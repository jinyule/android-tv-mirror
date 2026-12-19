package com.local.mirror.sender.vd;

import static com.local.mirror.sender.vd.ShizukuStartWatch.CONFIRM_MS;
import static com.local.mirror.sender.vd.ShizukuStartWatch.RESUME_GRACE_MS;
import static com.local.mirror.sender.vd.ShizukuStartWatch.START_TIMEOUT_MS;
import static com.local.mirror.sender.vd.ShizukuStartWatch.TRY_TTL_MS;
import static org.junit.Assert.assertEquals;

import com.local.mirror.sender.vd.ShizukuStartWatch.Phase;

import org.junit.Test;

/** dev-verify-5-user B7 改进方案 C：镜投自己判断「点了启动」之后有没有真的启动成功。 */
public class ShizukuStartWatchTest {
    @Test
    public void nothingHappensBeforeTryingToStart() {
        ShizukuStartWatch w = new ShizukuStartWatch();
        assertEquals(Phase.NONE, w.phase(0));
        assertEquals(Phase.NONE, w.phase(60_000));
        assertEquals(-1, w.recheckIn(0));
        assertEquals(0, w.tries());
    }

    @Test
    public void binderMustStayUpBeforeCountingAsStarted() {
        ShizukuStartWatch w = new ShizukuStartWatch();
        w.tryStart(1_000);
        w.received(4_000);
        assertEquals(Phase.CONFIRMING, w.phase(4_000));
        assertEquals(CONFIRM_MS, w.recheckIn(4_000));
        assertEquals(Phase.CONFIRMING, w.phase(4_000 + CONFIRM_MS - 1));
        assertEquals(Phase.STABLE, w.phase(4_000 + CONFIRM_MS));
        assertEquals(-1, w.recheckIn(4_000 + CONFIRM_MS));
    }

    /** B7 12:00 那次：页面显示 Service started，1 秒后服务端退出——不能算成功。 */
    @Test
    public void binderDyingRightAwayIsStoppedAgainNotSuccess() {
        ShizukuStartWatch w = new ShizukuStartWatch();
        w.tryStart(0);
        w.received(5_000);
        w.died(6_000);
        assertEquals(Phase.STOPPED_AGAIN, w.phase(6_000));
        // 结论一直留着，不会因为超时变成别的
        assertEquals(Phase.STOPPED_AGAIN, w.phase(600_000));
        assertEquals(-1, w.recheckIn(6_000));
        // 再去点一次启动：重新计时
        w.tryStart(10_000);
        assertEquals(Phase.WAITING, w.phase(10_000));
        assertEquals(2, w.tries());
        w.received(12_000);
        assertEquals(Phase.STABLE, w.phase(12_000 + CONFIRM_MS));
    }

    @Test
    public void stoppedAgainEvenWithoutTryingFromMirror() {
        // 用户自己从桌面打开 Shizuku 点了启动：binder 收到又断开，照样提示又停了
        ShizukuStartWatch w = new ShizukuStartWatch();
        w.received(0);
        w.died(CONFIRM_MS - 1);
        assertEquals(Phase.STOPPED_AGAIN, w.phase(CONFIRM_MS));
    }

    @Test
    public void deathAfterRunningStablyIsNotAStartVerdict() {
        // 稳定跑过再停（手机重启、被清理）：回到「没在启动流程里」，由页面照常引导
        ShizukuStartWatch w = new ShizukuStartWatch();
        w.tryStart(0);
        w.received(1_000);
        w.died(1_000 + CONFIRM_MS + 10_000);
        assertEquals(Phase.NONE, w.phase(1_000 + CONFIRM_MS + 10_001));
    }

    /** B7 11:40：fork 后被杀，Shizuku 一直停在 Waiting for service——10 秒后引导再点一次 / 重新配对。 */
    @Test
    public void noBinderTenSecondsAfterTryingIsNotStarted() {
        ShizukuStartWatch w = new ShizukuStartWatch();
        w.tryStart(0);
        assertEquals(Phase.WAITING, w.phase(START_TIMEOUT_MS - 1));
        assertEquals(START_TIMEOUT_MS - 1, w.recheckIn(1));
        assertEquals(Phase.NOT_STARTED, w.phase(START_TIMEOUT_MS));
        // 下一次变化是尝试过期
        assertEquals(TRY_TTL_MS - START_TIMEOUT_MS, w.recheckIn(START_TIMEOUT_MS));
        assertEquals(Phase.NONE, w.phase(TRY_TTL_MS));
    }

    /** 检视 m1：离开引导作废这次尝试；进程回收后恢复未过期的尝试。 */
    @Test
    public void attemptBelongsToTheGuide() {
        ShizukuStartWatch w = new ShizukuStartWatch();
        w.tryStart(0);
        w.cancelTry();
        assertEquals(Phase.NONE, w.phase(START_TIMEOUT_MS));
        assertEquals(0, w.tries());
        ShizukuStartWatch restored = new ShizukuStartWatch();
        restored.restoreTry(1_000, 2, 30_000);
        assertEquals(Phase.NOT_STARTED, restored.phase(30_000));
        assertEquals(2, restored.tries());
        ShizukuStartWatch expired = new ShizukuStartWatch();
        expired.restoreTry(0, 1, TRY_TTL_MS + 1);
        assertEquals(Phase.NONE, expired.phase(TRY_TTL_MS + 1));
        // 上一轮已经稳定跑着，再去点启动从 1 次重新数
        ShizukuStartWatch again = new ShizukuStartWatch();
        again.tryStart(0);
        again.tryStart(1);
        again.received(2);
        again.tryStart(2 + CONFIRM_MS);
        assertEquals(1, again.tries());
        assertEquals(1, again.receivedCount());
    }

    @Test
    public void waitsBrieflyAfterComingBackBeforeSayingNotStarted() {
        // 在 Shizuku 里待了 1 分钟才回来：服务端在跑的话 binder 马上会到，先等一小会儿
        ShizukuStartWatch w = new ShizukuStartWatch();
        w.tryStart(0);
        w.resumed(60_000);
        assertEquals(Phase.WAITING, w.phase(60_000));
        assertEquals(RESUME_GRACE_MS, w.recheckIn(60_000));
        assertEquals(Phase.NOT_STARTED, w.phase(60_000 + RESUME_GRACE_MS));
        // 宽限期内 binder 到了
        ShizukuStartWatch ok = new ShizukuStartWatch();
        ok.tryStart(0);
        ok.resumed(60_000);
        ok.received(60_300);
        assertEquals(Phase.CONFIRMING, ok.phase(60_000 + RESUME_GRACE_MS));
        assertEquals(Phase.STABLE, ok.phase(60_300 + CONFIRM_MS));
    }

    @Test
    public void lateBinderAfterTimeoutStillCounts() {
        ShizukuStartWatch w = new ShizukuStartWatch();
        w.tryStart(0);
        assertEquals(Phase.NOT_STARTED, w.phase(30_000));
        w.received(31_000);
        assertEquals(Phase.CONFIRMING, w.phase(31_000));
        assertEquals(Phase.STABLE, w.phase(31_000 + CONFIRM_MS));
    }

    @Test
    public void newServerBinderRestartsConfirmation() {
        ShizukuStartWatch w = new ShizukuStartWatch();
        w.received(0);
        w.received(2_000); // 服务端重启过，换了一个 binder
        assertEquals(Phase.CONFIRMING, w.phase(CONFIRM_MS));
        assertEquals(Phase.STABLE, w.phase(2_000 + CONFIRM_MS));
    }

    @Test
    public void deathWithoutBinderIsIgnored() {
        ShizukuStartWatch w = new ShizukuStartWatch();
        w.died(100);
        assertEquals(Phase.NONE, w.phase(200));
    }
}
