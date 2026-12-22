package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.receiver.EndReason.Category;
import com.jinyule.mirror.receiver.EndReason.Kind;
import org.junit.Test;

/** A14 原因对照表、A10 / A11「断线重连」判定。 */
public class EndReasonTest {
    private static final long S = 1000000L;

    @Test
    public void tvCloseMapsByeReasons() {
        EndReason u = EndReason.tvClose(Protocol.BYE_USER);
        assertEquals(Kind.TV_USER, u.kind);
        assertEquals(Protocol.BYE_USER, u.byeReason);
        assertEquals("你在电视上结束了投屏", u.text());
        assertEquals(Kind.TV_EXIT, EndReason.tvClose(Protocol.BYE_TV_EXIT).kind);
        assertFalse("离开播放页不显示结束卡", EndReason.tvClose(Protocol.BYE_TV_EXIT).showsEndCard());
        assertTrue(u.showsEndCard());
        EndReason r = EndReason.tvClose(Protocol.BYE_REPLACED);
        assertEquals(Kind.REPLACED, r.kind);
        assertTrue("被替换属于断线类", r.isDisconnect());
        EndReason other = EndReason.tvClose("receiver_stopped");
        assertEquals(Kind.TV_OTHER, other.kind);
        assertEquals("其他原因原样作为 BYE reason 发出（现状）", "receiver_stopped", other.byeReason);
        assertEquals(Kind.TV_OTHER, EndReason.tvClose(null).kind);
    }

    @Test
    public void peerByeTable() {
        assertEquals("手机上停止了投屏", EndReason.peerBye(Protocol.BYE_USER).text());
        assertEquals("C1：锁屏会停止投屏", "手机锁屏或停止了屏幕共享",
                EndReason.peerBye(Protocol.BYE_PROJECTION_STOPPED).text());
        assertEquals("手机编码出错，可以在手机上改用 720p", EndReason.peerBye(Protocol.BYE_ENCODER_ERROR).text());
        assertEquals("手机改投到另一台电视", EndReason.peerBye(Protocol.BYE_SWITCHED).text());
        assertEquals(Kind.PEER_SWITCHED, EndReason.peerBye("switched").kind);
        EndReason unknown = EndReason.peerBye("future_reason");
        assertEquals(Kind.PEER_OTHER, unknown.kind);
        assertEquals("手机结束了投屏", unknown.text());
        assertEquals(Kind.PEER_OTHER, EndReason.peerBye(null).kind);
        for (String r : new String[] {"user", "projection_stopped", "encoder_error", "switched", "x"}) {
            assertEquals(Category.PEER_END, EndReason.peerBye(r).category());
            assertNull("对端结束不发 BYE", EndReason.peerBye(r).byeReason);
        }
    }

    @Test
    public void networkEnds() {
        assertEquals("和手机的连接断了", EndReason.timeout(10).text());
        assertEquals("和手机的连接断了", EndReason.connectionError("对端断开").text());
        assertTrue(EndReason.timeout(10).isDisconnect());
        assertTrue(EndReason.connectionError("x").isDisconnect());
        assertEquals(Category.TV_END, EndReason.internal("内存不足").category());
        assertEquals(Category.TV_END, EndReason.switchFailed().category());
        assertTrue(EndReason.switchFailed().text().contains("切换到另一台手机"));
    }

    @Test
    public void codesRoundTrip() {
        for (Kind k : Kind.values()) {
            assertEquals(k, Kind.fromCode(k.code));
            assertEquals(k, EndReason.fromCode(k.code).kind);
        }
        assertNull(Kind.fromCode("nope"));
        assertNull(EndReason.fromCode(null));
    }

    /** n6：同 id、30 秒内、上一会话是断线类结束才算断线重连。 */
    @Test
    public void reconnectRule() {
        assertTrue(EndReason.isReconnect("A", "A", Kind.TIMEOUT, 0, 29 * S));
        assertTrue(EndReason.isReconnect("A", "A", Kind.CONNECTION_ERROR, 0, 1 * S));
        assertTrue("被同 id 的新连接替换", EndReason.isReconnect("A", "A", Kind.REPLACED, 5 * S, 5 * S));
        assertFalse("满 30 秒", EndReason.isReconnect("A", "A", Kind.TIMEOUT, 0, 30 * S));
        assertFalse("不同 id", EndReason.isReconnect("B", "A", Kind.TIMEOUT, 0, 1 * S));
        assertFalse("缺 id", EndReason.isReconnect("", "", Kind.TIMEOUT, 0, 1 * S));
        assertFalse(EndReason.isReconnect(null, null, Kind.TIMEOUT, 0, 1 * S));
        assertFalse("没有上一会话", EndReason.isReconnect("A", null, null, 0, 1 * S));
        for (Kind k : new Kind[] {Kind.PEER_USER, Kind.PEER_PROJECTION_STOPPED, Kind.PEER_ENCODER_ERROR,
                Kind.PEER_SWITCHED, Kind.PEER_OTHER, Kind.TV_USER, Kind.TV_EXIT, Kind.TV_OTHER, Kind.INTERNAL}) {
            assertFalse("对端 BYE / 电视结束都按新开始：" + k, EndReason.isReconnect("A", "A", k, 0, 1 * S));
        }
    }

    /** IMPL-SPEC §12 T50：vd_lost 是手机主动结束，不算断线重连；「上次」能还原原因。 */
    @Test
    public void vdLost() {
        EndReason r = EndReason.peerBye(Protocol.BYE_VD_LOST);
        assertEquals(Kind.PEER_VD_LOST, r.kind);
        assertFalse(r.isDisconnect());
        assertFalse("对端 BYE 结束的不算断线重连", EndReason.isReconnect("A", "A", Kind.PEER_VD_LOST, 0, 1000000L));
        assertEquals("上次：手机A · 手机的后台投屏服务停止了",
                WaitingPage.lastLine("手机A", EndReason.fromCode(Kind.PEER_VD_LOST.code).kind, 0, 0,
                        java.util.TimeZone.getTimeZone("UTC")));
    }
}
