package com.jinyule.mirror.sender.vd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 集成检视 A5：旧会话迟到的收尾、死亡通知清不掉新会话。 */
public class VdSessionsTest {
    @Test
    public void lateCloseOfOldSessionDoesNotTouchNewOne() {
        VdSessions s = new VdSessions();
        Object a = new Object();
        Object b = new Object();
        int one = s.open(a);
        int two = s.open(b);
        assertFalse(s.close(one));
        assertTrue(s.isCurrent(two));
        assertTrue(s.close(two));
        assertEquals(0, s.current());
        assertFalse(s.close(two));
    }

    @Test
    public void staleClientDeathIsIgnored() {
        VdSessions s = new VdSessions();
        Object cb = new Object();
        int one = s.open(cb);
        // 同一个回调 Binder 重绑：新会话号；旧会话的死亡通知不算
        int two = s.open(cb);
        assertFalse(s.isCurrentClient(one, cb));
        assertTrue(s.isCurrentClient(two, cb));
        assertFalse(s.isCurrentClient(two, new Object()));
    }

    @Test
    public void lateOpenFromAnOlderBindingDoesNotReplaceTheNewCast() {
        // 复检 F8：旧绑定检查完租约后停在 openSession 之前；新绑定先登记、建屏；旧的 openSession 这才到
        VdSessions s = new VdSessions();
        Object oldClient = new Object();
        Object newClient = new Object();
        long oldOrder = 100;
        long newOrder = 200;
        org.junit.Assert.assertTrue(s.admits(newOrder));
        int now = s.open(newClient, newOrder);
        // 迟到的旧绑定不收：当前会话还是新投屏
        org.junit.Assert.assertFalse(s.admits(oldOrder));
        org.junit.Assert.assertEquals(now, s.current());
        org.junit.Assert.assertTrue(s.isCurrentClient(now, newClient));
        org.junit.Assert.assertFalse(s.isCurrentClient(now, oldClient));
        // 之后更新的绑定照常
        org.junit.Assert.assertTrue(s.admits(300));
        // 关掉之后序号也不回退
        s.close(now);
        org.junit.Assert.assertFalse(s.admits(newOrder));
    }

    @Test
    public void lateAudioStopIsNotChargedToTheNextSession() {
        VdSessions s = new VdSessions();
        Object oldAudio = new Object();
        Object newAudio = new Object();
        int one = s.open(new Object(), 1);
        assertTrue(s.audioStopApplies(oldAudio, oldAudio, one));
        int two = s.open(new Object(), 2);
        // 会话 1 起的采音迟到的错误：不算会话 2 的
        assertFalse(s.audioStopApplies(oldAudio, oldAudio, one));
        // 会话 2 换了新的采音实例（代次可能一样）：旧实例的回调不动新采音
        assertFalse(s.audioStopApplies(newAudio, oldAudio, two));
        assertTrue(s.audioStopApplies(newAudio, newAudio, two));
        assertFalse(s.audioStopApplies(null, newAudio, two));
    }
}
