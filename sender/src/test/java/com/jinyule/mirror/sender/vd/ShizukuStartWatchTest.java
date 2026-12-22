package com.jinyule.mirror.sender.vd;

import static com.jinyule.mirror.sender.vd.ShizukuStartWatch.CONFIRM_MS;
import static com.jinyule.mirror.sender.vd.ShizukuStartWatch.RESUME_GRACE_MS;
import static com.jinyule.mirror.sender.vd.ShizukuStartWatch.START_TIMEOUT_MS;
import static com.jinyule.mirror.sender.vd.ShizukuStartWatch.TRY_TTL_MS;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.sender.vd.ShizukuStartWatch.Phase;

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
        // 到点前的 ping 不算
        assertFalse(w.confirmDue(4_000 + CONFIRM_MS - 1));
        assertFalse(w.confirm(4_000 + CONFIRM_MS - 1));
        assertEquals(1, w.confirmWait(4_000 + CONFIRM_MS - 1));
        // 复检 R1：到点只说明该探活了，ping 通了才算成功
        assertEquals(Phase.CONFIRMING, w.phase(4_000 + CONFIRM_MS));
        assertTrue(w.confirmDue(4_000 + CONFIRM_MS));
        // 探活结果经监听回来；这里只是兜底，不每 1 ms 醒一次（复检 R3）
        assertEquals(ShizukuStartWatch.PROBE_RETRY_MS, w.recheckIn(4_000 + CONFIRM_MS));
        assertTrue(w.confirm(4_000 + CONFIRM_MS));
        assertEquals(Phase.STABLE, w.phase(4_000 + CONFIRM_MS));
        assertFalse(w.confirmDue(4_000 + CONFIRM_MS));
        assertEquals(-1, w.confirmWait(4_000 + CONFIRM_MS));
        assertEquals(-1, w.recheckIn(4_000 + CONFIRM_MS));
    }

    /** 复检 R1：服务 1 秒时已经退出，死亡通知晚于 2.5 秒才到（或到点探活时 ping 不通）：仍是又停了，不是成功。 */
    @Test
    public void lateDeathBeforeConfirmationIsStoppedAgain() {
        ShizukuStartWatch w = new ShizukuStartWatch();
        w.tryStart(0);
        w.received(1_000);
        assertTrue(w.confirmDue(1_000 + CONFIRM_MS));
        w.died(1_000 + CONFIRM_MS + 5_000);
        assertEquals(Phase.STOPPED_AGAIN, w.phase(1_000 + CONFIRM_MS + 5_000));
        assertEquals(1, w.tries());
    }

    /** B7 12:00 那次：页面显示 Service started，1 秒后服务端退出——不能算成功。 */
    @Test
    public void binderDyingRightAwayIsStoppedAgainNotSuccess() {
        ShizukuStartWatch w = new ShizukuStartWatch();
        w.tryStart(0);
        w.received(5_000);
        w.died(6_000);
        assertEquals(Phase.STOPPED_AGAIN, w.phase(6_000));
        // 结论留着，不会因为 10 秒超时变成别的；下一次变化是过期
        assertEquals(Phase.STOPPED_AGAIN, w.phase(300_000));
        assertEquals(TRY_TTL_MS, w.recheckIn(6_000));
        // 再去点一次启动：重新计时
        w.tryStart(10_000);
        assertEquals(Phase.WAITING, w.phase(10_000));
        assertEquals(2, w.tries());
        w.received(12_000);
        w.confirm(12_000 + CONFIRM_MS);
        assertEquals(Phase.STABLE, w.phase(12_000 + CONFIRM_MS));
    }

    /**
     * 二次复检 m1 残留：过期以后中间没人读阶段，新 binder 先到又很快退出——先按事件时间结算过期，
     * 旧的尝试次数不能续到新一轮（之后超时不会提前强调「重新配对」）。
     */
    @Test
    public void expiryIsSettledBeforeNewEventsWithoutReads() {
        ShizukuStartWatch w = new ShizukuStartWatch();
        w.tryStart(0);
        w.tryStart(1_000);
        w.received(2_000);
        w.died(3_000);
        // 10 分钟后：中间没有 phase() / tryStart() 读取
        long t = 3_000 + TRY_TTL_MS + 60_000;
        w.received(t);
        w.died(t + 1_000);
        assertEquals(Phase.STOPPED_AGAIN, w.phase(t + 1_000));
        assertEquals(0, w.tries());
        w.tryStart(t + 2_000);
        assertEquals(1, w.tries());
        // 「没启动起来」过期后同样：先来一个死亡事件也不续旧次数
        ShizukuStartWatch n = new ShizukuStartWatch();
        n.tryStart(0);
        n.tryStart(1);
        n.died(1 + TRY_TTL_MS);
        n.tryStart(2 + TRY_TTL_MS);
        assertEquals(1, n.tries());
    }

    /** 复检 m1：「又停了」超过 10 分钟就过期，不再显示；再点启动从 1 次数起。 */
    @Test
    public void stoppedAgainExpiresWithItsTries() {
        ShizukuStartWatch w = new ShizukuStartWatch();
        w.tryStart(0);
        w.tryStart(1_000);
        w.received(2_000);
        w.died(3_000);
        assertEquals(Phase.STOPPED_AGAIN, w.phase(3_000 + TRY_TTL_MS - 1));
        assertEquals(1, w.recheckIn(3_000 + TRY_TTL_MS - 1));
        assertEquals(Phase.NONE, w.phase(3_000 + TRY_TTL_MS));
        assertEquals(0, w.tries());
        assertEquals(-1, w.recheckIn(3_000 + TRY_TTL_MS));
        w.tryStart(3_000 + TRY_TTL_MS + 5);
        assertEquals(1, w.tries());
        // 没先查阶段、直接再点启动也一样不继承
        ShizukuStartWatch direct = new ShizukuStartWatch();
        direct.tryStart(0);
        direct.tryStart(1);
        direct.tryStart(1 + TRY_TTL_MS);
        assertEquals(1, direct.tries());
        // 没从镜投点过启动的「又停了」同样过期
        ShizukuStartWatch own = new ShizukuStartWatch();
        own.received(0);
        own.died(100);
        assertEquals(Phase.STOPPED_AGAIN, own.phase(100 + TRY_TTL_MS - 1));
        assertEquals(Phase.NONE, own.phase(100 + TRY_TTL_MS));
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
        w.confirm(1_000 + CONFIRM_MS);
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
        // 下一次变化是尝试过期；过期后次数清零
        assertEquals(TRY_TTL_MS - START_TIMEOUT_MS, w.recheckIn(START_TIMEOUT_MS));
        assertEquals(Phase.NONE, w.phase(TRY_TTL_MS));
        assertEquals(0, w.tries());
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
        again.confirm(2 + CONFIRM_MS);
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
        ok.confirm(60_300 + CONFIRM_MS);
        assertEquals(Phase.STABLE, ok.phase(60_300 + CONFIRM_MS));
    }

    @Test
    public void lateBinderAfterTimeoutStillCounts() {
        ShizukuStartWatch w = new ShizukuStartWatch();
        w.tryStart(0);
        assertEquals(Phase.NOT_STARTED, w.phase(30_000));
        w.received(31_000);
        assertEquals(Phase.CONFIRMING, w.phase(31_000));
        w.confirm(31_000 + CONFIRM_MS);
        assertEquals(Phase.STABLE, w.phase(31_000 + CONFIRM_MS));
    }

    @Test
    public void newServerBinderRestartsConfirmation() {
        ShizukuStartWatch w = new ShizukuStartWatch();
        w.received(0);
        w.received(2_000); // 服务端重启过，换了一个 binder
        // 旧 binder 的到点探活不能替新 binder 确认
        assertFalse(w.confirm(CONFIRM_MS));
        assertEquals(Phase.CONFIRMING, w.phase(CONFIRM_MS));
        w.confirm(2_000 + CONFIRM_MS);
        assertEquals(Phase.STABLE, w.phase(2_000 + CONFIRM_MS));
    }

    @Test
    public void deathWithoutBinderIsIgnored() {
        ShizukuStartWatch w = new ShizukuStartWatch();
        w.died(100);
        assertEquals(Phase.NONE, w.phase(200));
    }
}
