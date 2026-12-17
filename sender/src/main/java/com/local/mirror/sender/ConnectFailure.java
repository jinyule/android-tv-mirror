package com.local.mirror.sender;

import com.local.mirror.proto.Protocol;

import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.Locale;

/**
 * 连接失败的分类和界面文字（纯 Java，便于单测）。界面上的状态和结束原因都用这里的文字，
 * 异常原文只进日志。见 DESIGN 第 6 节"连接等待"。
 */
enum ConnectFailure {
    /** 连接被拒（ECONNREFUSED）：电视网络已通，但接收端还没运行（电视刚开机、首页还没出现）。 */
    RECEIVER_NOT_RUNNING(
            "电视已开机，但接收端还没启动：电视刚开机要等首页出现（约 1 分钟）；一直这样就在电视上打开一次「镜投接收端」"),
    /** 连接超时、无路由、网络不可达、地址解析失败。 */
    UNREACHABLE("连不上电视：确认电视已开机、IP 正确、手机和电视网络互通"),
    /** TCP 已连上，但握手阶段出错（协议错误、对端立即关闭、读超时）。 */
    HANDSHAKE("电视端没有正常应答（握手失败）：在电视上重新打开一次「镜投接收端」；仍不行就确认手机和电视装的是同一版本"),
    /** HELLO_ACK accepted=0 reason=need_confirm：电视正在投另一台手机，等用户在电视上按确认键（不是终止，约每 1 秒再试）。 */
    NEED_CONFIRM("电视正在投另一台手机，请在电视上按确认键允许切换"),
    /**
     * HELLO_ACK accepted=0 reason=busy：电视正在为另一台手机显示确认提示（DESIGN 第 4 节）。不是终止，
     * 和 need_confirm 一样约每 1 秒再试；那个提示结束后，本机的下一次请求会弹出自己的提示。
     */
    BUSY("电视正在处理另一台手机的请求，请稍后");

    private final String hint;

    ConnectFailure(String hint) {
        this.hint = hint;
    }

    /** 给用户看的原因和建议。 */
    String hint() {
        return hint;
    }

    /** 电视端在线但暂时不接受（need_confirm、busy）：约每 1 秒再请求一次，而不是按普通失败的间隔。 */
    boolean retryEverySecond() {
        return this == NEED_CONFIRM || this == BUSY;
    }

    /**
     * 连接失败分类。电视端明确拒绝（{@link Connection.RejectedException}）时：need_confirm、busy 可以重试，
     * 返回 {@link #NEED_CONFIRM} / {@link #BUSY}；其他拒绝（denied、协议版本不一致……）是终止，返回 null，
     * 用 {@link #rejectedText} 显示。
     */
    static ConnectFailure classify(Throwable e) {
        if (e instanceof Connection.RejectedException) {
            String reason = ((Connection.RejectedException) e).reason;
            if (Protocol.REASON_NEED_CONFIRM.equals(reason)) return NEED_CONFIRM;
            if (Protocol.REASON_BUSY.equals(reason)) return BUSY;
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

    /** 电视端明确拒绝（终止）时的结束原因。 */
    static String rejectedText(String reason) {
        if (Protocol.REASON_DENIED.equals(reason)) return "电视端拒绝了这次投屏";
        return "电视端拒绝连接：" + reason;
    }

    /** 投屏中收到电视端 BYE（终止、不重连）时的结束原因。 */
    static String byeText(String reason) {
        if (Protocol.BYE_REPLACED.equals(reason)) return "已被另一台手机接管投屏";
        if (reason == null || reason.isEmpty() || Protocol.BYE_USER.equals(reason)
                || Protocol.BYE_TV_EXIT.equals(reason)) {
            return "电视端已结束投屏";
        }
        return "电视端结束投屏（" + reason + "）";
    }

    /** 首次连接等待中的状态行。 */
    static String waitingLine(long waitedMs) {
        return String.format(Locale.ROOT, "正在等待电视就绪（已等 %d 秒，最多 %d 分钟）",
                waitedMs / 1000, RetryPolicy.FIRST_BUDGET_MS / 60_000);
    }

    /** 断线重连中的状态行。 */
    static String reconnectingLine(long waitedMs, String host, int port) {
        return String.format(Locale.ROOT, "重连中（已 %d 秒，最多 %d 秒）%s:%d",
                waitedMs / 1000, RetryPolicy.RECONNECT_BUDGET_MS / 1000, host, port);
    }

    /** 预算用完、结束投屏时的原因。 */
    static String giveUpReason(boolean firstConnection, ConnectFailure last) {
        String head = firstConnection
                ? "等了 " + RetryPolicy.FIRST_BUDGET_MS / 60_000 + " 分钟仍未连上电视。"
                : "断线后重连 " + RetryPolicy.RECONNECT_BUDGET_MS / 1000 + " 秒仍未成功。";
        return head + last.hint();
    }
}
