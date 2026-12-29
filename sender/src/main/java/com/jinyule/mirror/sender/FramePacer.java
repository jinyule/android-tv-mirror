package com.jinyule.mirror.sender;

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
import android.view.Surface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.Locale;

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
                    + "uniform vec4 uCrop;\n" // 裁剪区域 (u0, v0, 宽, 高)，完整画面为 (0, 0, 1, 1)
                    + "varying vec2 vTex;\n"
                    + "void main() {\n"
                    + "  gl_Position = aPosition;\n"
                    + "  vTex = (uTexMatrix * vec4(uCrop.xy + aTexCoord.xy * uCrop.zw, 0.0, 1.0)).xy;\n"
                    + "}\n";
    private static final String FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n"
                    + "precision mediump float;\n"
                    + "varying vec2 vTex;\n"
                    + "uniform samplerExternalOES sTex;\n"
                    + "void main() {\n"
                    + "  gl_FragColor = texture2D(sTex, vTex);\n"
                    + "}\n";
    /**
     * 黑边检测的亮度剖面：输出一行像素，每个像素是完整画面一列（uAxis=0）或一行（uAxis=1）上
     * {@value #PROFILE_SAMPLES} 个采样点的最大亮度（R）和最小亮度（G）。
     * 采样跳过两端各 {@value #PROFILE_EDGE_SKIP}：横屏时状态栏（"Wi-Fi"、电量）和侧边导航栏是横跨/竖贯
     * 黑边的细条，不跳过的话这些列（行）会被当成内容，黑边就裁不干净。
     */
    private static final int PROFILE_SAMPLES = 128;
    private static final String PROFILE_EDGE_SKIP = "0.07";
    private static final String PROFILE_VERTEX_SHADER =
            "attribute vec4 aPosition;\n"
                    + "varying float vPos;\n"
                    + "void main() {\n"
                    + "  gl_Position = aPosition;\n"
                    + "  vPos = (aPosition.x + 1.0) * 0.5;\n"
                    + "}\n";
    private static final String PROFILE_FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n"
                    + "precision highp float;\n"
                    + "varying float vPos;\n"
                    + "uniform samplerExternalOES sTex;\n"
                    + "uniform mat4 uTexMatrix;\n"
                    + "uniform float uAxis;\n"
                    + "void main() {\n"
                    + "  float mx = 0.0;\n"
                    + "  float mn = 1.0;\n"
                    + "  for (int i = 0; i < " + PROFILE_SAMPLES + "; i++) {\n"
                    + "    float s = " + PROFILE_EDGE_SKIP + " + (float(i) + 0.5) / " + PROFILE_SAMPLES
                    + ".0 * (1.0 - 2.0 * " + PROFILE_EDGE_SKIP + ");\n"
                    + "    vec2 uv = uAxis < 0.5 ? vec2(vPos, s) : vec2(s, vPos);\n"
                    + "    vec3 c = texture2D(sTex, (uTexMatrix * vec4(uv, 0.0, 1.0)).xy).rgb;\n"
                    + "    float y = dot(c, vec3(0.299, 0.587, 0.114));\n"
                    + "    mx = max(mx, y);\n"
                    + "    mn = min(mn, y);\n"
                    + "  }\n"
                    + "  gl_FragColor = vec4(mx, mn, 0.0, 1.0);\n"
                    + "}\n";
    /** 检测间隔：60fps 下每 400ms 一次，一次只画两行剖面、读回几 KB。 */
    private static final long DETECT_INTERVAL_NS = 400_000_000L;
    /** 剖面最长 2048 像素（2800 宽的屏上误差约 1.4 像素）。 */
    private static final int PROFILE_MAX_LEN = 2048;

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
    private int uCrop;
    private final float[] texMatrix = new float[16];
    // 黑边检测
    private int profileProgram;
    private int pPosition;
    private int pTexMatrix;
    private int pAxis;
    private int profileTex;
    private int profileFbo;
    private int profileFboWidth;
    private ByteBuffer profileBuf;
    private final BlackBarDetector detector = new BlackBarDetector();
    private volatile boolean autoCrop = true;
    interface BlackSampleListener { void sample(boolean black, long nowNs); }
    private volatile BlackSampleListener blackSampleListener;

    void setBlackSampleListener(BlackSampleListener listener) {
        blackSampleListener = listener;
    }
    /** 整屏投判黑（BEHAVIOR-SPEC 第 53 节）。只读亮度剖面，不影响节拍和裁剪。 */
    private final BlackSampler blackSampler = new BlackSampler();
    private volatile boolean watchBlack;

    /** 整屏投时打开；单独投 App 走 {@link #setBlackSampleListener}。 */
    void setWatchBlack(boolean on) {
        watchBlack = on;
    }

    /** 画面到此刻连续黑了多久，0 = 不黑。任意线程。 */
    long blackForMs() {
        return watchBlack ? blackSampler.blackForMs(System.nanoTime()) : 0;
    }

    private volatile float[] desiredCrop = BlackBarDetector.FULL;
    private volatile Runnable cropListener;
    private volatile Runnable outputErrorListener;
    private long lastDetectNs;
    /** 当前编码器使用的裁剪（已内缩 1 像素，避免采到黑边的插值）和 VirtualDisplay 尺寸。 */
    private float[] drawCrop = {0f, 0f, 1f, 1f};
    private int srcWidth;
    private int srcHeight;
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
    /** 这一帧画完马上要为裁黑边读一次，判黑就用那次的结果，不另外读。 */
    private boolean cropReadNext;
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
        if (!runSync(this::initGl)) throw new IllegalStateException("节拍线程初始化 GL 超时");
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
        setOutput(encoderSurface, width, height, fps, BlackBarDetector.FULL, width, height);
    }

    /**
     * @param crop       编码哪一块（{u0, v0, u1, v1}，完整画面为 {0,0,1,1}）
     * @param srcW, srcH VirtualDisplay 的尺寸（裁剪时会比编码尺寸大，保证裁出来的区域不用放大）
     */
    void setOutput(Surface encoderSurface, int width, int height, int fps, float[] crop, int srcW, int srcH) {
        runSync(() -> {
            releaseWindow();
            outWidth = width;
            outHeight = height;
            intervalNs = 1_000_000_000L / Math.max(1, fps);
            toleranceNs = Math.min(2_000_000L, intervalNs / 12);
            if (srcW > 0 && srcH > 0) {
                srcWidth = srcW;
                srcHeight = srcH;
                surfaceTexture.setDefaultBufferSize(srcW, srcH);
                // 被裁的边往里缩 1 个源像素：线性插值不会把黑边的颜色带进来
                float du = 1f / srcW, dv = 1f / srcH;
                drawCrop = new float[] {
                        crop[0] > 0 ? crop[0] + du : 0f, crop[1] > 0 ? crop[1] + dv : 0f,
                        crop[2] < 1 ? crop[2] - du : 1f, crop[3] < 1 ? crop[3] - dv : 1f};
            }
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

    /** 检测到黑边变化、需要按新裁剪重建编码器时回调（在节拍线程上，不能阻塞）。 */
    /** 超时后才执行的同步任务出错（输出可能没接上）时回调，在节拍线程上调用。 */
    void setOutputErrorListener(Runnable r) {
        outputErrorListener = r;
    }

    void setCropListener(Runnable r) {
        cropListener = r;
    }

    /** 当前希望使用的裁剪区域（编码线程重建时读取）。 */
    float[] desiredCrop() {
        return desiredCrop;
    }

    /** 界面开关"自动裁掉黑边"。关闭时立即回到完整画面。 */
    void setAutoCrop(boolean on) {
        autoCrop = on;
        if (handler == null) return;
        handler.post(() -> {
            if (!on) {
                detector.reset();
                setDesiredCrop(BlackBarDetector.FULL, "关闭自动裁黑边");
            }
        });
    }

    /** 旋转等源尺寸变化：回到完整画面，重新检测（编码器会因为源尺寸变化而重建，这里不再通知）。 */
    void resetCrop() {
        if (handler == null) return;
        handler.post(() -> {
            detector.reset();
            desiredCrop = BlackBarDetector.FULL;
            lastDetectNs = System.nanoTime(); // 给旋转后的画面一点时间稳定
        });
    }

    private void setDesiredCrop(float[] c, String why) {
        if (BlackBarDetector.close(c, desiredCrop)) return;
        Log.i(TAG, why + "：裁剪 " + BlackBarDetector.text(desiredCrop) + " → " + BlackBarDetector.text(c));
        desiredCrop = c;
        Runnable l = cropListener;
        if (l != null) l.run();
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
            if (profileProgram != 0) GLES20.glDeleteProgram(profileProgram);
            if (profileFbo != 0) GLES20.glDeleteFramebuffers(1, new int[] {profileFbo}, 0);
            if (profileTex != 0) GLES20.glDeleteTextures(1, new int[] {profileTex}, 0);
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
        blackSampler.onNewFrame(arrivedNs);
        cropReadNext = autoCrop && blackSampleListener == null && window != EGL14.EGL_NO_SURFACE
                && arrivedNs - lastDetectNs >= DETECT_INTERVAL_NS;
        tick();
        if (cropReadNext) {
            cropReadNext = false;
            lastDetectNs = arrivedNs;
            try {
                detectBlackBars(arrivedNs, true);
            } catch (RuntimeException e) {
                Log.w(TAG, "黑边检测失败: " + e);
            }
        }
    }

    /**
     * 把完整画面画成两条亮度剖面（列、行）读回，交给 {@link BlackBarDetector}。
     * 每次只画 W+H 个像素（每像素 128 次采样），读回几 KB，60fps 下每 400ms 一次，开销可以忽略。
     */
    private void detectBlackBars(long now, boolean cropToo) {
        if (srcWidth <= 0 || srcHeight <= 0) return;
        int w = Math.min(srcWidth, PROFILE_MAX_LEN);
        int h = Math.min(srcHeight, PROFILE_MAX_LEN);
        int len = Math.max(w, h);
        if (profileFbo == 0 || profileFboWidth < len) createProfileFbo(len);
        surfaceTexture.getTransformMatrix(texMatrix);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, profileFbo);
        GLES20.glUseProgram(profileProgram);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glUniformMatrix4fv(pTexMatrix, 1, false, texMatrix, 0);
        quad.position(0);
        GLES20.glVertexAttribPointer(pPosition, 2, GLES20.GL_FLOAT, false, 16, quad);
        GLES20.glEnableVertexAttribArray(pPosition);
        GLES20.glViewport(0, 0, w, 1);
        GLES20.glUniform1f(pAxis, 0f);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        GLES20.glViewport(0, 1, h, 1);
        GLES20.glUniform1f(pAxis, 1f);
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
        profileBuf.clear();
        GLES20.glReadPixels(0, 0, profileFboWidth, 2, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, profileBuf);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        int[] colMax = new int[w], colMin = new int[w], rowMax = new int[h], rowMin = new int[h];
        for (int i = 0; i < w; i++) {
            colMax[i] = profileBuf.get(i * 4) & 0xff;
            colMin[i] = profileBuf.get(i * 4 + 1) & 0xff;
        }
        int row1 = profileFboWidth * 4;
        for (int i = 0; i < h; i++) {
            rowMax[i] = profileBuf.get(row1 + i * 4) & 0xff;
            rowMin[i] = profileBuf.get(row1 + i * 4 + 1) & 0xff;
        }
        BlackSampleListener black = blackSampleListener;
        if (black != null) {
            boolean allBlack = true;
            for (int v : colMax) allBlack &= v <= 12;
            for (int v : rowMax) allBlack &= v <= 12;
            black.sample(allBlack, now);
        }
        if (watchBlack && blackSampler.onSample(BlackBarDetector.pureBlack(colMax, w, rowMax, h), now)) {
            // 这条线路要真的 GL，单测够不着：真机上看这一行确认接通了
            Log.i(TAG, "整屏判黑：读到第一次");
        }
        if (!autoCrop || !cropToo) return;
        float[] detected = BlackBarDetector.analyze(colMax, colMin, w, rowMax, rowMin, h);
        if (detector.update(detected, now)) setDesiredCrop(detector.current(), "黑边变化");
    }

    private void createProfileFbo(int len) {
        if (profileFbo != 0) {
            GLES20.glDeleteFramebuffers(1, new int[] {profileFbo}, 0);
            GLES20.glDeleteTextures(1, new int[] {profileTex}, 0);
        }
        int[] ids = new int[1];
        GLES20.glGenTextures(1, ids, 0);
        profileTex = ids[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, profileTex);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, len, 2, 0, GLES20.GL_RGBA,
                GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
        GLES20.glGenFramebuffers(1, ids, 0);
        profileFbo = ids[0];
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, profileFbo);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D,
                profileTex, 0);
        int status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
        if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
            throw new IllegalStateException("剖面 FBO 不完整: 0x" + Integer.toHexString(status));
        }
        profileFboWidth = len;
        profileBuf = ByteBuffer.allocateDirect(len * 2 * 4).order(ByteOrder.nativeOrder());
    }

    private void tick() {
        if (window == EGL14.EGL_NO_SURFACE || !haveFrame) return;
        long now = System.nanoTime();
        if (blackSampleListener != null && now - lastDetectNs >= DETECT_INTERVAL_NS) {
            lastDetectNs = now;
            try {
                detectBlackBars(now, true);
            } catch (RuntimeException e) {
                Log.w(TAG, "虚拟屏黑画面检测失败", e);
            }
        }
        refill(now);
        if (now >= lastDrawNs + intervalNs - toleranceNs) {
            if (newFrame ? (creditNs >= intervalNs || !sourceTooFast(now))
                    : (creditNs >= intervalNs && now >= repeatAfterNs())) {
                draw(now);
            }
        }
        schedule();
        // 放在画完之后，不让这一帧等它。自动裁黑边每 400ms 顺带取样，走到这里的只有：它关着，或画面停住、最后一张还没看过
        if (watchBlack && !cropReadNext && blackSampler.due(now)) {
            try {
                detectBlackBars(now, false);
            } catch (RuntimeException e) {
                Log.w(TAG, "整屏黑画面检测失败，这次投屏不再检测", e);
                watchBlack = false;
            }
        }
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

    static long presentationNs(long pts, long now, long lastPtsNs, long minGap) {
        // VirtualDisplay 有时给的是预计上屏时间，允许正常超前；异时钟的值不能抬高后续每帧的下限。
        if (pts <= 0 || pts - now > 100_000_000L) pts = now;
        // 采集可能早于上次补帧，仍要保持 I-容差 的最小间隔。
        if (lastPtsNs <= 0) return pts;
        // 间隔加不下时饱和；上一帧已到上限时只能持平，不能回绕倒退。
        if (minGap > Long.MAX_VALUE - lastPtsNs) return Long.MAX_VALUE;
        return Math.max(pts, lastPtsNs + minGap);
    }

    private void draw(long now) {
        boolean repeat = !newFrame;
        long pts = presentationNs(repeat ? now : newFrameTsNs, now, lastPtsNs, intervalNs - toleranceNs);
        surfaceTexture.getTransformMatrix(texMatrix);
        GLES20.glViewport(0, 0, outWidth, outHeight);
        GLES20.glUseProgram(program);
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
        GLES20.glUniformMatrix4fv(uTexMatrix, 1, false, texMatrix, 0);
        GLES20.glUniform4f(uCrop, drawCrop[0], drawCrop[1], drawCrop[2] - drawCrop[0], drawCrop[3] - drawCrop[1]);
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

        program = buildProgram(VERTEX_SHADER, FRAGMENT_SHADER);
        aPosition = GLES20.glGetAttribLocation(program, "aPosition");
        aTexCoord = GLES20.glGetAttribLocation(program, "aTexCoord");
        uTexMatrix = GLES20.glGetUniformLocation(program, "uTexMatrix");
        uCrop = GLES20.glGetUniformLocation(program, "uCrop");
        profileProgram = buildProgram(PROFILE_VERTEX_SHADER, PROFILE_FRAGMENT_SHADER);
        pPosition = GLES20.glGetAttribLocation(profileProgram, "aPosition");
        pTexMatrix = GLES20.glGetUniformLocation(profileProgram, "uTexMatrix");
        pAxis = GLES20.glGetUniformLocation(profileProgram, "uAxis");
        quad = ByteBuffer.allocateDirect(QUAD.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        quad.put(QUAD).position(0);
    }

    private int buildProgram(String vertex, String fragment) {
        int vs = compile(GLES20.GL_VERTEX_SHADER, vertex);
        int fs = compile(GLES20.GL_FRAGMENT_SHADER, fragment);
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

    /**
     * 同步等待的上限。节拍线程可能卡在 eglSwapBuffers（编码器输入队列满、编码器又不出帧），
     * 这时编码线程不能在 setOutput(null)/release() 上永久等待：超时后记日志（带节拍线程的栈）、继续停止流程——
     * 编码线程接着释放编码器，卡住的 swap 随之返回，排队的任务仍按顺序在节拍线程上执行。
     */
    static final long SYNC_TIMEOUT_MS = 2000;

    /**
     * 在节拍线程上同步执行，异常抛回调用方；超过 {@link #SYNC_TIMEOUT_MS} 返回 false（任务仍会在之后执行）。
     * 超时的任务之后执行时如果出错（例如 setOutput 里 eglCreateWindowSurface 失败，编码器就收不到帧），
     * 调用方已经走了：记日志并通知 {@link #setOutputErrorListener 输出出错监听}（VideoPipeline 据此重建编码器）。
     */
    private boolean runSync(Runnable r) {
        if (Thread.currentThread() == thread) {
            r.run();
            return true;
        }
        return SyncCall.run(handler::post, r, SYNC_TIMEOUT_MS, () -> {
            StringBuilder sb = new StringBuilder();
            for (StackTraceElement el : thread.getStackTrace()) sb.append("\n    at ").append(el);
            Log.w(TAG, "节拍线程 " + SYNC_TIMEOUT_MS + "ms 内没有完成同步任务，不再等待，继续后续流程。节拍线程栈：" + sb);
        }, e -> {
            Log.e(TAG, "超时后才执行的同步任务出错，请求重建编码器", e);
            Runnable l = outputErrorListener;
            if (l != null) l.run();
        });
    }
}
