package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import com.jinyule.mirror.sender.VdBuiltinUi.Pair;
import com.jinyule.mirror.sender.VdSetupFlow.Flow;
import com.jinyule.mirror.sender.VdSetupFlow.Step;
import com.jinyule.mirror.sender.a11y.SettingsNav.Goal;
import com.jinyule.mirror.sender.vd.VdRoute.Wd;

import org.junit.Test;

/** DAY-a11y-pairing：「让镜投帮你点」卡在哪些步显示、帮到哪一步。 */
public class VdSetupFlowAssistTest {
    private static VdSetupFlow.Ctx ctx(VdBuiltinUi.Builder b, boolean wifi, boolean dev, Wd wd) {
        return new VdSetupFlow.Ctx(b.build(), new VdBuiltinUi.Sys(wifi, dev, wd), false);
    }

    @Test public void firstSetupHelpsAllTheWayToPairing() {
        VdBuiltinUi.Builder b = new VdBuiltinUi.Builder();
        assertEquals(Goal.PAIR, VdSetupFlow.assistGoal(Flow.SETUP, Step.DEV, ctx(b, true, false, Wd.OFF)));
        assertEquals(Goal.PAIR, VdSetupFlow.assistGoal(Flow.SETUP, Step.WD, ctx(b, true, true, Wd.OFF)));
        assertEquals(Goal.PAIR, VdSetupFlow.assistGoal(Flow.SETUP, Step.PAIR, ctx(b, true, true, Wd.ON)));
        assertNull(VdSetupFlow.assistGoal(Flow.SETUP, Step.PREPARE, ctx(b, true, true, Wd.ON)));
    }

    @Test public void recoveryPagesOnlyTurnOnWirelessDebugging() {
        VdBuiltinUi.Builder b = new VdBuiltinUi.Builder().paired(true);
        assertEquals(Goal.WD, VdSetupFlow.assistGoal(Flow.WIRELESS, Step.WD, ctx(b, true, true, Wd.OFF)));
        assertEquals(Goal.WD, VdSetupFlow.assistGoal(Flow.DEV, Step.DEV, ctx(b, true, false, Wd.OFF)));
        // 重新配对页：一路帮到配好
        assertEquals(Goal.PAIR, VdSetupFlow.assistGoal(Flow.REPAIR, Step.WD,
                ctx(new VdBuiltinUi.Builder().paired(true).revoked(true), true, true, Wd.OFF)));
    }

    @Test public void hiddenWhileQrOrPairingRunsOrNoWifi() {
        assertNull(VdSetupFlow.assistGoal(Flow.SETUP, Step.PAIR, ctx(new VdBuiltinUi.Builder().pair(Pair.QR_WAITING), true, true, Wd.ON)));
        assertNull(VdSetupFlow.assistGoal(Flow.SETUP, Step.PAIR, ctx(new VdBuiltinUi.Builder().pair(Pair.WORKING), true, true, Wd.ON)));
        assertNull(VdSetupFlow.assistGoal(Flow.SETUP, Step.WD, ctx(new VdBuiltinUi.Builder(), false, true, Wd.OFF)));
    }
}
