package com.jinyule.mirror.sender.vd;

import static com.jinyule.mirror.sender.vd.VdStateMachine.Event.*;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VdStateMachineTest {
    @Test
    public void happyPathAndRestart() {
        VdStateMachine sm = new VdStateMachine();
        assertEquals(VdStateMachine.State.IDLE, sm.state());
        assertFalse(sm.serviceUsable());
        assertTrue(sm.on(CONNECT));
        assertTrue(sm.on(SERVICE_CONNECTED));
        assertTrue(sm.serviceUsable());
        assertFalse(sm.hasDisplay());
        assertTrue(sm.on(DISPLAY_CREATED));
        assertTrue(sm.hasDisplay());
        assertTrue(sm.on(APP_STARTED));
        assertTrue(sm.on(APP_STARTED)); // 换一个应用
        assertEquals(VdStateMachine.State.RUNNING, sm.state());
        assertTrue(sm.on(STOP));
        assertTrue(sm.serviceUsable());
        assertTrue(sm.on(STOPPED));
        assertEquals(VdStateMachine.State.READY, sm.state());
        assertTrue(sm.on(DISPLAY_CREATED)); // 可以再建屏
    }

    @Test
    public void illegalEventsAreIgnored() {
        VdStateMachine sm = new VdStateMachine();
        assertFalse(sm.on(DISPLAY_CREATED));
        assertFalse(sm.on(APP_STARTED));
        assertFalse(sm.on(STOP));
        assertFalse(sm.on(STOPPED));
        assertEquals(VdStateMachine.State.IDLE, sm.state());
        sm.on(CONNECT);
        assertFalse(sm.on(CONNECT));
        assertNull(VdStateMachine.next(VdStateMachine.State.READY, APP_STARTED));
    }

    @Test
    public void serviceDeathFailsAndAllowsReconnect() {
        VdStateMachine sm = new VdStateMachine();
        sm.on(CONNECT);
        sm.on(SERVICE_CONNECTED);
        sm.on(DISPLAY_CREATED);
        assertTrue(sm.on(SERVICE_DIED));
        assertEquals(VdStateMachine.State.FAILED, sm.state());
        assertEquals(VdError.SERVICE_DIED, sm.lastError());
        assertFalse(sm.hasDisplay());
        assertTrue(sm.on(CONNECT));
        assertEquals(VdStateMachine.State.CONNECTING, sm.state());
    }

    @Test
    public void failureKeepsGivenError() {
        VdStateMachine sm = new VdStateMachine();
        sm.on(CONNECT);
        sm.on(FAILURE, VdError.NO_PERMISSION);
        assertEquals(VdError.NO_PERMISSION, sm.lastError());
        sm.on(CONNECT);
        sm.on(FAILURE);
        assertEquals(VdError.UNKNOWN, sm.lastError());
    }

    @Test
    public void closedIsTerminal() {
        VdStateMachine sm = new VdStateMachine();
        assertTrue(sm.on(CLOSE));
        for (VdStateMachine.Event e : VdStateMachine.Event.values()) assertFalse(sm.on(e));
        assertEquals(VdStateMachine.State.CLOSED, sm.state());
    }
}
