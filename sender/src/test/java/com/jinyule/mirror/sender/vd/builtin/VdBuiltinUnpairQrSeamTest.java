package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.sender.adb.AdbPairingCoordinator;
import com.jinyule.mirror.sender.adb.AdbPairingSession;
import com.jinyule.mirror.sender.adb.AdbSeamAccess;
import com.jinyule.mirror.sender.adb.AndroidAdb;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;

import java.util.Collections;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 接缝（今晚总集成；p1-fix2-eng 和 qr-q2 合在一起后）：引擎解除配对的真实几步（ENG-A 的 unpairSteps，带 ENG-B 的
 * 「解除中」句柄）遇到 Q2 的二维码会话——
 * <ul>
 *   <li>解除开始（封住）时开着的二维码会话结束，电视撤码（cancel）；</li>
 *   <li>解除中经引擎入口点二维码配对：不连电视出码，解除做完（finally 放掉句柄）再开始；</li>
 *   <li>解除中点了二维码又点停止：推迟的不做。</li>
 * </ul>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class VdBuiltinUnpairQrSeamTest {
    private AdbPairingCoordinator c;
    private Context app;
    private AdbSeamAccess.QrFakes tvs;
    private Runnable restoreKeys;
    private Runnable restoreFakes;

    @Before public void setUp() {
        Context ctx = RuntimeEnvironment.getApplication();
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.POST_NOTIFICATIONS);
        tvs = new AdbSeamAccess.QrFakes();
        restoreFakes = AdbSeamAccess.useQrFakes(tvs);
        VdBuiltin.get(ctx);
        restoreKeys = AdbSeamAccess.useMemoryKeys(new AdbSeamAccess.MemKeys());
        c = AdbSeamAccess.freshCoordinator(ctx);
        app = AdbSeamAccess.appOf(c);
        AdbSeamAccess.idleAll();
    }

    @After public void tearDown() throws InterruptedException {
        try {
            AdbSeamAccess.finishCoordinator(c);
        } finally {
            restoreKeys.run();
            restoreFakes.run();
        }
    }

    private static VdBuiltinActions.QrTarget target() {
        return new VdBuiltinActions.QrTarget("10.0.0.96", 27183, "示例电视", "tv-1", "示例手机", "phone-1");
    }

    private static void offMain(Runnable r) throws InterruptedException {
        Thread t = new Thread(r);
        t.start();
        t.join(10_000);
    }

    private void waitDeferred(boolean want) throws InterruptedException {
        for (int i = 0; i < 150 && AdbSeamAccess.qrDeferred(c) != want; i++) Thread.sleep(20);
    }

    /** 走一遍引擎的解除配对（work 线程上），收回那一步里调 {@code duringRevoke}。 */
    private void unpair(Runnable duringRevoke) throws InterruptedException {
        VdBuiltinEngine.UnpairSteps steps = VdBuiltinEngine.realUnpairSteps(app, () -> {
            duringRevoke.run();
            return false;
        }, () -> { }, () -> { });
        offMain(() -> VdBuiltinEngine.unpairSteps(steps));
        AdbSeamAccess.idleAll();
    }

    @Test public void unpairHidesOpenQrAndDefersNewQrUntilDone() throws Exception {
        offMain(() -> c.beginQr(target()));
        tvs.shown(300_000L);
        AdbSeamAccess.idleAll();
        assertEquals(AdbPairingSession.Phase.WAITING, c.session().phase);

        AtomicReference<String> wrong = new AtomicReference<>();
        int[] openedDuring = new int[1];
        unpair(() -> {
            if (!c.unpairing()) wrong.set("收回时不在解除中");
            if (!tvs.hides.get(0).equals(Collections.singletonList(Protocol.PAIR_QR_WHY_CANCEL))) {
                wrong.set("封住时电视没撤码：" + tvs.hides);
            }
            if (c.session().phase.open()) wrong.set("封住后二维码会话还开着");
            // 解除中界面点了二维码配对（经引擎入口）
            VdBuiltin.get(app).beginQrPairing(target());
            try {
                waitDeferred(true);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (!AdbSeamAccess.qrDeferred(c)) wrong.set("解除中的二维码配对没推迟");
            openedDuring[0] = tvs.opened();
        });
        assertNull(wrong.get(), wrong.get());
        assertEquals("解除中不连电视", 1, openedDuring[0]);
        assertFalse(AndroidAdb.paired(app));
        assertFalse(c.unpairing());
        // 解除做完：接着开始推迟的那次
        for (int i = 0; i < 150 && tvs.opened() < 2; i++) Thread.sleep(20);
        AdbSeamAccess.idleAll();
        assertEquals(2, tvs.opened());
        assertFalse(AdbSeamAccess.qrDeferred(c));
        assertEquals(AdbPairingSession.Phase.TV_PENDING, c.session().phase);
    }

    @Test public void stopDuringUnpairDropsDeferredQr() throws Exception {
        unpair(() -> {
            VdBuiltin.get(app).beginQrPairing(target());
            try {
                waitDeferred(true);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            // 界面上点了停止（顶栏返回 = endPairing）
            VdBuiltin.get(app).endPairing();
            try {
                waitDeferred(false);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        Thread.sleep(200);
        AdbSeamAccess.idleAll();
        assertEquals("停止以后解除做完也不连电视", 0, tvs.opened());
        assertFalse(AdbSeamAccess.qrDeferred(c));
        assertFalse(c.session().phase.open());
    }
}
