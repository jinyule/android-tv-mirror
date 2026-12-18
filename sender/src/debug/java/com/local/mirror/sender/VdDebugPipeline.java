package com.local.mirror.sender;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.KeyEvent;
import android.view.Surface;

import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.Protocol;
import com.local.mirror.sender.vd.ShizukuDisplaySource;
import com.local.mirror.sender.vd.VdError;
import com.local.mirror.sender.vd.VdParams;
import com.local.mirror.sender.vd.VdStateMachine;
import com.local.mirror.sender.vd.VirtualDisplaySource;

import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 只在 debug 构建里存在的最小端到端管线（WP-V 第 1 轮验证用，不接主界面）：
 * Shizuku 虚拟屏 → FramePacer → MediaCodec(avc) → Connection → 电视；虚拟屏里应用的声音按 UID 回环 → Connection。
 * 只调用现有的 FramePacer / Connection / Caps / CongestionController，不修改它们。没有断线重连、没有模式切换。
 */
final class VdDebugPipeline implements Connection.Listener, VirtualDisplaySource.Listener {
    private static final String TAG = "镜投.虚拟屏调试";

    interface Ui {
        /** 状态文本（主线程）。 */
        void onStatus(String text);
    }

    private final Context context;
    private final String host;
    private final int port;
    private final String pkg;
    private final String mode;
    private final boolean audioWanted;
    private final Ui ui;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ShizukuDisplaySource source;
    private final CountDownLatch ready = new CountDownLatch(1);

    private volatile boolean stopped;
    private volatile Connection conn;
    private volatile String status = "未开始";
    private volatile int pendingBitrate = -1;
    private volatile boolean pendingSync;
    private volatile float fps;
    /** 虚拟屏 Surface 尺寸（预览触控换算用），建屏前为 null。 */
    private volatile int[] vdSize;
    private Thread thread;

    VdDebugPipeline(Context context, String host, int port, String pkg, String mode, boolean audio, Ui ui) {
        this.context = context.getApplicationContext();
        this.host = host;
        this.port = port;
        this.pkg = pkg;
        this.mode = Protocol.MODE_QUALITY.equals(mode) ? Protocol.MODE_QUALITY : Protocol.MODE_LOW_LATENCY;
        this.audioWanted = audio;
        this.ui = ui;
        this.source = new ShizukuDisplaySource(this.context, main);
    }

    void start() {
        thread = new Thread(this::run, "镜投-虚拟屏调试");
        thread.start();
    }

    /** 结束：moveToPhone=true 把应用移回手机继续，否则暂停并销毁。在后台线程执行。 */
    void stop(boolean moveToPhone) {
        stop(moveToPhone, false);
    }

    private void stop(boolean moveToPhone, boolean failed) {
        if (stopped) return;
        stopped = true;
        Thread t = new Thread(() -> {
            Thread w = thread;
            if (w != null) {
                try {
                    w.join(3000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            source.stop(moveToPhone);
            source.close();
            Connection c = conn;
            if (c != null) c.close(Protocol.BYE_USER, 500);
            if (!failed) setStatus("已停止（" + (moveToPhone ? "应用已移回手机" : "应用已关闭") + "）");
        }, "镜投-虚拟屏调试停止");
        t.start();
    }

    boolean running() {
        return !stopped;
    }

    void tapKey(int keyCode) {
        long now = SystemClock.uptimeMillis();
        source.injectKey(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
        source.injectKey(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
    }

    int[] vdSize() {
        return vdSize;
    }

    VirtualDisplaySource source() {
        return source;
    }

    String describe() {
        Connection c = conn;
        return status + "\n帧率 " + String.format(java.util.Locale.ROOT, "%.1f", fps)
                + (c != null ? "，码率 " + c.cc.bitrate() / 1000 + " kbps，发送 " + c.sendBps() / 1000 + " kbps" : "")
                + "\n" + source.describe();
    }

    private void setStatus(String s) {
        status = s;
        Log.i(TAG, s);
        main.post(() -> ui.onStatus(s));
    }

    private void fail(String s) {
        setStatus("失败：" + s);
        stop(false, true);
    }

    // ---------------- 控制线程 ----------------

    private void run() {
        setStatus("连接 Shizuku 虚拟屏服务…");
        source.start(this);
        try {
            if (!ready.await(VdServiceConnectorTimeout.MS, TimeUnit.MILLISECONDS)) {
                fail("虚拟屏服务没有就绪：" + source.describe());
                return;
            }
        } catch (InterruptedException e) {
            return;
        }
        if (source.state() != VdStateMachine.State.READY) {
            fail(source.describe());
            return;
        }
        Connection c = connectTv();
        if (c == null) return;
        conn = c;
        Caps caps = Caps.forMode(c.helloAck, mode, 1080);
        DisplayMetrics m = new DisplayMetrics();
        Display d = context.getSystemService(DisplayManager.class).getDisplay(Display.DEFAULT_DISPLAY);
        d.getRealMetrics(m);
        VdParams p = VdParams.forTv(caps.boxLong, caps.boxShort, m.widthPixels, m.heightPixels, m.densityDpi,
                Build.VERSION.SDK_INT);
        setStatus("已连上电视，虚拟屏 " + p + "，" + caps.fps + "fps");
        if (audioWanted) {
            try {
                source.startAudio(pkg, c::sendAudio);
                c.sendAudioFormat(AudioPipeline.format());
                c.cc.setAudioOn(true);
            } catch (VdError.VdException e) {
                Log.w(TAG, "只投画面：" + e.getMessage(), e);
                c.cc.setAudioOn(false);
            }
        } else {
            c.cc.setAudioOn(false);
        }
        encodeLoop(c, p, caps.fps);
    }

    /** 连电视；need_confirm / busy 时每秒再试，最多 60 秒。 */
    private Connection connectTv() {
        long deadline = SystemClock.elapsedRealtime() + 60_000;
        CongestionController.Actions acts = new CongestionController.Actions() {
            @Override
            public void setVideoBitrate(int bps) {
                pendingBitrate = bps;
            }

            @Override
            public void requestKeyFrame() {
                pendingSync = true;
            }

            @Override
            public void onEvent(String msg) {
                Log.i(TAG, msg);
            }
        };
        while (!stopped) {
            setStatus("连接电视 " + host + ":" + port + "…");
            KeyValues hello = helloBase().put("mode", mode).put("fit", Protocol.FIT_CONTAIN);
            try {
                return Connection.open(new Socket(), host, port, hello, mode, 1080, audioWanted, acts, this);
            } catch (Connection.RejectedException e) {
                if (!Protocol.REASON_NEED_CONFIRM.equals(e.reason) && !Protocol.REASON_BUSY.equals(e.reason)) {
                    fail("电视拒绝：" + e.reason);
                    return null;
                }
                setStatus("请在电视上按确认键允许（" + e.reason + "）");
            } catch (Exception e) {
                fail("连接电视失败：" + e);
                return null;
            }
            if (SystemClock.elapsedRealtime() > deadline) {
                fail("等电视确认超时");
                return null;
            }
            SystemClock.sleep(1000);
        }
        return null;
    }

    /** 与 MirrorSessionAndroid.helloBase 相同的字段（那个类的构造是私有的，这里不改它）。 */
    private KeyValues helloBase() {
        String name = android.provider.Settings.Global.getString(context.getContentResolver(),
                android.provider.Settings.Global.DEVICE_NAME);
        if (name == null || name.isEmpty()) name = Build.MODEL;
        return new KeyValues().put("proto", Protocol.VERSION).put("name", name).put("model", Build.MODEL)
                .put("sdk", Build.VERSION.SDK_INT).put("id", DeviceHistory.deviceId(context));
    }

    private void encodeLoop(Connection c, VdParams p, int fpsTarget) {
        FramePacer pacer = new FramePacer();
        MediaCodec codec = null;
        Surface input = null;
        boolean launched = false;
        try {
            pacer.start();
            pacer.setAutoCrop(false);
            int[] enc = VideoPipeline.fitToBox(p.width, p.height, p.width, p.height);
            int br = c.cc.bitrate();
            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, enc[0], enc[1]);
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            f.setInteger(MediaFormat.KEY_BIT_RATE, br);
            f.setInteger(MediaFormat.KEY_FRAME_RATE, fpsTarget);
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, VideoPipeline.I_FRAME_INTERVAL_S);
            f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            input = codec.createInputSurface();
            codec.start();
            c.cc.expectKeyFrame();
            c.sendVideoFormat(new KeyValues().put("codec", Protocol.CODEC_AVC).put("width", enc[0])
                    .put("height", enc[1]).put("fps", fpsTarget).put("bitrate", br).put("rotation", 0));
            pacer.setOutput(input, enc[0], enc[1], fpsTarget, new float[] {0, 0, 1, 1}, p.width, p.height);
            source.bindSurface(pacer.inputSurface(), p.width, p.height, p.dpi);
            vdSize = new int[] {p.width, p.height};
            String comp = source.launchApp(pkg);
            launched = true;
            setStatus("投屏中：" + comp + " → " + host + "（" + enc[0] + "x" + enc[1] + "@" + fpsTarget + "）");
            drain(codec, c);
        } catch (VdError.VdException e) {
            fail(e.getMessage());
        } catch (Exception e) {
            Log.e(TAG, "编码出错", e);
            fail("编码出错：" + e);
        } finally {
            if (!launched && !stopped) stop(false);
            try {
                pacer.setOutput(null, 0, 0, fpsTarget);
            } catch (RuntimeException ignored) {
            }
            if (codec != null) {
                try {
                    codec.stop();
                } catch (RuntimeException ignored) {
                }
                codec.release();
            }
            if (input != null) input.release();
            // 虚拟屏还指着节拍器的 Surface：先让它暂停输出（释放虚拟屏由 stop() 按 StopPlan 做），再放节拍器
            try {
                if (launched || source.touchMapper() != null) source.bindSurface(null, p.width, p.height, p.dpi);
            } catch (VdError.VdException | RuntimeException e) {
                Log.w(TAG, "暂停虚拟屏输出失败", e);
            }
            pacer.release();
        }
    }

    private void drain(MediaCodec codec, Connection c) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long keyIntervalUs = MirrorSession.keyFrameIntervalUs(mode);
        long lastKeyNs = System.nanoTime();
        long winStart = System.nanoTime();
        int frames = 0;
        int bitrate = c.cc.bitrate();
        while (!stopped && !c.isClosed()) {
            int br = pendingBitrate;
            if (br > 0) {
                pendingBitrate = -1;
                if (br != bitrate) {
                    Bundle b = new Bundle();
                    b.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, br);
                    codec.setParameters(b);
                    bitrate = br;
                }
            }
            long now = System.nanoTime();
            if (pendingSync || (now - lastKeyNs) / 1000 >= keyIntervalUs) {
                pendingSync = false;
                lastKeyNs = now;
                Bundle b = new Bundle();
                b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
                codec.setParameters(b);
            }
            int idx = codec.dequeueOutputBuffer(info, 10_000);
            if (idx >= 0) {
                if (info.size > 0) {
                    ByteBuffer buf = codec.getOutputBuffer(idx);
                    byte[] data = new byte[info.size];
                    buf.position(info.offset);
                    buf.get(data, 0, info.size);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                        c.sendVideo(data, Protocol.FLAG_CODEC_CONFIG, 0);
                    } else {
                        boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                        if (key) lastKeyNs = System.nanoTime();
                        c.sendVideo(data, key ? Protocol.FLAG_KEY_FRAME : 0, info.presentationTimeUs);
                        frames++;
                    }
                }
                codec.releaseOutputBuffer(idx, false);
            }
            if (now - winStart >= 1_000_000_000L) {
                fps = frames * 1e9f / (now - winStart);
                winStart = now;
                frames = 0;
            }
        }
        if (c.isClosed() && !stopped) fail("电视断开：" + (c.remoteByeReason() != null ? c.remoteByeReason() : c.lostCause()));
    }

    // ---------------- VirtualDisplaySource.Listener ----------------

    @Override
    public void onStateChanged(VdStateMachine.State state, VdError error) {
        Log.i(TAG, "虚拟屏源状态 " + state + (error != null ? "（" + error + "）" : ""));
        if (state == VdStateMachine.State.READY || state == VdStateMachine.State.FAILED) ready.countDown();
        if (state == VdStateMachine.State.FAILED && !stopped) fail("虚拟屏服务：" + (error != null ? error.message : "?"));
    }

    @Override
    public void onDisplayChanged(int displayId, int logicalW, int logicalH, int rotation, int dpi) {
        main.post(() -> ui.onStatus(status));
    }

    @Override
    public void onAudioStopped(VdError error, String detail) {
        Connection c = conn;
        if (c != null) c.cc.setAudioOn(false);
        Log.w(TAG, "声音停了：" + error + " " + detail);
    }

    // ---------------- Connection.Listener ----------------

    @Override
    public void onKeyFrameRequest(Connection c) {
        pendingSync = true;
    }

    @Override
    public void onModeRequest(Connection c, String m) {
        Log.i(TAG, "电视请求切模式 " + m + "（调试管线不处理）");
    }

    @Override
    public void onViewRequest(Connection c, String fit) {
        Log.i(TAG, "电视请求画面填充 " + fit + "（调试管线不处理）");
    }

    @Override
    public void onCaps(Connection c, KeyValues caps) {
        Log.i(TAG, "电视能力变化 " + caps + "（调试管线不处理）");
    }

    @Override
    public void onRemoteBye(Connection c, String reason) {
        Log.i(TAG, "电视结束：" + reason);
    }

    @Override
    public void onLost(Connection c, Exception e) {
        Log.w(TAG, "连接断开：" + e);
    }

    /** 等虚拟屏服务就绪的上限（比 VdServiceConnector.BIND_TIMEOUT_MS 多留一点）。 */
    private static final class VdServiceConnectorTimeout {
        static final long MS = com.local.mirror.sender.vd.VdServiceConnector.BIND_TIMEOUT_MS + 2000;
    }
}
