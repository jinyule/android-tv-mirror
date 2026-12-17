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
import java.util.concurrent.CountDownLatch;

/**
 * 帧节拍器：VirtualDisplay → SurfaceTexture →（OpenGL 拷贝）→ 编码器输入 Surface，按固定帧率输出。
 *
 * <p>为什么不用 MediaCodec 的 KEY_REPEAT_PREVIOUS_FRAME_AFTER：实测设成一个帧间隔时，静止画面只有约 22fps，
 * 画面在动时重复帧又会插进真实帧之间，30fps 片源输出变成 40fps、帧间隔 0~1ms（KEY_MAX_FPS_TO_ENCODER 管不住重复帧）。
 * 电视端海思解码器要攒约 4 帧才出帧、最多显示 30fps，需要发送端恒定帧率、且不超过 maxFps。
 *
 * <p>节拍（I = 1/fps）：每个节拍点 nextDue 最多出一帧，长期帧率不超过 fps；任意两帧至少隔 I-2ms。
 * <ul>
 *   <li>有新画面：到 max(nextDue, 上一帧 + I)（提前 2ms 容差）就画，pts 用该画面的采集时间（SurfaceTexture 时间戳，CLOCK_MONOTONIC）。
 *       准时画的，nextDue 沿网格前进 I；新画面来晚了（已过 nextDue）就立即画，并以此刻重新对齐网格，
 *       这样 24fps、30fps 片源的帧来一帧画一帧，不会因为相位差被推迟或被重复帧挤掉。</li>
 *   <li>没有新画面：过了 nextDue 再等一个间隔仍没有，就重复上一帧，pts 用当前时间，网格照常前进——
 *       画面静止时就是稳定的 fps（只有静止后的第一个重复帧离上一帧约 2 个间隔）。
 *       多等这一个间隔是给低于 fps 的片源留余地：24fps 视频的帧间隔 41.7ms，只等半个间隔（50ms）时
 *       合成抖动就会让重复帧插进真实帧之间（实测 24fps 片源输出变成 27fps）；等一个间隔后 20fps 以上的片源都不会被插帧。</li>
 * </ul>
 * 所有 GL 操作都在"镜投-帧节拍"线程上执行。
 */
final class FramePacer implements SurfaceTexture.OnFrameAvailableListener {
    private static final String TAG = "镜投.节拍";
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    private static final long EARLY_TOLERANCE_NS = 2_000_000L;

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
    private boolean haveFrame;
    private boolean newFrame;
    private long newFrameTsNs;
    private long nextDueNs;
    private long lastPtsNs;
    private long lastDrawNs;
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
            if (width > 0 && height > 0) surfaceTexture.setDefaultBufferSize(width, height);
            if (encoderSurface != null) {
                window = EGL14.eglCreateWindowSurface(display, config, encoderSurface, new int[] {EGL14.EGL_NONE}, 0);
                checkEgl("eglCreateWindowSurface");
                makeCurrent(window);
                nextDueNs = System.nanoTime();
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
        newFrame = true;
        haveFrame = true;
        tick();
    }

    private void tick() {
        if (window == EGL14.EGL_NO_SURFACE || !haveFrame) return;
        long now = System.nanoTime();
        if (newFrame) {
            if (now >= newFrameDueNs() - EARLY_TOLERANCE_NS) {
                draw(now);
            }
        } else if (now >= nextDueNs + intervalNs) {
            draw(now);
        }
        schedule();
    }

    private void schedule() {
        if (window == EGL14.EGL_NO_SURFACE) return;
        long target = newFrame ? newFrameDueNs() - EARLY_TOLERANCE_NS : nextDueNs + intervalNs;
        long delayMs = Math.max(0, (target - System.nanoTime() + 999_999) / 1_000_000);
        if (checkPosted) handler.removeCallbacks(check);
        handler.postAtTime(check, SystemClock.uptimeMillis() + delayMs);
        checkPosted = true;
    }

    /** 新画面最早可画的时间：节拍点，且离上一帧（可能是晚半拍的重复帧）至少一个间隔。 */
    private long newFrameDueNs() {
        return Math.max(nextDueNs, lastDrawNs + intervalNs);
    }

    private void draw(long now) {
        boolean repeat = !newFrame;
        long pts = repeat ? now : newFrameTsNs;
        if (pts <= 0) pts = now;
        // pts 间隔也不小于 I-2ms：新画面的采集时间可能早于上一个重复帧，或和上一帧的采集时间挨得很近
        long minPts = lastPtsNs + intervalNs - EARLY_TOLERANCE_NS;
        if (lastPtsNs > 0 && pts < minPts) pts = Math.min(minPts, now);
        if (pts <= lastPtsNs) pts = lastPtsNs + 1_000L;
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
        newFrame = false;
        framesDrawn++;
        if (repeat) framesRepeated++;
        if (repeat) {
            // 重复帧画在 nextDue + I，网格照常前进一格，下一个重复帧在再一个间隔之后；
            // 落后不止一格（比如节拍线程被卡住）就从此刻重新起算
            nextDueNs += intervalNs;
            if (now - nextDueNs > intervalNs) nextDueNs = now;
        } else if (now > nextDueNs) {
            // 新画面来晚了：以此刻重新对齐网格（减去容差，免得下一帧因为几毫秒抖动被推迟一整个间隔）
            nextDueNs = now + intervalNs - EARLY_TOLERANCE_NS;
        } else {
            nextDueNs += intervalNs;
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
