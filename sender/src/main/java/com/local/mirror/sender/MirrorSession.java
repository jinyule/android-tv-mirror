package com.local.mirror.sender;

import android.content.Context;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.Settings;
import android.util.Log;

import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.Protocol;

import java.util.Locale;

/**
 * 一次投屏会话：持有 MediaProjection、视频/音频管线和当前连接，负责断线重连。
 * 连接的建立、切换、关闭都在"镜投-控制"线程上串行执行。
 */
final class MirrorSession implements Connection.Listener, VideoPipeline.ErrorListener {
    private static final String TAG = "镜投.会话";
    static final int MAX_RETRIES = 5;

    interface Callback {
        void onSessionEnded(MirrorSession s, String reason);
    }

    enum State { CONNECTING, CONNECTED, RECONNECTING, STOPPED }

    private final Context context;
    private final MediaProjection projection;
    final String host;
    final int port;
    private final Callback callback;
    private final HandlerThread ctlThread = new HandlerThread("镜投-控制");
    private final Handler ctl;

    private volatile String mode;
    private volatile State state = State.CONNECTING;
    private volatile String detail = "";
    private volatile Connection current;
    private volatile VideoPipeline video;
    /** 当前连接的电视端能力（HELLO_ACK，收到 CAPS 后替换），只在控制线程访问。 */
    private KeyValues caps = new KeyValues();
    private volatile boolean autoCrop = true;
    /** 画面填充方式（Protocol.FIT_*），持久化在 DeviceHistory。 */
    private volatile String fit;
    /** 用户选的清晰度：1080（默认）或 720。 */
    private volatile int resolution = 1080;
    private AudioPipeline audio;
    private boolean audioStarted;
    private int retries;
    private volatile boolean stopped;
    private volatile String endReason;

    private final MediaProjection.Callback projectionCallback = new MediaProjection.Callback() {
        @Override
        public void onStop() {
            Log.i(TAG, "MediaProjection 被系统停止");
            stop("屏幕采集已被系统停止", "projection_stopped");
        }

        @Override
        public void onCapturedContentResize(int width, int height) {
            VideoPipeline v = video;
            if (v != null) v.onCapturedContentResize(width, height);
        }
    };

    /** 拥塞控制的动作落到视频管线上。 */
    private final CongestionController.Actions ccActions = new CongestionController.Actions() {
        @Override
        public void setVideoBitrate(int bps) {
            VideoPipeline v = video;
            if (v != null) v.setBitrate(bps);
        }

        @Override
        public void requestKeyFrame() {
            VideoPipeline v = video;
            if (v != null) v.requestKeyFrame();
        }

        @Override
        public void onEvent(String msg) {
            Log.i(TAG, msg);
        }
    };

    MirrorSession(Context context, MediaProjection projection, String host, int port, String mode, int resolution,
                  boolean autoCrop, Callback callback) {
        this.context = context.getApplicationContext();
        this.autoCrop = autoCrop;
        this.resolution = resolution == 720 ? 720 : 1080;
        this.fit = DeviceHistory.loadFit(context);
        this.projection = projection;
        this.host = host;
        this.port = port;
        this.mode = mode;
        this.callback = callback;
        ctlThread.start();
        ctl = new Handler(ctlThread.getLooper());
    }

    void start() {
        // Android 14+ 要求 createVirtualDisplay 之前先注册回调
        projection.registerCallback(projectionCallback, ctl);
        audio = AudioPipeline.create(context, projection);
        ctl.post(this::connect);
    }

    /** 用户或系统主动停止。 */
    void stop(String reason, String byeReason) {
        if (stopped) return;
        stopped = true;
        ctl.post(() -> shutdown(reason, byeReason));
    }

    /** 本端切换模式（界面操作）。 */
    void setMode(String newMode) {
        ctl.post(() -> applyMode(newMode, true));
    }

    String mode() {
        return mode;
    }

    /** 本端（界面）修改画面填充方式。 */
    void setFit(String f) {
        ctl.post(() -> applyFit(f, true));
    }

    String fit() {
        return fit;
    }

    /** 界面上的"清晰度"（1080/720）：投屏中修改立即重建编码器。 */
    void setResolution(int res) {
        ctl.post(() -> applyResolution(res == 720 ? 720 : 1080));
    }

    int resolution() {
        return resolution;
    }

    /** 界面开关"自动裁掉黑边"。 */
    void setAutoCrop(boolean on) {
        autoCrop = on;
        VideoPipeline v = video;
        if (v != null) v.setAutoCrop(on);
    }

    State state() {
        return state;
    }

    String endReason() {
        return endReason;
    }

    // ---------------- 控制线程 ----------------

    private KeyValues hello() {
        String name = Settings.Global.getString(context.getContentResolver(), Settings.Global.DEVICE_NAME);
        if (name == null || name.isEmpty()) name = Build.MODEL;
        return new KeyValues().put("proto", Protocol.VERSION).put("name", name).put("model", Build.MODEL)
                .put("sdk", Build.VERSION.SDK_INT).put("mode", mode).put("fit", fit);
    }

    private void connect() {
        if (stopped) return;
        state = retries == 0 ? State.CONNECTING : State.RECONNECTING;
        Connection c;
        try {
            Log.i(TAG, "连接 " + host + ":" + port + (retries > 0 ? "（第 " + retries + " 次重连）" : ""));
            c = Connection.open(host, port, hello(), mode, resolution, audio != null, ccActions, this);
        } catch (Connection.RejectedException e) {
            shutdown("电视端拒绝连接: " + e.getMessage(), null);
            return;
        } catch (Exception e) {
            Log.w(TAG, "连接失败: " + e);
            scheduleRetry("连接失败: " + e.getMessage());
            return;
        }
        if (stopped) {
            c.close("user", 500);
            return;
        }
        onConnected(c);
    }

    private void onConnected(Connection c) {
        Log.i(TAG, "已连接，HELLO_ACK " + c.helloAck);
        current = c;
        retries = 0;
        state = State.CONNECTED;
        detail = "";
        c.setStatsSource(this::fillStats);
        final Connection conn = c;
        VideoPipeline.Sink sink = new VideoPipeline.Sink() {
            @Override
            public void onVideoFormat(KeyValues kv) {
                conn.cc.expectKeyFrame();
                conn.sendVideoFormat(kv);
            }

            @Override
            public void onVideoData(byte[] data, int flags, long ptsUs) {
                conn.sendVideo(data, flags, ptsUs);
            }
        };
        if (audio != null) {
            c.sendAudioFormat(AudioPipeline.format());
            audio.setSink(c::sendAudio);
            if (!audioStarted) {
                try {
                    audio.start();
                    audioStarted = true;
                } catch (Exception e) {
                    Log.w(TAG, "启动声音采集失败，只投画面", e);
                    audio.setSink(null);
                    audio = null;
                }
            }
        }
        // 电视端能力：按当前模式取 maxFps.<mode> / maxSize.<mode>，见 Caps
        caps = c.helloAck;
        Caps cur = Caps.forMode(caps, mode, resolution);
        Log.i(TAG, "当前模式 " + mode + " 的能力 " + cur);
        VideoPipeline v = video;
        if (v == null) {
            v = new VideoPipeline(context, projection, c.cc.bitrate(), this);
            video = v;
            v.setAutoCrop(autoCrop);
            v.setFit(fit);
            v.setLimits(cur.fps, cur.boxLong, cur.boxShort);
            v.setKeyFrameInterval(keyFrameIntervalUs(mode));
            v.attach(sink);
            v.start();
        } else {
            v.setLimits(cur.fps, cur.boxLong, cur.boxShort);
            v.setKeyFrameInterval(keyFrameIntervalUs(mode));
            v.setBitrate(c.cc.bitrate());
            v.attach(sink);
        }
        // 模式以本端为准：如果 HELLO 之后本端又切过模式，这里同步一次
        if (!mode.equals(c.cc.mode())) c.cc.setMode(mode, Protocol.nowUs());
    }

    static long keyFrameIntervalUs(String mode) {
        return Protocol.MODE_QUALITY.equals(mode) ? 2_000_000L : 1_000_000L;
    }

    private void detach(Connection c) {
        if (current != c) return;
        current = null;
        VideoPipeline v = video;
        if (v != null) v.attach(null);
        if (audio != null) audio.setSink(null);
    }

    private void scheduleRetry(String why) {
        if (stopped) return;
        if (retries >= MAX_RETRIES) {
            shutdown("重连 " + MAX_RETRIES + " 次失败（" + why + "）", null);
            return;
        }
        retries++;
        state = State.RECONNECTING;
        detail = why;
        long delay = Math.min(3000, 1000L * retries);
        Log.i(TAG, why + "，" + delay + "ms 后第 " + retries + " 次重连");
        ctl.postDelayed(this::connect, delay);
    }

    private void applyMode(String newMode, boolean local) {
        if (!Protocol.MODE_LOW_LATENCY.equals(newMode) && !Protocol.MODE_QUALITY.equals(newMode)) {
            Log.w(TAG, "忽略未知模式: " + newMode);
            return;
        }
        Log.i(TAG, (local ? "本端" : "电视端请求") + "切换模式: " + mode + " → " + newMode);
        Caps before = Caps.forMode(caps, mode, resolution);
        mode = newMode;
        VideoPipeline v = video;
        if (v != null) v.setKeyFrameInterval(keyFrameIntervalUs(newMode));
        Connection c = current;
        if (c != null) {
            // 码率换算到新模式的能力（编码器重建时用这个码率）
            c.cc.setMode(newMode, Protocol.nowUs());
            // 本端是模式的权威：无论谁发起，都回发 MODE 作为确认/通知；必须在重建编码器之前，
            // 电视端先按新模式准备好，再收到新的 VIDEO_FORMAT + CODEC_CONFIG + 关键帧
            c.sendMode(newMode);
            Caps after = Caps.forMode(caps, newMode, resolution);
            if (v != null && !after.sameAs(before)) {
                Log.i(TAG, "两种模式的能力不同（" + before + " → " + after + "），重建编码器");
                v.setLimits(after.fps, after.boxLong, after.boxShort);
            }
        }
    }

    private void applyFit(String f, boolean local) {
        if (!DeviceHistory.isFit(f)) {
            Log.w(TAG, "忽略未知画面填充方式: " + f);
            return;
        }
        Log.i(TAG, (local ? "本端" : "电视端请求") + "画面填充: " + fit + " → " + f);
        fit = f;
        DeviceHistory.saveFit(context, f);
        VideoPipeline v = video;
        if (v != null) v.setFit(f);
        // 本端是权威：应用、保存后回发 VIEW 确认（本端修改时就是通知）
        Connection c = current;
        if (c != null) c.sendView(f);
    }

    private void applyResolution(int res) {
        if (res == resolution) return;
        Caps before = Caps.forMode(caps, mode, resolution);
        resolution = res;
        Caps after = Caps.forMode(caps, mode, res);
        Log.i(TAG, "清晰度改为 " + res + "p：" + before + " → " + after);
        Connection c = current;
        if (c != null) {
            int[] bps = Caps.defaultBitrates(caps, res);
            c.cc.setCaps(caps.getLong("maxBitrate", 0), bps[0], bps[1], Protocol.nowUs());
        }
        VideoPipeline v = video;
        if (v != null) v.setLimits(after.fps, after.boxLong, after.boxShort);
    }

    private void applyCaps(Connection c, KeyValues kv) {
        // CAPS 整体替换能力字段（只给了 maxFps/maxSize 时不能沿用旧的分模式字段）；没给 maxBitrate 时沿用旧值
        KeyValues next = KeyValues.decode(kv.encode());
        if (!next.has("maxBitrate") && caps.has("maxBitrate")) next.put("maxBitrate", caps.get("maxBitrate", ""));
        Caps before = Caps.forMode(caps, mode, resolution);
        caps = next;
        Caps after = Caps.forMode(caps, mode, resolution);
        Log.i(TAG, "电视端能力变化 " + kv + "，当前模式 " + before + " → " + after);
        int[] bps = Caps.defaultBitrates(caps, resolution);
        c.cc.setCaps(caps.getLong("maxBitrate", 0), bps[0], bps[1], Protocol.nowUs());
        VideoPipeline v = video;
        if (v != null) v.setLimits(after.fps, after.boxLong, after.boxShort);
    }

    private void shutdown(String reason, String byeReason) {
        stopped = true;
        if (state == State.STOPPED) return;
        Log.i(TAG, "结束投屏: " + reason);
        Connection c = current;
        if (c != null) {
            detach(c);
            c.close(byeReason, 800);
        }
        VideoPipeline v = video;
        if (v != null) v.stop();
        if (audio != null && audioStarted) audio.stop();
        try {
            projection.unregisterCallback(projectionCallback);
            projection.stop();
        } catch (Exception ignored) {
        }
        endReason = reason;
        state = State.STOPPED;
        callback.onSessionEnded(this, reason);
        ctlThread.quitSafely();
    }

    // ---------------- Connection.Listener（读线程回调，转到控制线程） ----------------

    @Override
    public void onKeyFrameRequest(Connection c) {
        Log.i(TAG, "电视端请求关键帧");
        VideoPipeline v = video;
        if (v != null && c == current) v.requestKeyFrame();
    }

    @Override
    public void onModeRequest(Connection c, String newMode) {
        ctl.post(() -> {
            if (c == current) applyMode(newMode, false);
        });
    }

    @Override
    public void onViewRequest(Connection c, String f) {
        ctl.post(() -> {
            if (c == current) applyFit(f, false);
        });
    }

    @Override
    public void onCaps(Connection c, KeyValues kv) {
        ctl.post(() -> {
            if (c == current) applyCaps(c, kv);
        });
    }

    @Override
    public void onRemoteBye(Connection c, String reason) {
        ctl.post(() -> {
            if (c != current) return;
            detach(c);
            shutdown("电视端结束投屏" + (reason.isEmpty() ? "" : "（" + reason + "）"), null);
        });
    }

    @Override
    public void onLost(Connection c, Exception e) {
        ctl.post(() -> {
            if (c != current) return;
            detach(c);
            c.close(null, 0);
            scheduleRetry("连接断开: " + e.getMessage());
        });
    }

    @Override
    public void onVideoError(String msg) {
        stop(msg, "encoder_error");
    }

    // ---------------- 统计 ----------------

    private void fillStats(KeyValues kv) {
        VideoPipeline v = video;
        if (v != null) {
            kv.put("fps", String.format(Locale.ROOT, "%.1f", v.fps()));
            kv.put("size", v.sizeText());
        }
        kv.put("audio", audio != null ? 1 : 0);
    }

    static String fitText(String fit) {
        if (Protocol.FIT_COVER.equals(fit)) return "放大铺满";
        if (Protocol.FIT_STRETCH.equals(fit)) return "拉伸铺满";
        return "完整显示";
    }

    /** 界面上显示的多行状态。 */
    String statusText() {
        StringBuilder sb = new StringBuilder();
        switch (state) {
            case CONNECTING: sb.append("正在连接 ").append(host).append(':').append(port); break;
            case CONNECTED: sb.append("已连接 ").append(host).append(':').append(port); break;
            case RECONNECTING:
                sb.append("重连中（").append(retries).append('/').append(MAX_RETRIES).append("）")
                        .append(host).append(':').append(port);
                if (!detail.isEmpty()) sb.append("\n").append(detail);
                break;
            case STOPPED: sb.append("已停止：").append(endReason); break;
        }
        sb.append("\n模式：").append(Protocol.MODE_QUALITY.equals(mode) ? "高画质" : "低延迟")
                .append("，").append(resolution).append("p，").append(fitText(fit));
        sb.append(audio != null ? "，有声音" : "，无声音");
        Connection c = current;
        VideoPipeline v = video;
        if (c != null && v != null) {
            CongestionController.Snapshot s = c.cc.snapshot();
            sb.append(String.format(Locale.ROOT,
                    "\n%s %.0ffps 目标 %.1fMbps 实发 %.1fMbps\nRTT %dms 积压 %dms%s 丢帧 %d",
                    v.sizeText(), v.fps(), s.bitrate / 1e6, c.sendBps() / 1e6, c.bestRttMs(), s.netDelayMs,
                    s.congested ? "（拥塞）" : "", s.droppedVideo));
        }
        return sb.toString();
    }
}
