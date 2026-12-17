package com.local.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.local.mirror.proto.Protocol;

import org.junit.Test;

import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;

public class ConnectFailureTest {
    private static final String NOT_RUNNING =
            "电视已开机，但接收端还没启动：电视刚开机要等首页出现（约 1 分钟）；一直这样就在电视上打开一次「镜投接收端」";
    private static final String UNREACHABLE = "连不上电视：确认电视已开机、IP 正确、手机和电视网络互通";

    private static ConnectException connect(String msg, Throwable cause) {
        ConnectException e = new ConnectException(msg);
        if (cause != null) e.initCause(cause);
        return e;
    }

    @Test
    public void refusedMeansReceiverNotRunning() {
        // Android 上 ECONNREFUSED 的原文
        assertEquals(ConnectFailure.RECEIVER_NOT_RUNNING, ConnectFailure.classify(connect(
                "failed to connect to /192.168.1.11 (port 27183) from /192.168.1.5 (port 40000) after 3000ms: "
                        + "isConnected failed: ECONNREFUSED (Connection refused)", null)));
        assertEquals(ConnectFailure.RECEIVER_NOT_RUNNING, ConnectFailure.classify(connect("Connection refused", null)));
        assertEquals(ConnectFailure.RECEIVER_NOT_RUNNING, ConnectFailure.classify(new ConnectException()));
    }

    @Test
    public void timeoutAndNoRouteMeanUnreachable() {
        assertEquals(ConnectFailure.UNREACHABLE, ConnectFailure.classify(new SocketTimeoutException(
                "failed to connect to /192.168.1.11 (port 27183) after 3000ms")));
        assertEquals(ConnectFailure.UNREACHABLE, ConnectFailure.classify(new NoRouteToHostException("No route to host")));
        assertEquals(ConnectFailure.UNREACHABLE, ConnectFailure.classify(new UnknownHostException("tv")));
        // Android 把 EHOSTUNREACH/ENETUNREACH 包成 ConnectException，errno 在原文或 cause 里
        assertEquals(ConnectFailure.UNREACHABLE, ConnectFailure.classify(connect(
                "failed to connect to /192.168.1.11 (port 27183): connect failed: EHOSTUNREACH (No route to host)",
                null)));
        assertEquals(ConnectFailure.UNREACHABLE, ConnectFailure.classify(connect(
                "failed to connect to /192.168.1.11 (port 27183)",
                new IOException("connect failed: ENETUNREACH (Network is unreachable)"))));
        assertEquals(ConnectFailure.UNREACHABLE, ConnectFailure.classify(
                new SocketException("sendto failed: ENETUNREACH (Network is unreachable)")));
    }

    @Test
    public void handshakeProblemsAreHandshakeFailures() {
        // 握手阶段（TCP 已连上）的任何错误都归为握手失败，即使里面是读超时
        assertEquals(ConnectFailure.HANDSHAKE, ConnectFailure.classify(
                new Connection.HandshakeException(new SocketTimeoutException("Read timed out"))));
        assertEquals(ConnectFailure.HANDSHAKE, ConnectFailure.classify(
                new Connection.HandshakeException(new IOException("握手时对端关闭连接"))));
        assertEquals(ConnectFailure.HANDSHAKE, ConnectFailure.classify(new EOFException()));
        assertEquals(ConnectFailure.HANDSHAKE, ConnectFailure.classify(new IOException("期望 HELLO_ACK，收到 x")));
        assertEquals(ConnectFailure.HANDSHAKE, ConnectFailure.classify(new IllegalStateException("bad preamble")));
    }

    @Test
    public void hintTexts() {
        assertEquals(NOT_RUNNING, ConnectFailure.RECEIVER_NOT_RUNNING.hint());
        assertEquals(UNREACHABLE, ConnectFailure.UNREACHABLE.hint());
        String h = ConnectFailure.HANDSHAKE.hint();
        assertTrue(h, h.contains("握手失败"));
        // 界面文字不带异常原文
        for (ConnectFailure f : ConnectFailure.values()) {
            assertFalse(f.hint().contains("Exception"));
            assertFalse(f.hint().contains("ECONN"));
        }
    }

    @Test
    public void waitingAndReconnectingLines() {
        assertEquals("正在等待电视就绪（已等 0 秒，最多 2 分钟）", ConnectFailure.waitingLine(400));
        assertEquals("正在等待电视就绪（已等 37 秒，最多 2 分钟）", ConnectFailure.waitingLine(37_900));
        assertEquals("重连中（已 12 秒，最多 30 秒）192.168.1.11:27183",
                ConnectFailure.reconnectingLine(12_300, "192.168.1.11", 27183));
    }

    @Test
    public void giveUpReasons() {
        assertEquals("等了 2 分钟仍未连上电视。" + NOT_RUNNING,
                ConnectFailure.giveUpReason(true, ConnectFailure.RECEIVER_NOT_RUNNING));
        assertEquals("断线后重连 30 秒仍未成功。" + UNREACHABLE,
                ConnectFailure.giveUpReason(false, ConnectFailure.UNREACHABLE));
    }

    @Test
    public void needConfirmIsRetryableOthersAreTerminal() {
        assertEquals(ConnectFailure.NEED_CONFIRM,
                ConnectFailure.classify(new Connection.RejectedException(Protocol.REASON_NEED_CONFIRM)));
        assertEquals("电视正在投另一台手机，请在电视上按确认键允许切换", ConnectFailure.NEED_CONFIRM.hint());
        assertNull(ConnectFailure.classify(new Connection.RejectedException(Protocol.REASON_DENIED)));
        assertNull(ConnectFailure.classify(new Connection.RejectedException("version")));
    }

    @Test
    public void busyIsRetryableLikeNeedConfirm() {
        // 电视正在为另一台手机显示确认提示（DESIGN 第 4 节）：不是终止，同样在预算内约每 1 秒再试
        ConnectFailure f = ConnectFailure.classify(new Connection.RejectedException(Protocol.REASON_BUSY));
        assertEquals(ConnectFailure.BUSY, f);
        assertEquals("电视正在处理另一台手机的请求，请稍后", f.hint());
        assertTrue(f.retryEverySecond());
        assertTrue(ConnectFailure.NEED_CONFIRM.retryEverySecond());
        assertFalse(ConnectFailure.RECEIVER_NOT_RUNNING.retryEverySecond());
        assertEquals("等了 2 分钟仍未连上电视。电视正在处理另一台手机的请求，请稍后",
                ConnectFailure.giveUpReason(true, ConnectFailure.BUSY));
    }

    @Test
    public void rejectedAndByeTexts() {
        assertEquals("电视端拒绝了这次投屏", ConnectFailure.rejectedText(Protocol.REASON_DENIED));
        assertEquals("电视端拒绝连接：协议版本不一致", ConnectFailure.rejectedText("协议版本不一致"));
        assertEquals("已被另一台手机接管投屏", ConnectFailure.byeText(Protocol.BYE_REPLACED));
        assertEquals("电视端已结束投屏", ConnectFailure.byeText(Protocol.BYE_USER));
        assertEquals("电视端已结束投屏", ConnectFailure.byeText(Protocol.BYE_TV_EXIT));
        assertEquals("电视端结束投屏（shutdown）", ConnectFailure.byeText("shutdown"));
        assertEquals("电视端已结束投屏", ConnectFailure.byeText(""));
    }
}
