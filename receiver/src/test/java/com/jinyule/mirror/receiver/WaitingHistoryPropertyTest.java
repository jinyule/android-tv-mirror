package com.jinyule.mirror.receiver;

import static android.view.KeyEvent.*;
import static com.jinyule.mirror.receiver.WaitingAwake.KeyResult.*;
import static org.junit.Assert.*;

import com.jinyule.mirror.proto.testing.Prop;
import org.junit.Test;

public class WaitingHistoryPropertyTest {
    // 2d61a923 / a96b2de1 / 159c592c / 7d687bde. Times from the waiting-page contract.
    private enum Event { RESUME, PAUSE, SHOW, CLOSE, PHONE, NETWORK, HOME, OK, TICK, DIM, HOLD, MS }

    @Test public void pairingAndRemoteRespectIdleDeadlines() {
        class Page {
            final WaitingAwake page = new WaitingAwake();
            long now, dimAt, releaseAt;
            boolean visible, overlay;

            void restart() {
                dimAt = now + 600000;
                releaseAt = now + 7200000;
            }

            boolean dark() {
                return visible && !overlay && now >= dimAt;
            }

            void step(Event event) {
                switch (event) {
                    case RESUME:
                        page.onVisible(now);
                        visible = true;
                        restart();
                        break;
                    case PAUSE:
                        page.onHidden();
                        visible = false;
                        break;
                    case SHOW:
                        assertEquals(dark(), page.onQrShown(now));
                        overlay = true;
                        break;
                    case CLOSE:
                        page.onQrHidden(now);
                        if (overlay) restart();
                        overlay = false;
                        break;
                    case PHONE:
                        assertEquals(dark(), page.onPhone(now));
                        if (visible) restart();
                        break;
                    case NETWORK:
                        page.onActivity(now);
                        if (visible && !dark()) restart();
                        break;
                    case HOME:
                        // Home must reach the system even in the middle of a long press.
                        WaitingAwake.KeyResult home = dark() ? HOME_PASS : PASS;
                        assertEquals(home, page.onKey(ACTION_DOWN, KEYCODE_HOME, now));
                        assertEquals(home, page.onKey(ACTION_DOWN, KEYCODE_HOME, now));
                        assertEquals(home, page.onKey(ACTION_UP, KEYCODE_HOME, now));
                        if (visible && !dark()) restart();
                        break;
                    case OK:
                        assertEquals(dark() ? WOKE : PASS, page.onKey(ACTION_DOWN, KEYCODE_ENTER, now));
                        assertEquals(dark() ? SWALLOW : PASS, page.onKey(ACTION_UP, KEYCODE_ENTER, now));
                        if (visible) restart();
                        break;
                    case TICK: now += 59999; break;
                    case DIM: now += 600000; break;
                    case HOLD: now += 7200000; break;
                    case MS: now++; break;
                }
                assertEquals(overlay || (visible && now < releaseAt), page.keepOn(now));
                assertEquals(dark(), page.dimmed(now));
                assertEquals(dark() ? (now - dimAt) / 60000 : 0, page.driftStep(now));
                assertEquals(dark() ? 60000 - (now - dimAt) % 60000 : 0, page.msUntilNextDrift(now));
                assertEquals(!visible ? 0 : overlay ? 600000 : Math.max(0, dimAt - now), page.msUntilDim(now));
                assertEquals(!visible ? 0 : overlay ? 7200000 : Math.max(0, releaseAt - now),
                        page.msUntilRelease(now));
            }
        }
        Prop.stateMachine("waiting page", 300, 100, Page::new, r -> r.pick(Event.values()), Page::step);
    }
}
