package com.local.mirror.sender;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;

import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.Protocol;

import java.io.IOException;
import java.nio.ByteBuffer;

/**
 * 画面采集与编码：MediaProjection → VirtualDisplay → FramePacer（恒定帧率）→ MediaCodec(avc, Surface 输入)。
 *
 * <p>编码器只由"镜投-视频编码"线程创建、驱动和释放；其他线程只能通过 volatile 标志
 * 请求改码率、请求同步帧、请求重建（旋转），由编码线程在下一次循环（≤10ms）里执行。
 *
 * <p>Android 14+ 同一个 MediaProjection 只能 createVirtualDisplay 一次，所以旋转、重连都不重建
 * VirtualDisplay，只 resize + setSurface 换到新编码器上。
 */
final class VideoPipeline implements Runnable, VideoSource {
    private static final String TAG = "镜投.视频";
    /** HELLO_ACK 没给 maxSize/maxFps 时的缺省值（DESIGN 第 5 节）。 */
    static final int DEFAULT_BOX_LONG = 1920;
    static final int DEFAULT_BOX_SHORT = 1080;
    static final int DEFAULT_FPS = 30;
    static final int MAX_FPS = 60;
    /**
     * 编码器自身的关键帧间隔只作兜底（10s）。实际间隔（low_latency 1s、quality 2s）由编码线程按当前模式
     * 主动请求同步帧实现：切模式不用重建编码器，也不会和编码器自己的 GOP 叠出多余的关键帧。
     */
    static final int I_FRAME_INTERVAL_S = 10;
    /** 编码输出去向（会话把它转给当前连接）。在 sinkLock 内调用，实现不能阻塞。 */
    interface Sink {
        void onVideoFormat(KeyValues kv);

        void onVideoData(byte[] data, int flags, long ptsUs);
    }

    interface ErrorListener {
        void onVideoError(String msg);
    }

    private final Context context;
    private final MediaProjection projection;
    private final ErrorListener errorListener;
    private final Object sinkLock = new Object();
    private Sink sink;
    private KeyValues cachedFormat;
    private byte[] cachedConfig;

    private volatile boolean stopped;
    private volatile boolean reconfigure;
    private volatile int pendingBitrate = -1;
    private volatile boolean pendingSync;
    private volatile int bitrate;
    private volatile int srcWidth;
    private volatile int srcHeight;
    /** 正在编码的源尺寸（编码线程写，兜底检查读）。 */
    private volatile int builtSrcWidth;
    private volatile int builtSrcHeight;
    /** 自然方向是否竖屏，start() 时由第一次读到的尺寸和旋转确定。只在主线程访问。 */
    private boolean naturalPortrait = true;
    private boolean naturalKnown;
    private volatile int rotationDeg;
    private volatile int encWidth;
    private volatile int encHeight;
    private volatile float fps;
    private volatile int targetFps = DEFAULT_FPS;
    private volatile int boxLong = DEFAULT_BOX_LONG;
    private volatile int boxShort = DEFAULT_BOX_SHORT;
    /** 自动裁黑边开关（界面"自动裁掉黑边"），以及当前编码用的裁剪区域 {u0, v0, u1, v1}。 */
    private volatile boolean autoCrop = true;
    private volatile float[] activeCrop = BlackBarDetector.FULL;
    private volatile FramePacer pacerRef;
    /** 画面填充方式（Protocol.FIT_*），只对横屏内容生效。 */
    private volatile String fit = Protocol.FIT_CONTAIN;
    /** 当前编码器的布局（编码线程写，其他线程只读比较）。 */
    private volatile Layout currentLayout;
    /** 当前模式要求的最长关键帧间隔（us）。 */
    private volatile long keyFrameIntervalUs = 2_000_000L;
    private Thread thread;

    private final DisplayManager displayManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int displayId) {
        }

        @Override
        public void onDisplayRemoved(int displayId) {
        }

        @Override
        public void onDisplayChanged(int displayId) {
            if (displayId == Display.DEFAULT_DISPLAY) refreshSourceSize("显示变化");
        }
    };

    VideoPipeline(Context context, MediaProjection projection, int initialBitrate, ErrorListener errorListener) {
        this.context = context.getApplicationContext();
        this.projection = projection;
        this.bitrate = initialBitrate;
        this.errorListener = errorListener;
        this.displayManager = context.getSystemService(DisplayManager.class);
    }

    @Override
    public void start() {
        readDisplay();
        displayManager.registerDisplayListener(displayListener, mainHandler);
        mainHandler.postDelayed(fallbackCheck, FALLBACK_CHECK_MS);
        thread = new Thread(this, "镜投-视频编码");
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
    }

    @Override
    public void stop() {
        stopped = true;
        displayManager.unregisterDisplayListener(displayListener);
        mainHandler.removeCallbacks(fallbackCheck);
        mainHandler.removeCallbacks(staleRecheck);
        if (thread != null) {
            try {
                thread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** 接上（或断开，传 null）输出去向；接上时先补发当前格式和 SPS/PPS，再请求同步帧。 */
    @Override
    public void attach(Sink s) {
        synchronized (sinkLock) {
            sink = s;
            if (s != null) {
                if (cachedFormat != null) s.onVideoFormat(cachedFormat.put("bitrate", pendingBitrate > 0 ? pendingBitrate : bitrate));
                if (cachedConfig != null) s.onVideoData(cachedConfig, Protocol.FLAG_CODEC_CONFIG, 0);
            }
        }
        if (s != null) requestKeyFrame();
    }

    /** 按电视端能力（HELLO_ACK.maxFps / maxSize）限制编码参数；变化时重建编码器。 */
    @Override
    public void setLimits(int maxFps, int maxLong, int maxShort) {
        int f = Math.max(1, Math.min(MAX_FPS, maxFps));
        boolean changed = f != targetFps || maxLong != boxLong || maxShort != boxShort;
        targetFps = f;
        boxLong = maxLong;
        boxShort = maxShort;
        if (changed && thread != null) {
            Log.i(TAG, "电视端能力变化：" + f + "fps，" + maxLong + "x" + maxShort + "，重建编码器");
            reconfigure = true;
        }
    }

    /** 界面开关"自动裁掉黑边"：关闭时立即回到完整画面（节拍器通知后重建编码器）。 */
    @Override
    public void setAutoCrop(boolean on) {
        if (autoCrop == on) return;
        autoCrop = on;
        Log.i(TAG, "自动裁黑边：" + (on ? "开" : "关"));
        FramePacer p = pacerRef;
        if (p != null) p.setAutoCrop(on);
    }

    /** 画面填充方式：只有输出布局真的变了（横屏且不是 16:9）才重建编码器。 */
    @Override
    public void setFit(String f) {
        if (!Protocol.FIT_COVER.equals(f) && !Protocol.FIT_STRETCH.equals(f)) f = Protocol.FIT_CONTAIN;
        if (f.equals(fit)) return;
        fit = f;
        Layout cur = currentLayout;
        if (cur == null) return;
        Layout next = layout(cur.srcW, cur.srcH, cur.barCrop, f, boxLong, boxShort);
        if (!next.sameOutput(cur)) {
            Log.i(TAG, "画面填充改为 " + f + "，输出 " + cur.encW + "x" + cur.encH + " → " + next.encW + "x" + next.encH + "，重建编码器");
            reconfigure = true;
        } else {
            Log.i(TAG, "画面填充改为 " + f + "，当前内容不受影响（竖屏或已是 16:9）");
        }
    }

    /** 一次编码器配置的几何布局。 */
    static final class Layout {
        final int srcW, srcH;
        /** 裁黑边的结果 {u0, v0, u1, v1}。 */
        final float[] barCrop;
        /** 实际送进编码器的纹理区域（裁黑边 + cover 再裁）。 */
        final float[] texCrop;
        final int encW, encH, vdW, vdH;

        Layout(int srcW, int srcH, float[] barCrop, float[] texCrop, int encW, int encH, int vdW, int vdH) {
            this.srcW = srcW;
            this.srcH = srcH;
            this.barCrop = barCrop;
            this.texCrop = texCrop;
            this.encW = encW;
            this.encH = encH;
            this.vdW = vdW;
            this.vdH = vdH;
        }

        boolean sameOutput(Layout o) {
            return o != null && encW == o.encW && encH == o.encH && vdW == o.vdW && vdH == o.vdH
                    && BlackBarDetector.close(texCrop, o.texCrop);
        }
    }

    /**
     * 计算布局（DESIGN 第 6 节）：先裁黑边，再按 fit 处理横屏内容。
     * <ul>
     *   <li>contain：内容区等比放进框（16 对齐），宽高比不是 16:9 时电视上留黑边；</li>
     *   <li>cover：居中裁成 16:9（宽了裁左右，高了裁上下）再放进框；</li>
     *   <li>stretch：内容区不裁，编码成 16:9（非等比）。</li>
     * </ul>
     * 竖屏内容（宽 ≤ 高）始终 contain。VirtualDisplay 保持手机屏宽高比，大到送进编码器的区域不需要放大。
     */
    static Layout layout(int sw, int sh, float[] barCrop, String fit, int boxLong, int boxShort) {
        double cw = sw * (barCrop[2] - barCrop[0]);
        double ch = sh * (barCrop[3] - barCrop[1]);
        float[] tex = barCrop;
        double tw = cw, th = ch; // 送进编码器的纹理区域（手机物理像素）
        double ow = cw, oh = ch; // 输出的宽高比基准
        boolean landscape = cw > ch;
        double target = 16.0 / 9.0;
        if (landscape && Math.abs(cw / ch / target - 1) <= 0.01) {
            // 已经接近 16:9（检测误差 1% 以内）：输出按精确 16:9，正好填满电视
            ow = ch * target;
        } else if (landscape) {
            if (Protocol.FIT_COVER.equals(fit)) {
                float u0 = barCrop[0], v0 = barCrop[1], u1 = barCrop[2], v1 = barCrop[3];
                if (cw / ch > target) {
                    double keep = ch * target / sw; // 保留的宽度（占画面比例）
                    double mid = (u0 + u1) / 2.0;
                    u0 = (float) (mid - keep / 2);
                    u1 = (float) (mid + keep / 2);
                    tw = ch * target;
                } else {
                    double keep = cw / target / sh;
                    double mid = (v0 + v1) / 2.0;
                    v0 = (float) (mid - keep / 2);
                    v1 = (float) (mid + keep / 2);
                    th = cw / target;
                }
                tex = new float[] {u0, v0, u1, v1};
                ow = tw;
                oh = th;
            } else if (Protocol.FIT_STRETCH.equals(fit)) {
                // 输出按 16:9，取内容区较大的那一维作基准（不额外放大）
                if (cw / ch > target) {
                    ow = cw;
                    oh = cw / target;
                } else {
                    oh = ch;
                    ow = ch * target;
                }
            }
        }
        int[] size = fitToBox((int) Math.round(ow), (int) Math.round(oh), boxLong, boxShort);
        double vdScale = Math.min(1.0, Math.max(size[0] / tw, size[1] / th));
        int vdW = Math.max(16, (int) Math.ceil(sw * vdScale - 0.01));
        int vdH = Math.max(16, (int) Math.ceil(sh * vdScale - 0.01));
        return new Layout(sw, sh, barCrop, tex, size[0], size[1], vdW, vdH);
    }

    /** low_latency 1s，quality 2s。 */
    @Override
    public void setKeyFrameInterval(long us) {
        keyFrameIntervalUs = us;
    }

    @Override
    public void setBitrate(int bps) {
        pendingBitrate = bps;
    }

    @Override
    public void requestKeyFrame() {
        pendingSync = true;
    }

    /** MediaProjection 回调告知被采集内容尺寸变化（Android 14+）。 */
    void onCapturedContentResize(int w, int h) {
        mainHandler.post(() -> refreshSourceSize("采集内容尺寸 " + w + "x" + h));
    }

    int bitrate() {
        return bitrate;
    }

    @Override
    public float fps() {
        return fps;
    }

    @Override
    public String sizeText() {
        if (encWidth <= 0) return "-";
        return encWidth + "x" + encHeight + (BlackBarDetector.isFull(activeCrop) ? "" : "（已裁黑边）");
    }

    // ---------------- 尺寸 ----------------

    private Display defaultDisplay() {
        return displayManager.getDisplay(Display.DEFAULT_DISPLAY);
    }

    /** 读当前显示尺寸和旋转，更新 srcWidth/srcHeight；返回尺寸是否变化。只在主线程调用。 */
    private boolean readDisplay() {
        Display d = defaultDisplay();
        DisplayMetrics m = new DisplayMetrics();
        d.getRealMetrics(m);
        int rot = d.getRotation() * 90;
        if (!naturalKnown) {
            naturalPortrait = (rot % 180 == 0) == (m.heightPixels >= m.widthPixels);
            naturalKnown = true;
        }
        int[] size = sizeForRotation(m.widthPixels, m.heightPixels, rot, naturalPortrait);
        if (size[0] != m.widthPixels) {
            long now = SystemClock.elapsedRealtime();
            if (staleSinceMs == 0) staleSinceMs = now;
            if (now - staleSinceMs > STALE_GIVE_UP_MS) {
                // 持续对不上就不是"还没更新"，而是自然方向判断错了（例如折叠屏换了屏幕）：相信系统给的尺寸。
                // 已知局限（复检 N8，暂不处理，当前用户不是折叠屏）：内外屏自然方向不同的折叠屏开合后，
                // 会先按对调后的尺寸编码约 1.5 秒才改判；要根治可在 Display.Mode 物理尺寸变化时重新判定自然方向
                naturalPortrait = !naturalPortrait;
                staleSinceMs = 0;
                size = new int[] {m.widthPixels, m.heightPixels};
                Log.w(TAG, "显示尺寸与旋转持续不一致，重新判定自然方向为" + (naturalPortrait ? "竖屏" : "横屏"));
            } else {
                Log.i(TAG, "显示尺寸还没更新（" + m.widthPixels + "x" + m.heightPixels + "，旋转 " + rot + "°），按旋转推算为 "
                        + size[0] + "x" + size[1] + "，稍后复查");
                mainHandler.removeCallbacks(staleRecheck);
                mainHandler.postDelayed(staleRecheck, STALE_RECHECK_MS);
            }
        } else {
            staleSinceMs = 0;
        }
        boolean changed = size[0] != srcWidth || size[1] != srcHeight;
        srcWidth = size[0];
        srcHeight = size[1];
        rotationDeg = rot;
        return changed;
    }

    /** 尺寸和旋转对不上时，过一会儿再读一次（系统更新完之后）。 */
    private static final long STALE_RECHECK_MS = 300;
    /** 尺寸与旋转对不上持续这么久，就改为相信系统尺寸、重新判定自然方向。 */
    private static final long STALE_GIVE_UP_MS = 1500;
    private long staleSinceMs;
    private final Runnable staleRecheck = () -> refreshSourceSize("复查显示尺寸");

    /**
     * 兜底：每秒对比一次当前显示尺寸和正在编码的源尺寸，不一致（又没有待处理的重建）就重建。
     * 正常情况下显示事件会先处理掉；真机日志里出现"兜底发现尺寸变化"就说明有一次转屏事件被漏掉了。
     */
    static final long FALLBACK_CHECK_MS = 1000;
    private final Runnable fallbackCheck = new Runnable() {
        @Override
        public void run() {
            if (stopped) return;
            readDisplay();
            int bw = builtSrcWidth, bh = builtSrcHeight;
            if (fallbackNeedsRebuild(bw, bh, srcWidth, srcHeight, reconfigure)) {
                Log.i(TAG, "兜底发现尺寸变化：正在按 " + bw + "x" + bh + " 编码，屏幕是 " + srcWidth + "x" + srcHeight
                        + " 旋转 " + rotationDeg + "°，重建编码器");
                FramePacer p = pacerRef;
                if (p != null) p.resetCrop();
                reconfigure = true;
            }
            mainHandler.postDelayed(this, FALLBACK_CHECK_MS);
        }
    };

    private void refreshSourceSize(String why) {
        if (stopped) return;
        if (readDisplay()) {
            Log.i(TAG, why + "，屏幕变为 " + srcWidth + "x" + srcHeight + " 旋转 " + rotationDeg + "°，重建编码器");
            FramePacer p = pacerRef;
            if (p != null) p.resetCrop();
            reconfigure = true;
        }
    }

    /**
     * 由 getRealMetrics 的宽高和当前旋转得出源尺寸（纯函数，便于单测）。onDisplayChanged 到达时旋转可能已经更新、
     * 宽高却还是旧的；以前这种情况会判成"没变化"，如果之后没有别的显示事件，这次转屏就漏掉了。
     *
     * @param naturalPortrait 自然方向（0°）是否竖屏：手机是，多数平板不是
     */
    static int[] sizeForRotation(int w, int h, int rotationDeg, boolean naturalPortrait) {
        if (w == h) return new int[] {w, h};
        // 0°/180° 时是自然方向，90°/270° 时和自然方向相反；宽高和旋转对不上说明尺寸还是旧的（系统还没更新），按旋转对调
        boolean expectPortrait = (rotationDeg % 180 == 0) == naturalPortrait;
        if ((h > w) != expectPortrait) return new int[] {h, w};
        return new int[] {w, h};
    }

    /** 兜底检查：显示尺寸和正在编码的源尺寸不一致、又没有待处理的重建时，需要重建。 */
    static boolean fallbackNeedsRebuild(int builtW, int builtH, int curW, int curH, boolean rebuildPending) {
        if (builtW <= 0 || builtH <= 0 || rebuildPending) return false;
        return builtW != curW || builtH != curH;
    }

    /** 等比缩放到 boxLong×boxShort 框内（横竖屏同一个框，默认 1920×1080），宽高向下取 16 的倍数，不放大。 */
    static int[] fitToBox(int w, int h, int boxLong, int boxShort) {
        double scale = Math.min(1.0, Math.min((double) boxLong / w, (double) boxShort / h));
        // 16:9 内容正好填满框（1920x1080、1280x720）时直接用框的尺寸：1080 不是 16 的倍数，但编码器和电视都支持
        if (Math.abs(w * scale - boxLong) < 1 && Math.abs(h * scale - boxShort) < 1) return new int[] {boxLong, boxShort};
        // 加一点余量再取整：2800 * (720 / 2800.0) 会算成 719.999…，直接截断会掉一档 16
        int ew = Math.max(16, (int) (w * scale + 1e-6) / 16 * 16);
        int eh = Math.max(16, (int) (h * scale + 1e-6) / 16 * 16);
        return new int[] {ew, eh};
    }

    // ---------------- 编码线程 ----------------

    @Override
    public void run() {
        VirtualDisplay vd = null;
        FramePacer pacer = null;
        int failures = 0;
        int builtW = 0, builtH = 0;
        int dpi = context.getResources().getConfiguration().densityDpi;
        while (!stopped) {
            MediaCodec codec = null;
            Surface surface = null;
            try {
                if (pacer == null) {
                    FramePacer p = new FramePacer();
                    try {
                        p.start();
                    } catch (RuntimeException e) {
                        p.release();
                        throw e;
                    }
                    p.setAutoCrop(autoCrop);
                    p.setOutputErrorListener(() -> reconfigure = true);
                    p.setCropListener(() -> {
                        Log.i(TAG, "裁剪区域变化，重建编码器");
                        reconfigure = true;
                    });
                    pacer = p;
                    pacerRef = p;
                }
                reconfigure = false;
                int sw = srcWidth, sh = srcHeight;
                // 源尺寸变了（旋转）：旧的裁剪区域不再适用，先用完整画面（节拍器那边也会重置检测）
                float[] crop = autoCrop && sw == builtW && sh == builtH ? pacer.desiredCrop() : BlackBarDetector.FULL;
                builtW = sw;
                builtH = sh;
                builtSrcWidth = sw;
                builtSrcHeight = sh;
                String fitNow = fit;
                Layout lay = layout(sw, sh, crop, fitNow, boxLong, boxShort);
                int[] size = {lay.encW, lay.encH};
                int vdW = lay.vdW, vdH = lay.vdH;
                activeCrop = crop;
                currentLayout = lay;
                int fpsNow = targetFps;
                int br = pendingBitrate > 0 ? pendingBitrate : bitrate;
                pendingBitrate = -1;
                codec = createEncoder(size[0], size[1], br, fpsNow);
                surface = codec.createInputSurface();
                codec.start();
                bitrate = br;
                encWidth = size[0];
                encHeight = size[1];
                emitFormat(new KeyValues().put("codec", Protocol.CODEC_AVC).put("width", size[0])
                        .put("height", size[1]).put("fps", fpsNow).put("bitrate", br).put("rotation", rotationDeg));
                pacer.setOutput(surface, size[0], size[1], fpsNow, lay.texCrop, vdW, vdH);
                if (vd == null) {
                    vd = projection.createVirtualDisplay("镜投", vdW, vdH, dpi,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, pacer.inputSurface(), null, null);
                    if (vd == null) throw new IllegalStateException("createVirtualDisplay 返回 null");
                } else {
                    vd.resize(vdW, vdH, dpi);
                }
                Log.i(TAG, "编码器启动 " + size[0] + "x" + size[1] + "@" + fpsNow + " 码率 " + br + " 源 " + sw + "x" + sh
                        + " 裁黑边 " + BlackBarDetector.text(crop) + " 填充 " + fitNow + " 纹理区域 "
                        + BlackBarDetector.text(lay.texCrop) + " VirtualDisplay " + vdW + "x" + vdH);
                drain(codec);
                failures = 0;
            } catch (Exception e) {
                failures++;
                Log.e(TAG, "编码出错（第 " + failures + " 次）", e);
                if (failures >= 5 || e instanceof SecurityException) {
                    stopped = true;
                    errorListener.onVideoError("编码器反复出错: " + e.getMessage());
                } else {
                    sleep(200);
                }
            } finally {
                if (pacer != null) {
                    try {
                        pacer.setOutput(null, 0, 0, targetFps);
                    } catch (RuntimeException e) {
                        Log.w(TAG, "节拍器断开编码器失败", e);
                    }
                }
                if (codec != null) {
                    try {
                        codec.stop();
                    } catch (Exception ignored) {
                    }
                    codec.release();
                }
                if (surface != null) surface.release();
            }
        }
        if (vd != null) vd.release();
        pacerRef = null;
        if (pacer != null) pacer.release();
        Log.i(TAG, "编码线程结束");
    }

    private MediaCodec createEncoder(int w, int h, int br, int fps) throws IOException {
        MediaCodec codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        MediaFormat f = baseFormat(w, h, br, fps, codec);
        f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
        f.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42);
        try {
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            return codec;
        } catch (Exception e) {
            Log.w(TAG, "High Profile 配置失败，改用默认 profile: " + e);
            codec.reset();
        }
        codec.configure(baseFormat(w, h, br, fps, codec), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        return codec;
    }

    private static MediaFormat baseFormat(int w, int h, int br, int fps, MediaCodec codec) {
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, br);
        f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        // 帧率由 FramePacer 控制（不超过 fps、静止时重复上一帧），这里不再设 KEY_MAX_FPS_TO_ENCODER /
        // KEY_REPEAT_PREVIOUS_FRAME_AFTER：前者会按 pts 间隔丢掉节拍器送来的帧，后者的重复帧会插进真实帧之间
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, I_FRAME_INTERVAL_S);
        f.setInteger(MediaFormat.KEY_PRIORITY, 0);
        f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
        MediaCodecInfo.EncoderCapabilities caps = codec.getCodecInfo()
                .getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).getEncoderCapabilities();
        // 优先 CBR：实测骁龙 8 Gen 3 的 VBR 在复杂画面上会超发 20% 左右，拥塞控制算出的码率天花板就失效了
        if (caps.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)) {
            f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
        } else if (caps.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)) {
            f.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
        }
        return f;
    }

    private void drain(MediaCodec codec) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long fpsWindowStart = System.nanoTime();
        int fpsFrames = 0;
        long lastKeyNs = System.nanoTime();
        while (!stopped && !reconfigure) {
            applyPendingParams(codec);
            int idx = codec.dequeueOutputBuffer(info, 10_000);
            if (idx >= 0) {
                if (info.size > 0) {
                    ByteBuffer buf = codec.getOutputBuffer(idx);
                    byte[] data = new byte[info.size];
                    buf.position(info.offset);
                    buf.get(data, 0, info.size);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        emitConfig(data);
                    } else {
                        int flags = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 ? Protocol.FLAG_KEY_FRAME : 0;
                        if (flags != 0) lastKeyNs = System.nanoTime();
                        emitFrame(data, flags, info.presentationTimeUs);
                        fpsFrames++;
                    }
                }
                codec.releaseOutputBuffer(idx, false);
                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
            }
            long now = System.nanoTime();
            if ((now - lastKeyNs) / 1000 >= keyFrameIntervalUs && !pendingSync) {
                pendingSync = true;
                lastKeyNs = now; // 避免关键帧出来之前重复请求
            }
            if (now - fpsWindowStart >= 1_000_000_000L) {
                fps = fpsFrames * 1e9f / (now - fpsWindowStart);
                fpsWindowStart = now;
                fpsFrames = 0;
            }
        }
    }

    private void applyPendingParams(MediaCodec codec) {
        int br = pendingBitrate;
        if (br > 0) {
            pendingBitrate = -1;
            if (br != bitrate) {
                Bundle b = new Bundle();
                b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, br);
                codec.setParameters(b);
                Log.i(TAG, "码率 " + bitrate / 1000 + " → " + br / 1000 + " kbps");
                bitrate = br;
            }
        }
        if (pendingSync) {
            pendingSync = false;
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            codec.setParameters(b);
        }
    }

    private void emitFormat(KeyValues kv) {
        synchronized (sinkLock) {
            cachedFormat = kv;
            cachedConfig = null;
            if (sink != null) sink.onVideoFormat(kv);
        }
    }

    private void emitConfig(byte[] data) {
        synchronized (sinkLock) {
            cachedConfig = data;
            if (sink != null) sink.onVideoData(data, Protocol.FLAG_CODEC_CONFIG, 0);
        }
    }

    private void emitFrame(byte[] data, int flags, long ptsUs) {
        synchronized (sinkLock) {
            if (sink != null) sink.onVideoData(data, flags, ptsUs);
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
