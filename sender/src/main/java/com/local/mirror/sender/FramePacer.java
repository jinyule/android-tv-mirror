package com.local.mirror.sender;

import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;

/**
 * 帧节拍器：VirtualDisplay → SurfaceTexture →（OpenGL 拷贝）→ 编码器输入 Surface，按固定帧率输出。
 *
 * <p>为什么不用 MediaCodec 的 KEY_REPEAT_PREVIOUS_FRAME_AFTER：实测设成一个帧间隔时，静止画面只有约 22fps，
 * 画面在动时重复帧又会插进真实帧之间，30fps 片源输出变成 40fps、帧间隔 0~1ms（KEY_MAX_FPS_TO_ENCODER 管不住重复帧）。
 * 电视端海思解码器要攒约 4 帧才出帧，需要发送端恒定帧率、且不超过 maxFps（30 或 60）。
 *
 * <p>节拍（I = 1/fps）：
 * <ol>
 *   <li>任意两帧至少隔 I-容差（容差 = min(2ms, I/12)：30fps 时 ≥31.3ms，60fps 时 ≥15.3ms）。</li>
 *   <li>片源（VirtualDisplay 出帧）最近 1 秒不超过 1.1×fps 时"跟随"：新画面一到、满足最小间隔就画。
 *       片源帧率等于 fps 时（30fps 视频投 30fps、60fps 视频投 60fps）任何限速器都会把一次抖动造成的滞后一直保留下去
 *       （实测 30fps 片源每帧多等 11~16ms），所以只要片源本身不超速就不限速，输出帧率就是片源帧率。</li>
 *   <li>片源超速（120Hz 界面动画、60fps 视频投 30fps 档）时用令牌桶限速：额度按时间累积、上限 1.5I，
 *       每画一帧扣 I，额度满 I 才能画——帧率严格等于 fps，多余的帧被新帧覆盖。</li>
 * </ol>
 * 不用"固定网格 + 晚到重新对齐"（第二轮的做法）：定时器晚几毫秒就被当成晚到、网格不断提前，
 * 60fps 片源投 30fps 档输出 31fps，投 60fps 档会出现 <15ms 的帧间隔。
 * <ul>
 *   <li>有新画面：按上面的规则画最新的那一帧，pts 用该画面的采集时间（SurfaceTexture 时间戳，CLOCK_MONOTONIC），
 *       并保证 pts 间隔也不小于 I-容差。</li>
 *   <li>没有新画面：离上一个真实帧满 max(2I, 66.7ms) 仍没有新画面，才开始重复上一帧（pts 用当前时间），
 *       之后按额度每 I 重复一次——画面静止时就是稳定的 fps，只有静止后的第一个重复帧离上一帧约 67ms。
 *       等这么久是给低于 fps 的片源留余地：30fps 下只等 50ms 时，24fps 视频（帧间隔 41.7ms）会因为合成抖动
 *       被插进重复帧（实测输出 27fps）；60fps 下如果只等 2I（33ms），30fps 视频的每一帧都会和重复帧抢位置。
 *       按绝对时间等约 67ms，30fps 和 60fps 下 24/30fps 片源都是来一帧出一帧，不插帧。</li>
 * </ul>
 * 所有 GL 操作都在"镜投-帧节拍"线程上执行。
 */
final class FramePacer implements SurfaceTexture.OnFrameAvailableListener {
    private static final String TAG = "镜投.节拍";
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    /** 画面停下后，最早多久开始补重复帧（见类注释）。 */
    private static final long FIRST_REPEAT_AFTER_NS = 66_666_667L;

    private static final String VERTEX_SHADER =
            "attribute vec4 aPosition;\n"
                    + "attribute vec4 aTexCoord;\n"
                    + "uniform mat4 uTexMatrix;\n"
                    + "varying vec2 vTex;\n"
                    + "void main() {\n"
                    + "  gl_Position = aPosition;\n"
                    + "  vTex = (uTexMatrix * aTexCoord).xy;\n"
                    + "}\n";
    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n"
                    + "precision mediump float;\n"
                    + "varying vec2 vTex;\n"
                    + "uniform samplerExternalOES sTex;\n"
                    + "void main() {\n"
                    + "  gl_FragColor = texture2D(sTex, vTex);\n"
                    + "}\n";
    /** 全屏四边形：x, y, s, t（三角形带）。 */
    private static final float[] QUAD = {
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f,
    };

    private final HandlerThread thread = new HandlerThread("镜投-帧节拍");
    private Handler handler;

    private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
    private EGLContext context = EGL14.EGL_NO_CONTEXT;
    private EGLConfig config;
    private EGLSurface pbuffer = EGL14.EGL_NO_SURFACE;
    private EGLSurface window = EGL14.EGL_NO_SURFACE;

    private int texId;
    private SurfaceTexture surfaceTexture;
    private Surface inputSurface;
    private int program;
    private int aPosition;
    private int aTexCoord;
    private int uTexMatrix;
    private final float[] texMatrix = new float[16];
    private FloatBuffer quad;

    // 以下只在节拍线程上访问
    private int outWidth;
    private int outHeight;
    private long intervalNs = 1_000_000_000L / 30;
    /** 两帧最小间隔比 I 少的部分，见类注释。 */
    private long toleranceNs = 2_000_000L;
    private long lastDrawNs;
    /** 最近 1 秒内新画面到达的时间（环形缓冲），用来判断片源是否超速。 */
    private final long[] arrivals = new long[256];
    private int arrivalHead;
    private int arrivalCount;
    // 诊断：新画面从到达到画出的等待时间（每 5 秒打一次日志；限速时从第一帧开始等算起，被覆盖的帧也算在内）
    private long newFrameArrivalNs;
    private long statStartNs;
    private long statWaitSumNs;
    private long statWaitMaxNs;
    private int statReal;
    private int statRepeat;
    /** 令牌桶：当前额度（ns）和上次结算额度的时间。 */
    private long creditNs;
    private long creditAtNs;
    private boolean haveFrame;
    private boolean newFrame;
    private long newFrameTsNs;
    private long lastPtsNs;
    /** 上一个真实（非重复）帧画出的时间。 */
    private long lastRealDrawNs;
    private boolean checkPosted;
    private long framesDrawn;
    private long framesRepeated;

    private final Runnable check = () -> {
        checkPosted = false;
        tick();
    };

    /** 启动节拍线程并建立 GL 环境（同步）。 */
    void start() {
        thread.start();
        handler = new Handler(thread.getLooper());
        runSync(this::initGl);
    }

    /** VirtualDisplay 要渲染到的 Surface。 */
    Surface inputSurface() {
        return inputSurface;
    }

    /**
     * 切换输出到新的编码器输入 Surface（同步）。encoderSurface 为 null 表示暂停输出（编码器重建期间），
     * 这时 VirtualDisplay 的帧照样取走丢弃，避免它的缓冲队列堵住。
     */
    void setOutput(Surface encoderSurface, int width, int height, int fps) {
        runSync(() -> {
            releaseWindow();
            outWidth = width;
            outHeight = height;
            intervalNs = 1_000_000_000L / Math.max(1, fps);
            toleranceNs = Math.min(2_000_000L, intervalNs / 12);
            if (width > 0 && height > 0) surfaceTexture.setDefaultBufferSize(width, height);
            if (encoderSurface != null) {
                window = EGL14.eglCreateWindowSurface(display, config, encoderSurface, new int[] {EGL14.EGL_NONE}, 0);
                checkEgl("eglCreateWindowSurface");
                makeCurrent(window);
                creditNs = intervalNs;
                creditAtNs = System.nanoTime();
                schedule();
            } else {
                makeCurrent(pbuffer);
            }
        });
    }

    /** 统计：实际画出的帧数、其中重复帧数。 */
    long[] counters() {
        return new long[] {framesDrawn, framesRepeated};
    }

    void release() {
        if (handler == null) return;
        runSync(() -> {
            handler.removeCallbacks(check);
            releaseWindow();
            if (surfaceTexture != null) surfaceTexture.release();
            if (inputSurface != null) inputSurface.release();
            if (program != 0) GLES20.glDeleteProgram(program);
            if (texId != 0) GLES20.glDeleteTextures(1, new int[] {texId}, 0);
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (pbuffer != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, pbuffer);
                EGL14.eglDestroyContext(display, context);
                EGL14.eglReleaseThread();
                EGL14.eglTerminate(display);
            }
            display = EGL14.EGL_NO_DISPLAY;
        });
        thread.quitSafely();
    }

    // ---------------- 节拍线程 ----------------

    @Override
    public void onFrameAvailable(SurfaceTexture st) {
        // 在节拍线程上回调（setOnFrameAvailableListener 指定了 handler）
        if (display == EGL14.EGL_NO_DISPLAY) return;
        try {
            st.updateTexImage();
        } catch (RuntimeException e) {
            Log.w(TAG, "updateTexImage 失败: " + e);
            return;
        }
        newFrameTsNs = st.getTimestamp();
        long arrivedNs = System.nanoTime();
        if (!newFrame) newFrameArrivalNs = arrivedNs;
        arrivals[(arrivalHead + arrivalCount) % arrivals.length] = arrivedNs;
        if (arrivalCount < arrivals.length) arrivalCount++;
        else arrivalHead = (arrivalHead + 1) % arrivals.length;
        newFrame = true;
        haveFrame = true;
        tick();
    }

    private void tick() {
        if (window == EGL14.EGL_NO_SURFACE || !haveFrame) return;
        long now = System.nanoTime();
        refill(now);
        if (now >= lastDrawNs + intervalNs - toleranceNs) {
            if (newFrame ? (creditNs >= intervalNs || !sourceTooFast(now))
                    : (creditNs >= intervalNs && now >= repeatAfterNs())) {
                draw(now);
            }
        }
        schedule();
    }

    private void refill(long now) {
        creditNs = Math.min(intervalNs + intervalNs / 2, creditNs + (now - creditAtNs));
        creditAtNs = now;
    }

    private void schedule() {
        if (window == EGL14.EGL_NO_SURFACE) return;
        long now = System.nanoTime();
        long minGapAt = lastDrawNs + intervalNs - toleranceNs;
        long creditAt = creditAtNs + Math.max(0, intervalNs - creditNs);
        long target;
        if (newFrame) {
            target = sourceTooFast(now) ? Math.max(minGapAt, creditAt) : minGapAt;
        } else {
            target = Math.max(Math.max(minGapAt, creditAt), repeatAfterNs());
        }
        long delayMs = Math.max(0, (target - now + 999_999) / 1_000_000);
        if (checkPosted) handler.removeCallbacks(check);
        handler.postAtTime(check, SystemClock.uptimeMillis() + delayMs);
        checkPosted = true;
    }

    /** 片源最近 1 秒的出帧数是否超过 1.1×fps。 */
    private boolean sourceTooFast(long now) {
        while (arrivalCount > 0 && now - arrivals[arrivalHead] > 1_000_000_000L) {
            arrivalHead = (arrivalHead + 1) % arrivals.length;
            arrivalCount--;
        }
        return arrivalCount * intervalNs > 1_100_000_000L;
    }

    /** 没有新画面时，最早从什么时候开始补重复帧：离上一个真实帧 max(2I, 66.7ms)。 */
    private long repeatAfterNs() {
        return lastRealDrawNs + Math.max(2 * intervalNs, FIRST_REPEAT_AFTER_NS) - toleranceNs;
    }

    private void draw(long now) {
        boolean repeat = !newFrame;
        long pts = repeat ? now : newFrameTsNs;
        if (pts <= 0) pts = now;
        // pts 间隔也不小于 I-容差：新画面的采集时间可能早于上一个重复帧、和上一帧的采集时间挨得很近，
        // 也可能略晚于此刻（VirtualDisplay 的缓冲时间戳有时是预计上屏时间），所以不能用 now 封顶。
        // 往后推的量有界：每帧最多推 I-容差，而帧本身间隔 ≥ I-容差，很快就回到真实时间。
        if (lastPtsNs > 0) pts = Math.max(pts, lastPtsNs + intervalNs - toleranceNs);
        surfaceTexture.getTransformMatrix(texMatrix);
        GLES20.glViewport(0, 0, outWidth, outHeight);
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0);
        quad.position(0);
        GLES20.glVertexAttribPointer(aPosition, 2, GLES20.GL_FLOAT, false, 16, quad);
        GLES20.glEnableVertexAttribArray(aPosition);
        quad.position(2);
        GLES20.glVertexAttribPointer(aTexCoord, 2, GLES20.GL_FLOAT, false, 16, quad);
        GLES20.glEnableVertexAttribArray(aTexCoord);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        EGLExt.eglPresentationTimeANDROID(display, window, pts);
        if (!EGL14.eglSwapBuffers(display, window)) {
            Log.w(TAG, "eglSwapBuffers 失败: 0x" + Integer.toHexString(EGL14.eglGetError()));
        }
        lastPtsNs = pts;
        lastDrawNs = now;
        creditNs = Math.max(0, creditNs - intervalNs);
        newFrame = false;
        framesDrawn++;
        if (repeat) {
            framesRepeated++;
            statRepeat++;
        } else {
            lastRealDrawNs = now;
            long wait = now - newFrameArrivalNs;
            statWaitSumNs += wait;
            statWaitMaxNs = Math.max(statWaitMaxNs, wait);
            statReal++;
        }
        if (now - statStartNs >= 5_000_000_000L) {
            if (statStartNs > 0) {
                Log.i(TAG, String.format(Locale.ROOT, "近 %.1fs：新画面 %d 帧（平均等待 %.1fms，最大 %.1fms），重复帧 %d",
                        (now - statStartNs) / 1e9, statReal, statReal > 0 ? statWaitSumNs / 1e6 / statReal : 0.0,
                        statWaitMaxNs / 1e6, statRepeat));
            }
            statStartNs = now;
            statWaitSumNs = statWaitMaxNs = 0;
            statReal = statRepeat = 0;
        }
    }

    private void initGl() {
        display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int[] version = new int[2];
        if (!EGL14.eglInitialize(display, version, 0, version, 1)) throw new IllegalStateException("eglInitialize 失败");
        int[] attribs = {
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE};
        EGLConfig[] configs = new EGLConfig[1];
        int[] num = new int[1];
        if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, num, 0) || num[0] == 0) {
            throw new IllegalStateException("找不到可录制的 EGL 配置");
        }
        config = configs[0];
        context = EGL14.eglCreateContext(display, config, EGL14.EGL_NO_CONTEXT,
                new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        checkEgl("eglCreateContext");
        pbuffer = EGL14.eglCreatePbufferSurface(display, config,
                new int[] {EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE}, 0);
        checkEgl("eglCreatePbufferSurface");
        makeCurrent(pbuffer);

        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        texId = tex[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        surfaceTexture = new SurfaceTexture(texId);
        surfaceTexture.setOnFrameAvailableListener(this, handler);
        inputSurface = new Surface(surfaceTexture);

        program = buildProgram();
        aPosition = GLES20.glGetAttribLocation(program, "aPosition");
        aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord");
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix");
        quad = ByteBuffer.allocateDirect(QUAD.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(QUAD).position(0);
    }

    private int buildProgram() {
        int vs = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
        int fs = compile(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER);
        int p = GLES20.glCreateProgram();
        GLES20.glAttachShader(p, vs);
        GLES20.glAttachShader(p, fs);
        GLES20.glLinkProgram(p);
        int[] ok = new int[1];
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException("着色器链接失败: " + GLES20.glGetProgramInfoLog(p));
        GLES20.glDeleteShader(vs);
        GLES20.glDeleteShader(fs);
        return p;
    }

    private static int compile(int type, String src) {
        int s = GLES20.glCreateShader(type);
        GLES20.glShaderSource(s, src);
        GLES20.glCompileShader(s);
        int[] ok = new int[1];
        GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
        if (ok[0] == 0) throw new IllegalStateException("着色器编译失败: " + GLES20.glGetShaderInfoLog(s));
        return s;
    }

    private void makeCurrent(EGLSurface s) {
        if (!EGL14.eglMakeCurrent(display, s, s, context)) {
            throw new IllegalStateException("eglMakeCurrent 失败: 0x" + Integer.toHexString(EGL14.eglGetError()));
        }
    }

    private void releaseWindow() {
        if (window != EGL14.EGL_NO_SURFACE) {
            makeCurrent(pbuffer);
            EGL14.eglDestroySurface(display, window);
            window = EGL14.EGL_NO_SURFACE;
        }
    }

    private static void checkEgl(String what) {
        int err = EGL14.eglGetError();
        if (err != EGL14.EGL_SUCCESS) throw new IllegalStateException(what + " 失败: 0x" + Integer.toHexString(err));
    }

    /** 在节拍线程上同步执行，异常抛回调用方。 */
    private void runSync(Runnable r) {
        if (Thread.currentThread() == thread) {
            r.run();
            return;
        }
        CountDownLatch done = new CountDownLatch(1);
        RuntimeException[] err = new RuntimeException[1];
        handler.post(() -> {
            try {
                r.run();
            } catch (RuntimeException e) {
                err[0] = e;
            } finally {
                done.countDown();
            }
        });
        try {
            done.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (err[0] != null) throw err[0];
    }
}
