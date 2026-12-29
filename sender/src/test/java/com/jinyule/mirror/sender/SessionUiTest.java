package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.ProtocolFields;

import org.junit.Test;

import java.util.Arrays;

/** §4 状态 → 界面（方案 2 影院暗场 IMPL-SPEC §4–§6）：银幕卡、操作坞、提示卡、切换卡、通知（A29–A32）、结果卡（A25–A27）、A13 判定。 */
public class SessionUiTest {
    private static final Target X = Target.of("镜投-示例电视", "192.168.1.11", 27183);
    private static final Target Y = Target.of("备用电视", "192.168.1.12", 27183);

    private static SessionStatus st(SessionStatus.Phase p, ConnectFailure f, SessionStatus.Switching sw) {
        return new SessionStatus(p, X, 14_000, p == SessionStatus.Phase.RECONNECTING ? 30_000 : 120_000, f, sw,
                Protocol.MODE_LOW_LATENCY, Protocol.FIT_CONTAIN, 1080, SessionStatus.Audio.ON,
                p == SessionStatus.Phase.CONNECTED ? 1_700_000_000_000L : 0, false, null);
    }

    @Test
    public void timeoutCopyAndActionsForEveryFailure() {
        assertTimeout(null, Copy.P_END_TIMEOUT_UNREACHABLE_T, Copy.P_HINT_UNREACHABLE,
                Copy.P_SHORT_WAITED, SessionUi.CardAction.EDIT_ADDRESS);
        assertTimeout(ConnectFailure.RECEIVER_NOT_RUNNING, Copy.P_END_TIMEOUT_REFUSED_T,
                Copy.P_HINT_REFUSED, Copy.P_SHORT_REFUSED, null);
        assertTimeout(ConnectFailure.UNREACHABLE, Copy.P_END_TIMEOUT_UNREACHABLE_T,
                Copy.P_HINT_UNREACHABLE, Copy.P_SHORT_UNREACHABLE, SessionUi.CardAction.EDIT_ADDRESS);
        assertTimeout(ConnectFailure.HANDSHAKE, Copy.P_END_TIMEOUT_HANDSHAKE_T,
                Copy.P_HINT_HANDSHAKE, Copy.P_SHORT_HANDSHAKE, null);
        assertTimeout(ConnectFailure.NEED_CONFIRM, Copy.P_END_TIMEOUT_NEED_CONFIRM_T,
                Copy.P_HINT_NEED_CONFIRM, Copy.P_SHORT_NEED_CONFIRM, null);
        assertTimeout(ConnectFailure.BUSY, Copy.P_END_TIMEOUT_BUSY_T,
                Copy.P_HINT_BUSY, Copy.P_SHORT_BUSY, null);
        assertTimeout(ConnectFailure.FIRST_VISIT, CopyTrust.TR_TIMEOUT_T,
                CopyTrust.TR_HINT, CopyTrust.TR_SHORT, SessionUi.CardAction.SCAN);
        assertTimeout(ConnectFailure.FIRST_BUSY, Copy.P_END_TIMEOUT_BUSY_T,
                CopyTrust.TR_HINT_BUSY, Copy.P_SHORT_BUSY, SessionUi.CardAction.SCAN);
        assertTimeout(ConnectFailure.FIRST_SCAN, CopyTrust.TR_SCANONLY_T,
                CopyTrust.TR_HINT_SCAN, CopyTrust.TR_SHORT_SCAN, SessionUi.CardAction.SCAN);
    }

    private static void assertTimeout(ConnectFailure cause, String title, String body, String shortText,
                                      SessionUi.CardAction action) {
        SessionUi.Card card = SessionUi.resultCard(EndReason.timeout(true, X, cause, 0), 1080, 0, 34);
        assertEquals(title, card.title);
        assertEquals(body, card.body);
        assertEquals(shortText, Copy.shortText(cause));
        assertEquals(action, card.firstAction());
        assertEquals(action == null ? 0 : 1, card.buttons.size());
        assertTrue(card.retry);
    }

    @Test
    public void targetNames() {
        assertEquals("示例电视", X.name);
        assertEquals("192.168.1.11", Target.of(null, "192.168.1.11", 27183).name);
        assertEquals("192.168.1.11:5555", Target.of("", "192.168.1.11", 5555).name);
        assertTrue(Target.of(null, "192.168.1.11", 27183).nameIsAddress());
        assertTrue(X.sameAddress(Target.of("别名", "192.168.1.11", 27183)));
        assertFalse(X.sameAddress(Target.of("示例电视", "192.168.1.11", 5555)));
    }

    @Test
    public void connectingNotification() {
        SessionUi.Notif n = SessionUi.notification(st(SessionStatus.Phase.CONNECTING, ConnectFailure.RECEIVER_NOT_RUNNING,
                null));
        assertEquals("正在连接「示例电视」", n.title);
        assertEquals("已等 0:14（最多 2 分钟） · 接收端还在启动", n.text);
        assertEquals(Arrays.asList(SessionUi.NotifAction.CANCEL), n.actions);
        assertEquals("取消", SessionUi.actionLabel(SessionUi.NotifAction.CANCEL, null));
        assertTrue(n.ticking);
        // 检视 PH-m2：10 秒后按已等 / 120 秒的进度
        assertEquals(120, n.progressMax);
        assertEquals(14, n.progress);
        assertFalse(n.progressIndeterminate);
    }

    @Test
    public void waitConfirmAndBusyNotification() {
        SessionUi.Notif n = SessionUi.notification(st(SessionStatus.Phase.WAIT_CONFIRM, ConnectFailure.NEED_CONFIRM, null));
        assertEquals("等「示例电视」上确认", n.title);
        assertEquals("请在电视上按确认键 · 已等 0:14", n.text);
        n = SessionUi.notification(st(SessionStatus.Phase.BUSY, ConnectFailure.BUSY, null));
        assertEquals("电视正在处理另一台手机的请求 · 已等 0:14", n.text);
    }

    @Test
    public void connectedNotificationHasStopAndModeToggle() {
        SessionUi.Notif n = SessionUi.notification(st(SessionStatus.Phase.CONNECTED, null, null));
        assertEquals("正在投屏到「示例电视」", n.title);
        assertEquals("跟手模式", n.text);
        assertEquals(Arrays.asList(SessionUi.NotifAction.STOP, SessionUi.NotifAction.MODE), n.actions);
        assertEquals("切到观影", SessionUi.actionLabel(SessionUi.NotifAction.MODE, n.modeTarget));
        assertEquals("停止投屏", SessionUi.actionLabel(SessionUi.NotifAction.STOP, null));
        assertTrue(n.chronometerSinceWallMs > 0);
        SessionStatus compat = new SessionStatus(SessionStatus.Phase.CONNECTED, X, 0, 0, null, null,
                Protocol.MODE_QUALITY, Protocol.FIT_CONTAIN, 1080, SessionStatus.Audio.NO_PERMISSION, 1, true, null);
        n = SessionUi.notification(compat);
        assertEquals("观影模式 · 兼容播放，最高 30 帧 · 没有声音", n.text);
        assertEquals("切到跟手", SessionUi.actionLabel(SessionUi.NotifAction.MODE, n.modeTarget));
    }

    @Test
    public void reconnectingNotification() {
        SessionUi.Notif n = SessionUi.notification(st(SessionStatus.Phase.RECONNECTING, null, null));
        assertEquals("和「示例电视」的连接断了，正在重连", n.title);
        assertEquals("已 14 秒（最多 30 秒）", n.text);
        assertEquals(Arrays.asList(SessionUi.NotifAction.STOP), n.actions);
    }

    @Test
    public void switchingNotificationCardAndDock() {
        SessionStatus.Switching sw = new SessionStatus.Switching(Y, SessionStatus.Phase.WAIT_CONFIRM, 5_000, 120_000,
                ConnectFailure.NEED_CONFIRM, SessionStatus.Old.CASTING);
        SessionStatus s = st(SessionStatus.Phase.CONNECTED, null, sw);
        SessionUi.Notif n = SessionUi.notification(s);
        assertEquals("正在切换到「备用电视」", n.title);
        assertEquals("仍在投「示例电视」", n.text);
        assertTrue("检视 PH-m1：还在投 X 时通知继续显示投屏时长", n.chronometerSinceWallMs > 0);
        assertEquals(Arrays.asList(SessionUi.NotifAction.CANCEL_SWITCH, SessionUi.NotifAction.STOP), n.actions);
        SessionUi.SwitchCard c = SessionUi.switchCard(s);
        assertEquals("等对方电视确认", c.eyebrow);
        assertEquals("请在「备用电视」上按确认键", c.title);
        assertEquals("「示例电视」上的画面会继续，直到「备用电视」接上", c.sub);
        assertEquals("已等 0:05 · 最多 2:00", c.meta);
        assertEquals("取消切换", c.button);
        assertEquals(SessionUi.SwitchAction.CANCEL_SWITCH, c.action);
        // 投屏中主按钮总是「停止投屏」
        assertEquals("停止投屏", SessionUi.sessionDock(s).label);
        assertEquals(SessionUi.DockVariant.STOP, SessionUi.sessionDock(s).variant);
        SessionUi.Ask a = SessionUi.ask(st(SessionStatus.Phase.CONNECTED, null, null), Y);
        assertEquals("正在投屏到「示例电视」，切换到「备用电视」？", a.title);
        assertEquals("「备用电视」接上之前，「示例电视」上的画面会继续；接上后「示例电视」立即断开。", a.body);
        assertEquals("切换", a.ok);
        a = SessionUi.ask(st(SessionStatus.Phase.CONNECTING, null, null), Y);
        assertEquals("改为投到「备用电视」？", a.title);
        assertEquals("改投", a.ok);

        // 只剩候选（X 重连失败）
        SessionStatus.Switching lost = new SessionStatus.Switching(Y, SessionStatus.Phase.CONNECTING, 5_000, 120_000,
                null, SessionStatus.Old.GONE, false);
        SessionStatus g = st(SessionStatus.Phase.RECONNECTING, null, lost);
        assertEquals(Arrays.asList(SessionUi.NotifAction.STOP), SessionUi.notification(g).actions);
        assertEquals("「示例电视」已断开，正在等「备用电视」", SessionUi.notification(g).text);
        assertEquals("只剩候选时不计时", 0, SessionUi.notification(g).chronometerSinceWallMs);
        c = SessionUi.switchCard(g);
        assertEquals("停止投屏", c.button);
        assertEquals(SessionUi.SwitchAction.STOP, c.action);
        assertEquals("「示例电视」没能重连上，正在等「备用电视」", c.sub);
        SessionUi.Screen scr = SessionUi.sessionScreen(g, 0);
        assertEquals("没能重连上", scr.eyebrow);
        assertEquals("已断开", scr.meta);
        assertNull("只剩候选时没有重连提示卡", SessionUi.explainCard(g, "示例手机"));
        // 检视 PH-M6：X 自己结束（BYE）
        SessionStatus.Switching ended = new SessionStatus.Switching(Y, SessionStatus.Phase.CONNECTING, 5_000, 120_000,
                null, SessionStatus.Old.GONE, true);
        SessionStatus e = st(SessionStatus.Phase.RECONNECTING, null, ended);
        assertEquals("「示例电视」那边结束了投屏，正在等「备用电视」", SessionUi.switchCard(e).sub);
        assertEquals("已结束", SessionUi.sessionScreen(e, 0).eyebrow);
        assertEquals("「示例电视」那边结束了投屏，正在等切换的那台", SessionUi.sessionScreen(e, 0).sub);
    }

    /** 检视 m6：只剩候选时的三处边界（结束原因、改投第三台的确认、选回 X 的通知）。 */
    @Test
    public void onlyCandidateLeftEdgeCases() {
        Target z = Target.of("另一房间", "192.168.1.13", 27183);
        EndReason xLost = EndReason.timeout(false, X, ConnectFailure.UNREACHABLE, 7);
        // 用户点停止：直接用旧电视的原始原因 → 「断线后 30 秒没能重连」
        assertEquals("断线后 30 秒没能重连", SessionUi.resultCard(xLost, 1080, 0).title);
        // 候选自己也失败：按此刻的候选合成，改投过 Z 时指向 Z 而不是已放弃的 Y
        EndReason r = MirrorSession.onlyCandidateFailedReason(xLost, X, z, null);
        assertEquals(EndReason.Kind.SWITCH_FAILED_OLD_LOST, r.kind);
        assertTrue(z.sameAddress(r.other));
        assertEquals(ConnectFailure.UNREACHABLE, r.failure);
        assertEquals("和「示例电视」的连接断了，「另一房间」也没有接上", SessionUi.resultCard(r, 1080, 0).title);
        // 旧电视那边结束的（BYE）照用旧原因；没有旧原因时用候选的
        EndReason bye = EndReason.bye(Protocol.BYE_USER, X, 3);
        assertTrue(bye == MirrorSession.onlyCandidateFailedReason(bye, X, z, null));
        assertTrue(xLost == MirrorSession.onlyCandidateFailedReason(null, X, z, xLost));
        // 旧电视重连超时后，新电视的本机授权保存失败仍要提示用户处理手机存储。
        EndReason save = EndReason.of(EndReason.Kind.TRUST_SAVE_FAILED, z, 8);
        assertEquals(save, MirrorSession.onlyCandidateFailedReason(xLost, X, z, save));

        SessionStatus.Switching lost = new SessionStatus.Switching(Y, SessionStatus.Phase.CONNECTING, 5_000, 120_000,
                null, SessionStatus.Old.GONE, false);
        SessionStatus g = st(SessionStatus.Phase.RECONNECTING, null, lost);
        SessionUi.Ask a = SessionUi.ask(g, z);
        assertEquals("改为切换到「另一房间」？", a.title);
        assertEquals("正在等「备用电视」，确认后放弃它，改连「另一房间」。", a.body);

        SessionStatus.Switching back = new SessionStatus.Switching(X, SessionStatus.Phase.CONNECTING, 1_000, 120_000,
                null, SessionStatus.Old.GONE, false);
        SessionUi.Notif n = SessionUi.notification(st(SessionStatus.Phase.RECONNECTING, null, back));
        assertEquals("正在重新连接「示例电视」", n.title);
        assertEquals("「示例电视」断开了，正在重新连它", n.text);
    }

    /** m7：只剩候选时旧电视的行可点（改选目标），确认后重新连它。 */
    @Test
    public void goneOldRowIsRetargetable() {
        SessionStatus.Switching lost = new SessionStatus.Switching(Y, SessionStatus.Phase.CONNECTING, 5_000, 120_000,
                null, SessionStatus.Old.GONE, false);
        SessionStatus g = st(SessionStatus.Phase.RECONNECTING, null, lost);
        assertEquals(SessionUi.RowRole.CURRENT_GONE, SessionUi.rowRole(true, false, g));
        assertEquals(SessionUi.RowRole.CANDIDATE, SessionUi.rowRole(false, true, g));
        SessionUi.Ask a = SessionUi.ask(g, X);
        assertEquals("改为重新连接「示例电视」？", a.title);
        assertEquals("正在等「备用电视」，确认后放弃它，重新连接「示例电视」。", a.body);
        // 选回 X 之后：候选就是 X
        SessionStatus.Switching back = new SessionStatus.Switching(X, SessionStatus.Phase.CONNECTING, 1_000, 120_000,
                null, SessionStatus.Old.GONE, false);
        SessionStatus b = st(SessionStatus.Phase.RECONNECTING, null, back);
        assertTrue(b.reconnectingGoneOld());
        assertEquals(SessionUi.RowRole.CANDIDATE, SessionUi.rowRole(true, true, b));
        assertEquals("正在重新连接「示例电视」…", SessionUi.switchCard(b).title);
        // 普通投屏中：当前那台不可点
        assertEquals(SessionUi.RowRole.CURRENT, SessionUi.rowRole(true, false, st(SessionStatus.Phase.CONNECTED, null,
                null)));
        assertEquals("正在投", SessionUi.currentTag(st(SessionStatus.Phase.CONNECTED, null, null)));
        assertEquals("正在重连", SessionUi.currentTag(st(SessionStatus.Phase.RECONNECTING, null, null)));
    }

    @Test
    public void localStopHasNoCardAndNoNotification() {
        EndReason r = EndReason.localStop(X, 0, "测试");
        assertTrue(r.byLocalUser());
        assertNull(SessionUi.resultCard(r, 1080, 0));
        assertNull(SessionUi.resultNotification(r));
        assertEquals("已停止投屏", SessionUi.localStopSnack(r));
        assertEquals("已取消投屏", SessionUi.localStopSnack(EndReason.localStop(X, 0, "测试", true)));
    }

    @Test
    public void encoderErrorOffers720p() {
        EndReason r = EndReason.encoderError(X, 0, "boom");
        SessionUi.Card c = SessionUi.resultCard(r, 1080, 0);
        assertEquals(SessionUi.CardAction.RETRY_720, c.firstAction());
        assertEquals("用 720p 重试", c.buttons.get(0).label);
        assertEquals("投屏出错停止了", c.eyebrow);
        assertEquals(SessionUi.CardKind.ERR, c.kind);
        assertEquals("技术信息：boom", c.code);
        c = SessionUi.resultCard(r, 720, 0);
        assertEquals(SessionUi.CardAction.RETRY, c.firstAction());
        assertEquals("再试一次", c.buttons.get(0).label);
        assertEquals(new String[] {"投屏已结束", "手机画面编码出错，投屏已停止"}[1], SessionUi.resultNotification(r)[1]);
    }

    @Test
    public void deniedCountdown() {
        KeyValues ack = ProtocolFields.putDeny(new KeyValues().put("reason", Protocol.REASON_DENIED),
                Protocol.DENY_SCOPE_BUSY, 20_000);
        EndReason r = EndReason.rejected(Connection.RejectedException.fromAck(ack), X, 1000);
        SessionUi.Card c = SessionUi.resultCard(r, 1080, 1000);
        assertEquals("电视拒绝了这次投屏", c.title);
        assertEquals("电视那边没有同意这次投屏。", c.body);
        assertEquals("约 20 秒内再请求还会被拒；对方停止投屏后可以直接连。", c.extra);
        assertEquals("约 15 秒内再请求还会被拒；对方停止投屏后可以直接连。", SessionUi.resultCard(r, 1080, 6000).extra);
        assertNull("倒数到 0 去掉这句", SessionUi.resultCard(r, 1080, 21_000).extra);
    }

    @Test
    public void deniedIdleAndLegacy() {
        KeyValues idle = ProtocolFields.putDeny(new KeyValues().put("reason", Protocol.REASON_DENIED),
                Protocol.DENY_SCOPE_IDLE, 0);
        EndReason r = EndReason.rejected(Connection.RejectedException.fromAck(idle), X, 0);
        SessionUi.Card c = SessionUi.resultCard(r, 1080, 0);
        assertEquals("电视那边离开了投屏", c.title);
        assertEquals("没有接入", c.eyebrow);
        assertNull("idle 不倒数", c.extra);
        // 老电视：没有字段 → busy + 60 秒
        EndReason legacy = EndReason.rejected(Connection.RejectedException.fromAck(
                new KeyValues().put("reason", Protocol.REASON_DENIED)), X, 0);
        assertEquals(Protocol.DENY_SCOPE_BUSY, legacy.denyScope);
        assertEquals(60, legacy.denyLeftSec(0));
        // 未知 scope → busy
        EndReason unknown = EndReason.rejected(Connection.RejectedException.fromAck(new KeyValues()
                .put("reason", Protocol.REASON_DENIED).put(Protocol.KEY_DENY_SCOPE, "later")), X, 0);
        assertEquals(Protocol.DENY_SCOPE_BUSY, unknown.denyScope);
        // 版本不一致（电视端写的是「协议版本不支持: N」）
        EndReason ver = EndReason.rejected(new Connection.RejectedException("协议版本不支持: 3"), X, 0);
        assertEquals(EndReason.Kind.REJECTED, ver.kind);
        c = SessionUi.resultCard(ver, 1080, 0);
        assertEquals("电视端的镜投版本和手机不一样", c.title);
        assertEquals("电视拒绝了连接（协议版本不支持：3）。请把手机和电视上的镜投更新到同一版本。", c.body);
        assertEquals(SessionUi.CardTone.FAIL, c.tone);
    }

    @Test
    public void endCards() {
        SessionUi.Card c = SessionUi.resultCard(EndReason.bye(Protocol.BYE_USER, X, 0), 1080, 0);
        assertEquals("上次投屏已结束", c.eyebrow);
        assertEquals("电视端已结束投屏", c.title);
        assertTrue(c.body.startsWith("有人在电视上按了「返回」"));
        assertEquals("技术信息：电视发来 BYE reason=user", c.code);
        assertTrue(SessionUi.resultCard(EndReason.bye(Protocol.BYE_TV_EXIT, X, 0), 1080, 0).body
                .startsWith("电视离开了投屏画面"));
        c = SessionUi.resultCard(EndReason.bye(Protocol.BYE_REPLACED, X, 0), 1080, 0);
        assertEquals("已被另一台手机接管投屏", c.title);
        assertEquals(SessionUi.CardAction.START, c.firstAction());
        assertEquals("再次投屏（需要电视确认）", c.buttons.get(0).label);
        // 锁屏 / 在状态栏停止共享（检视 PH-M7）
        c = SessionUi.resultCard(EndReason.projectionStopped(X, 0, true), 1080, 0);
        assertEquals("锁屏后，系统停止了投屏", c.title);
        assertEquals("锁屏后停止了", c.eyebrow);
        c = SessionUi.resultCard(EndReason.projectionStopped(X, 0, false), 1080, 0);
        assertEquals("屏幕共享被停止了", c.title);
        // 超时：按分类给标题，连不上时可改地址；可重试 → 主按钮「重新连接」
        c = SessionUi.resultCard(EndReason.timeout(true, X, ConnectFailure.UNREACHABLE, 0), 1080, 0);
        assertEquals("等了 2 分钟仍连不上电视", c.title);
        assertEquals("刚才没连上", c.eyebrow);
        assertEquals(SessionUi.CardAction.EDIT_ADDRESS, c.firstAction());
        assertTrue(c.retry);
        c = SessionUi.resultCard(EndReason.timeout(true, X, ConnectFailure.RECEIVER_NOT_RUNNING, 0), 1080, 0);
        assertEquals("等了 2 分钟，接收端还没启动", c.title);
        assertTrue(c.buttons.isEmpty());
        c = SessionUi.resultCard(EndReason.timeout(false, X, ConnectFailure.UNREACHABLE, 0), 1080, 0);
        assertEquals("断线后 30 秒没能重连", c.title);
        assertEquals("和「示例电视」的连接断了，「备用电视」也没有接上",
                SessionUi.resultCard(EndReason.switchFailedOldLost(X, Y, null, 0), 1080, 0).title);
        c = SessionUi.resultCard(EndReason.of(EndReason.Kind.AUTH_CANCELLED, X, 0), 1080, 0);
        assertEquals("没有开始投屏", c.title);
        assertEquals(SessionUi.CardTone.NONE, c.tone);
        String[] notification = SessionUi.resultNotification(EndReason.bye(Protocol.BYE_USER, X, 0));
        assertEquals("投屏已结束", notification[0]);
        assertEquals("电视「示例电视」结束了投屏", notification[1]);
        assertEquals("电视「示例电视」离开了投屏画面",
                SessionUi.resultNotification(EndReason.bye(Protocol.BYE_TV_EXIT, X, 0))[1]);
        assertFalse(EndReason.bye(Protocol.BYE_USER, X, 0).byLocalUser());
    }

    @Test
    public void switchNotices() {
        EndReason denied = EndReason.rejected(new Connection.RejectedException(Protocol.REASON_DENIED), Y, 0);
        assertEquals("「备用电视」拒绝了，仍在投「示例电视」", ConnectFailure.switchRejectedText(Y, denied, X));
        assertEquals("连不上「备用电视」（连不上），仍在投「示例电视」",
                ConnectFailure.switchGiveUpText(Y, ConnectFailure.UNREACHABLE, X));
        assertEquals("连不上「备用电视」（没人确认），仍在投「示例电视」",
                ConnectFailure.switchGiveUpText(Y, ConnectFailure.NEED_CONFIRM, X));
        assertEquals(4000, SessionUi.snackDurationMs(MirrorSession.Notice.Kind.FAIL));
        assertEquals(3000, SessionUi.snackDurationMs(MirrorSession.Notice.Kind.INFO));
    }

    @Test
    public void homeScreenAndDock() {
        SessionUi.Home h = new SessionUi.Home();
        h.searching = true;
        SessionUi.Screen s = SessionUi.homeScreen(h);
        assertEquals("寻找电视", s.eyebrow);
        assertTrue(s.sweep);
        SessionUi.Dock d = SessionUi.homeDock(h);
        assertEquals(SessionUi.DockVariant.DISABLED, d.variant);
        assertEquals("正在找电视…", d.pre);
        h.searching = false;
        h.searchedOnce = true;
        assertEquals("没有找到电视", SessionUi.homeScreen(h).eyebrow);
        assertEquals("最快的办法：扫电视上的码", SessionUi.homeScreen(h).foot);
        assertEquals("先选一台电视", SessionUi.homeDock(h).pre);
        h.foundCount = 2;
        assertEquals("投到哪台电视？", SessionUi.homeScreen(h).title);
        // 检视 PH-M5：没有网络
        h.noNetwork = true;
        assertEquals("没有连接网络", SessionUi.homeScreen(h).eyebrow);
        assertEquals("先连上网络", SessionUi.homeDock(h).pre);
        h.selected = X;
        assertEquals("有选中的电视时主按钮照常可点", SessionUi.DockAction.START, SessionUi.homeDock(h).action);
        h.noNetwork = false;
        h.selectedFound = true;
        s = SessionUi.homeScreen(h);
        assertEquals("在线 · 就绪", s.eyebrow);
        assertEquals(SessionUi.Tone.AMBER, s.tone);
        assertEquals("示例电视", s.title);
        assertEquals("192.168.1.11", s.sub);
        assertEquals("跟手", s.chips.get(0).text);
        assertEquals("1080p", s.chips.get(1).text);
        assertEquals("完整显示", s.chips.get(2).text);
        d = SessionUi.homeDock(h);
        assertEquals("开始投屏", d.label);
        assertEquals("示例电视", d.name);
        assertEquals("点开始后，系统会询问是否允许录屏", d.pre);
        h.selectedFound = false;
        assertEquals("没找到 · 可能没开机或不在同一网络", SessionUi.homeScreen(h).eyebrow);
        h.searchedOnce = false;
        assertEquals("上次使用", SessionUi.homeScreen(h).eyebrow);
        // 失败结果卡在时：眉题红色、主按钮「重新连接 · 示例电视」
        h.card = SessionUi.resultCard(EndReason.timeout(true, X, ConnectFailure.UNREACHABLE, 0), 1080, 0);
        s = SessionUi.homeScreen(h);
        assertEquals("刚才没连上", s.eyebrow);
        assertEquals(SessionUi.Glow.FAIL, s.glow);
        assertEquals("重新连接", SessionUi.homeDock(h).label);
        h.auth = true;
        assertEquals("等待系统授权", SessionUi.homeScreen(h).eyebrow);
        assertEquals(SessionUi.DockVariant.BUSY, SessionUi.homeDock(h).variant);
    }

    @Test
    public void sessionScreens() {
        SessionUi.Screen s = SessionUi.sessionScreen(st(SessionStatus.Phase.CONNECTING, null, null), 0);
        assertEquals("正在连接", s.eyebrow);
        assertEquals("已等 0:14", s.meta);
        assertEquals("正在连接…", s.sub);
        assertEquals(SessionUi.Progress.DETERMINATE, s.progress);
        s = SessionUi.sessionScreen(st(SessionStatus.Phase.CONNECTING, ConnectFailure.RECEIVER_NOT_RUNNING, null), 0);
        assertEquals("电视已开机，接收端还在启动", s.sub);
        assertEquals(SessionUi.Step.DONE, s.steps[0]);
        assertEquals(SessionUi.Step.DOING, s.steps[1]);
        s = SessionUi.sessionScreen(st(SessionStatus.Phase.WAIT_CONFIRM, ConnectFailure.NEED_CONFIRM, null), 0);
        assertEquals("请在电视上\n按「确认」键", s.title);
        assertEquals("已等 0:14 · 最多 2:00", s.meta);
        assertEquals(SessionUi.Remote.CONFIRM, s.remote);
        assertEquals("等确认", s.stepLabels[2]);
        SessionUi.Card e = SessionUi.explainCard(st(SessionStatus.Phase.WAIT_CONFIRM, ConnectFailure.NEED_CONFIRM, null),
                "示例手机");
        assertTrue(e.body.endsWith("电视上显示的是你的手机名「示例手机」。"));
        assertEquals("最多等 2 分钟 · 不想等了随时可以取消",
                SessionUi.sessionDock(st(SessionStatus.Phase.WAIT_CONFIRM, ConnectFailure.NEED_CONFIRM, null)).pre);
        assertEquals(SessionUi.DockAction.CANCEL,
                SessionUi.sessionDock(st(SessionStatus.Phase.CONNECTING, null, null)).action);

        SessionStatus c = st(SessionStatus.Phase.CONNECTED, null, null);
        s = SessionUi.sessionScreen(c, 1_700_000_000_000L + 743_000);
        assertEquals("正在投屏", s.eyebrow);
        assertEquals("已投 12:23", s.meta);
        assertEquals("跟手模式 · 画面和声音", s.sub);
        assertEquals(SessionUi.Glow.CAST, s.glow);
        assertEquals("60 帧", s.chips.get(1).text);
        assertEquals("已投 1:02:03", SessionUi.castingMeta(1, 1 + 3_723_000));

        s = SessionUi.sessionScreen(st(SessionStatus.Phase.RECONNECTING, null, null), 0);
        assertEquals("信号中断", s.eyebrow);
        assertEquals("14 / 30 秒", s.meta);
        assertEquals(SessionUi.Glow.FAIL, s.glow);
        assertEquals("还没连上电视，继续重试",
                SessionUi.explainCard(st(SessionStatus.Phase.RECONNECTING, null, null), null).title);
    }

    @Test
    public void infoRowsAndRowMeta() {
        SessionStatus noPerm = new SessionStatus(SessionStatus.Phase.CONNECTED, X, 0, 0, null, null,
                Protocol.MODE_QUALITY, Protocol.FIT_CONTAIN, 1080, SessionStatus.Audio.NO_PERMISSION, 1, true, null);
        java.util.List<SessionUi.InfoRow> rows = SessionUi.infoRows(noPerm, false);
        assertEquals(2, rows.size());
        assertEquals("没有声音 · 没有录音权限", rows.get(0).text);
        assertEquals("去开启", rows.get(0).link);
        assertEquals("电视改用了兼容播放，这次最高 30 帧", rows.get(1).text);
        SessionStatus failed = new SessionStatus(SessionStatus.Phase.CONNECTED, X, 0, 0, null, null,
                Protocol.MODE_QUALITY, Protocol.FIT_CONTAIN, 1080, SessionStatus.Audio.JOIN_FAILED, 1, false, null);
        assertEquals("这次没能接上声音，下次投屏起会有声音", SessionUi.infoRows(failed, false).get(0).text);
        assertEquals(SessionUi.RowKind.OK,
                SessionUi.infoRows(st(SessionStatus.Phase.CONNECTED, null, null), true).get(0).kind);
        assertTrue(SessionUi.infoRows(st(SessionStatus.Phase.CONNECTED, null, null), false).isEmpty());

        TvList.Item found = new TvList.Item(X, null, true, true);
        TvList.Item hist = new TvList.Item(X, null, true, false);
        TvList.Item manual = new TvList.Item(Target.of(null, "10.0.0.2", 27183), null, true, false);
        assertEquals("在线", SessionUi.rowMeta(found, true, true).text);
        assertTrue(SessionUi.rowMeta(found, false, true).online);
        assertEquals("正在找…", SessionUi.rowMeta(hist, true, false).text);
        assertEquals("最近使用", SessionUi.rowMeta(hist, false, false).text);
        assertEquals("没找到", SessionUi.rowMeta(hist, false, true).text);
        assertEquals("手动添加", SessionUi.rowMeta(manual, false, true).text);
        assertEquals("1080p · 放大铺满 · 不裁黑边", SessionUi.settingsSummary(1080, Protocol.FIT_COVER, false));
        assertEquals("网络良好", SessionUi.netRating(20));
        assertEquals("网络一般", SessionUi.netRating(80));
        assertEquals("网络较差", SessionUi.netRating(200));
        assertEquals("「一二三四五六七…」", SessionUi.shortName(Target.of("一二三四五六七八九", "1.1.1.1", 27183)));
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
    @Test
    public void pictureDetailsFormatsDimensionsAndCropMarker() {
        assertEquals("416×1072（已裁黑边） · 60 帧", SessionUi.pictureDetails("416x1072 (已裁黑边)", 60));
        assertEquals("480×1072 · 60 帧", SessionUi.pictureDetails("480x1072", 60));
    }

    /** 联动 R3-3：会话认定断开的那台（列表右侧「已断开」）副文不再显示「在线」，当前会话状态优先于上次发现结果。 */
    @Test
    public void lostCurrentTvRowIsNotOnline() {
        TvList.Item found = new TvList.Item(Target.of("假电视X", "192.168.1.20", 27183), null, true, true);
        SessionUi.RowMeta normal = SessionUi.rowMeta(found, false, true);
        assertEquals(Copy.P_DEV_ONLINE, normal.text);
        assertTrue(normal.online);
        SessionUi.RowMeta lost = SessionUi.rowMeta(found, false, true, true);
        assertFalse(lost.online);
        assertNull(lost.text);
        assertNull("搜索中也不写「正在找…」", SessionUi.rowMeta(found, true, true, true).text);
        TvList.Item manual = new TvList.Item(Target.of(null, "192.168.1.20", 5555), null, true, true);
        assertEquals(Copy.P_DEV_MANUAL, SessionUi.rowMeta(manual, false, true, true).text);
    }

    /** 第 53 节：提醒「网络有点慢」的时候，连接详情不能还写「网络良好」。 */
    @Test
    public void detailsSaySlowWhenTheTipDoes() {
        MirrorSession.Stats fine = new MirrorSession.Stats("1920x1080", 60, 18_000_000, 18e6, 5, 5, false, 0, false);
        MirrorSession.Stats slow = new MirrorSession.Stats("1920x1080", 60, 4_000_000, 4e6, 5, 5, false, 0, true);
        assertTrue(SessionUi.detailsSummary(fine, 1080).contains(Copy.P_NET_GOOD));
        assertTrue(SessionUi.detailsSummary(slow, 1080).contains(Copy.P_NET_POOR));
    }
}
