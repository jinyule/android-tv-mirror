package com.local.mirror.receiver;

import static org.junit.Assert.*;

import com.local.mirror.proto.Protocol;
import com.local.mirror.receiver.PlayerModel.Phase;
import com.local.mirror.receiver.PlayerModel.Snapshot;
import com.local.mirror.receiver.PlayerModel.StatsLevel;
import org.junit.Test;

/** 播放页状态（BEHAVIOR-SPEC §4、A1 / A3 / A4 / A7–A14）。时间单位毫秒。 */
public class PlayerModelTest {
    private static Snapshot snap(PlayerModel m, long now) {
        return m.snapshot(now, TakeoverPolicy.Prompt.NONE, now * 1000L);
    }

    private static PlayerModel playing(long now) {
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("手机A", false, false, now);
        m.onFirstFrame(now);
        return m;
    }

    /** A11：首帧前显示过渡页，5 秒补一句；首帧后进入播放并显示按键提示条 5 秒（A10）。 */
    @Test
    public void transitionThenKeyHint() {
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("手机A", false, false, 0);
        assertEquals(Phase.BEFORE_FIRST_FRAME, m.phase());
        Snapshot s = snap(m, 100);
        assertEquals("正在接收「手机A」的画面…", s.transitionTitle);
        assertNull(s.transitionSlow);
        assertNull("过渡页期间不显示按键提示条", s.keyHint);
        assertNotNull(snap(m, 5000).transitionSlow);
        m.onFirstFrame(6000);
        assertEquals(Phase.PLAYING, m.phase());
        s = snap(m, 6000);
        assertNull(s.transitionTitle);
        assertNotNull(s.keyHint);
        assertFalse("C6：没有信息键，不列", s.keyHint.contains("信息"));
        assertTrue(s.keyHint.contains("齿轮"));
        assertNull("5 秒后收起", snap(m, 11000).keyHint);
        m.onFirstFrame(12000);
        assertNull("首帧只算一次", snap(m, 12000).keyHint);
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
        assertNotNull("过渡页收起后照样显示按键提示条", snap(m, 15000).keyHint);
        m.onFirstFrame(16000);
        assertNull("之后首帧来了不再弹第二次", snap(m, 21000).keyHint);
    }

    /** A10 / A11：同一台手机断线重连成新会话：不显示整页过渡、不弹按键提示条，显示「连接已恢复」；1 秒没首帧显示小字。 */
    @Test
    public void reconnectSkipsTransition() {
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("手机A", true, false, 0);
        assertEquals(Phase.PLAYING, m.phase());
        Snapshot s = snap(m, 500);
        assertNull(s.transitionTitle);
        assertEquals("连接已恢复", s.stallLine);
        assertNull(s.restoringLine);
        assertEquals("正在恢复画面…", snap(m, 1000).restoringLine);
        m.onFirstFrame(1500);
        s = snap(m, 1500);
        assertNull(s.restoringLine);
        assertNull("断线重连不弹按键提示条", s.keyHint);
        assertNull(snap(m, 2000).stallLine);
        assertFalse("重连时按键不受首帧前限制", m.keyState(false).beforeFirstFrame);
    }

    /** A12：约 4 秒没消息显示断流提示和倒数；恢复后显示「连接已恢复」2 秒。首帧前不显示。 */
    @Test
    public void stallAndRecover() {
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("手机A", false, false, 0);
        m.tick(4500, 4500);
        assertFalse("首帧前不显示断流", m.stalled());
        m.onFirstFrame(5000);
        m.tick(5100, 3999);
        assertFalse(m.stalled());
        m.tick(5200, 4000);
        assertTrue(m.stalled());
        Snapshot s = snap(m, 5200);
        assertTrue(s.stalled);
        assertTrue(s.stallLine, s.stallLine.contains("还有 6 秒"));
        assertTrue(m.keyState(false).stalled);
        m.tick(7000, 6500);
        assertTrue(snap(m, 7000).stallLine.contains("还有 4 秒"));
        m.tick(7300, 100);
        assertFalse(m.stalled());
        assertEquals("连接已恢复", snap(m, 7300).stallLine);
        assertNull(snap(m, 9300).stallLine);
    }

    /** A9：立即显示「正在切换到…」；收到确认变「已切换到…」；3 秒没确认变「没换成」；连按目标反过来。 */
    @Test
    public void modeIndicator() {
        PlayerModel m = playing(0);
        String t = m.requestMode(Protocol.MODE_LOW_LATENCY, 100);
        assertEquals(Protocol.MODE_QUALITY, t);
        Snapshot s = snap(m, 100);
        assertEquals("正在切换到 高画质…", s.modeLine);
        assertTrue(s.modePending);
        assertEquals("连按：目标反过来", Protocol.MODE_LOW_LATENCY, m.requestMode(Protocol.MODE_LOW_LATENCY, 500));
        m.onModeConfirmed(Protocol.MODE_LOW_LATENCY, 800);
        s = snap(m, 800);
        assertEquals("已切换到 低延迟", s.modeLine);
        assertFalse(s.modePending);
        assertNull(snap(m, 3300).modeLine);

        m.requestMode(Protocol.MODE_LOW_LATENCY, 10000);
        m.tick(12999, 0);
        assertTrue(snap(m, 12999).modePending);
        m.tick(13000, 0);
        assertEquals("手机没有回应，没换成", snap(m, 13000).modeLine);
        assertNull(snap(m, 15500).modeLine);
        assertEquals("超时后再按从当前模式算", Protocol.MODE_QUALITY, m.requestMode(Protocol.MODE_LOW_LATENCY, 16000));

        m.modeBlocked(20000);
        assertEquals("手机连接中断，暂时不能切换模式", snap(m, 20000).modeLine);
        m.onModeConfirmed(Protocol.MODE_QUALITY, 30000);
        assertEquals("手机主动切：直接显示已切换", "已切换到 高画质", snap(m, 30000).modeLine);
    }

    /** A8：左右立即显示目标（等确认态）；连按从目标项继续；以手机确认的为准；3 秒超时。 */
    @Test
    public void fitIndicator() {
        PlayerModel m = playing(0);
        assertEquals(Protocol.FIT_COVER, m.requestFit(true, Protocol.FIT_CONTAIN, 0));
        Snapshot s = snap(m, 0);
        assertTrue(s.fitPending);
        assertTrue(s.fitLine.startsWith("放大铺满"));
        assertEquals("从目标项继续往下切", Protocol.FIT_STRETCH, m.requestFit(true, Protocol.FIT_CONTAIN, 500));
        assertEquals(Protocol.FIT_COVER, m.requestFit(false, Protocol.FIT_CONTAIN, 600));
        m.onFitConfirmed(Protocol.FIT_STRETCH, 900);
        s = snap(m, 900);
        assertFalse(s.fitPending);
        assertEquals("和目标不一致时以手机确认的为准", "拉伸铺满", s.fitLine);
        assertNull(snap(m, 3400).fitLine);
        m.requestFit(false, Protocol.FIT_CONTAIN, 5000);
        m.tick(8000, 0);
        assertEquals("手机没有回应，没换成", snap(m, 8000).fitLine);
        m.fitBlocked(9000);
        assertEquals("手机连接中断，暂时不能切换画面填充", snap(m, 9000).fitLine);
        assertEquals(Protocol.FIT_STRETCH, PlayerModel.nextFit(Protocol.FIT_CONTAIN, false));
        assertEquals("未知取值按完整显示算", Protocol.FIT_COVER, PlayerModel.nextFit("unknown", true));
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
        assertEquals("接管的新会话也有首帧前阶段", "正在接收「手机B」的画面…", snap(m, 1000).transitionTitle);
        m.cycleStats();
        assertEquals(StatsLevel.OFF, m.stats());
        m.cycleStats();
        m.closeStats();
        assertEquals(StatsLevel.OFF, m.stats());
        m.cycleStats();
        m.onSessionEnded(EndReason.peerBye("user"), "手机B", 2000);
        assertEquals("会话结束时归零", StatsLevel.OFF, m.stats());
    }

    /** A4：下键再显示 5 秒，已在显示时重新计时。 */
    @Test
    public void keyHintAgain() {
        PlayerModel m = playing(0);
        m.showKeyHint(4000);
        assertNotNull(snap(m, 8999).keyHint);
        assertNull(snap(m, 9000).keyHint);
    }

    /** A14：结束卡约 2 秒，人话原因 + 手机名；到点回等待页；tv_exit 不显示。 */
    @Test
    public void endCard() {
        PlayerModel m = playing(0);
        assertTrue(m.onSessionEnded(EndReason.peerBye(Protocol.BYE_PROJECTION_STOPPED), "手机A", 1000));
        assertTrue(m.endCard());
        Snapshot s = snap(m, 1000);
        assertEquals("投屏已结束", s.endTitle);
        assertEquals("手机锁屏或停止了屏幕共享", s.endReason);
        assertEquals("手机A", s.endName);
        assertNull("结束卡上不叠别的", s.keyHint);
        assertTrue(m.keyState(true).endCard);
        assertFalse("结束卡时提示不参与按键判定", m.keyState(true).takeoverPrompt);
        assertFalse(m.tick(2999, -1));
        assertTrue(m.tick(3000, -1));

        PlayerModel exit = playing(0);
        assertFalse(exit.onSessionEnded(EndReason.tvClose(Protocol.BYE_TV_EXIT), "手机A", 1000));
        assertFalse(exit.endCard());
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
        assertEquals("正在接收「手机B」的画面…", snap(m, 3000).transitionTitle);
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

    /** A13：退回兼容播放提示 5 秒，同一会话只提示一次；新会话重新计。 */
    @Test
    public void fallbackHintOncePerSession() {
        PlayerModel m = playing(0);
        m.onFallback(1000);
        assertEquals("已换成兼容播放方式，画面最高 30 帧", snap(m, 1000).fallbackLine);
        assertNull(snap(m, 6000).fallbackLine);
        m.onFallback(7000);
        assertNull("同一会话只提示一次", snap(m, 7000).fallbackLine);
        m.onSessionStarted("手机B", false, true, 8000);
        m.onFallback(9000);
        assertNotNull(snap(m, 9000).fallbackLine);
    }

    /** A6 / A7：提示显示已请求 m:ss、按键含义；8 秒后缩到角落；A5 的那句 2 秒。 */
    @Test
    public void promptSnapshot() {
        PlayerModel m = playing(0);
        long shownUs = 10000000L;
        TakeoverPolicy.Prompt p = new TakeoverPolicy.Prompt(true, "手机B", 1000000L, -1, shownUs, 1);
        Snapshot s = m.snapshot(10000, p, shownUs);
        assertTrue(s.prompt);
        assertFalse(s.promptCompact);
        assertEquals("已请求 0:09", s.promptElapsed);
        assertEquals("确认 = 换到「手机B」 · 返回 = 拒绝", s.promptKeys);
        assertNull(s.promptBlocked);
        s = m.snapshot(18000, p, shownUs + 8000000L);
        assertTrue(s.promptCompact);
        assertTrue("角落卡片上始终写明按键含义", s.promptKeys.contains("确认 = 换到"));
        assertEquals("已请求 0:17", s.promptElapsed);
        m.promptBlocked(18000);
        assertNotNull(m.snapshot(19999, p, shownUs).promptBlocked);
        assertNull(m.snapshot(20000, p, shownUs).promptBlocked);
        assertTrue(m.keyState(true).takeoverPrompt);
        assertEquals("1:05", PlayerModel.formatElapsed(65000));
        assertEquals("0:00", PlayerModel.formatElapsed(-10));
    }

    /** 播放页重建时接上已出过首帧的会话：直接是播放状态，不再弹按键提示条。 */
    @Test
    public void attachToRunningSession() {
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("手机A", false, true, 0);
        assertEquals(Phase.PLAYING, m.phase());
        assertNull(snap(m, 0).keyHint);
        assertNull(snap(m, 0).transitionTitle);
    }

    /** m4（检视）：断线重连成的新会话一直没有首帧，「正在恢复画面…」也按 15 秒兜底收起。 */
    @Test
    public void reconnectWithoutFirstFrameGivesUp() {
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("手机A", true, false, 0);
        m.tick(14999, 100);
        assertEquals("正在恢复画面…", snap(m, 14999).restoringLine);
        assertFalse(m.gaveUpFirstFrame());
        m.tick(15000, 100);
        assertTrue(m.gaveUpFirstFrame());
        assertNull(snap(m, 15000).restoringLine);
        m.tick(60000, 100);
        assertNull("60 秒后不再显示", m.snapshot(60000, TakeoverPolicy.Prompt.NONE, 60000000L).restoringLine);
        assertNull("重连不弹按键提示条", snap(m, 60000).keyHint);
    }

    /** m6：手机没带名字时过渡页写「手机」，结束卡省掉名字。 */
    @Test
    public void emptyPhoneName() {
        PlayerModel m = new PlayerModel();
        m.onSessionStarted("", false, false, 0);
        assertEquals("正在接收手机的画面…", snap(m, 0).transitionTitle);
        m.onSessionEnded(EndReason.peerBye("user"), "", 100);
        assertEquals("", snap(m, 100).endName);
    }
}
