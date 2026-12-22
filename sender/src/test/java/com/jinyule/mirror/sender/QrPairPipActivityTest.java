package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Intent;

import com.jinyule.mirror.sender.VdBuiltinUi.Pair;

import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

/** 画中画小窗 V67（DESIGN-qr-pairing §3.3）：只读快照、只记 qrPip、结束后拉起 MainActivity。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class QrPairPipActivityTest {
    private static final long NOW = 50_000_000L;
    private VdBuiltinUi.Fake engine;
    private ActivityController<QrPairPipActivity> controller;

    @After public void tearDown() {
        QrPairPipActivity.testEngine = null;
        QrPairPipActivity.testNow = 0;
        QrPairPipActivity.testPipResult = null;
        if (controller != null) controller.pause().stop().destroy();
    }

    private QrPairPipActivity open(VdBuiltinUi.State s, boolean pipOk) {
        engine = new VdBuiltinUi.Fake(s);
        QrPairPipActivity.testEngine = engine;
        QrPairPipActivity.testNow = NOW;
        QrPairPipActivity.testPipResult = pipOk;
        controller = Robolectric.buildActivity(QrPairPipActivity.class).setup();
        return controller.get();
    }

    private static VdBuiltinUi.State waiting(long leftMs) {
        return new VdBuiltinUi.Builder().pair(Pair.QR_WAITING).qrTv("示例电视").qrDeadline(NOW + leftMs).build();
    }

    private static boolean mainStarted(QrPairPipActivity a) {
        Intent i = Shadows.shadowOf(a).getNextStartedActivity();
        return i != null && i.getComponent().getClassName().equals(MainActivity.class.getName())
                && i.getBooleanExtra(com.jinyule.mirror.sender.adb.AdbPairingNotifier.EXTRA_OPEN_PAIRING, false);
    }

    /** 首帧显示「还剩 5:00」（协调者 12-19 裁定 3），记下进成了小窗；不显示二维码、密码、服务名。 */
    @Test public void firstFrameShowsFiveMinutes() {
        QrPairPipActivity a = open(waiting(com.jinyule.mirror.proto.Protocol.PAIR_QR_TTL_MS), true);
        assertEquals(CopyVdSetup.VD_HQ_PIP_TITLE, a.titleText().toString());
        assertEquals("还剩 5:00", a.subText().toString());
        assertEquals(Boolean.TRUE, engine.lastPip);
        assertFalse(a.isFinishing());
        assertEquals(QrPairPipActivity.Look.WAITING, a.lookNow());
    }

    /** 进不成小窗：记 qrPip = false、关掉（第 ② 层兜底）。 */
    @Test public void pipRefusedFallsBack() {
        QrPairPipActivity a = open(waiting(161_000), false);
        assertEquals(Boolean.FALSE, engine.lastPip);
        assertTrue(a.isFinishing());
    }

    /** 扫到码晚于进小窗 22 秒，配对一成功就请求回镜投，助手可以还没开始准备。 */
    @Test public void pairedGoesBackToMirror() {
        QrPairPipActivity a = open(waiting(161_000), true);
        QrPairPipActivity.testNow = NOW + 22_000;
        ShadowLooper.idleMainLooper(22, TimeUnit.SECONDS);
        engine.set(new VdBuiltinUi.Builder().pair(Pair.QR_WORKING).qrTv("示例电视").build());
        assertEquals(CopyVdSetup.VD_HQ_PIP_WORKING, a.titleText().toString());
        assertNull(a.subText());
        engine.set(new VdBuiltinUi.Builder().paired(true).justPaired(true).helper(VdBuiltinUi.Helper.IDLE).build());
        assertEquals(CopyVdSetup.VD_HQ_PIP_DONE, a.titleText().toString());
        assertEquals(CopyVdSetup.VD_HQ_PIP_BACK, a.subText().toString());
        assertFalse(a.isFinishing());
        assertTrue(mainStarted(a));
        // 系统如果没有切回镜投，小窗继续留着供用户展开。
        ShadowLooper.idleMainLooper(QrPairPipActivity.DONE_SHOW_MS, TimeUnit.MILLISECONDS);
        assertFalse(a.isFinishing());
        assertEquals(CopyVdSetup.VD_HQ_PIP_TAP_BACK, a.subText().toString());
        assertTrue(QrPairPipActivity.returningAfterPairing());
        a.leftPip();
        assertTrue(mainStarted(a));
        assertTrue(a.isFinishing());
    }

    /** 出错：显示「没配上」3 秒后自己关，不拉起页面（页面和通知负责说明）。 */
    @Test public void failedClosesAfterThreeSeconds() {
        QrPairPipActivity a = open(waiting(161_000), true);
        engine.set(new VdBuiltinUi.Builder().pair(Pair.ERR_QR_TIMEOUT).build());
        assertEquals(CopyVdSetup.VD_HQ_PIP_FAILED, a.titleText().toString());
        ShadowLooper.idleMainLooper(2_000, TimeUnit.MILLISECONDS);
        assertFalse(a.isFinishing());
        ShadowLooper.idleMainLooper(1_100, TimeUnit.MILLISECONDS);
        assertTrue(a.isFinishing());
        assertNull(Shadows.shadowOf(a).getNextStartedActivity());
    }

    /** 取消 / 改用配对码：立刻关掉。 */
    @Test public void cancelClosesImmediately() {
        QrPairPipActivity a = open(waiting(161_000), true);
        engine.set(new VdBuiltinUi.Builder().pair(Pair.WAITING).build());
        assertTrue(a.isFinishing());
    }

    /** 展开成全屏：关掉并拉起 MainActivity；拖出屏幕关掉：只记 qrPip = false。 */
    @Test public void expandOpensMirrorDismissOnlyRecords() {
        QrPairPipActivity a = open(waiting(161_000), true);
        a.leftPip();
        assertTrue(mainStarted(a));
        assertTrue(a.isFinishing());
        controller.pause().stop().destroy();
        controller = null;

        a = open(waiting(161_000), true);
        controller.pause().stop();
        a.leftPip();
        assertEquals(Boolean.FALSE, engine.lastPip);
        assertTrue(a.isFinishing());
        assertNull(Shadows.shadowOf(a).getNextStartedActivity());
        controller.destroy();
        controller = null;
    }

    /** 镜投自己回到前台：小窗关掉。 */
    @Test public void closeIfOpen() {
        QrPairPipActivity a = open(waiting(161_000), true);
        assertTrue(QrPairPipActivity.isOpen());
        QrPairPipActivity.closeIfOpen();
        assertTrue(a.isFinishing());
        assertNotNull(a);
    }

    /** 倒计时每秒刷新。 */
    @Test public void countdownTicks() {
        QrPairPipActivity a = open(waiting(161_000), true);
        assertEquals("还剩 2:41", a.subText().toString());
        QrPairPipActivity.testNow = NOW + 1_000;
        ShadowLooper.idleMainLooper(1_000, TimeUnit.MILLISECONDS);
        assertEquals("还剩 2:40", a.subText().toString());
    }
}
