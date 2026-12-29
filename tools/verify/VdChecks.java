package com.jinyule.mirror.sender.vd.builtin;

import static com.jinyule.mirror.sender.vd.VdStateMachine.Event.*;
import static com.jinyule.mirror.sender.vd.VdStateMachine.State.*;

import com.jinyule.mirror.sender.vd.VdStateMachine;
import com.jinyule.mirror.sender.vd.VdStateMachine.Event;
import com.jinyule.mirror.sender.vd.VdStateMachine.State;
import java.util.EnumMap;
import java.util.Map;

/** Runs the checked-out Java classes. Serial calls represent lock acquisition order. */
public final class VdChecks {
    private static void check(boolean ok, String where) {
        if (!ok) throw new AssertionError(where);
    }

    private static void lifecycle() {
        Map<State, Event[]> paths = new EnumMap<>(State.class);
        paths.put(IDLE, new Event[]{});
        paths.put(CONNECTING, new Event[]{CONNECT});
        paths.put(READY, new Event[]{CONNECT, SERVICE_CONNECTED});
        paths.put(DISPLAY, new Event[]{CONNECT, SERVICE_CONNECTED, DISPLAY_CREATED});
        paths.put(RUNNING, new Event[]{CONNECT, SERVICE_CONNECTED, DISPLAY_CREATED, APP_STARTED});
        paths.put(STOPPING, new Event[]{CONNECT, SERVICE_CONNECTED, DISPLAY_CREATED, STOP});
        paths.put(FAILED, new Event[]{FAILURE});
        paths.put(CLOSED, new Event[]{CLOSE});
        for (State state : State.values()) {
            for (Event event : Event.values()) {
                VdStateMachine m = new VdStateMachine();
                for (Event e : paths.get(state)) check(m.on(e), state.name());
                check(m.state() == state, state.name());
                boolean changed = m.on(event);
                String where = state + "/" + event;
                if (state == CLOSED) check(!changed && m.state() == CLOSED, where);
                else if (event == CLOSE) check(changed && m.state() == CLOSED, where);
                else if (event == FAILURE || event == SERVICE_DIED) check(changed && m.state() == FAILED, where);
                if (!changed) check(m.state() == state, where);
                if (m.hasDisplay()) check(m.serviceUsable(), where);
                if (m.state() == RUNNING) check(state == DISPLAY || state == RUNNING, where);
            }
        }
        System.out.println("V3 lifecycle: " + State.values().length * Event.values().length + " state/event pairs");
    }

    private static void lease() {
        // One publish attempt and three independent finish calls.
        for (int publishAt = 0; publishAt < 4; publishAt++) {
            CastLease<Object> lease = new CastLease<>();
            Object session = new Object();
            int owners = 0;
            for (int i = 0; i < 4; i++) {
                if (i == publishAt) {
                    boolean published = lease.publish(session);
                    check(published == (i == 0), "late publish");
                    if (!published) owners++; // publisher must clean up
                } else {
                    Object claimed = lease.finish();
                    if (claimed != null) {
                        check(claimed == session, "wrong session");
                        owners++;
                    }
                    check(lease.finished(), "finish");
                }
            }
            check(owners == 1, "session ownership");
        }
        System.out.println("V3 CastLease: all four single-publish positions");
    }

    private static void gate() {
        // 6^6 traces. Independent oracle records invalidation since the last
        // ticket, not the gate's numeric generation. Probe every prefix.
        int allowed = 0, denied = 0;
        for (int trace = 0; trace < 46656; trace++) {
            PrepareGate gate = new PrepareGate();
            long ticket = gate.ticket();
            boolean invalidated = false, forUnpair = false, origin = true;
            int depth = 0, code = trace;
            for (int i = 0; i < 6; i++, code /= 6) {
                switch (code % 6) {
                    case 0:
                        ticket = gate.ticket();
                        forUnpair = invalidated = false;
                        origin = true;
                        break;
                    case 1:
                        gate.stop(() -> {});
                        invalidated = true;
                        break;
                    case 2:
                        gate.beginUnpair();
                        depth++;
                        invalidated = true;
                        break;
                    case 3:
                        gate.endUnpair();
                        if (depth > 0) depth--;
                        break;
                    case 4:
                        ticket = gate.beginUnpair();
                        depth++;
                        forUnpair = origin = true;
                        invalidated = false;
                        break;
                    case 5:
                        origin = false;
                        break;
                }
                final boolean paired = origin;
                int[] starts = {0};
                String reason = gate.startIfCurrent(ticket, forUnpair, () -> paired, () -> starts[0]++);
                boolean expected = !invalidated && origin && (depth == 0 || forUnpair);
                if (expected) allowed++; else denied++;
                if ((reason == null) != expected || starts[0] != (expected ? 1 : 0)
                        || gate.unpairing() != (depth > 0)) {
                    throw new AssertionError("trace=" + trace + " step=" + i);
                }
            }
        }
        check(allowed > 0 && denied > 0, "no positive/negative control");
        System.out.println("V3 PrepareGate: depth 6, starts=" + allowed + ", rejected=" + denied);
    }

    public static void main(String[] args) {
        lifecycle();
        lease();
        gate();
    }
}
