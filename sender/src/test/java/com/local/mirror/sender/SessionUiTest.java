package com.local.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.Protocol;
import com.local.mirror.proto.ProtocolFields;

import org.junit.Test;

import java.util.Arrays;

/** §4 状态 → 界面：通知（A29–A32）、结果卡（A25–A27）、结束原因文案（§4、A26）、A13 判定。 */
public class SessionUiTest {
    private static final Target X = Target.of("镜投-客厅", "192.168.1.11", 27183);
    private static final Target Y = Target.of("卧室", "192.168.1.12", 27183);

    private static SessionStatus st(SessionStatus.Phase p, ConnectFailure f, SessionStatus.Switching sw) {
        return new SessionStatus(p, X, 14_000, p == SessionStatus.Phase.RECONNECTING ? 30_000 : 120_000, f, sw,
                Protocol.MODE_LOW_LATENCY, Protocol.FIT_CONTAIN, 1080, SessionStatus.Audio.ON,
                p == SessionStatus.Phase.CONNECTED ? 1_700_000_000_000L : 0, false, null);
    }

    @Test
    public void targetNames() {
        assertEquals("客厅", X.name);
        assertEquals("192.168.1.11", Target.of(null, "192.168.1.11", 27183).name);
        assertEquals("192.168.1.11:5555", Target.of("", "192.168.1.11", 5555).name);
        assertTrue(Target.of(null, "192.168.1.11", 27183).nameIsAddress());
        assertTrue(X.sameAddress(Target.of("别名", "192.168.1.11", 27183)));
        assertFalse(X.sameAddress(Target.of("客厅", "192.168.1.11", 5555)));
    }

    @Test
    public void connectingNotification() {
        SessionUi.Notif n = SessionUi.notification(st(SessionStatus.Phase.CONNECTING, ConnectFailure.RECEIVER_NOT_RUNNING,
                null));
        assertEquals("正在连接 「客厅」", n.title);
        assertTrue(n.text.startsWith("已等 0:14（最多 2:00）"));
        assertTrue(n.text.contains("接收端还没启动"));
        assertEquals(Arrays.asList(SessionUi.NotifAction.CANCEL), n.actions);
        assertEquals("等电视", n.shortCritical);
        assertTrue(n.ticking);
        assertEquals(0, n.chronometerSinceWallMs);
    }

    @Test
    public void waitConfirmAndBusyNotification() {
        SessionUi.Notif n = SessionUi.notification(st(SessionStatus.Phase.WAIT_CONFIRM, ConnectFailure.NEED_CONFIRM, null));
        assertEquals("等 「客厅」 上确认", n.title);
        assertTrue(n.text.startsWith("请在电视上按确认键"));
        assertEquals("等确认", n.shortCritical);
        n = SessionUi.notification(st(SessionStatus.Phase.BUSY, ConnectFailure.BUSY, null));
        assertTrue(n.text.startsWith("电视正在处理另一台手机的请求"));
    }

    @Test
    public void connectedNotificationHasStopAndModeToggle() {
        SessionUi.Notif n = SessionUi.notification(st(SessionStatus.Phase.CONNECTED, null, null));
        assertEquals("正在投屏到 「客厅」", n.title);
        assertEquals("低延迟", n.text);
        assertEquals(Arrays.asList(SessionUi.NotifAction.STOP, SessionUi.NotifAction.MODE), n.actions);
        assertEquals(Protocol.MODE_QUALITY, n.modeTarget);
        assertEquals("切到高画质", SessionUi.actionLabel(SessionUi.NotifAction.MODE, n.modeTarget));
        assertNull("投屏中胶囊显示计时", n.shortCritical);
        assertEquals(1_700_000_000_000L, n.chronometerSinceWallMs);
        assertFalse("计时不用每秒刷新", n.ticking);
        SessionStatus compat = new SessionStatus(SessionStatus.Phase.CONNECTED, X, 0, 0, null, null,
                Protocol.MODE_QUALITY, Protocol.FIT_CONTAIN, 1080, SessionStatus.Audio.NO_PERMISSION, 1, true, null);
        n = SessionUi.notification(compat);
        assertTrue(n.text.contains("兼容播放"));
        assertTrue(n.text.contains("没有声音"));
        assertEquals("切到低延迟", SessionUi.actionLabel(SessionUi.NotifAction.MODE, n.modeTarget));
    }

    @Test
    public void reconnectingNotification() {
        SessionUi.Notif n = SessionUi.notification(st(SessionStatus.Phase.RECONNECTING, null, null));
        assertEquals("和 「客厅」 的连接断了，正在重连", n.title);
        assertEquals("已 14 秒（最多 30 秒）", n.text);
        assertEquals(Arrays.asList(SessionUi.NotifAction.STOP), n.actions);
        assertEquals("重连中", n.shortCritical);
    }

    @Test
    public void switchingNotificationAndHome() {
        SessionStatus.Switching sw = new SessionStatus.Switching(Y, SessionStatus.Phase.WAIT_CONFIRM, 5_000, 120_000,
                ConnectFailure.NEED_CONFIRM, SessionStatus.Old.CASTING);
        SessionStatus s = st(SessionStatus.Phase.CONNECTED, null, sw);
        SessionUi.Notif n = SessionUi.notification(s);
        assertEquals("正在切换到 「卧室」", n.title);
        assertTrue(n.text.startsWith("仍在投 「客厅」"));
        assertEquals(Arrays.asList(SessionUi.NotifAction.CANCEL_SWITCH, SessionUi.NotifAction.STOP), n.actions);
        assertEquals("取消切换", SessionUi.runningPrimaryLabel(s));
        String home = SessionUi.homeStatus(s);
        assertTrue(home.startsWith("正在切换到 「卧室」…（「客厅」 上的画面会继续，直到 「卧室」 接上）"));
        assertTrue(home.contains("请在 「卧室」 上按确认键（已等 0:05"));
        assertEquals("正在投屏到 「客厅」，切换到 「卧室」？", SessionUi.switchQuestion(s, Y));

        // n4：只剩候选 → 没有「取消切换」，主按钮是「停止投屏」
        SessionStatus.Switching gone = new SessionStatus.Switching(Y, SessionStatus.Phase.CONNECTING, 5_000, 120_000,
                null, SessionStatus.Old.GONE);
        SessionStatus g = st(SessionStatus.Phase.RECONNECTING, null, gone);
        assertTrue(g.onlyCandidateLeft());
        assertEquals("停止投屏", SessionUi.runningPrimaryLabel(g));
        assertEquals(Arrays.asList(SessionUi.NotifAction.STOP), SessionUi.notification(g).actions);
        assertTrue(SessionUi.homeStatus(g).startsWith("「客厅」 已经断开，正在等 「卧室」"));
    }

    @Test
    public void localStopHasNoCardAndNoNotification() {
        EndReason r = EndReason.localStop(X, 0, "界面停止");
        assertTrue(r.byLocalUser());
        assertNull(SessionUi.resultCard(r, 1080, 0));
        assertNull(SessionUi.resultNotificationText(r));
    }

    @Test
    public void encoderErrorOffers720p() {
        EndReason r = EndReason.encoderError(X, 0, "MediaCodec 错误");
        SessionUi.Card c = SessionUi.resultCard(r, 1080, 0);
        assertEquals(SessionUi.CardAction.RETRY_720, c.action);
        assertEquals("用 720p 重试", c.actionLabel());
        assertTrue(c.body.contains("可在画面设置里改回"));
        c = SessionUi.resultCard(r, 720, 0);
        assertEquals(SessionUi.CardAction.RETRY, c.action);
        assertEquals("再试一次", c.actionLabel());
        assertNotNull(SessionUi.resultNotificationText(r));
    }

    @Test
    public void deniedCountdown() {
        KeyValues ack = ProtocolFields.putDeny(new KeyValues().put("accepted", 0).put("reason", Protocol.REASON_DENIED),
                Protocol.DENY_SCOPE_BUSY, 20_000);
        EndReason r = EndReason.rejected(Connection.RejectedException.fromAck(ack), X, 1000);
        SessionUi.Card c = SessionUi.resultCard(r, 1080, 1000);
        assertEquals("电视拒绝了这次投屏", c.body);
        assertEquals("约 20 秒内再请求还会被拒；对方停止投屏后可以直接连", c.extra);
        assertEquals("约 15 秒内再请求还会被拒；对方停止投屏后可以直接连", SessionUi.resultCard(r, 1080, 6000).extra);
        assertEquals("不足 1 秒向上取整", 1, r.denyLeftSec(20_500));
        assertNull("倒数到 0 去掉这句", SessionUi.resultCard(r, 1080, 21_000).extra);
    }

    @Test
    public void deniedIdleAndLegacy() {
        KeyValues idle = ProtocolFields.putDeny(new KeyValues().put("reason", Protocol.REASON_DENIED),
                Protocol.DENY_SCOPE_IDLE, 0);
        EndReason r = EndReason.rejected(Connection.RejectedException.fromAck(idle), X, 0);
        assertEquals("电视那边离开了投屏，这次没有接入；需要时再点开始", ConnectFailure.endText(r));
        assertNull("idle 不倒数", SessionUi.resultCard(r, 1080, 0).extra);
        // 老电视：没有字段 → busy + 60 秒
        EndReason legacy = EndReason.rejected(Connection.RejectedException.fromAck(
                new KeyValues().put("reason", Protocol.REASON_DENIED)), X, 0);
        assertEquals(Protocol.DENY_SCOPE_BUSY, legacy.denyScope);
        assertEquals(60, legacy.denyLeftSec(0));
        // 未知 scope → busy
        EndReason unknown = EndReason.rejected(Connection.RejectedException.fromAck(new KeyValues()
                .put("reason", Protocol.REASON_DENIED).put(Protocol.KEY_DENY_SCOPE, "later")), X, 0);
        assertEquals(Protocol.DENY_SCOPE_BUSY, unknown.denyScope);
        // 其他拒绝 → REJECTED
        EndReason other = EndReason.rejected(new Connection.RejectedException("协议版本不一致: 2"), X, 0);
        assertEquals(EndReason.Kind.REJECTED, other.kind);
    }

    @Test
    public void endTexts() {
        assertEquals("「客厅」上结束了投屏", ConnectFailure.endText(EndReason.bye(Protocol.BYE_USER, X, 0)));
        assertEquals(EndReason.Kind.REPLACED, EndReason.bye(Protocol.BYE_REPLACED, X, 0).kind);
        assertEquals("已被另一台手机接管投屏", ConnectFailure.endText(EndReason.bye(Protocol.BYE_REPLACED, X, 0)));
        assertTrue(ConnectFailure.endText(EndReason.bye(Protocol.BYE_TV_EXIT, X, 0)).contains("离开了投屏画面"));
        assertEquals("电视端结束投屏（新原因）", ConnectFailure.endText(EndReason.bye("新原因", X, 0)));
        assertTrue(ConnectFailure.endText(EndReason.of(EndReason.Kind.PROJECTION_STOPPED, X, 0)).contains("锁屏"));
        assertTrue(ConnectFailure.endText(EndReason.timeout(true, X, ConnectFailure.UNREACHABLE, 0))
                .startsWith("等了 2 分钟仍未连上电视。"));
        assertTrue(ConnectFailure.endText(EndReason.timeout(false, X, ConnectFailure.UNREACHABLE, 0))
                .startsWith("断线后重连 30 秒仍未成功。"));
        assertEquals("和「客厅」的连接断了，「卧室」也没有接上",
                ConnectFailure.endText(EndReason.switchFailedOldLost(X, Y, null, 0)));
        assertFalse(EndReason.bye(Protocol.BYE_USER, X, 0).byLocalUser());
    }

    @Test
    public void switchNotices() {
        EndReason denied = EndReason.rejected(new Connection.RejectedException(Protocol.REASON_DENIED), Y, 0);
        assertEquals("卧室 拒绝了，仍在投 客厅", ConnectFailure.switchRejectedText(Y, denied, X));
        assertTrue(ConnectFailure.switchGiveUpText(Y, ConnectFailure.UNREACHABLE, X).startsWith("连不上 卧室（"));
    }

    @Test
    public void primaryLabels() {
        assertEquals("先选一台电视", SessionUi.idlePrimaryLabel(null));
        assertEquals("开始投屏 · 客厅", SessionUi.idlePrimaryLabel(X));
        assertEquals("停止投屏", SessionUi.runningPrimaryLabel(st(SessionStatus.Phase.CONNECTED, null, null)));
    }

    @Test
    public void compatFallbackDetection() {
        KeyValues ack = new KeyValues().put("maxFps", 60).put(Protocol.KEY_PIPELINE, Protocol.PIPELINE_VO);
        // 新电视：CAPS 带 pipeline=codec，之前是 vo → 是退回
        KeyValues caps = new KeyValues().put("maxFps", 30).put(Protocol.KEY_PIPELINE, Protocol.PIPELINE_CODEC);
        assertTrue(Caps.fellBackToCodec(ack, Protocol.PIPELINE_VO, caps, Protocol.MODE_LOW_LATENCY));
        // CAPS 带 pipeline=vo（别的原因发 CAPS，比如降分辨率）→ 不是
        KeyValues capsVo = new KeyValues().put("maxFps", 30).put(Protocol.KEY_PIPELINE, Protocol.PIPELINE_VO);
        assertFalse(Caps.fellBackToCodec(ack, Protocol.PIPELINE_VO, capsVo, Protocol.MODE_LOW_LATENCY));
        // 一开始就是 codec → 不算「改用」
        assertFalse(Caps.fellBackToCodec(ack, Protocol.PIPELINE_CODEC, caps, Protocol.MODE_LOW_LATENCY));
        // 老电视：没有 pipeline，maxFps 从 60 降到 30 → 推断为退回；没降 → 不是
        KeyValues oldAck = new KeyValues().put("maxFps", 60);
        assertTrue(Caps.fellBackToCodec(oldAck, null, new KeyValues().put("maxFps", 30), Protocol.MODE_LOW_LATENCY));
        assertFalse(Caps.fellBackToCodec(oldAck, null, new KeyValues().put("maxFps", 60), Protocol.MODE_LOW_LATENCY));
        assertFalse(Caps.fellBackToCodec(oldAck, null, new KeyValues().put("maxFps", 50), Protocol.MODE_LOW_LATENCY));
    }

    @Test
    public void mmss() {
        assertEquals("0:00", SessionUi.mmss(0));
        assertEquals("0:14", SessionUi.mmss(14_999));
        assertEquals("2:00", SessionUi.mmss(120_000));
    }
}
