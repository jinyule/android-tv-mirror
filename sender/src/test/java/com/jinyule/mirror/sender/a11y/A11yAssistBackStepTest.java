package com.jinyule.mirror.sender.a11y;

import static org.junit.Assert.assertEquals;

import com.jinyule.mirror.sender.a11y.A11yAssist.BackStep;
import com.jinyule.mirror.sender.a11y.MirrorA11yService.FrontKind;

import org.junit.Test;

/** 帮你点做完回镜投（iQOO 12-20：startActivity 被后台启动限制悄悄拦掉，要在设置里按返回退出来）。 */
public class A11yAssistBackStepTest {

    @Test
    public void doneWhenAppIsBack() {
        assertEquals(BackStep.DONE, A11yAssist.backStep(true, FrontKind.SETTINGS, false, 0, 0));
        assertEquals(BackStep.DONE, A11yAssist.backStep(true, FrontKind.OTHER, false, 3, 7));
    }

    @Test
    public void pressesBackInSettingsUntilLimit() {
        for (int b = 0; b < A11yAssist.MAX_BACKS; b++) {
            assertEquals(BackStep.BACK, A11yAssist.backStep(false, FrontKind.SETTINGS, false, b, b));
        }
        assertEquals(BackStep.GIVE_UP, A11yAssist.backStep(false, FrontKind.SETTINGS, false, A11yAssist.MAX_BACKS, 5));
    }

    @Test
    public void waitsOnDialogsAndSystemUi() {
        // 设置里有弹框（配对码框还没关、系统确认框）：不按返回，等
        assertEquals(BackStep.WAIT, A11yAssist.backStep(false, FrontKind.SETTINGS, true, 0, 0));
        assertEquals(BackStep.WAIT, A11yAssist.backStep(false, FrontKind.SYSTEM, false, 0, 0));
        assertEquals(BackStep.WAIT, A11yAssist.backStep(false, FrontKind.UNKNOWN, false, 1, 1));
        // 一直等不到就放弃
        assertEquals(BackStep.GIVE_UP,
                A11yAssist.backStep(false, FrontKind.SETTINGS, true, 0, A11yAssist.MAX_RETURN_CHECKS));
    }

    @Test
    public void neverPressesBackInOtherApps() {
        // 用户切到了别的 App，或已经退到桌面：不按
        assertEquals(BackStep.GIVE_UP, A11yAssist.backStep(false, FrontKind.OTHER, false, 0, 0));
        assertEquals(BackStep.GIVE_UP, A11yAssist.backStep(false, null, false, 0, 0));
    }
}
