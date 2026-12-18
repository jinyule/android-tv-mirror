package com.local.mirror.receiver;

import com.local.mirror.proto.Protocol;

/**
 * 会话结束原因（结构化，BEHAVIOR-SPEC A14 / A18 / A10）。纯逻辑，便于单测。
 * - {@link #kind}：结束的种类，决定结束卡和等待页「上次」的人话原因（A14 原因对照表）；
 * - {@link #category()}：断线类 / 对端结束 / 电视结束，A10 / A11 的「断线重连」判定只认断线类；
 * - {@link #detail}：给日志看的原文（旧版 closeReason 的字符串）。
 */
final class EndReason {
    enum Kind {
        /** 电视上按返回断开（BYE user 由电视发出），含首帧前取消。 */
        TV_USER("tv_user"),
        /** 离开播放页（BYE tv_exit）：不显示结束卡。 */
        TV_EXIT("tv_exit"),
        /** 电视端其他原因主动结束（服务停止、启动失败等）。 */
        TV_OTHER("tv_other"),
        /** 被新连接替换（MirrorHub.activate 发 BYE replaced）；同 id 时属于断线类。 */
        REPLACED("replaced"),
        PEER_USER("peer_user"),
        PEER_PROJECTION_STOPPED("peer_projection_stopped"),
        PEER_ENCODER_ERROR("peer_encoder_error"),
        PEER_SWITCHED("peer_switched"),
        /** 对端 BYE vd_lost：虚拟屏模式的后台投屏服务停止了（IMPL-SPEC §12，T50）。 */
        PEER_VD_LOST("peer_vd_lost"),
        /** 对端 BYE 的其他 / 未知 reason（含老手机将来的新取值）。 */
        PEER_OTHER("peer_other"),
        /** 10 秒没有收到数据（读超时）。 */
        TIMEOUT("timeout"),
        /** 连接出错、对端直接断开（没有 BYE）、发送失败。 */
        CONNECTION_ERROR("connection_error"),
        /** 电视端内部错误（读线程异常、内存不足）。 */
        INTERNAL("internal"),
        /** 换手机时旧连接已断开、新手机却没能连上。 */
        SWITCH_FAILED("switch_failed");

        /** 持久化用的稳定代码（A18 存到 SharedPreferences）。 */
        final String code;

        Kind(String code) {
            this.code = code;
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

    /**
     * 手机 BYE 的新取值 vd_lost（IMPL-SPEC §12 / §6.12，T50；common 的 Protocol 还没有这个常量，WP-V 合入时可换成 Protocol 里的）。
     */
    static final String BYE_VD_LOST = "vd_lost";

    /** 收到手机的 BYE。 */
    static EndReason peerBye(String reason) {
        String r = reason == null ? "" : reason;
        Kind k;
        if (Protocol.BYE_USER.equals(r)) k = Kind.PEER_USER;
        else if (Protocol.BYE_PROJECTION_STOPPED.equals(r)) k = Kind.PEER_PROJECTION_STOPPED;
        else if (Protocol.BYE_ENCODER_ERROR.equals(r)) k = Kind.PEER_ENCODER_ERROR;
        else if (Protocol.BYE_SWITCHED.equals(r)) k = Kind.PEER_SWITCHED;
        else if (BYE_VD_LOST.equals(r)) k = Kind.PEER_VD_LOST;
        else k = Kind.PEER_OTHER;
        return new EndReason(k, "对端结束：" + r, null);
    }

    static EndReason timeout(int seconds) {
        return new EndReason(Kind.TIMEOUT, seconds + " 秒没有收到数据", null);
    }

    static EndReason connectionError(String detail) {
        return new EndReason(Kind.CONNECTION_ERROR, detail, null);
    }

    static EndReason internal(String detail) {
        return new EndReason(Kind.INTERNAL, detail, null);
    }

    static EndReason switchFailed() {
        return new EndReason(Kind.SWITCH_FAILED, "切换到另一台手机时连接中断", null);
    }

    /** 从持久化代码还原（A18「上次」）；未知代码返回 null。 */
    static EndReason fromCode(String code) {
        Kind k = Kind.fromCode(code);
        return k == null ? null : new EndReason(k, code, null);
    }

    Category category() {
        return categoryOf(kind);
    }

    static Category categoryOf(Kind k) {
        switch (k) {
            case TIMEOUT:
            case CONNECTION_ERROR:
            case REPLACED:
                return Category.DISCONNECT;
            case PEER_USER:
            case PEER_PROJECTION_STOPPED:
            case PEER_ENCODER_ERROR:
            case PEER_SWITCHED:
            case PEER_VD_LOST:
            case PEER_OTHER:
                return Category.PEER_END;
            default:
                return Category.TV_END;
        }
    }

    boolean isDisconnect() {
        return category() == Category.DISCONNECT;
    }

    /** 结束卡要不要显示（A14）：离开播放页不显示；被接管不走结束流程（MirrorHub 不通知界面）。 */
    boolean showsEndCard() {
        return kind != Kind.TV_EXIT;
    }

    /** 人话原因（A14 原因对照表，文案见 IMPL-SPEC §6.12 {@link TvText}）。 */
    String text() {
        return textOf(kind);
    }

    static String textOf(Kind k) {
        switch (k) {
            case TV_USER:
                return TvText.TV_REASON_TVBACK;
            case TV_EXIT:
                return TvText.TV_REASON_TV_EXIT;
            case TV_OTHER:
                return TvText.TV_REASON_TV_OTHER;
            case REPLACED:
                return TvText.TV_REASON_REPLACED;
            case PEER_USER:
                return TvText.TV_REASON_USER;
            case PEER_PROJECTION_STOPPED:
                return TvText.TV_REASON_PROJECTION_STOPPED;
            case PEER_ENCODER_ERROR:
                return TvText.TV_REASON_ENCODER_ERROR;
            case PEER_SWITCHED:
                return TvText.TV_REASON_SWITCHED;
            case PEER_VD_LOST:
                return TvText.TV_REASON_VD_LOST;
            case TIMEOUT:
            case CONNECTION_ERROR:
                return TvText.TV_REASON_LOST;
            case INTERNAL:
                return TvText.TV_REASON_INTERNAL;
            case SWITCH_FAILED:
                return TvText.TV_REASON_SWITCH_FAILED;
            case PEER_OTHER:
            default:
                return TvText.TV_REASON_OTHER;
        }
    }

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

    @Override
    public String toString() {
        return kind.code + "（" + detail + "）";
    }
}
