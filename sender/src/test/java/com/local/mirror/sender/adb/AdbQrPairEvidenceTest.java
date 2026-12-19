package com.local.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;

import com.local.mirror.sender.adb.AdbPairingCoordinator.Fallback;

import org.junit.Test;

import java.net.ServerSocket;

/**
 * 复检 REVIEW-tonight-engine M6：二维码配对判「可能被抢先」（DESIGN-qr-pairing §5.2 PAIRING 行、§8.2）。
 * 前半是配对层报出的「和对端走到了哪一步」（本机假配对服务），后半是按迹象给结论的纯逻辑。
 */
public class AdbQrPairEvidenceTest {
    private final AdbTls client = TestTls.tls(TestTls.CLIENT);
    private static final char[] PW = "Abc123def456".toCharArray();

    private AdbPairingException pairWith(TestTls.FakePairingServer.Behavior b, int timeoutMs) throws Exception {
        try (TestTls.FakePairingServer server = new TestTls.FakePairingServer("Abc123def456", b)) {
            return assertThrows(AdbPairingException.class, () -> new AdbPairing(client)
                    .pair("127.0.0.1", server.port(), PW.clone(), timeoutMs, AdbPairingDeadline.NONE));
        }
    }

    @Test public void peerClosingBeforeTlsIsClosedEarly() throws Exception {
        AdbPairingException e = pairWith(TestTls.FakePairingServer.Behavior.CLOSE_BEFORE_TLS, 3_000);
        assertEquals(e.reason + " " + e, AdbPairingException.Peer.CLOSED_EARLY, e.peer);
    }

    /** 修之前：PROTOCOL 被回退折成 FAILED，只报普通的没配上。 */
    @Test public void peerClosingBeforeKeyExchangeIsClosedEarly() throws Exception {
        AdbPairingException e = pairWith(TestTls.FakePairingServer.Behavior.CLOSE_BEFORE_SPAKE, 3_000);
        assertEquals(AdbPairingException.Reason.PROTOCOL, e.reason);
        assertEquals(AdbPairingException.Peer.CLOSED_EARLY, e.peer);
    }

    @Test public void silentPeerBeforeKeyExchangeIsOther() throws Exception {
        AdbPairingException e = pairWith(TestTls.FakePairingServer.Behavior.STALL_BEFORE_SPAKE, 800);
        assertEquals(AdbPairingException.Reason.PROTOCOL, e.reason);
        assertEquals("对端不说话（超时）不算断开", AdbPairingException.Peer.OTHER, e.peer);
    }

    @Test public void closingAfterOurPeerInfoIsWrongCode() throws Exception {
        AdbPairingException e = pairWith(TestTls.FakePairingServer.Behavior.CLOSE_AFTER_SPAKE, 3_000);
        assertEquals(AdbPairingException.Reason.WRONG_CODE, e.reason);
    }

    @Test public void refusedPortIsUnreachable() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        int p = port;
        AdbPairingException e = assertThrows(AdbPairingException.class,
                () -> new AdbPairing(client).pair("127.0.0.1", p, PW.clone(), 2_000, AdbPairingDeadline.NONE));
        assertEquals(AdbPairingException.Reason.CONNECT_FAILED, e.reason);
        assertEquals(AdbPairingException.Peer.UNREACHABLE, e.peer);
    }

    /** 本地没开始的（截止时间已撤、没时间了）：没碰到对端。 */
    @Test public void localSkipsNeverTouchThePeer() throws Exception {
        try (TestTls.FakePairingServer server = new TestTls.FakePairingServer("Abc123def456")) {
            AdbPairingDeadline cancelled = new AdbPairingDeadline(Long.MAX_VALUE - 1);
            cancelled.cancel();
            AdbPairingException e = assertThrows(AdbPairingException.class,
                    () -> new AdbPairing(client).pair("127.0.0.1", server.port(), PW.clone(), 2_000, cancelled));
            assertEquals(AdbPairingException.Peer.NONE, e.peer);
            AdbPairingDeadline over = new AdbPairingDeadline(0);
            e = assertThrows(AdbPairingException.class,
                    () -> new AdbPairing(client).pair("127.0.0.1", server.port(), PW.clone(), 2_000, over));
            assertEquals(AdbPairingException.Peer.NONE, e.peer);
        }
    }

    /** 没写明时的默认：旧的调用方（退避、填码版）照旧。 */
    @Test public void defaultPeerKeepsOldCallers() {
        assertEquals(AdbPairingException.Peer.UNREACHABLE,
                new AdbPairingException(AdbPairingException.Reason.CONNECT_FAILED, "x").peer);
        assertEquals(AdbPairingException.Peer.NONE, new AdbPairingException(AdbPairingException.Reason.NOT_LOCAL, "x").peer);
        assertEquals(AdbPairingException.Peer.OTHER, new AdbPairingException(AdbPairingException.Reason.TLS_FAILED, "x").peer);
    }

    // —— 按迹象给结论 ——

    private static AdbQrPairEvidence ev(AdbPairingException.Peer... peers) {
        AdbQrPairEvidence e = new AdbQrPairEvidence();
        for (AdbPairingException.Peer p : peers) e.record(p);
        return e;
    }

    @Test public void verdicts() {
        assertNull(ev().failure(Fallback.Kind.SUCCESS));
        assertEquals("码对不上 = 码被换了", AdbPairingFailure.QR_HIJACK, ev().failure(Fallback.Kind.WRONG_CODE));
        assertEquals("密钥交换前断开", AdbPairingFailure.QR_HIJACK,
                ev(AdbPairingException.Peer.CLOSED_EARLY).failure(Fallback.Kind.FAILED));
        assertEquals("自己的服务连不上", AdbPairingFailure.QR_HIJACK,
                ev(AdbPairingException.Peer.UNREACHABLE).failure(Fallback.Kind.NOT_FOUND));
        assertEquals("一下都没试（服务在连上前没了）", AdbPairingFailure.QR_HIJACK, ev().failure(Fallback.Kind.NOT_FOUND));
        // 误报：本地退避（一个 socket 都没开）不是抢先
        assertEquals(AdbPairingFailure.QR_FAILED,
                ev(AdbPairingException.Peer.NONE, AdbPairingException.Peer.NONE).failure(Fallback.Kind.NOT_FOUND));
        assertEquals("超时、读不懂", AdbPairingFailure.QR_FAILED, ev(AdbPairingException.Peer.OTHER).failure(Fallback.Kind.FAILED));
        assertEquals("拿钥匙失败（没试）", AdbPairingFailure.QR_FAILED, ev().failure(Fallback.Kind.FAILED));
        // 先连不上、后来别的错：有过迹象就按抢先报（宁可提醒用户检查）
        assertEquals(AdbPairingFailure.QR_HIJACK,
                ev(AdbPairingException.Peer.UNREACHABLE, AdbPairingException.Peer.OTHER).failure(Fallback.Kind.FAILED));
    }
}
