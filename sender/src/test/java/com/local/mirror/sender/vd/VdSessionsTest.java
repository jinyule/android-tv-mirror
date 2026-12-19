package com.local.mirror.sender.vd;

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
}
