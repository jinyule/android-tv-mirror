package com.local.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.local.mirror.sender.vd.builtin.VdBuiltinActions.Result;

import org.junit.Test;

/** 集成检视 A9：跨失败、跨进程重启的补偿。「进程被杀」= 丢掉 VdCompensation 对象，只留存储，下次新建一个接着做。 */
public class VdCompensationTest {
    static final class Mem implements VdCompensation.Store {
        Boolean auto;
        /** 开关的目标值（正式是 auto_prepare）。 */
        Boolean target;
        String step;
        boolean byUs;
        String original = "\u0000none";

        @Override public Boolean autoPending() { return auto; }
        @Override public void setAutoPending(Boolean t) { auto = t; }
        @Override public void beginAuto(boolean on) { target = on; auto = on; }
        @Override public String noExpiryPending() { return step; }
        @Override public void setNoExpiryPending(String s) { step = s; }
        @Override public boolean noExpiryByUs() { return byUs; }
        @Override public void setNoExpiryByUs(boolean v) { byUs = v; }
        @Override public String noExpiryOriginal() { return "\u0000none".equals(original) ? null : original; }
        @Override public void saveNoExpiryOriginal(String v) { original = v; }
    }

    /** 假助手：系统里的实际值；可以让某一步失败或「写进去了但读回失败」。 */
    static final class FakeSystem implements VdCompensation.Helper {
        boolean grant;
        boolean idle;
        String timeout = "604800000";
        boolean grantFails;
        /** 授予的结果码（grantFails 时用）。 */
        int grantCode = VdCompensation.GRANT_REFUSED;
        boolean idleFails;
        boolean putFails;
        /** 写进去了但返回失败（读回不对）。 */
        boolean putLies;
        /** 写 0 之前进程被杀（抛出来模拟）。 */
        boolean dieBeforePut;

        @Override
        public int grantSecureSettings(boolean g) {
            if (grantFails) return grantCode;
            grant = g;
            return VdCompensation.GRANT_OK;
        }

        @Override
        public boolean setIdleWhitelist(boolean a) {
            if (idleFails) return false;
            idle = a;
            return true;
        }

        @Override public String getConnectionTimeout() { return timeout; }

        @Override
        public boolean putConnectionTimeout(String v) {
            if (dieBeforePut) throw new IllegalStateException("进程被杀");
            if (putFails) return false;
            timeout = v;
            return !putLies;
        }
    }

    private final Mem store = new Mem();
    private final FakeSystem sys = new FakeSystem();

    @Test
    public void autoOffWithoutHelperIsRevokedWhenReady() {
        sys.grant = true;
        sys.idle = true;
        assertEquals(Result.NOT_READY, new VdCompensation(store).setAuto(null, false));
        assertEquals(Boolean.FALSE, store.auto);
        // 进程重启后助手就绪：补撤
        assertEquals(Result.OK, new VdCompensation(store).resume(sys));
        assertFalse(sys.grant);
        assertFalse(sys.idle);
        assertNull(store.auto);
    }

    @Test
    public void partialRevokeStaysPendingUntilBothAreDone() {
        sys.grant = true;
        sys.idle = true;
        sys.idleFails = true;
        assertEquals(Result.PARTIAL, new VdCompensation(store).setAuto(sys, false));
        assertFalse(sys.grant);
        assertEquals(Boolean.FALSE, store.auto);
        sys.idleFails = false;
        assertEquals(Result.OK, new VdCompensation(store).resume(sys));
        assertFalse(sys.idle);
        assertNull(store.auto);
        // 没有待办时 resume 什么都不做
        assertNull(new VdCompensation(store).resume(sys));
    }

    @Test
    public void refusedGrantClearsThePending() {
        sys.grantFails = true;
        assertEquals(Result.REFUSED, new VdCompensation(store).setAuto(sys, true));
        assertNull(store.auto);
    }

    @Test
    public void killedBeforeWritingZeroStillKnowsTheOriginal() throws Exception {
        sys.dieBeforePut = true;
        try {
            new VdCompensation(store).noExpiryOn(sys);
        } catch (Exception expected) {
        }
        // 写 0 之前就已经落盘：原值、是镜投改的、待办 ON
        assertEquals("604800000", store.original);
        assertTrue(store.byUs);
        assertEquals(VdCompensation.ON, store.step);
        sys.dieBeforePut = false;
        new VdCompensation(store).resume(sys);
        assertEquals("0", sys.timeout);
        assertNull(store.step);
        // 关掉时恢复原值，而不是把 0 当系统设置
        assertEquals(Result.OK, new VdCompensation(store).noExpiryOff(sys));
        assertEquals("604800000", sys.timeout);
        assertFalse(store.byUs);
    }

    @Test
    public void writtenButReadBackFailedIsConfirmedByActualState() throws Exception {
        sys.putLies = true;
        assertEquals(Result.FAILED, new VdCompensation(store).noExpiryOn(sys));
        assertEquals("0", sys.timeout);
        // 读到实际值时有待办：不清「是镜投改的」
        assertTrue(new VdCompensation(store).observe("0"));
        sys.putLies = false;
        new VdCompensation(store).resume(sys);
        assertNull(store.step);
        assertTrue(store.byUs);
    }

    @Test
    public void failedWriteKeepsByUsWhileRetrying() throws Exception {
        sys.putFails = true;
        assertEquals(Result.FAILED, new VdCompensation(store).noExpiryOn(sys));
        // 实际还不是 0，但待办没完：observe 不清 byUs（否则之后写成 0 会被当成系统设置）
        assertFalse(new VdCompensation(store).observe("604800000"));
        assertTrue(store.byUs);
        sys.putFails = false;
        new VdCompensation(store).resume(sys);
        assertEquals("0", sys.timeout);
        assertTrue(new VdCompensation(store).observe("0"));
    }

    @Test
    public void failedRestoreIsRetriedWhenReady() throws Exception {
        new VdCompensation(store).noExpiryOn(sys);
        sys.putFails = true;
        assertEquals(Result.FAILED, new VdCompensation(store).noExpiryOff(sys));
        assertEquals(VdCompensation.OFF, store.step);
        assertTrue(new VdCompensation(store).noExpiryPending());
        sys.putFails = false;
        new VdCompensation(store).resume(sys);
        assertEquals("604800000", sys.timeout);
        assertFalse(store.byUs);
        assertNull(store.step);
    }

    @Test
    public void restoreThatActuallyLandedIsConfirmedWithoutRewriting() throws Exception {
        new VdCompensation(store).noExpiryOn(sys);
        sys.putLies = true;
        assertEquals(Result.FAILED, new VdCompensation(store).noExpiryOff(sys));
        assertEquals("604800000", sys.timeout);
        sys.putLies = false;
        sys.putFails = true;
        new VdCompensation(store).resume(sys);
        assertNull(store.step);
        assertFalse(store.byUs);
    }

    @Test
    public void alreadyZeroIsNotOurs() throws Exception {
        sys.timeout = "0";
        assertEquals(Result.OK, new VdCompensation(store).noExpiryOn(sys));
        assertFalse(store.byUs);
        assertNull(store.step);
        assertFalse(new VdCompensation(store).observe("0"));
    }

    @Test
    public void observeClearsByUsOnceSomeoneElseChangedIt() throws Exception {
        new VdCompensation(store).noExpiryOn(sys);
        assertTrue(new VdCompensation(store).observe("0"));
        assertFalse(new VdCompensation(store).observe("3600000"));
        assertFalse(store.byUs);
    }

    // ---- 复检 F11 ----

    @Test
    public void switchingOffRecordsTargetAndPendingBeforeTheHelper() {
        sys.grant = true;
        sys.idle = true;
        // 用户拨关：目标和待办一次落盘，然后进程在取助手时被杀
        new VdCompensation(store).beginAuto(false);
        assertEquals(Boolean.FALSE, store.target);
        assertEquals(Boolean.FALSE, store.auto);
        // 重启后就绪：仍知道要撤
        assertEquals(Result.OK, new VdCompensation(store).resume(sys));
        assertFalse(sys.grant);
        assertFalse(sys.idle);
        assertNull(store.auto);
    }

    @Test
    public void timedOutOrFailedGrantIsNotRefusalAndSkipsTheWhitelist() {
        for (int code : new int[]{VdCompensation.GRANT_TIMED_OUT, VdCompensation.GRANT_FAILED}) {
            Mem m = new Mem();
            FakeSystem f = new FakeSystem();
            f.grantFails = true;
            f.grantCode = code;
            new VdCompensation(m).beginAuto(true);
            assertEquals(Result.FAILED, new VdCompensation(m).setAuto(f, true));
            // 不当成被拒：待办留着，白名单没加
            assertEquals(Boolean.TRUE, m.auto);
            assertFalse(f.idle);
            // 下次就绪重试成功
            f.grantFails = false;
            assertEquals(Result.OK, new VdCompensation(m).resume(f));
            assertTrue(f.grant);
            assertTrue(f.idle);
            assertNull(m.auto);
        }
    }

    @Test
    public void refusedGrantLeavesNoWhitelistBehind() {
        sys.grantFails = true;
        sys.grantCode = VdCompensation.GRANT_REFUSED;
        assertEquals(Result.REFUSED, new VdCompensation(store).setAuto(sys, true));
        assertFalse(sys.idle);
        assertNull(store.auto);
    }

    @Test
    public void unpairWithoutHelperStillRestoresTheOriginalLater() throws Exception {
        // 此前成功写了 0：没有待办
        assertEquals(Result.OK, new VdCompensation(store).noExpiryOn(sys));
        assertNull(store.step);
        // 解除配对：取助手之前转成「恢复原值」待办；拿不到助手，原值和待办留着（clearAfterUnpair 看 noExpiryPending）
        new VdCompensation(store).beginUnpair();
        assertEquals(VdCompensation.OFF, store.step);
        assertTrue(new VdCompensation(store).noExpiryPending());
        assertEquals("604800000", store.original);
        // 下次配对就绪：恢复原值
        new VdCompensation(store).resume(sys);
        assertEquals("604800000", sys.timeout);
        assertNull(store.step);
        assertFalse(store.byUs);
    }

    @Test
    public void unfinishedOnAtUnpairBecomesRestoreNotAnotherZero() {
        sys.dieBeforePut = true;
        try {
            new VdCompensation(store).noExpiryOn(sys);
        } catch (Exception expected) {
        }
        assertEquals(VdCompensation.ON, store.step);
        sys.dieBeforePut = false;
        new VdCompensation(store).beginUnpair();
        assertEquals(VdCompensation.OFF, store.step);
        // 下次就绪：实际不是 0，不再补写 0
        assertTrue(new VdCompensation(store).resumeNoExpiry(sys));
        assertEquals("604800000", sys.timeout);
        assertNull(store.step);
        assertFalse(store.byUs);
    }

    @Test
    public void unpairDoesNotTouchValuesTheMirrorDidNotWrite() throws Exception {
        sys.timeout = "0";
        new VdCompensation(store).noExpiryOn(sys);
        new VdCompensation(store).beginUnpair();
        assertNull(store.step);
        assertTrue(new VdCompensation(store).resumeNoExpiry(sys));
        assertEquals("0", sys.timeout);
        // 镜投写的 0 之后别人改成了别的值：解除时按实际值确认，不覆盖
        Mem m = new Mem();
        FakeSystem f = new FakeSystem();
        new VdCompensation(m).noExpiryOn(f);
        f.timeout = "3600000";
        new VdCompensation(m).beginUnpair();
        assertTrue(new VdCompensation(m).resumeNoExpiry(f));
        assertEquals("3600000", f.timeout);
        assertFalse(m.byUs);
    }
}
