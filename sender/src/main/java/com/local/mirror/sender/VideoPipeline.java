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
import android.util.DisplayMetrics;
import android.util.Log;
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
final class VideoPipeline implements Runnable {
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
    private volatile int rotationDeg;
    private volatile int encWidth;
    private volatile int encHeight;
    private volatile float fps;
    private volatile int targetFps = DEFAULT_FPS;
    private volatile int boxLong = DEFAULT_BOX_LONG;
    private volatile int boxShort = DEFAULT_BOX_SHORT;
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

    void start() {
        readDisplay();
        displayManager.registerDisplayListener(displayListener, mainHandler);
        thread = new Thread(this, "镜投-视频编码");
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
    }

    void stop() {
        stopped = true;
        displayManager.unregisterDisplayListener(displayListener);
        if (thread != null) {
            try {
                thread.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** 接上（或断开，传 null）输出去向；接上时先补发当前格式和 SPS/PPS，再请求同步帧。 */
    void attach(Sink s) {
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
    void setLimits(int maxFps, int maxLong, int maxShort) {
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

    /** low_latency 1s，quality 2s。 */
    void setKeyFrameInterval(long us) {
        keyFrameIntervalUs = us;
    }

    void setBitrate(int bps) {
        pendingBitrate = bps;
    }

    void requestKeyFrame() {
        pendingSync = true;
    }

    /** MediaProjection 回调告知被采集内容尺寸变化（Android 14+）。 */
    void onCapturedContentResize(int w, int h) {
        mainHandler.post(() -> refreshSourceSize("采集内容尺寸 " + w + "x" + h));
    }

    int bitrate() {
        return bitrate;
    }

    float fps() {
        return fps;
    }

    String sizeText() {
        return encWidth > 0 ? encWidth + "x" + encHeight : "-";
    }

    // ---------------- 尺寸 ----------------

    private Display defaultDisplay() {
        return displayManager.getDisplay(Display.DEFAULT_DISPLAY);
    }

    private boolean readDisplay() {
        Display d = defaultDisplay();
        DisplayMetrics m = new DisplayMetrics();
        d.getRealMetrics(m);
        int rot = d.getRotation() * 90;
        boolean changed = m.widthPixels != srcWidth || m.heightPixels != srcHeight;
        srcWidth = m.widthPixels;
        srcHeight = m.heightPixels;
        rotationDeg = rot;
        return changed;
    }

    private void refreshSourceSize(String why) {
        if (stopped) return;
        if (readDisplay()) {
            Log.i(TAG, why + "，屏幕变为 " + srcWidth + "x" + srcHeight + " 旋转 " + rotationDeg + "°，重建编码器");
            reconfigure = true;
        }
    }

    /** 等比缩放到 boxLong×boxShort 框内（横竖屏同一个框，默认 1920×1080），宽高向下取 16 的倍数，不放大。 */
    static int[] fitToBox(int w, int h, int boxLong, int boxShort) {
        double scale = Math.min(1.0, Math.min((double) boxLong / w, (double) boxShort / h));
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
                    pacer = p;
                }
                reconfigure = false;
                int[] size = fitToBox(srcWidth, srcHeight, boxLong, boxShort);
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
                pacer.setOutput(surface, size[0], size[1], fpsNow);
                if (vd == null) {
                    vd = projection.createVirtualDisplay("镜投", size[0], size[1], dpi,
                            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, pacer.inputSurface(), null, null);
                    if (vd == null) throw new IllegalStateException("createVirtualDisplay 返回 null");
                } else {
                    vd.resize(size[0], size[1], dpi);
                }
                Log.i(TAG, "编码器启动 " + size[0] + "x" + size[1] + "@" + fpsNow + " 码率 " + br + " 源 " + srcWidth + "x" + srcHeight);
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
