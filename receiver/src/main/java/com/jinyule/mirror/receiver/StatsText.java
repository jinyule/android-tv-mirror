package com.jinyule.mirror.receiver;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Protocol;

/** 两档播放详情共用的统计文案（A3）。 */
final class StatsText {
    private static final String DASH = "—";

    interface Rows {
        void set(String label, String value);
    }

    private StatsText() {}

    static void brief(Session s, Rows rows) {
        Stats st = s.stats;
        String mode = s.mode();
        rows.set(TvText.TV_STATS_K_SOURCE, source(s.senderName, s.remoteIp()));
        rows.set(TvText.TV_STATS_K_MODE, TvText.modeShort(mode) + " · "
                + (Protocol.MODE_QUALITY.equals(mode) ? "画质优先" : "延迟优先"));
        String size = resolution(st);
        String fps = number(st.renderFps, "%.0f 帧/秒");
        String pipeline = s.fellBack() ? "兼容播放" : s.hiVo != null ? "视频层" : "解码器";
        rows.set(TvText.TV_STATS_K_PICTURE, DASH.equals(size) && DASH.equals(fps) ? DASH : join(size, fps, pipeline));
        rows.set(TvText.TV_STATS_K_LATENCY, number(st.latencyMs / 1000.0, "约 %.2f 秒（手机画面 → 电视）"));
        rows.set(TvText.TV_STATS_K_NET, join(number(st.recvBitrate / 1e6, "%.1f Mbps"),
                number(s.clock.bestRttUs() / 1000.0, "往返 %.0f ms")));
        rows.set(TvText.TV_STATS_K_DROP, number(st.dropped.get(), "%d"));
    }

    static void detail(Session s, Rows rows) {
        Stats st = s.stats;
        PlayoutClock clock = s.clock;
        HiVoVideoPipeline vo = s.hiVo;
        String size = resolution(st);
        String codec = st.codec;
        rows.set(TvText.TV_STATS_KD_RES, codec.isEmpty() ? size : join(size, codec));
        rows.set(TvText.TV_STATS_KD_NOMINAL, join(number(st.senderFps, "%d 帧"),
                number(st.senderBitrate / 1e6, "%.1f Mbps")));
        rows.set(TvText.TV_STATS_KD_FPS, join(number(st.recvFps, "收 %.1f"), number(st.decodeFps, "解 %.1f"),
                number(st.renderFps, "显 %.1f")));
        // O6：丢掉的异常延迟采样（超出合理范围）有了才显示
        long rejected = st.latencyRejected.get();
        rows.set(TvText.TV_STATS_KD_LATENCY, number(st.latencyMs, "采集→显示 %d ms")
                + (rejected > 0 ? TvText.format("（丢异常采样 %d）", rejected) : ""));
        rows.set(TvText.TV_STATS_KD_DECODE, join(number(st.decodeDelayMs, "%d ms"), number(st.decodeDepth, "%.1f 帧")));
        String pipeline;
        if (vo != null) pipeline = vo.lowDelay() ? TvText.TV_STATS_V_PIPELINE : "视频层 · low delay 关";
        else if (s.fellBack()) pipeline = TvText.format(TvText.TV_STATS_V_PIPELINE_COMPAT, s.fallbackReason());
        else pipeline = "解码器";
        rows.set(TvText.TV_STATS_KD_PIPELINE, pipeline);
        rows.set(TvText.TV_STATS_KD_VO, vo == null ? DASH : join(number(vo.repeatFps, "重复 %.1f/s"),
                number(vo.catchups, "追帧 %d"), number(vo.playerRebuilds, "重建 %d"), number(vo.pipeLatencyMs, "管线 %d ms"))
                + (vo.invalidPtsSamples > 0 ? TvText.format(" · 无效 PTS %d", vo.invalidPtsSamples) : ""));

        rows.set(TvText.TV_STATS_KD_RATE, number(st.recvBitrate / 1e6, "%.2f Mbps"));
        long transit = clock.transitP98Us();
        rows.set(TvText.TV_STATS_KD_RTT, join(number(clock.bestRttUs() / 1000.0, "%.1f ms"),
                transit == PlayoutClock.TRANSIT_UNKNOWN ? DASH
                        : "抖动 P98 " + signed((long) Math.floor(transit / 1000.0)) + " ms"));
        rows.set(TvText.TV_STATS_KD_BUFFER, s.isQualityMode()
                ? join(number(Math.floor(clock.playoutDelayUs() / 1000.0), "%.0f ms"),
                        "音频主时钟 " + (clock.audioMasterActive(Protocol.nowUs()) ? "是" : "否")) : DASH);
        rows.set(TvText.TV_STATS_KD_FRAMES, join(number(st.videoFrames.get(), "收 %d"), number(st.rendered.get(), "显 %d")));
        rows.set(TvText.TV_STATS_KD_DROP, join(number(st.dropped.get(), "%d"), number(st.keyFrames.get(), "关键帧 %d"),
                number(st.keyframeRequests.get(), "请求 %d"), number(st.decoderResets.get(), "重建 %d")));
        VideoSink video = s.video;
        // 视频层的解码器队列深度由管线延迟估算，还没测到延迟时没有深度值。
        String inDecoder = video == vo && vo.pipeLatencyMs < 0 ? DASH : number(video.inDecoder(), "%d");
        rows.set(TvText.TV_STATS_KD_QUEUE, "视频 " + number(video.queueSize(), "%d") + "+"
                + inDecoder + " · 音频 " + number(s.audio.queueSize(), "%d"));
        rows.set(TvText.TV_STATS_KD_SOURCE, source(s.senderName, s.remote()));

        String latency = number(st.audioLatencyMs, "%d ms");
        String target = number(st.audioTargetMs, "%d");
        rows.set(TvText.TV_STATS_KD_AUDIO, DASH.equals(latency) && DASH.equals(target)
                ? DASH : latency + "（目标 " + target + (st.audioDeepMs > 0 ? "，加深 " + st.audioDeepMs : "") + "）");
        long chunks = st.audioChunks.get();
        String adjustments = chunks > 0 ? "微调 " + number(st.audioFramesDropped.get(), "删%d")
                + "/" + number(st.audioFramesInserted.get(), "插%d") : DASH;
        int avOffset = st.avOffsetMs;
        String offset = avOffset == Stats.AV_OFFSET_UNKNOWN ? DASH : "偏差 " + signed(avOffset) + " ms";
        rows.set(TvText.TV_STATS_KD_AV, join(offset, adjustments,
                chunks > 0 ? number(st.audioJumps.get(), "跳变 %d") : DASH));
        // DAY2 检视 Minor 5：断流后按新起点重对齐的次数（区分正常断流和反复误触发）
        rows.set(TvText.TV_STATS_KD_ABLOCK, join(number(chunks, "收 %d"), number(st.audioDropped.get(), "整块丢 %d"),
                number(st.audioResyncs.get(), "重对齐 %d")));
        KeyValues phone = st.senderStats;
        rows.set(TvText.TV_STATS_KD_BACKLOG, join(number(phone.getLong("netDelayMs", -1), "%d ms"),
                congestion(phone.get("congested", ""))));
        rows.set(TvText.TV_STATS_KD_ENCODE, join(number(phone.getLong("encDropped", -1), "丢帧 %d"),
                number(phone.getLong("sendBps", -1) / 1e6, "发送 %.1f Mbps")));
        rows.set(TvText.TV_STATS_KD_MODE, TvText.modeShort(s.mode()) + " · " + TvText.fitName(s.fit()));
    }

    private static String resolution(Stats st) {
        int width = st.videoWidth;
        int height = st.videoHeight;
        return width > 0 && height > 0 ? width + "×" + height : DASH;
    }

    private static String source(String senderName, String remote) {
        String name = TakeoverPolicy.sanitizeName(senderName, "");
        // C18：经过 NAT 时这是路由器的地址，只当「连接来源」。
        return name.isEmpty() ? remote : name + " · " + remote;
    }

    private static String congestion(String value) {
        if ("1".equals(value) || "true".equalsIgnoreCase(value)) return "拥塞 是";
        if ("0".equals(value) || "false".equalsIgnoreCase(value)) return "拥塞 否";
        return DASH;
    }

    private static String join(String... parts) {
        StringBuilder text = new StringBuilder();
        boolean anyKnown = false;
        for (String part : parts) {
            if (text.length() > 0) text.append(" · ");
            text.append(part);
            anyKnown |= !DASH.equals(part);
        }
        return anyKnown ? text.toString() : DASH;
    }

    /** 可正可负的测量值（音画偏差、到达耗时）带符号显示：正数带「+」，0 不带符号。未知要由调用方另判。 */
    static String signed(long value) {
        return value > 0 ? "+" + value : String.valueOf(value);
    }

    /** 只能是非负数的量：负数、非有限数都是缺测（A3）。可以为负的量别走这里，见 {@link #signed}。 */
    private static boolean known(double value) {
        return value >= 0 && !Double.isInfinite(value);
    }

    private static String number(long value, String format) {
        return known(value) ? TvText.format(format, value) : DASH;
    }

    private static String number(double value, String format) {
        return known(value) ? TvText.format(format, value == 0 ? 0.0 : value) : DASH;
    }
}
