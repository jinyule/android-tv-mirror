package com.jinyule.mirror.receiver;

import com.jinyule.mirror.proto.Protocol;

/**
 * 会话结束原因（结构化，BEHAVIOR-SPEC A14 / A18 / A10）。纯逻辑，便于单测。
 * - {@link #kind}：结束的种类，决定结束卡和等待页「上次」的人话原因（A14 原因对照表）；
 * - {@link #category()}：断线类 / 对端结束 / 电视结束，A10 / A11 的「断线重连」判定只认断线类；
 * - {@link #detail}：给日志看的原文（旧版 closeReason 的字符串）。
 */
final class EndReason {
    /** A18 的稳定存储码、重连分类和 A14 结束文案一一对应。 */
    enum Kind {
        TV_USER("tv_user", Category.TV_END, TvText.TV_REASON_TVBACK),
        TV_EXIT("tv_exit", Category.TV_END, TvText.TV_REASON_TV_EXIT),
        TV_OTHER("tv_other", Category.TV_END, TvText.TV_REASON_TV_OTHER),
        REPLACED("replaced", Category.DISCONNECT, TvText.TV_REASON_REPLACED),
        PEER_USER("peer_user", Category.PEER_END, TvText.TV_REASON_USER),
        PEER_PROJECTION_STOPPED("peer_projection_stopped", Category.PEER_END, TvText.TV_REASON_PROJECTION_STOPPED),
        PEER_ENCODER_ERROR("peer_encoder_error", Category.PEER_END, TvText.TV_REASON_ENCODER_ERROR),
        PEER_SWITCHED("peer_switched", Category.PEER_END, TvText.TV_REASON_SWITCHED),
        PEER_VD_LOST("peer_vd_lost", Category.PEER_END, TvText.TV_REASON_VD_LOST),
        PEER_OTHER("peer_other", Category.PEER_END, TvText.TV_REASON_OTHER),
        TIMEOUT("timeout", Category.DISCONNECT, TvText.TV_REASON_LOST),
        CONNECTION_ERROR("connection_error", Category.DISCONNECT, TvText.TV_REASON_LOST),
        INTERNAL("internal", Category.TV_END, TvText.TV_REASON_INTERNAL),
        SWITCH_FAILED("switch_failed", Category.TV_END, TvText.TV_REASON_SWITCH_FAILED);

        final String code;
        private final Category category;
        private final String text;

        Kind(String code, Category category, String text) {
            this.code = code;
            this.category = category;
            this.text = text;
        }

        static Kind fromCode(String code) {
            for (Kind k : values()) if (k.code.equals(code)) return k;
            return null;
        }
    }

    enum Category {
        /** 断线类：读超时、连接出错、被同 id 的新连接替换。 */
        DISCONNECT,
        /** 对端 BYE 结束（user / projection_stopped / encoder_error / switched / 其他）。 */
        PEER_END,
        /** 电视这边结束。 */
        TV_END
    }

    final Kind kind;
    /** 日志用原文。 */
    final String detail;
    /** 电视主动结束时发给手机的 BYE reason；对端或网络结束时为 null。 */
    final String byeReason;

    private EndReason(Kind kind, String detail, String byeReason) {
        this.kind = kind;
        this.detail = detail == null ? "" : detail;
        this.byeReason = byeReason;
    }

    /** 电视主动关闭：reason 就是要发出的 BYE reason（user / tv_exit / replaced / 其他文字）。 */
    static EndReason tvClose(String reason) {
        String r = reason == null ? "" : reason;
        Kind k;
        if (Protocol.BYE_USER.equals(r)) k = Kind.TV_USER;
        else if (Protocol.BYE_TV_EXIT.equals(r)) k = Kind.TV_EXIT;
        else if (Protocol.BYE_REPLACED.equals(r)) k = Kind.REPLACED;
        else k = Kind.TV_OTHER;
        return new EndReason(k, r, r);
    }

    /** 收到手机的 BYE。 */
    static EndReason peerBye(String reason) {
        String r = reason == null ? "" : reason;
        Kind k;
        if (Protocol.BYE_USER.equals(r)) k = Kind.PEER_USER;
        else if (Protocol.BYE_PROJECTION_STOPPED.equals(r)) k = Kind.PEER_PROJECTION_STOPPED;
        else if (Protocol.BYE_ENCODER_ERROR.equals(r)) k = Kind.PEER_ENCODER_ERROR;
        else if (Protocol.BYE_SWITCHED.equals(r)) k = Kind.PEER_SWITCHED;
        else if (Protocol.BYE_VD_LOST.equals(r)) k = Kind.PEER_VD_LOST;
        else k = Kind.PEER_OTHER;
        return new EndReason(k, "对端结束：" + r, null);
    }

    static EndReason timeout(int seconds) { return new EndReason(Kind.TIMEOUT, seconds + " 秒没有收到数据", null); }

    static EndReason connectionError(String detail) {
        return new EndReason(Kind.CONNECTION_ERROR, detail, null);
    }

    static EndReason internal(String detail) { return new EndReason(Kind.INTERNAL, detail, null); }
    static EndReason switchFailed() { return new EndReason(Kind.SWITCH_FAILED, "切换到另一台手机时连接中断", null); }

    /** 从持久化代码还原（A18「上次」）；未知代码返回 null。 */
    static EndReason fromCode(String code) {
        Kind k = Kind.fromCode(code);
        return k == null ? null : new EndReason(k, code, null);
    }

    Category category() { return kind.category; }
    static Category categoryOf(Kind k) { return k.category; }
    boolean isDisconnect() { return category() == Category.DISCONNECT; }

    /** 结束卡要不要显示（A14）：离开播放页不显示；被接管不走结束流程（MirrorHub 不通知界面）。 */
    boolean showsEndCard() { return kind != Kind.TV_EXIT; }
    String text() { return kind.text; }
    static String textOf(Kind k) { return k.text; }

    /** 断线重连的时间窗口（A10 / A11 / A14 共用）。 */
    static final long RECONNECT_WINDOW_US = 30000000L;

    /**
     * 「断线重连」判定（A10，第 2 轮按复检 n6 收紧）：新会话的 id 和上一会话相同（且不为空）、
     * 上一会话结束不到 30 秒、且上一会话是断线类结束。对端 BYE 结束、电视结束的都不算（按新开始处理）。
     *
     * @param prevKind 上一会话的结束种类；null 表示没有上一会话
     */
    static boolean isReconnect(String newId, String prevId, Kind prevKind, long prevEndUs, long nowUs) {
        if (newId == null || newId.isEmpty() || prevKind == null) return false;
        if (!newId.equals(prevId)) return false;
        if (categoryOf(prevKind) != Category.DISCONNECT) return false;
        return nowUs - prevEndUs < RECONNECT_WINDOW_US;
    }

    @Override public String toString() { return kind.code + "（" + detail + "）"; }
}
