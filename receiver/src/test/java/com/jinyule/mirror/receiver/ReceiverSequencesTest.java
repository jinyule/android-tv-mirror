package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.testing.Prop;

import org.junit.Test;

public class ReceiverSequencesTest {
    private enum Phone { REQUEST, APPROVE, REJECT, ACK_FAILED, ACK_SENT, LOST, EXIT, DELIVER, WAIT }

    /** 475fe73e、6648edc3、4d2c68a2：一部手机排队接管，电视后来又在投另一台。 */
    private static final class Admission {
        final TakeoverPolicy policy = new TakeoverPolicy();
        final TakeoverPolicy.Request request = new TakeoverPolicy.Request("a", "a", "ip", 0, 120000);
        long now, promptUntil, approvedUntil, deniedUntil, exitUntil;
        boolean pending;
        TakeoverPolicy.Decision session;

        void step(Phone cmd) {
            now += cmd == Phone.WAIT ? 20000000 : 100001;
            boolean visible = now <= promptUntil;
            switch (cmd) {
                case REQUEST:
                    if (pending || session != null) break;
                    TakeoverPolicy.Decision d = policy.decide(request, "b", now);
                    if (now < deniedUntil || now < exitUntil) {
                        assertTrue(d.denied());
                        assertEquals(Protocol.DENY_SCOPE_BUSY, d.denyScope);
                        assertEquals(Math.max(0, (deniedUntil - now + 999) / 1000), d.retryAfterMs);
                    } else if (now < approvedUntil) {
                        assertTrue(d.accepted());
                        session = d;
                        pending = true;
                    } else {
                        assertEquals(Protocol.REASON_NEED_CONFIRM, d.reason);
                        promptUntil = now + 5000000;
                    }
                    break;
                case APPROVE:
                    assertEquals(visible, policy.approve(now));
                    if (visible) approvedUntil = now + 60000000;
                    promptUntil = 0;
                    break;
                case REJECT:
                    assertEquals(visible, policy.deny(now));
                    if (visible) deniedUntil = now + 60000000;
                    promptUntil = 0;
                    break;
                case ACK_FAILED:
                    if (pending) {
                        policy.refund(session.key, now);
                        session = null;
                        pending = false;
                    }
                    break;
                case ACK_SENT:
                    if (pending) policy.settle(session.key);
                    pending = false;
                    break;
                case LOST:
                    if (!pending && session != null) {
                        policy.restoreApproval(session, now);
                        session = null;
                    }
                    break;
                case EXIT:
                    policy.onTvExit(now);
                    if (visible || (pending || session == null) && now < approvedUntil) {
                        deniedUntil = now + 60000000;
                        exitUntil = now + 122000000;
                    }
                    approvedUntil = promptUntil = 0;
                    break;
                case DELIVER:
                    policy.onDenyDelivered(request.key());
                    exitUntil = 0;
                    break;
                default: break;
            }
            assertEquals(now <= promptUntil, policy.promptVisible(now));
        }
    }

    @Test
    public void onlyUnexpiredUnspentApprovalsCanReturn() {
        Prop.stateMachine("takeover", 500, 80, Admission::new, r -> r.pick(Phone.values()), Admission::step);
    }

    private enum Player { START, RECONNECT, FRAME, STALL, RECOVER, STATS, TIMEOUT, EXIT, TICK }

    /** A3、A10、A11、A12、A14：接管保留统计，结束清零，重连不显示首帧过渡。 */
    private static final class Playback {
        final PlayerModel model = new PlayerModel();
        PlayerModel.Phase phase = PlayerModel.Phase.NONE;
        long now, started, ended;
        boolean stalled;
        int stats;

        void step(Player event) {
            now += event == Player.TICK ? 1000 : 100;
            boolean active = phase == PlayerModel.Phase.BEFORE_FIRST_FRAME || phase == PlayerModel.Phase.PLAYING;
            if (event == Player.START || event == Player.RECONNECT) {
                boolean reconnect = event == Player.RECONNECT;
                model.onSessionStarted("phone", reconnect, false, now);
                if (!active) stats = 0;
                phase = reconnect ? PlayerModel.Phase.PLAYING : PlayerModel.Phase.BEFORE_FIRST_FRAME;
                started = now;
                stalled = false;
            } else if (event == Player.FRAME && active) {
                model.onFirstFrame(now);
                phase = PlayerModel.Phase.PLAYING;
            } else if ((event == Player.TIMEOUT || event == Player.EXIT) && active) {
                boolean show = event == Player.TIMEOUT;
                assertEquals(show, model.onSessionEnded(show ? EndReason.timeout(10)
                        : EndReason.tvClose(Protocol.BYE_TV_EXIT), "phone", now));
                stats = 0;
                stalled = false;
                ended = now;
                phase = show ? PlayerModel.Phase.END_CARD : PlayerModel.Phase.NONE;
            } else if (event == Player.STATS && active) {
                model.cycleStats();
                stats = (stats + 1) % 3;
            } else {
                if (phase == PlayerModel.Phase.BEFORE_FIRST_FRAME && now - started >= 15000) {
                    phase = PlayerModel.Phase.PLAYING;
                }
                long gap = event == Player.STALL ? 4000 : event == Player.RECOVER ? 3999 : -1;
                if (phase == PlayerModel.Phase.PLAYING && gap >= 0) stalled = gap >= 4000;
                assertEquals(phase == PlayerModel.Phase.END_CARD && now - ended >= 2000, model.tick(now, gap));
            }
            PlayerModel.Snapshot view = model.snapshot(now, TakeoverPolicy.Prompt.NONE, now * 1000);
            assertEquals(phase, view.phase);
            assertEquals(stats, view.stats.ordinal());
            assertEquals(stalled, view.stalled);
            assertEquals(phase == PlayerModel.Phase.BEFORE_FIRST_FRAME, view.transitionTitle != null);
        }
    }

    @Test
    public void playbackLifecycleAndRemote() {
        Prop.stateMachine("player", 200, 100, Playback::new, r -> r.pick(Player.values()), Playback::step);
    }

    private enum Qr { DROPPED, REJOIN, OTHER, STALE_BYE, BACK, ELAPSE, EXPIRE }

    /** c2ac17f8：连接和码有不同寿命。同 sid 重连不延长显示期，旧连接不能再撤码。 */
    private static final class Pairing {
        final QrPairHubTest.FakeEnv env = new QrPairHubTest.FakeEnv();
        final QrPairHub hub = new QrPairHub(env);
        final Object page = new Object();
        final QrMatrix matrix;
        QrPairHubTest.FakePeer peer = new QrPairHubTest.FakePeer();
        QrPairHubTest.FakePeer stale;
        long deadline;
        String ended;

        Pairing(QrMatrix matrix) {
            this.matrix = matrix;
            hub.onShow(peer, QrPairHubTest.show("sid0000a", "a", "a"), matrix);
            hub.uiResumed(page);
            deadline = env.now + 300000;
        }

        void step(Qr event) {
            switch (event) {
                case DROPPED:
                    if (peer != null) hub.onPeerClosed(peer);
                    stale = peer;
                    peer = null;
                    break;
                case REJOIN:
                    stale = peer;
                    peer = new QrPairHubTest.FakePeer();
                    hub.onShow(peer, QrPairHubTest.show("sid0000a", "a", "a"), matrix);
                    if (ended == null) {
                        assertTrue(peer.last().isShown());
                        assertEquals(deadline - env.now, peer.last().ttlMs);
                        if (stale != null) assertTrue(stale.closed);
                    } else {
                        assertTrue(peer.last().isHidden());
                        assertEquals(ended, peer.last().why);
                    }
                    break;
                case OTHER:
                    if (ended != null) break;
                    QrPairHubTest.FakePeer other = new QrPairHubTest.FakePeer();
                    hub.onShow(other, QrPairHubTest.show("sid0000b", "b", "b"), matrix);
                    assertTrue(other.last().isRefused());
                    break;
                case STALE_BYE:
                    if (stale != null) hub.onBye(stale);
                    break;
                case BACK:
                    hub.uiBack(page);
                    if (ended == null) ended = Protocol.PAIR_QR_WHY_USER;
                    break;
                default:
                    env.advance(event == Qr.EXPIRE ? 300000 : 12345);
                    if (ended == null && env.now >= deadline) ended = Protocol.PAIR_QR_WHY_TTL;
            }
            assertEquals(ended == null, hub.showingCode());
            assertEquals(1, env.launches);
            if (ended == null) {
                assertSame(matrix, hub.view().matrix);
                assertEquals(deadline, hub.view().deadlineMs);
            } else {
                assertNull(hub.view().matrix);
            }
        }
    }

    @Test
    public void pairingOwnerAndDeadline() {
        QrMatrix matrix = QrPairHubTest.matrix();
        Prop.stateMachine("qr", 100, 50, () -> new Pairing(matrix), r -> r.pick(Qr.values()), Pairing::step);
    }
}
