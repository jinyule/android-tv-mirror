package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 复检 F12：等待续期的标志和本轮结算之间不漏唤醒、不重复。 */
public class RenewWaitTest {
    private final RenewWait wait = new RenewWait();

    @Test
    public void settlementAfterRegistrationTriggersOneRecheck() {
        assertTrue(wait.deferIfPreparing(() -> true));
        assertTrue(wait.settled(false));
        // 只认领一次
        assertFalse(wait.settled(false));
    }

    @Test
    public void settlementBetweenCheckAndRegistrationIsNotLost() {
        // 旧写法：先查 preparing（true），助手这时结算、onChanged 看到标志还是 false，再置标志 → 永远等不到
        // 新写法：先登记；结算在「登记之后、查 preparing 之前」到达并认领，查到的已不在准备
        boolean[] posted = {false};
        boolean deferred = wait.deferIfPreparing(() -> {
            posted[0] = wait.settled(false);
            return false;
        });
        assertTrue(posted[0]);
        // 结算已经排了重判：这次不再做，免得续两次
        assertTrue(deferred);
        assertFalse(wait.waiting());
    }

    @Test
    public void notPreparingProceedsWithoutLeavingARegistration() {
        assertFalse(wait.deferIfPreparing(() -> false));
        assertFalse(wait.waiting());
        assertFalse(wait.settled(false));
    }

    @Test
    public void stillPreparingKeepsTheRegistration() {
        assertTrue(wait.deferIfPreparing(() -> true));
        assertFalse(wait.settled(true));
        assertTrue(wait.waiting());
        assertTrue(wait.settled(false));
    }

    /** 复检 m3：touchAdbd 说「正在准备」之后、登记之前那一轮已经结算：要马上重判，不能只记推迟。 */
    @Test
    public void preparingSkipWhoseRoundAlreadySettledAsksForARecheck() {
        // 结算发生在登记之前：那时没有登记，结算什么都没排
        assertFalse(wait.settled(false));
        // 登记时已经不在准备：要调用方马上重判
        assertTrue(wait.recheckAfterPreparingSkip(() -> false));
        assertFalse(wait.waiting());
    }

    @Test
    public void preparingSkipWhileStillPreparingWaitsForTheSettlement() {
        assertFalse(wait.recheckAfterPreparingSkip(() -> true));
        assertTrue(wait.settled(false));
    }
}
