package com.jinyule.mirror.sender;

import com.jinyule.mirror.proto.Protocol;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

/**
 * 连接失败的分类和界面文字（纯 Java，便于单测）。界面上的状态和结束原因都用这里的文字，
 * 异常原文只进日志。见 DESIGN 第 6 节"连接等待"。
 */
enum ConnectFailure {
    /** 连接被拒（ECONNREFUSED）：电视网络已通，但接收端还没运行（电视刚开机、首页还没出现）。 */
    RECEIVER_NOT_RUNNING(
            "电视已开机，但接收端还没启动：电视刚开机要等首页出现（约 1 分钟）；一直这样就在电视上打开一次「镜投接收端」",
            Copy.P_END_TIMEOUT_REFUSED_T, Copy.P_HINT_REFUSED, Copy.P_SHORT_REFUSED),
    /** 连接超时、无路由、网络不可达、地址解析失败。 */
    UNREACHABLE("连不上电视：确认电视已开机、IP 正确、手机和电视网络互通",
            Copy.P_END_TIMEOUT_UNREACHABLE_T, Copy.P_HINT_UNREACHABLE, Copy.P_SHORT_UNREACHABLE),
    /** TCP 已连上，但握手阶段出错（协议错误、对端立即关闭、读超时）。 */
    HANDSHAKE("电视端没有正常应答（握手失败）：在电视上重新打开一次「镜投接收端」；仍不行就确认手机和电视装的是同一版本",
            Copy.P_END_TIMEOUT_HANDSHAKE_T, Copy.P_HINT_HANDSHAKE, Copy.P_SHORT_HANDSHAKE),
    /** HELLO_ACK accepted=0 reason=need_confirm：电视正在投另一台手机，等用户在电视上按确认键（不是终止，约每 1 秒再试）。 */
    NEED_CONFIRM("电视正在投另一台手机，请在电视上按确认键允许切换",
            Copy.P_END_TIMEOUT_NEED_CONFIRM_T, Copy.P_HINT_NEED_CONFIRM, Copy.P_SHORT_NEED_CONFIRM),
    /**
     * HELLO_ACK accepted=0 reason=busy：电视正在为另一台手机显示确认提示（DESIGN 第 4 节）。不是终止，
     * 和 need_confirm 一样约每 1 秒再试；那个提示结束后，本机的下一次请求会弹出自己的提示。
     */
    BUSY("电视正在处理另一台手机的请求，请稍后",
            Copy.P_END_TIMEOUT_BUSY_T, Copy.P_HINT_BUSY, Copy.P_SHORT_BUSY),
    /** 第 51 节：need_confirm 而且是第一次来访，等用户在电视上按确认键。 */
    FIRST_VISIT(CopyTrust.TR_HINT,
            CopyTrust.TR_TIMEOUT_T, CopyTrust.TR_HINT, CopyTrust.TR_SHORT),
    /** 第 51 节：第一次来访，电视现在顾不上问。 */
    FIRST_BUSY(CopyTrust.TR_HINT_BUSY,
            Copy.P_END_TIMEOUT_BUSY_T, CopyTrust.TR_HINT_BUSY, Copy.P_SHORT_BUSY),
    /** 第 51 节：第一次来访，等到放弃电视也不会来问，只能扫码。照样每秒再试：扫了码下一次就带着令牌。 */
    FIRST_SCAN(CopyTrust.TR_HINT_SCAN,
            CopyTrust.TR_SCANONLY_T, CopyTrust.TR_HINT_SCAN, CopyTrust.TR_SHORT_SCAN);

    private final String hint;

    /** 超时结果卡的标题、正文及切换提示里的简短原因。 */
    final String timeoutTitle;
    final String timeoutBody;
    final String shortText;

    ConnectFailure(String hint, String timeoutTitle, String timeoutBody, String shortText) {
        this.hint = hint;
        this.timeoutTitle = timeoutTitle;
        this.timeoutBody = timeoutBody;
        this.shortText = shortText;
    }

    /** 给用户看的原因和建议。 */
    String hint() {
        return hint;
    }

    /** 电视端在线但暂时不接受（need_confirm、busy）：约每 1 秒再请求一次，而不是按普通失败的间隔。 */
    boolean retryEverySecond() {
        return waitsForTv() || waitsForTurn();
    }

    /** 等人在电视上按确认（换手机、第一次来访）。 */
    boolean waitsForTv() {
        return this == NEED_CONFIRM || this == FIRST_VISIT;
    }

    /** 电视在忙别的请求，等它轮到自己。 */
    boolean waitsForTurn() {
        return this == BUSY || this == FIRST_BUSY || this == FIRST_SCAN;
    }

    /**
     * 连接失败分类。电视端明确拒绝（{@link Connection.RejectedException}）时：need_confirm、busy 可以重试，
     * 返回 {@link #NEED_CONFIRM} / {@link #BUSY}；其他拒绝（denied、协议版本不一致……）是终止，返回 null，
     * 用 {@link #rejectedText} 显示。
     */
    static ConnectFailure classify(Throwable e) {
        if (e instanceof Connection.TrustException) return null; // 本机终止，见 EndReason.trustFailure
        if (e instanceof Connection.RejectedException) {
            String reason = ((Connection.RejectedException) e).reason;
            boolean first = ((Connection.RejectedException) e).firstVisit;
            if (Protocol.REASON_NEED_CONFIRM.equals(reason)) return first ? FIRST_VISIT : NEED_CONFIRM;
            if (Protocol.REASON_BUSY.equals(reason)) {
                return ((Connection.RejectedException) e).scanOnly ? FIRST_SCAN : first ? FIRST_BUSY : BUSY;
            }
            return null;
        }
        if (e instanceof Connection.HandshakeException) return HANDSHAKE;
        if (e instanceof SocketTimeoutException || e instanceof NoRouteToHostException
                || e instanceof UnknownHostException) {
            return UNREACHABLE;
        }
        if (e instanceof SocketException && mentionsUnreachable(e)) return UNREACHABLE;
        if (e instanceof ConnectException) return RECEIVER_NOT_RUNNING;
        return HANDSHAKE;
    }

    /** Android 把 EHOSTUNREACH/ENETUNREACH/ETIMEDOUT 包成 ConnectException/SocketException，errno 在原文或 cause 里。 */
    private static boolean mentionsUnreachable(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            String m = t.getMessage();
            if (m != null && (m.contains("EHOSTUNREACH") || m.contains("ENETUNREACH") || m.contains("ETIMEDOUT")
                    || m.contains("No route to host") || m.contains("Network is unreachable"))) {
                return true;
            }
            if (t.getCause() == t) break;
        }
        return false;
    }

    /** A20：候选电视终止性拒绝（denied 等）时的轻提示。 */
    static String switchRejectedText(Target to, EndReason r, Target current) {
        if (r.kind == EndReason.Kind.DENIED && EndReason.DENY_SCOPE_IDLE.equals(r.denyScope)) {
            return Copy.f(Copy.P_SNACK_SW_DENIED_IDLE, Copy.q(to), Copy.q(current));
        }
        if (r.kind == EndReason.Kind.REJECTED) {
            return Copy.f(Copy.P_SNACK_SW_TIMEOUT, Copy.q(to), Copy.q(current),
                    SessionUi.isVersionReject(r.code) ? Copy.P_SHORT_VERSION
                            : EndReason.CODE_MEDIA_STUCK.equals(r.code) ? CopyTvStuck.TS_SHORT : r.code);
        }
        return Copy.f(Copy.P_SNACK_SW_DENIED, Copy.q(to), Copy.q(current));
    }

    /** A20：候选电视等满预算仍没接上时的轻提示。 */
    static String switchGiveUpText(Target to, ConnectFailure last, Target current) {
        return Copy.f(Copy.P_SNACK_SW_TIMEOUT, Copy.q(to), Copy.q(current), Copy.shortText(last));
    }
}
