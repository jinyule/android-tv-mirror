package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import android.view.KeyEvent;
import com.jinyule.mirror.receiver.PlayerKeys.Action;
import com.jinyule.mirror.receiver.PlayerKeys.Key;
import com.jinyule.mirror.receiver.PlayerKeys.State;
import org.junit.Test;

/** BEHAVIOR-SPEC §1.2 按键总表：逐个状态、逐个键核对。 */
public class PlayerKeysTest {
    private static final Key[] ALL = {Key.CONFIRM, Key.MENU, Key.LEFT, Key.RIGHT, Key.UP, Key.INFO, Key.DOWN, Key.BACK};

    @Test
    public void classifyKeyCodes() {
        assertEquals(Key.CONFIRM, PlayerKeys.classify(KeyEvent.KEYCODE_DPAD_CENTER));
        assertEquals(Key.CONFIRM, PlayerKeys.classify(KeyEvent.KEYCODE_ENTER));
        assertEquals(Key.CONFIRM, PlayerKeys.classify(KeyEvent.KEYCODE_NUMPAD_ENTER));
        assertEquals("C6：齿轮键就是菜单键 82", Key.MENU, PlayerKeys.classify(82));
        assertEquals(Key.LEFT, PlayerKeys.classify(21));
        assertEquals(Key.RIGHT, PlayerKeys.classify(22));
        assertEquals(Key.UP, PlayerKeys.classify(19));
        assertEquals(Key.DOWN, PlayerKeys.classify(20));
        assertEquals(Key.BACK, PlayerKeys.classify(4));
        assertEquals("信息键兼容别的遥控器", Key.INFO, PlayerKeys.classify(KeyEvent.KEYCODE_INFO));
        assertEquals(Key.OTHER, PlayerKeys.classify(KeyEvent.KEYCODE_VOLUME_UP));
        assertEquals("主页键由系统处理", Key.OTHER, PlayerKeys.classify(KeyEvent.KEYCODE_HOME));
    }

    @Test
    public void otherKeysAlwaysPass() {
        assertEquals(Action.PASS, PlayerKeys.decide(Key.OTHER, new State()));
        assertEquals(Action.PASS, PlayerKeys.decide(Key.OTHER, new State().endCard(true)));
        assertEquals(Action.PASS, PlayerKeys.decide(Key.OTHER, new State().takeoverPrompt(true)));
    }

    /** 优先级 1：结束卡上任意键立即回等待页，比换手机提示还优先。 */
    @Test
    public void endCardAnyKeyDismisses() {
        State st = new State().endCard(true).takeoverPrompt(true).statsOn(true);
        for (Key k : ALL) assertEquals(k.name(), Action.DISMISS_END_CARD, PlayerKeys.decide(k, st));
    }

    /** 优先级 2：换手机提示在时只认确认 / 返回（A5）；统计开着、首帧前、断流都不影响。 */
    @Test
    public void promptOnlyConfirmAndBack() {
        State st = new State().takeoverPrompt(true).statsOn(true).beforeFirstFrame(true).stalled(true);
        assertEquals(Action.APPROVE_TAKEOVER, PlayerKeys.decide(Key.CONFIRM, st));
        assertEquals("统计开着时返回也只作用于提示（A1 边界）", Action.DENY_TAKEOVER, PlayerKeys.decide(Key.BACK, st));
        for (Key k : new Key[] {Key.MENU, Key.LEFT, Key.RIGHT, Key.UP, Key.INFO, Key.DOWN}) {
            assertEquals("菜单也拦：" + k, Action.TAKEOVER_BLOCKED, PlayerKeys.decide(k, st));
        }
    }

    /** 优先级 3：首帧前过渡页（A11，用户已接受的规格补充）。 */
    @Test
    public void beforeFirstFrame() {
        State st = new State().beforeFirstFrame(true);
        assertEquals(Action.IGNORE, PlayerKeys.decide(Key.CONFIRM, st));
        assertEquals(Action.IGNORE, PlayerKeys.decide(Key.MENU, st));
        assertEquals(Action.IGNORE, PlayerKeys.decide(Key.LEFT, st));
        assertEquals(Action.IGNORE, PlayerKeys.decide(Key.RIGHT, st));
        assertEquals(Action.IGNORE, PlayerKeys.decide(Key.DOWN, st));
        assertEquals(Action.CYCLE_STATS, PlayerKeys.decide(Key.UP, st));
        assertEquals(Action.CYCLE_STATS, PlayerKeys.decide(Key.INFO, st));
        assertEquals(Action.CANCEL_SESSION, PlayerKeys.decide(Key.BACK, st));
        assertEquals("过渡页上开着统计：先关统计，再按一次才取消", Action.CLOSE_STATS,
                PlayerKeys.decide(Key.BACK, st.statsOn(true)));
        assertEquals("首帧前不显示断流，按键不受断流影响", Action.IGNORE,
                PlayerKeys.decide(Key.CONFIRM, new State().beforeFirstFrame(true).stalled(true)));
    }

    /** 优先级 4：有统计浮层（A1：返回只关浮层）。 */
    @Test
    public void statsOverlay() {
        State st = new State().statsOn(true);
        assertEquals(Action.TOGGLE_MODE, PlayerKeys.decide(Key.CONFIRM, st));
        assertEquals(Action.TOGGLE_MODE, PlayerKeys.decide(Key.MENU, st));
        assertEquals(Action.FIT_PREV, PlayerKeys.decide(Key.LEFT, st));
        assertEquals(Action.FIT_NEXT, PlayerKeys.decide(Key.RIGHT, st));
        assertEquals(Action.CYCLE_STATS, PlayerKeys.decide(Key.UP, st));
        assertEquals(Action.SHOW_KEY_HINT, PlayerKeys.decide(Key.DOWN, st));
        assertEquals(Action.CLOSE_STATS, PlayerKeys.decide(Key.BACK, st));
    }

    /** 优先级 5：普通播放。 */
    @Test
    public void normalPlaying() {
        State st = new State();
        assertEquals(Action.TOGGLE_MODE, PlayerKeys.decide(Key.CONFIRM, st));
        assertEquals(Action.TOGGLE_MODE, PlayerKeys.decide(Key.MENU, st));
        assertEquals(Action.FIT_PREV, PlayerKeys.decide(Key.LEFT, st));
        assertEquals(Action.FIT_NEXT, PlayerKeys.decide(Key.RIGHT, st));
        assertEquals(Action.CYCLE_STATS, PlayerKeys.decide(Key.UP, st));
        assertEquals(Action.CYCLE_STATS, PlayerKeys.decide(Key.INFO, st));
        assertEquals(Action.SHOW_KEY_HINT, PlayerKeys.decide(Key.DOWN, st));
        assertEquals(Action.DISCONNECT, PlayerKeys.decide(Key.BACK, st));
    }

    /** 断流（A12）：确认 / 菜单、左右直接说明不发请求；返回照常断开；统计、下键照常。 */
    @Test
    public void stalled() {
        for (boolean stats : new boolean[] {false, true}) {
            State st = new State().stalled(true).statsOn(stats);
            assertEquals(Action.MODE_BLOCKED, PlayerKeys.decide(Key.CONFIRM, st));
            assertEquals(Action.MODE_BLOCKED, PlayerKeys.decide(Key.MENU, st));
            assertEquals(Action.FIT_BLOCKED, PlayerKeys.decide(Key.LEFT, st));
            assertEquals(Action.FIT_BLOCKED, PlayerKeys.decide(Key.RIGHT, st));
            assertEquals(Action.CYCLE_STATS, PlayerKeys.decide(Key.UP, st));
            assertEquals(Action.SHOW_KEY_HINT, PlayerKeys.decide(Key.DOWN, st));
            assertEquals(stats ? Action.CLOSE_STATS : Action.DISCONNECT, PlayerKeys.decide(Key.BACK, st));
        }
    }

    /** 检视 M2：按键只对画出来的那一轮换手机提示生效。 */
    @Test
    public void staleTakeoverKeys() {
        PlayerKeys.Key ok = PlayerKeys.Key.CONFIRM;
        PlayerKeys.Key back = PlayerKeys.Key.BACK;
        assertFalse("画的就是这一轮：照常处理", PlayerKeys.staleTakeoverKey(back, true, 3, 3, true));
        assertTrue("新一轮还没画出来", PlayerKeys.staleTakeoverKey(back, true, 4, 3, true));
        assertTrue("提示刚出现、还没画", PlayerKeys.staleTakeoverKey(ok, true, 1, -1, false));
        assertTrue("提示已到期但还在淡出：返回不能断开正在投的手机", PlayerKeys.staleTakeoverKey(back, false, 3, -1, true));
        assertTrue("提示已到期、画面还没刷新", PlayerKeys.staleTakeoverKey(ok, false, 3, 3, true));
        assertFalse("画面上已经没有提示：返回照常断开", PlayerKeys.staleTakeoverKey(back, false, 3, -1, false));
        assertFalse("别的键不受影响", PlayerKeys.staleTakeoverKey(PlayerKeys.Key.UP, true, 4, 3, true));
        assertFalse(PlayerKeys.staleTakeoverKey(PlayerKeys.Key.MENU, false, 3, -1, true));
    }
}
