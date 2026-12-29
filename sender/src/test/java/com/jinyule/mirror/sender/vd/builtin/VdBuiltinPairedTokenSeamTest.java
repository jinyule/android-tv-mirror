package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import com.jinyule.mirror.sender.adb.AdbPairingCoordinator;
import com.jinyule.mirror.sender.adb.AdbPairingHelperBridge;
import com.jinyule.mirror.sender.adb.AdbSeamAccess;
import com.jinyule.mirror.sender.adb.AndroidAdb;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 接缝（夜间复检 Major 3，night-eng-a + night-eng-b）：真的协调器给出配对成功的凭据，经正式的 bridge 和
 * {@code VdBuiltin.prepareWithin(context, until, token)} 交给引擎；引擎起助手前在 PrepareGate 锁里用正式接法
 * （{@link EngBHooks#pairedTokens}）核对。引擎换成只做这一步核对的假实现（不连 adbd）。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class VdBuiltinPairedTokenSeamTest {
    private AdbPairingCoordinator c;
    private Context app;
    private Runnable restoreKeys;
    private VdBuiltinActions oldEngine;
    private final List<AdbSeamAccess.InFlight> inFlight = new ArrayList<>();
    private final PrepareGate gate = new PrepareGate();
    private final List<String> started = Collections.synchronizedList(new ArrayList<>());
    private PairedTokens tokens;

    @Before public void setUp() {
        Context ctx = RuntimeEnvironment.getApplication();
        VdBuiltin.get(ctx);
        restoreKeys = AdbSeamAccess.useMemoryKeys(new AdbSeamAccess.MemKeys());
        c = AdbSeamAccess.freshCoordinator(ctx);
        app = AdbSeamAccess.appOf(c);
        tokens = EngBHooks.pairedTokens(app);
        oldEngine = VdBuiltin.swapForTest(fakeEngine());
        AdbSeamAccess.idleAll();
    }

    @After public void tearDown() throws InterruptedException {
        VdBuiltin.swapForTest(oldEngine);
        for (AdbSeamAccess.InFlight f : inFlight) f.release();
        try {
            AdbSeamAccess.finishCoordinator(c);
        } finally {
            restoreKeys.run();
        }
    }

    /** 假引擎：prepareWithin 照引擎的做法——排队时取票，起助手前在 PrepareGate 锁里核对票和凭据。 */
    private VdBuiltinActions fakeEngine() {
        return (VdBuiltinActions) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {VdBuiltinActions.class, VdBuiltin.WindowedStart.class}, (proxy, m, args) -> {
                    if (m.getName().equals("prepareWithin") && args != null && args.length == 2) {
                        long token = (Long) args[1];
                        long ticket = gate.ticket();
                        String why = gate.startIfCurrent(ticket, false, VdBuiltinEngine.originOf(tokens, token),
                                () -> started.add("token " + token));
                        if (why != null) started.add("refused");
                        return (VdBuiltin.Window) () -> { };
                    }
                    if (m.getReturnType() == boolean.class) return false;
                    if (m.getReturnType() == int.class) return 0;
                    if (m.getReturnType() == long.class) return 0L;
                    return null;
                });
    }

    /** 一次配对成功（真的协调器），返回它的凭据。 */
    private long succeed() throws Exception {
        AdbSeamAccess.InFlight f = AdbSeamAccess.startBlockedPairing(c);
        inFlight.add(f);
        assertTrue(AdbSeamAccess.deliverSuccess(c, f.session, f.gen, AndroidAdb.pairingKey(app)));
        AdbSeamAccess.idleAll();
        long t = tokens.pairedToken();
        assertNotEquals(0, t);
        return t;
    }

    private void endOffMain() throws InterruptedException {
        Thread t = new Thread(c::end);
        t.start();
        t.join(10_000);
        AdbSeamAccess.idleAll();
    }

    /** A 的填码广播配上后被挂起，B 又配上了：A 恢复后经 bridge 带着 A 的凭据起助手，引擎不替 B 起；B 的照常起。 */
    @Test public void broadcastOfATokenCannotStartForB() throws Exception {
        long a = succeed();
        endOffMain();
        long b = succeed();
        assertNotEquals(a, b);
        AdbPairingHelperBridge bridge = AdbPairingHelperBridge.standard(app);
        bridge.startAfterPairing(3_000, a).close();
        assertEquals(Collections.singletonList("refused"), started);
        bridge.startAfterPairing(3_000, b).close();
        assertEquals("token " + b, started.get(1));
    }

    /** 配对成功的回报里当场取了凭据和票，之后停止（结束会话）：排着的准备不起。 */
    @Test public void stopAfterTheReportDropsTheQueuedPrepare() throws Exception {
        succeed();
        long token = VdBuiltinEngine.pairedTokenForReport(tokens, true);
        long ticket = gate.ticket();
        endOffMain();
        assertNotNull(gate.startIfCurrent(ticket, false, VdBuiltinEngine.originOf(tokens, token), () -> started.add("x")));
        assertTrue(started.isEmpty());
    }

    /** 停止先于取票（回报时那次成功已经不算数，凭据为 0）：二维码配好的回报不准备，不当成「没绑定」照旧起。 */
    @Test public void stopBeforeTheReportDoesNotPrepare() throws Exception {
        succeed();
        endOffMain();
        long token = VdBuiltinEngine.pairedTokenForReport(tokens, true);
        assertEquals(VdBuiltinEngine.STALE_TOKEN, token);
        assertNotNull(gate.startIfCurrent(gate.ticket(), false, VdBuiltinEngine.originOf(tokens, token),
                () -> started.add("x")));
        assertTrue(started.isEmpty());
    }

    /** 还算数的成功：正常起。 */
    @Test public void currentSuccessPrepares() throws Exception {
        long t = succeed();
        assertNull(gate.startIfCurrent(gate.ticket(), false, VdBuiltinEngine.originOf(tokens, t), () -> started.add("ok")));
        assertEquals(Collections.singletonList("ok"), started);
    }

    /** bacb9817 / 16fdceb8：真实凭据跨会话失效，领票后停止、嵌套解除、再次领票独立生效。 */
    @Test public void queuedPrepareProperty() throws Exception {
        long previous = succeed();
        endOffMain();
        long current = succeed();
        com.jinyule.mirror.proto.testing.Prop.forAll("prepare token", 100, r -> {
            PrepareGate local = new PrepareGate();
            long ticket = local.ticket();
            boolean stale = false;
            int unpair = 0;
            for (int i = 0; i < 60; ++i) {
                switch (r.nextInt(6)) {
                    case 0:
                        local.stop(() -> {});
                        stale = true;
                        break;
                    case 1:
                        local.beginUnpair();
                        unpair++;
                        stale = true;
                        break;
                    case 2:
                        if (unpair > 0) {
                            local.endUnpair();
                            unpair--;
                        }
                        break;
                    case 3:
                        ticket = local.ticket();
                        stale = false;
                        break;
                    default:
                        boolean forUnpair = r.nextBoolean();
                        long token = r.nextBoolean() ? previous : current;
                        boolean[] ran = {false};
                        String rejection = local.startIfCurrent(ticket, forUnpair,
                                VdBuiltinEngine.originOf(tokens, token), () -> ran[0] = true);
                        boolean allowed = !stale && token == current && (forUnpair || unpair == 0);
                        assertEquals(allowed, rejection == null);
                        assertEquals(allowed, ran[0]);
                }
            }
        });
    }
}
