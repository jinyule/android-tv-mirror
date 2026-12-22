package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.receiver.PlayerModel.Dot;
import com.jinyule.mirror.receiver.PlayerModel.Phase;
import com.jinyule.mirror.receiver.PlayerModel.Snapshot;
import com.jinyule.mirror.receiver.PlayerModel.StatsLevel;
import com.jinyule.mirror.receiver.PlayerModel.StripKind;
import org.junit.Test;

/** 播放页状态（BEHAVIOR-SPEC §4、A1 / A3 / A4 / A7–A14；文案按 IMPL-SPEC §6.11 / 检视意见）。时间单位毫秒。 */
public class PlayerModelTest {
    private static Snapshot snap(PlayerModel m, long now) {
        return m.snapshot(now, TakeoverPolicy.Prompt.NONE, now * 1000L);
    }

    /** 先按 250 ms 节拍推进一次（状态迁移在 tick 里，REVIEW-unreviewed-1 m4），再取快照。 */
    private static Snapshot tickSnap(PlayerModel m, long now) {
        m.tick(now, 0);
        return snap(m, now);
    }

    private static PlayerModel playing(long now) {
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("手机A", false, false, now);
        m.onFirstFrame(now);
        return m;
    }

    private static StripKind stripKind(Snapshot s) {
        return s.strip == null ? null : s.strip.kind;
    }

    /** A11：首帧前显示过渡页，5 秒后换副文；首帧后进入播放并显示按键提示条 5 秒（A10）。 */
    @Test
    public void transitionThenKeyHint() {
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("手机A", false, false, 0);
        assertEquals(Phase.BEFORE_FIRST_FRAME, m.phase());
        Snapshot s = snap(m, 100);
        assertEquals("正在接收「手机A」的画面…", s.transitionTitle.text());
        assertEquals("名字单独交给界面截断", "手机A", s.transitionTitle.name);
        assertEquals("马上就好", s.transitionSub);
        assertNull("过渡页期间不显示按键提示条", s.strip);
        assertEquals("还在等画面，手机可能正在准备", snap(m, 5000).transitionSub);
        m.onFirstFrame(6000);
        assertEquals(Phase.PLAYING, m.phase());
        s = snap(m, 6000);
        assertNull(s.transitionTitle);
        assertNull("检视 m1：过渡页淡出（300 ms）期间不出按键提示条", s.strip);
        s = snap(m, 6300);
        assertEquals(StripKind.KEY_HINT, stripKind(s));
        assertTrue(s.strip.keys);
        assertEquals("正在投屏 · 手机A", s.stripTitle());
        assertNotNull("淡出结束后完整显示 5 秒", snap(m, 11299).strip);
        assertNull("5 秒后收起", snap(m, 11300).strip);
        m.onFirstFrame(12000);
        assertNull("首帧只算一次", snap(m, 12000).strip);
    }

    /** A11 兜底：15 秒还没有首帧回调就收起过渡页，按普通播放处理。 */
    @Test
    public void firstFrameGiveUpAfter15s() {
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("手机A", false, false, 0);
        assertFalse(m.tick(14999, 100));
        assertTrue(m.beforeFirstFrame());
        m.tick(15000, 100);
        assertFalse(m.beforeFirstFrame());
        assertTrue(m.gaveUpFirstFrame());
        assertNull(snap(m, 15000).transitionTitle);
        assertEquals("过渡页收起（淡出 300 ms）后照样显示按键提示条", StripKind.KEY_HINT, stripKind(snap(m, 15300)));
        m.onFirstFrame(16000);
        assertNull("之后首帧来了不再弹第二次", snap(m, 21000).strip);
    }

    /**
     * A10 / A11：同一台手机断线重连成新会话：不显示整页过渡、不弹按键提示条，字幕条「连接已恢复」；
     * 1 秒没首帧在说明条位显示「正在恢复画面…」（检视 TV-M1：两者可以同时在）。
     */
    @Test
    public void reconnectSkipsTransition() {
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("手机A", true, false, 0);
        assertEquals(Phase.PLAYING, m.phase());
        Snapshot s = snap(m, 500);
        assertNull(s.transitionTitle);
        assertEquals("连接已恢复", s.stripTitle());
        assertNull(s.restoring);
        s = snap(m, 1000);
        assertEquals("连接已恢复", s.stripTitle());
        assertNotNull(s.restoring);
        assertNull("只有一行，没有标题", s.restoring.title);
        assertEquals("正在恢复画面…", s.restoring.subText());
        assertEquals(Dot.MUTE, s.restoring.dot);
        m.onFirstFrame(1500);
        s = snap(m, 1500);
        assertNull(s.restoring);
        assertEquals("断线重连不弹按键提示条", StripKind.RECOVERED, stripKind(s));
        assertNull(snap(m, 2000).strip);
        assertFalse("重连时按键不受首帧前限制", m.keyState(false).beforeFirstFrame);
    }

    /** A12：约 4 秒没消息显示断流提示和倒数（N = 10 − 已断秒数，最小 1）；恢复后显示「连接已恢复」2 秒。首帧前不显示。 */
    @Test
    public void stallAndRecover() {
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("手机A", false, false, 0);
        m.tick(4500, 4500);
        assertFalse("首帧前不显示断流", m.stalled());
        m.onFirstFrame(5000);
        m.tick(5300, 3999);
        assertFalse(m.stalled());
        assertEquals(StripKind.KEY_HINT, stripKind(snap(m, 5300)));
        m.tick(5400, 4000);
        assertTrue(m.stalled());
        Snapshot s = snap(m, 5400);
        assertTrue(s.stalled);
        assertEquals("断流提示顶掉按键提示条", StripKind.STALL, stripKind(s));
        assertEquals(Dot.RED, s.strip.dot);
        assertEquals("手机连接中断，正在等待恢复…", s.stripTitle());
        assertEquals("还有 6 秒回到等待页", s.strip.subText());
        assertTrue(m.keyState(false).stalled);
        m.tick(7000, 6500);
        assertEquals("还有 4 秒回到等待页", snap(m, 7000).strip.subText());
        m.tick(7100, 9900);
        assertEquals("最小 1", "还有 1 秒回到等待页", snap(m, 7100).strip.subText());
        m.tick(7300, 100);
        assertFalse(m.stalled());
        assertEquals("连接已恢复", snap(m, 7300).stripTitle());
        assertNull(snap(m, 9300).strip);
    }

    /** §3.2.2 note：断流提示占着字幕条时，其他短提示进说明条，不顶掉断流提示；恢复后说明条照常到时。 */
    @Test
    public void stallKeepsStripOthersGoToNote() {
        PlayerModel m = playing(0);
        m.tick(10000, 4000);
        m.modeBlocked(10100);
        Snapshot s = snap(m, 10100);
        assertEquals(StripKind.STALL, stripKind(s));
        assertEquals("手机连接中断，暂时不能切换模式", s.noteTitle());
        m.tick(10200, 100);
        s = snap(m, 10200);
        assertEquals("连接已恢复", s.stripTitle());
        assertEquals("手机连接中断，暂时不能切换模式", s.noteTitle());
        assertNull(snap(m, 12600).note);
        // 恢复后同一类提示再来走字幕条，不在两处重复
        m.requestMode(Protocol.MODE_LOW_LATENCY, 13000);
        s = snap(m, 13000);
        assertEquals(StripKind.MODE, stripKind(s));
        assertNull(s.note);
    }

    /** A9：「正在切换到…」→「已切换到…」；3 秒没确认「没换成 / 仍是…」；连按目标反过来；模式分段。 */
    @Test
    public void modeIndicator() {
        PlayerModel m = playing(0);
        String t = m.requestMode(Protocol.MODE_LOW_LATENCY, 100);
        assertEquals(Protocol.MODE_QUALITY, t);
        Snapshot s = snap(m, 100);
        assertEquals("正在切换到观影模式…", s.stripTitle());
        assertEquals("等手机确认", s.strip.subText());
        assertEquals(Dot.HOLLOW, s.strip.dot);
        assertEquals("分段：当前实心", Protocol.MODE_LOW_LATENCY, s.strip.segOn);
        assertEquals("分段：目标虚框", Protocol.MODE_QUALITY, s.strip.segPending);
        assertEquals("连按：目标反过来", Protocol.MODE_LOW_LATENCY, m.requestMode(Protocol.MODE_LOW_LATENCY, 500));
        m.onModeConfirmed(Protocol.MODE_LOW_LATENCY, 800);
        s = snap(m, 800);
        assertEquals("已切换到跟手模式", s.stripTitle());
        assertEquals("延迟优先，画面偶尔不够细", s.strip.subText());
        assertEquals(Dot.AMBER, s.strip.dot);
        assertEquals(Protocol.MODE_LOW_LATENCY, s.strip.segOn);
        assertNull(s.strip.segPending);
        assertNull(snap(m, 3300).strip);

        m.requestMode(Protocol.MODE_LOW_LATENCY, 10000);
        m.tick(12999, 0);
        assertEquals(Dot.HOLLOW, snap(m, 12999).strip.dot);
        m.tick(13000, 0);
        s = snap(m, 13000);
        assertEquals("手机没有回应，没换成", s.stripTitle());
        assertEquals("仍是跟手模式", s.strip.subText());
        assertEquals(Dot.MUTE, s.strip.dot);
        assertNull(snap(m, 15500).strip);
        assertEquals("超时后再按从当前模式算", Protocol.MODE_QUALITY, m.requestMode(Protocol.MODE_LOW_LATENCY, 16000));

        m.onModeConfirmed(Protocol.MODE_QUALITY, 30000);
        s = snap(m, 30000);
        assertEquals("手机主动切：直接显示已切换", "已切换到观影模式", s.stripTitle());
        assertEquals("画质优先，声音和画面对齐，延迟稍高", s.strip.subText());
    }

    /** A8：左右立即出面板（等确认虚线）；连按从目标项继续；以手机确认的为准，实线 2.5 秒；3 秒超时用字幕条报。 */
    @Test
    public void fitPanel() {
        PlayerModel m = playing(0);
        assertEquals(Protocol.FIT_COVER, m.requestFit(true, Protocol.FIT_CONTAIN, 0));
        Snapshot s = snap(m, 0);
        assertTrue(s.fill);
        assertTrue(s.fillPending);
        assertEquals(Protocol.FIT_COVER, s.fillFit);
        assertNull("面板出来时收起字幕条上的按键提示条", s.strip);
        assertEquals("从目标项继续往下切", Protocol.FIT_STRETCH, m.requestFit(true, Protocol.FIT_CONTAIN, 500));
        assertEquals(Protocol.FIT_COVER, m.requestFit(false, Protocol.FIT_CONTAIN, 600));
        m.onFitConfirmed(Protocol.FIT_STRETCH, 900);
        s = snap(m, 900);
        assertTrue(s.fill);
        assertFalse(s.fillPending);
        assertEquals("和目标不一致时以手机确认的为准", Protocol.FIT_STRETCH, s.fillFit);
        assertNull("面板本身就是提示，不再出字幕条", s.strip);
        assertFalse(snap(m, 3400).fill);
        m.requestFit(false, Protocol.FIT_CONTAIN, 5000);
        m.tick(8000, 0);
        s = snap(m, 8000);
        assertFalse(s.fill);
        assertEquals("手机没有回应，没换成", s.stripTitle());
        assertEquals("画面填充仍是「完整显示」", s.strip.subText());
        m.fitBlocked(9000);
        assertEquals("手机连接中断，暂时不能切换画面填充", snap(m, 9000).stripTitle());
        assertEquals(Protocol.FIT_STRETCH, PlayerModel.nextFit(Protocol.FIT_CONTAIN, false));
        assertEquals("未知取值按完整显示算", Protocol.FIT_COVER, PlayerModel.nextFit("unknown", true));
    }

    /** 检视 TV-m1：断流时收起填充面板（等确认计时照走）。 */
    @Test
    public void stallHidesFillPanel() {
        PlayerModel m = playing(0);
        m.requestFit(true, Protocol.FIT_CONTAIN, 1000);
        assertTrue(snap(m, 1000).fill);
        m.tick(1500, 4000);
        assertFalse(snap(m, 1500).fill);
    }

    /** A3：关 → 简要 → 详细 → 关；换手机接管保持档位；会话结束归零。 */
    @Test
    public void statsLevels() {
        PlayerModel m = playing(0);
        assertEquals(StatsLevel.OFF, m.stats());
        m.cycleStats();
        assertEquals(StatsLevel.BRIEF, m.stats());
        m.cycleStats();
        assertEquals(StatsLevel.DETAIL, m.stats());
        m.onSessionStarted("手机B", false, false, 1000);
        assertEquals("换手机接管时档位保持", StatsLevel.DETAIL, m.stats());
        assertEquals("接管的新会话也有首帧前阶段", "正在接收「手机B」的画面…", snap(m, 1000).transitionTitle.text());
        assertEquals("过渡页里也能看播放详情（A11）", StatsLevel.DETAIL, snap(m, 1000).stats);
        m.cycleStats();
        assertEquals(StatsLevel.OFF, m.stats());
        m.cycleStats();
        m.closeStats();
        assertEquals(StatsLevel.OFF, m.stats());
        m.cycleStats();
        m.onSessionEnded(EndReason.peerBye("user"), "手机B", 2000);
        assertEquals("会话结束时归零", StatsLevel.OFF, m.stats());
    }

    /** A4：下键再显示 5 秒，已在显示时重新计时；后来的提示顶掉它。 */
    @Test
    public void keyHintAgain() {
        PlayerModel m = playing(0);
        m.showKeyHint(4000);
        assertEquals(StripKind.KEY_HINT, stripKind(snap(m, 8999)));
        assertNull(snap(m, 9000).strip);
        m.showKeyHint(10000);
        m.onFallback(11000);
        assertEquals("后来的顶掉先来的", StripKind.FALLBACK, stripKind(snap(m, 11000)));
        assertEquals("被顶掉的不再回来", StripKind.FALLBACK, stripKind(snap(m, 14000)));
        assertNull(snap(m, 16000).strip);
    }

    /** m6：手机名为空时按键提示条标题只写「正在投屏」（检视 TV-M2）。 */
    @Test
    public void keyHintWithoutName() {
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("", false, false, 0);
        m.onFirstFrame(0);
        assertEquals("正在投屏", snap(m, 300).stripTitle());
    }

    /** A14：结束卡约 2 秒，人话原因 + 手机名；到点回等待页；tv_exit 不显示。 */
    @Test
    public void endCard() {
        PlayerModel m = playing(0);
        assertTrue(m.onSessionEnded(EndReason.peerBye(Protocol.BYE_PROJECTION_STOPPED), "手机A", 1000));
        assertTrue(m.endCard());
        Snapshot s = snap(m, 1000);
        assertEquals("手机锁屏或停止了屏幕共享", s.endReason);
        assertEquals("手机A", s.endName);
        assertNull("结束卡上不叠别的", s.strip);
        assertTrue(m.keyState(true).endCard);
        assertFalse("结束卡时提示不参与按键判定", m.keyState(true).takeoverPrompt);
        assertFalse(m.tick(2999, -1));
        assertTrue(m.tick(3000, -1));

        PlayerModel exit = playing(0);
        assertFalse(exit.onSessionEnded(EndReason.tvClose(Protocol.BYE_TV_EXIT), "手机A", 1000));
        assertFalse(exit.endCard());
    }

    /** A11：首帧前 10 秒没数据结束，结束卡写「没有收到手机的画面」（检视 TV-m11）；首帧后断开照旧。 */
    @Test
    public void noPictureReason() {
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("手机A", false, false, 0);
        m.onSessionEnded(EndReason.timeout(10), "手机A", 10000);
        assertEquals("没有收到手机的画面", snap(m, 10000).endReason);
        PlayerModel p = playing(0);
        p.onSessionEnded(EndReason.timeout(10), "手机A", 10000);
        assertEquals("和手机的连接断了", snap(p, 10000).endReason);
    }

    /** A14：电视按返回时先进结束卡；之后到来的结束通知不覆盖原因。 */
    @Test
    public void endCardKeepsFirstReason() {
        PlayerModel m = playing(0);
        m.onSessionEnded(EndReason.tvClose(Protocol.BYE_USER), "手机A", 100);
        m.onSessionEnded(EndReason.connectionError("x"), "手机A", 200);
        assertEquals("你在电视上结束了投屏", snap(m, 200).endReason);
    }

    /** A14 M4：结束卡期间来了新会话，立即撤卡，直接进过渡页（显示新手机名字）。 */
    @Test
    public void newSessionCancelsEndCard() {
        PlayerModel m = playing(0);
        m.onSessionEnded(EndReason.peerBye("user"), "手机A", 1000);
        m.onSessionStarted("手机B", false, false, 1500);
        assertFalse(m.endCard());
        assertFalse("到点也不会回等待页", m.tick(3000, 0));
        assertEquals("正在接收「手机B」的画面…", snap(m, 3000).transitionTitle.text());
        assertEquals("结束后从「关」开始", StatsLevel.OFF, m.stats());
    }

    /** n5：结束卡期间离开播放页，结束卡作废。 */
    @Test
    public void cancelEndCard() {
        PlayerModel m = playing(0);
        m.onSessionEnded(EndReason.peerBye("user"), "手机A", 0);
        m.cancelEndCard();
        assertFalse(m.endCard());
        assertEquals(Phase.NONE, m.phase());
    }

    /** A13：退回兼容播放提示 5 秒（信息图标），同一会话只提示一次；新会话重新计。 */
    @Test
    public void fallbackHintOncePerSession() {
        PlayerModel m = playing(0);
        m.onFallback(1000);
        Snapshot s = snap(m, 1000);
        assertEquals("已换成兼容播放方式，画面最高 30 帧", s.stripTitle());
        assertEquals("高帧率播放出了问题，投屏没有中断", s.strip.subText());
        assertEquals(Dot.INFO, s.strip.dot);
        assertNull(snap(m, 6000).strip);
        m.onFallback(7000);
        assertNull("同一会话只提示一次", snap(m, 7000).strip);
        m.onSessionStarted("手机B", false, true, 8000);
        m.onFallback(9000);
        assertEquals(StripKind.FALLBACK, stripKind(snap(m, 9000)));
    }

    /**
     * A28 c：中途接上声音（电视真的出声的那一刻）提示 4 秒（dev-verify-5-user A3：原 2 秒 3 米外没注意到）；
     * 用加大版样式（{@link PlayerModel.Dot#AUDIO}）；不可见期间发生、回来已过 4 秒的不补（检视 M3）。
     */
    @Test
    public void audioJoined() {
        assertEquals(4000, PlayerModel.AUDIO_JOINED_MS);
        PlayerModel m = playing(0);
        m.onAudioJoined(1000, 1000);
        assertEquals("已接上手机的声音", snap(m, 4999).stripTitle());
        assertEquals("加大版：喇叭图标", PlayerModel.Dot.AUDIO, snap(m, 1000).strip.dot);
        assertNull(snap(m, 5000).strip);
        // 播放页被屏保盖着时接上的：回来时还在 4 秒内，只显示剩下的时间
        m.onAudioJoined(10000, 13000);
        assertEquals("已接上手机的声音", snap(m, 13000).stripTitle());
        assertNull(snap(m, 14000).strip);
        // 回来时已过 4 秒：不补
        m.onAudioJoined(20000, 24000);
        assertNull(snap(m, 24000).strip);
    }

    /** A5：允许 / 拒绝换手机后的字幕条。 */
    @Test
    public void takeoverResultStrips() {
        PlayerModel m = playing(0);
        m.onTakeoverAllowed("手机B", 1000);
        Snapshot s = snap(m, 1000);
        assertEquals("已允许，正在等「手机B」连上…", s.stripTitle());
        assertEquals(Dot.HOLLOW, s.strip.dot);
        m.onTakeoverDenied("手机C", 2000);
        s = snap(m, 2000);
        assertEquals("已拒绝「手机C」", s.stripTitle());
        assertEquals("继续投「手机A」；1 分钟内它再来也会被拒绝", s.strip.subText());
        assertEquals("名字单独截断", "手机A", s.strip.sub.name);
        assertNull(snap(m, 4500).strip);
    }

    /** A6 / A7：提示显示已请求 m:ss；8 秒倒计时线按秒收；8 秒后缩到角落；A5 的那句 2 秒。 */
    @Test
    public void promptSnapshot() {
        assertEquals("倒计时格数和令牌一致", TvTokens.Motion.COUNTDOWN_STEPS, PlayerModel.PROMPT_COUNTDOWN_STEPS);
        PlayerModel m = playing(0);
        long shownUs = 10000000L;
        TakeoverPolicy.Prompt p = new TakeoverPolicy.Prompt(true, "手机B", 1000000L, -1, shownUs, 1);
        Snapshot s = m.snapshot(10000, p, shownUs);
        assertTrue(s.prompt);
        assertFalse(s.promptCompact);
        assertEquals("手机B", s.promptName);
        assertEquals("手机A", s.currentName);
        assertEquals("0:09", s.promptElapsed);
        assertEquals(8, s.promptCountdown);
        assertEquals(7, m.snapshot(11000, p, shownUs + 1000000L).promptCountdown);
        assertEquals(1, m.snapshot(17999, p, shownUs + 7999000L).promptCountdown);
        assertFalse(s.promptBlocked);
        s = m.snapshot(18000, p, shownUs + 8000000L);
        assertTrue(s.promptCompact);
        assertEquals("0:17", s.promptElapsed);
        m.promptBlocked(18000);
        assertTrue(m.snapshot(19999, p, shownUs).promptBlocked);
        assertFalse(m.snapshot(20000, p, shownUs).promptBlocked);
        assertTrue(m.keyState(true).takeoverPrompt);
        assertEquals("1:05", PlayerModel.formatElapsed(65000));
        assertEquals("0:00", PlayerModel.formatElapsed(-10));
    }

    /** 检视 TV-m1：换手机长条出现时收起按键提示条和填充面板；填充结果用字幕条报（手机改的带「手机上改的」）。 */
    @Test
    public void promptBarHidesKeyHintAndFill() {
        PlayerModel m = playing(0);
        long shownUs = 1000000L;
        TakeoverPolicy.Prompt p = new TakeoverPolicy.Prompt(true, "手机B", shownUs, -1, shownUs, 1);
        assertEquals(StripKind.KEY_HINT, stripKind(snap(m, 500)));
        assertNull("长条在时按键提示条收起", m.snapshot(1000, p, 1000000L).strip);
        m.tick(1000, 0, p, 1000000L);
        assertNull("长条收起后也不再回来", tickSnap(m, 2000).strip);
        m.requestFit(true, Protocol.FIT_CONTAIN, 2000);
        assertFalse("长条在时不出填充面板", m.snapshot(2000, p, 2000000L).fill);
        m.onFitConfirmed(Protocol.FIT_COVER, 2500);
        Snapshot s = m.snapshot(2500, p, 2500000L);
        assertFalse(s.fill);
        assertEquals("画面填充：放大铺满", s.stripTitle());
        assertNull("遥控器改的没有副文", s.strip.sub);
        m.onFitConfirmed(Protocol.FIT_STRETCH, 4000);
        s = m.snapshot(4000, p, 4000000L);
        assertEquals("画面填充：拉伸铺满", s.stripTitle());
        assertEquals("手机上改的", s.strip.subText());
        s = snap(m, 4100);
        assertTrue("长条不在时用面板", s.fill);
        assertNull(s.strip);
    }

    /** 播放页重建时接上已出过首帧的会话：直接是播放状态，不再弹按键提示条。 */
    @Test
    public void attachToRunningSession() {
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("手机A", false, true, 0);
        assertEquals(Phase.PLAYING, m.phase());
        assertNull(snap(m, 0).strip);
        assertNull(snap(m, 0).transitionTitle);
    }

    /** m4（检视）：断线重连成的新会话一直没有首帧，「正在恢复画面…」也按 15 秒兜底收起。 */
    @Test
    public void reconnectWithoutFirstFrameGivesUp() {
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("手机A", true, false, 0);
        m.tick(14999, 100);
        assertNotNull(snap(m, 14999).restoring);
        assertFalse(m.gaveUpFirstFrame());
        m.tick(15000, 100);
        assertTrue(m.gaveUpFirstFrame());
        assertNull(snap(m, 15000).restoring);
        m.tick(60000, 100);
        assertNull("60 秒后不再显示", m.snapshot(60000, TakeoverPolicy.Prompt.NONE, 60000000L).restoring);
        assertNull("重连不弹按键提示条", snap(m, 60000).strip);
    }

    /** m6：手机没带名字时过渡页写「手机」，结束卡省掉名字。 */
    @Test
    public void emptyPhoneName() {
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("", false, false, 0);
        assertEquals("正在接收手机的画面…", snap(m, 0).transitionTitle.text());
        m.onSessionEnded(EndReason.peerBye("user"), "", 100);
        assertEquals("", snap(m, 100).endName);
    }

    private static Snapshot snapPrompt(PlayerModel m, long now) {
        // 换手机长条刚出现（整条显示）
        return m.snapshot(now, new TakeoverPolicy.Prompt(true, "手机B", now * 1000L, -1, now * 1000L, 1), now * 1000L);
    }

    /** 检视 M1：手机主动改填充只出面板，不把字幕条上还有效的兼容播放提示顶掉。 */
    @Test
    public void fitConfirmKeepsFallbackStrip() {
        PlayerModel m = playing(0);
        m.onFallback(1000);
        m.onFitConfirmed(Protocol.FIT_COVER, 1500);
        Snapshot s = snap(m, 1500);
        assertTrue(s.fill);
        assertEquals(StripKind.FALLBACK, stripKind(s));
        assertEquals(StripKind.FALLBACK, stripKind(snap(m, 4500)));
        assertFalse("面板 2.5 秒后收起", snap(m, 4500).fill);
    }

    /** 检视 M1：断流时收到 VIEW——面板收起，确认改成说明条文字；比它早的备注让位，恢复后回到面板。 */
    @Test
    public void fitConfirmDuringStallGoesToNote() {
        PlayerModel m = playing(0);
        m.tick(5000, 4000);
        assertTrue(m.stalled());
        m.onAudioJoined(5100, 5100);
        assertEquals(StripKind.AUDIO, snap(m, 5100).note.kind);
        m.onFitConfirmed(Protocol.FIT_COVER, 5200);
        Snapshot s = snap(m, 5200);
        assertEquals("断流条仍在", StripKind.STALL, stripKind(s));
        assertFalse(s.fill);
        assertEquals(StripKind.FIT, s.note.kind);
        assertEquals("画面填充：放大铺满", s.noteTitle());
        assertEquals("手机上改的", s.note.subText());
        m.tick(5300, 0);
        s = snap(m, 5300);
        assertTrue("恢复后回到面板", s.fill);
        assertEquals("备注位回到还没到期的声音提示", StripKind.AUDIO, s.note == null ? null : s.note.kind);
    }

    /** 检视 M1 / TV-m1：长条在时确认改用字幕条；比它晚的提示照样顶掉它；长条走后剩余时间回到面板。 */
    @Test
    public void fitConfirmUnderPromptUsesStrip() {
        PlayerModel m = playing(0);
        m.onFallback(500);
        m.onFitConfirmed(Protocol.FIT_STRETCH, 1000);
        Snapshot s = snapPrompt(m, 1000);
        assertFalse(s.fill);
        assertEquals(StripKind.FIT, stripKind(s));
        assertEquals("画面填充：拉伸铺满", s.stripTitle());
        s = snap(m, 1200);
        assertTrue("长条收起后回到面板", s.fill);
        assertEquals("字幕条上的兼容提示还在", StripKind.FALLBACK, stripKind(s));
        m.onModeConfirmed(Protocol.MODE_QUALITY, 1300);
        assertEquals("比填充确认晚的模式提示顶掉它", StripKind.MODE, stripKind(snapPrompt(m, 1300)));
    }

    /** 检视 m5：等确认期间又按回当前模式，分段里那一项画成等确认，不画成已选。 */
    @Test
    public void modeSegmentWhenTogglingBack() {
        PlayerModel m = playing(0);
        assertEquals(Protocol.MODE_QUALITY, m.requestMode(Protocol.MODE_LOW_LATENCY, 1000));
        PlayerModel.Strip st = snap(m, 1000).strip;
        assertTrue(st.seg);
        assertEquals(Protocol.MODE_LOW_LATENCY, st.segOn);
        assertEquals(Protocol.MODE_QUALITY, st.segPending);
        assertEquals(Protocol.MODE_LOW_LATENCY, m.requestMode(Protocol.MODE_LOW_LATENCY, 1500));
        st = snap(m, 1500).strip;
        assertTrue(st.seg);
        assertNull("同一项既是当前又是目标：不画实心", st.segOn);
        assertEquals(Protocol.MODE_LOW_LATENCY, st.segPending);
        m.onModeConfirmed(Protocol.MODE_LOW_LATENCY, 2000);
        st = snap(m, 2000).strip;
        assertEquals(Protocol.MODE_LOW_LATENCY, st.segOn);
        assertNull(st.segPending);
    }

    /** 检视 M4：换了会话（接管）详情立即按新会话重填，不等 1 秒节拍。 */
    @Test
    public void statsRefreshFollowsSession() {
        Object a = new Object();
        Object b = new Object();
        StatsLevel d = StatsLevel.DETAIL;
        assertFalse(PlayerOverlays.statsDue(d, d, a, a, 1500, 1000));
        assertTrue("换了会话", PlayerOverlays.statsDue(d, d, b, a, 1500, 1000));
        assertTrue("换了档位", PlayerOverlays.statsDue(StatsLevel.BRIEF, d, a, a, 1500, 1000));
        assertTrue("满 1 秒", PlayerOverlays.statsDue(d, d, a, a, 2000, 1000));
    }

    /** 检视 M2：接管后档位保留，但模型按新会话重新开始（过渡页写新手机名）。 */
    @Test
    public void takeoverKeepsStatsLevelWithNewName() {
        PlayerModel m = playing(0);
        m.cycleStats();
        m.cycleStats();
        m.onSessionStarted("手机B", false, false, 1000);
        Snapshot s = snap(m, 1000);
        assertEquals(StatsLevel.DETAIL, s.stats);
        assertEquals("正在接收「手机B」的画面…", s.transitionTitle.text());
    }

    /** IMPL-SPEC §12 T50：手机 BYE vd_lost（虚拟屏模式的后台投屏服务停止）→ 结束卡写对应原因。 */
    @Test
    public void vdLostEndCard() {
        PlayerModel m = playing(0);
        assertTrue(m.onSessionEnded(EndReason.peerBye(Protocol.BYE_VD_LOST), "手机A", 1000));
        Snapshot s = snap(m, 1000);
        assertEquals("手机的后台投屏服务停止了", s.endReason);
        assertEquals("手机A", s.endName);
    }

    /**
     * dev-verify-3 问题 9（T22 vs T11）：首帧前就退回兼容播放时，过渡页期间不消耗 5 秒计时，
     * 首帧到达且过渡页淡出（300 ms）后完整播放 5 秒兼容提示（T22），首帧自动按键提示条（T11）顺延到它之后播 5 秒。
     */
    @Test
    public void fallbackBeforeFirstFrameNotOverwrittenByKeyHint() {
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("手机A", false, false, 0);
        m.onFallback(4000);
        assertNull("过渡页期间尚未开始显示兼容提示", snap(m, 4000).strip);
        assertNull(snap(m, 4400).strip);
        m.onFirstFrame(4500);
        assertNull("过渡页淡出 300 ms 期间不出字幕条", snap(m, 4799).strip);
        Snapshot s = snap(m, 4800);
        assertEquals("淡出结束后优先显示兼容提示 T22", StripKind.FALLBACK, stripKind(s));
        assertEquals("已换成兼容播放方式，画面最高 30 帧", s.stripTitle());
        assertEquals("完整显示满 5 秒", StripKind.FALLBACK, stripKind(snap(m, 9799)));
        // 兼容提示结束后，按键提示条顺延播出 5 秒
        s = tickSnap(m, 9800);
        assertEquals("兼容提示播完后顺延播按键提示条 T11", StripKind.KEY_HINT, stripKind(s));
        assertEquals("正在投屏 · 手机A", s.stripTitle());
        assertEquals(StripKind.KEY_HINT, stripKind(snap(m, 14799)));
        assertNull("顺延的按键提示条 5 秒后收起", snap(m, 14800).strip);
    }

    /** 首帧前退回兼容播放，过渡页淡出后 T22 播 2300–7300，顺延的 T11 在等字幕条。 */
    private static PlayerModel deferredKeyHint() {
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("手机A", false, false, 0);
        m.onFallback(1000);
        m.onFirstFrame(2000);
        assertEquals(StripKind.FALLBACK, stripKind(tickSnap(m, 2300)));
        return m;
    }

    /** 顺延的 T11 在 at 这一拍上了字幕条，完整播 5 秒，之后整次投屏不再自动播。 */
    private static void assertKeyHintPlaysOnceFrom(PlayerModel m, long at) {
        assertNotEquals("字幕条空出来之前不播", StripKind.KEY_HINT, stripKind(tickSnap(m, at - 250)));
        Snapshot s = tickSnap(m, at);
        assertEquals("字幕条空出来后补播 T11", StripKind.KEY_HINT, stripKind(s));
        assertEquals("正在投屏 · 手机A", s.stripTitle());
        assertEquals("完整 5 秒", StripKind.KEY_HINT, stripKind(tickSnap(m, at + PlayerModel.KEY_HINT_MS - 1)));
        assertNull(tickSnap(m, at + PlayerModel.KEY_HINT_MS).strip);
        assertNull("只播一次", tickSnap(m, at + 20000).strip);
    }

    /** REVIEW-unreviewed-1 m4：T22 期间来了模式提示（手机端切模式），顺延的 T11 不取消，模式提示到时后补播。 */
    @Test
    public void deferredKeyHintWaitsOutModeIndicator() {
        PlayerModel m = deferredKeyHint();
        m.onModeConfirmed(Protocol.MODE_QUALITY, 3000);
        assertEquals(StripKind.MODE, stripKind(tickSnap(m, 3000)));
        assertKeyHintPlaysOnceFrom(m, 3000 + PlayerModel.INDICATOR_MS);
    }

    /** REVIEW-unreviewed-1 m4：T22 期间接上了手机的声音（A28 c），T11 等「已接上手机的声音」播完。 */
    @Test
    public void deferredKeyHintWaitsOutAudioJoined() {
        PlayerModel m = deferredKeyHint();
        m.onAudioJoined(4000, 4000);
        assertEquals(StripKind.AUDIO, stripKind(tickSnap(m, 4000)));
        assertKeyHintPlaysOnceFrom(m, 4000 + PlayerModel.AUDIO_JOINED_MS);
    }

    /** REVIEW-unreviewed-1 m4：T22 期间断流，T11 等断流结束、「连接已恢复」播完再上，断流期间也不进说明条。 */
    @Test
    public void deferredKeyHintWaitsOutStall() {
        PlayerModel m = deferredKeyHint();
        m.tick(3000, 0);
        m.tick(7000, PlayerModel.STALL_AFTER_MS);
        Snapshot s = snap(m, 7000);
        assertEquals(StripKind.STALL, stripKind(s));
        assertNull(s.note);
        m.tick(9000, PlayerModel.STALL_AFTER_MS + 2000);
        s = snap(m, 9000);
        assertEquals("T22 早就到时，断流还在也不播", StripKind.STALL, stripKind(s));
        assertNull(s.note);
        assertEquals("恢复了先报「连接已恢复」", StripKind.RECOVERED, stripKind(tickSnap(m, 10000)));
        assertKeyHintPlaysOnceFrom(m, 10000 + PlayerModel.RECOVERED_MS);
    }

    /** REVIEW-unreviewed-1 m4：T22 期间出现换手机长条，T11 等长条缩成角卡后再播（TV-m1 不和长条叠在一起）。 */
    @Test
    public void deferredKeyHintWaitsOutPromptBar() {
        PlayerModel m = deferredKeyHint();
        TakeoverPolicy.Prompt p = new TakeoverPolicy.Prompt(true, "手机B", 3_000_000L, -1, 3_000_000L, 1);
        for (long t = 3000; t < 11000; t += 250) {
            m.tick(t, 0, p, t * 1000L);
            assertNotEquals("长条整条显示期间不播", StripKind.KEY_HINT, stripKind(m.snapshot(t, p, t * 1000L)));
        }
        m.tick(11000, 0, p, 11_000_000L);
        Snapshot s = m.snapshot(11000, p, 11_000_000L);
        assertTrue("长条缩成角卡", s.promptCompact);
        assertEquals(StripKind.KEY_HINT, stripKind(s));
    }

    /** REVIEW-unreviewed-1 m4：手机端改了填充（面板显示到 8500，比 T22 晚结束），T11 等面板收起。 */
    @Test
    public void deferredKeyHintWaitsOutFillPanel() {
        PlayerModel m = deferredKeyHint();
        m.onFitConfirmed(Protocol.FIT_COVER, 6000);
        assertTrue(tickSnap(m, 6000).fill);
        Snapshot s = tickSnap(m, 7300);
        assertTrue("T22 到时了，面板还在", s.fill);
        assertNull(s.strip);
        assertKeyHintPlaysOnceFrom(m, 6000 + PlayerModel.INDICATOR_MS);
    }

    /** REVIEW-unreviewed-1 m4：几种打断接连出现也只是继续往后推，最后仍播一次。 */
    @Test
    public void deferredKeyHintSurvivesChainedInterruptions() {
        PlayerModel m = deferredKeyHint();
        m.onModeConfirmed(Protocol.MODE_LOW_LATENCY, 3000);
        m.tick(3000, 0);
        m.tick(5000, PlayerModel.STALL_AFTER_MS);
        assertEquals(StripKind.STALL, stripKind(snap(m, 5000)));
        m.tick(6000, 0);
        m.onAudioJoined(6500, 6500);
        assertEquals(StripKind.AUDIO, stripKind(tickSnap(m, 6500)));
        assertKeyHintPlaysOnceFrom(m, 6500 + PlayerModel.AUDIO_JOINED_MS);
    }

    /** dev-verify-3 问题 9：T22 期间用户按下键（A4）立即显示按键提示条，算已经看过，之后不再补播。 */
    @Test
    public void deferredKeyHintDroppedAfterManualKey() {
        PlayerModel manual = deferredKeyHint();
        manual.showKeyHint(3000);
        assertEquals("手动下键立即生效", StripKind.KEY_HINT, stripKind(tickSnap(manual, 3000)));
        assertNull("5 秒后结束，不再顺延", tickSnap(manual, 8000).strip);
        assertNull(tickSnap(manual, 20000).strip);
    }

    /**
     * REVIEW-unreviewed-1 m4（协调者定）：顺延期间按了遥控器上任意键（确认、菜单、左右、上、下、返回、信息），
     * 说明用户已经在用遥控器，T11 不再补播；音量等不归播放页的键不算。
     */
    @Test
    public void deferredKeyHintDroppedAfterAnyRemoteKey() {
        for (PlayerKeys.Key k : PlayerKeys.Key.values()) {
            if (k == PlayerKeys.Key.OTHER) continue;
            PlayerModel m = deferredKeyHint();
            m.onRemoteKey(k);
            for (long t = 2500; t <= 30000; t += 250) {
                assertNotEquals(k + " 之后不补播", StripKind.KEY_HINT, stripKind(tickSnap(m, t)));
            }
        }
        // 遥控器切模式：按键先作废顺延，模式提示播完后也不补播
        PlayerModel mode = deferredKeyHint();
        mode.onRemoteKey(PlayerKeys.Key.CONFIRM);
        mode.requestMode(Protocol.MODE_LOW_LATENCY, 3000);
        mode.onModeConfirmed(Protocol.MODE_QUALITY, 3200);
        assertEquals(StripKind.MODE, stripKind(tickSnap(mode, 3200)));
        assertNull(tickSnap(mode, 3200 + PlayerModel.INDICATOR_MS).strip);
        assertNull(tickSnap(mode, 20000).strip);
        // 断流后才按的键（顺延已经推到断流之后）同样作废
        PlayerModel stall = deferredKeyHint();
        stall.tick(7000, PlayerModel.STALL_AFTER_MS);
        stall.onRemoteKey(PlayerKeys.Key.LEFT);
        stall.fitBlocked(7000);
        stall.tick(9000, 0);
        assertNull(tickSnap(stall, 9000 + PlayerModel.RECOVERED_MS + 3000).strip);
    }

    /** 不归播放页的键（音量等）不算用户在用遥控器，T11 照常补播。 */
    @Test
    public void deferredKeyHintKeptAfterOtherKey() {
        PlayerModel m = deferredKeyHint();
        m.onRemoteKey(PlayerKeys.Key.OTHER);
        assertKeyHintPlaysOnceFrom(m, 7300);
    }

    /** 顺延以外按键不影响首帧自动按键提示条：过渡页上按上键开统计，首帧后照常播 T11。 */
    @Test
    public void remoteKeyBeforeFirstFrameKeepsNormalKeyHint() {
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("手机A", false, false, 0);
        m.onRemoteKey(PlayerKeys.Key.UP);
        m.cycleStats();
        m.onFirstFrame(1000);
        assertEquals(StripKind.KEY_HINT, stripKind(tickSnap(m, 1300)));
    }

    /** 顺延期间会话结束、换成新会话：旧会话的顺延作废，不带到新会话上。 */
    @Test
    public void deferredKeyHintClearedWithSession() {
        PlayerModel m = deferredKeyHint();
        m.onSessionStarted("手机B", false, true, 4000);
        assertNull(tickSnap(m, 8000).strip);
    }

    /** dev-verify-3 问题 9：首帧前退回兼容播放 + 15 秒无首帧兜底，同样先播满 5 秒 T22 再顺延 T11。 */
    @Test
    public void fallbackBeforeFirstFrameGiveUpAfter15s() {
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("手机A", false, false, 0);
        m.onFallback(2000);
        m.tick(15000, 100);
        assertEquals(Phase.PLAYING, m.phase());
        assertEquals(StripKind.FALLBACK, stripKind(snap(m, 15300)));
        assertEquals(StripKind.KEY_HINT, stripKind(tickSnap(m, 20300)));
        assertNull(tickSnap(m, 25300).strip);
    }

    /** dev-verify-3 问题 8（T35）：详细统计面板遮挡过渡页眉题时向下避让，在剩余竖向空间里重新居中且不压底栏。 */
    @Test
    public void transitionAvoidsDetailStats() {
        // 典型 T35：1080 高舞台，过渡内容块 245 高（默认 top=417），详细统计底边 496，底部按键顶边 956，间距 24
        int dy = PlayerOverlays.transitionAvoidOffset(1080, 245, 496, 956, 24);
        int top = (1080 - 245) / 2 + dy;
        int bottom = top + 245;
        assertTrue("避开详细统计 + 间距", top >= 496 + 24);
        assertTrue("不压底部按键说明 + 间距", bottom <= 956 - 24);
        // 上下留白近似相等（在 [520, 932] 内居中）
        assertTrue("剩余空间内居中", Math.abs((top - 520) - (932 - bottom)) <= 1);
        // 不遮挡时不偏移
        assertEquals(0, PlayerOverlays.transitionAvoidOffset(1080, 245, 380, 956, 24));
        // REVIEW-unreviewed-1 n4：放不下时优先不压底部按键说明，上沿和详细统计重叠
        int tightDy = PlayerOverlays.transitionAvoidOffset(1080, 500, 496, 956, 24);
        int tightTop = (1080 - 500) / 2 + tightDy;
        assertEquals("底边贴按键说明顶边 − 间距", 956 - 24, tightTop + 500);
        assertTrue("上沿和详细统计重叠", tightTop < 496 + 24);
        // 内容块高到居中时就压着底栏：只会向下避让，不往上挪
        assertEquals(0, PlayerOverlays.transitionAvoidOffset(1080, 1000, 496, 956, 24));
        assertEquals(0, PlayerOverlays.transitionAvoidOffset(1080, 245, 0, 956, 24));
    }

    /**
     * dev-verify-5-user A3 复看（用户决定）：T38 加大版在底部叠放里水平居中，离底 72 不变；
     * 普通字幕条仍左对齐 96；叠放顺序、间距不变，所以和长条、填充面板、其他字幕条上下错开不重叠。
     */
    @Test
    public void largeAudioStripCenteredInBottomStack() {
        // 顺序同 OverlayLayer：长条、A5 一句说明、填充面板、字幕条、说明条、正在恢复画面
        int[] w = {-1, -1, -1, 480, -1, -1};
        int[] h = {0, 0, 0, 104, 0, 0};
        boolean[] c = {true, false, true, true, false, false};
        int[] p = new int[12];
        PlayerOverlays.OverlayLayer.stackBottom(1920, 1080, w, h, c, p);
        assertEquals("水平居中", (1920 - 480) / 2, p[6]);
        assertEquals("离底 72", 1080 - 72 - 104, p[7]);

        // 普通字幕条（不居中）仍在左下
        c[3] = false;
        PlayerOverlays.OverlayLayer.stackBottom(1920, 1080, w, h, c, p);
        assertEquals(96, p[6]);
        assertEquals(1080 - 72 - 104, p[7]);

        // 断流时：断流条在字幕条位（左），T38 在说明条位（居中），排在断流条上方 24，上下不重叠
        int[] w2 = {-1, -1, -1, 900, 480, -1};
        int[] h2 = {0, 0, 0, 110, 104, 0};
        boolean[] c2 = {true, false, true, false, true, false};
        PlayerOverlays.OverlayLayer.stackBottom(1920, 1080, w2, h2, c2, p);
        assertEquals("断流条左对齐", 96, p[6]);
        assertEquals("T38 说明条居中", (1920 - 480) / 2, p[8]);
        assertEquals("说明条底边 = 断流条顶边 − 24", p[7] - 24, p[9] + 104);

        // 换手机长条在时：T38 排在长条上方 24，都居中
        int[] w3 = {1300, -1, -1, 480, -1, -1};
        int[] h3 = {200, 0, 0, 104, 0, 0};
        boolean[] c3 = {true, false, true, true, false, false};
        PlayerOverlays.OverlayLayer.stackBottom(1920, 1080, w3, h3, c3, p);
        assertEquals((1920 - 1300) / 2, p[0]);
        assertEquals(1080 - 72 - 200, p[1]);
        assertEquals((1920 - 480) / 2, p[6]);
        assertEquals("长条顶边 − 24", p[1] - 24, p[7] + 104);
    }
}
