package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions.Result;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions.UnpairIssue;

import org.junit.Test;

import java.util.EnumSet;

/** 集成检视 A9：跨失败、跨进程重启的补偿。「进程被杀」= 丢掉 VdCompensation 对象，只留存储，下次新建一个接着做。 */
public class VdCompensationTest {
    static class Mem implements VdCompensation.Store {
        Boolean auto;
        /** 开关的目标值（正式是 auto_prepare）。 */
        Boolean target;
        String step;
        boolean byUs;
        String original = "\u0000none";

        /** 拒绝记录（正式是 grant_refused）。 */
        boolean refused;
        /** 模拟落盘失败（commit 返回 false）：写不进去。 */
        boolean failWrites;
        /** 只让拒绝记录写不进去。 */
        boolean failRefuse;
        /** 一次落盘写了几项（看拒绝是不是一次写完）。 */
        final java.util.List<String> commits = new java.util.ArrayList<>();

        @Override public Boolean autoPending() { return auto; }
        @Override public boolean setAutoPending(Boolean t) { if (failWrites) return false; auto = t; commits.add("pending"); return true; }
        @Override public boolean beginAuto(boolean on) { if (failWrites) return false; target = on; auto = on; commits.add("begin"); return true; }

        @Override
        public boolean refuseAuto() {
            if (failWrites || failRefuse) return false;
            refused = true;
            target = false;
            auto = null;
            commits.add("refuse");
            return true;
        }

        @Override public String noExpiryPending() { return step; }
        @Override public boolean noExpiryByUs() { return byUs; }
        @Override public String noExpiryOriginal() { return "\u0000none".equals(original) ? null : original; }
        @Override public boolean recordNoExpiry(String v, boolean confirmed, String s) {
            if (failWrites) return false;
            original = v;
            byUs = confirmed;
            step = s;
            return true;
        }
    }

    /** 假助手：系统里的实际值；可以让某一步失败或「写进去了但读回失败」。 */
    static class FakeSystem implements VdCompensation.Helper {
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

        @Override public String putConnectionTimeoutReadback(String v) {
            return putConnectionTimeout(v) ? String.valueOf(v) : null;
        }

        public boolean putConnectionTimeout(String v) {
            if (dieBeforePut) throw new IllegalStateException("进程被杀");
            if (putFails) return false;
            timeout = v;
            return !putLies;
        }
    }

    private final Mem store = new Mem();
    private final FakeSystem sys = new FakeSystem();

    @Test public void throwingGrantBlocksEnableButNeverSkipsBatteryRemoval() {
        FakeSystem h = new FakeSystem() {
            @Override public int grantSecureSettings(boolean on) { throw new IllegalStateException(); }
        };
        VdCompensation c = new VdCompensation(store);
        assertEquals(Result.FAILED, c.setAuto(h, true));
        assertFalse(h.idle);
        assertEquals(Boolean.TRUE, store.auto);
        h.idle = true;
        EnumSet<UnpairIssue> issues = c.planUnpair();
        c.revokeForUnpair(h, issues);
        assertFalse(h.idle);
        assertEquals(EnumSet.of(UnpairIssue.SECURE_SETTINGS), issues);
        assertEquals(Boolean.FALSE, store.auto);
    }

    @Test public void throwingBatteryRemovalPreservesGrantOutcomeAndPendingWork() {
        for (boolean throwGrant : new boolean[]{false, true}) {
            FakeSystem h = new FakeSystem() {
                @Override public int grantSecureSettings(boolean on) {
                    if (throwGrant) throw new IllegalStateException();
                    return super.grantSecureSettings(on);
                }
                @Override public boolean setIdleWhitelist(boolean on) {
                    idle = true; // 记录已尝试
                    throw new IllegalStateException();
                }
            };
            VdCompensation c = new VdCompensation(store);
            EnumSet<UnpairIssue> issues = c.planUnpair();
            c.revokeForUnpair(h, issues);
            assertTrue(h.idle);
            assertEquals(throwGrant ? EnumSet.of(UnpairIssue.BATTERY, UnpairIssue.SECURE_SETTINGS)
                    : EnumSet.of(UnpairIssue.BATTERY), issues);
            assertEquals(Boolean.FALSE, store.auto);
        }
    }

    /** 用户能在进程不在时自行改设置。直接解除和先就绪再解除，都不能替用户撤销。 */
    @Test public void userZeroBetweenIntentAndHelperSurvivesUnpair() throws Exception {
        for (boolean reopen : new boolean[]{false, true}) {
            for (String changed : new String[]{"0", "123456"}) {
                Mem m = new Mem();
                FakeSystem h = new FakeSystem();
                h.dieBeforePut = true;
                org.junit.Assert.assertThrows(IllegalStateException.class,
                        () -> new VdCompensation(m).noExpiryOn(h));
                h.dieBeforePut = false;
                h.timeout = changed;
                VdCompensation restart = new VdCompensation(m);
                if (reopen) {
                    assertEquals(!"0".equals(changed), restart.resumeNoExpiry(h));
                    assertFalse(restart.observe(changed));
                }
                assertTrue(restart.beginUnpair());
                assertEquals(!"0".equals(changed), restart.resumeNoExpiry(h));
                assertEquals(changed, h.timeout);
                assertFalse(m.byUs);
            }
        }
    }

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
        // 写 0 之前只记录原值和待办 ON
        assertEquals("604800000", store.original);
        assertFalse(store.byUs);
        assertEquals(VdCompensation.ON, store.step);
        sys.dieBeforePut = false;
        new VdCompensation(store).resume(sys);
        assertEquals("0", sys.timeout);
        assertNull(store.step);
        assertTrue(store.byUs);
        // 关掉时恢复原值，而不是把 0 当系统设置
        assertEquals(Result.OK, new VdCompensation(store).noExpiryOff(sys));
        assertEquals("604800000", sys.timeout);
        assertFalse(store.byUs);
    }

    @Test
    public void writtenButReadBackFailedCannotProveOwnership() throws Exception {
        sys.putLies = true;
        assertEquals(Result.UNVERIFIED, new VdCompensation(store).noExpiryOn(sys));
        assertEquals("0", sys.timeout);
        // 未收到写入确认，与用户自行改成 0 无法区分。
        assertFalse(new VdCompensation(store).observe("0"));
        sys.putLies = false;
        new VdCompensation(store).resume(sys);
        assertEquals(VdCompensation.VERIFY, store.step);
        assertEquals("604800000", store.original);
        assertFalse(store.byUs);
        assertTrue(new VdCompensation(store).beginUnpair());
        assertFalse(new VdCompensation(store).resumeNoExpiry(sys));
        assertEquals("0", sys.timeout);
    }

    @Test
    public void failedWriteOnlyClaimsOwnershipAfterSuccessfulRetry() throws Exception {
        sys.putFails = true;
        assertEquals(Result.UNVERIFIED, new VdCompensation(store).noExpiryOn(sys));
        assertFalse(new VdCompensation(store).observe("604800000"));
        assertFalse(store.byUs);
        assertEquals(VdCompensation.ON, store.step);
        sys.putFails = false;
        new VdCompensation(store).resume(sys);
        assertEquals("0", sys.timeout);
        assertTrue(new VdCompensation(store).observe("0"));
    }

    @Test
    public void failedRestoreIsRetriedWhenReady() throws Exception {
        new VdCompensation(store).noExpiryOn(sys);
        sys.putFails = true;
        assertEquals(Result.UNVERIFIED, new VdCompensation(store).noExpiryOff(sys));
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
        assertEquals(Result.UNVERIFIED, new VdCompensation(store).noExpiryOff(sys));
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
        assertEquals(Result.UNCHANGED, new VdCompensation(store).noExpiryOn(sys));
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
    public void unfinishedOnAtUnpairIsCancelled() {
        sys.dieBeforePut = true;
        try {
            new VdCompensation(store).noExpiryOn(sys);
        } catch (Exception expected) {
        }
        assertEquals(VdCompensation.ON, store.step);
        sys.dieBeforePut = false;
        new VdCompensation(store).beginUnpair();
        assertEquals(VdCompensation.VERIFY, store.step);
        assertFalse(store.byUs);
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

    // ---- 复检 M4 ----

    /** 解除配对拿不到助手：授权和白名单的撤销待办留着，下次配对就绪后补撤。 */
    @Test
    public void unpairWithoutHelperKeepsTheRevokePending() {
        sys.grant = true;
        sys.idle = true;
        assertTrue(new VdCompensation(store).beginUnpair());
        assertEquals(Boolean.FALSE, store.auto);
        assertTrue(new VdCompensation(store).autoPending());
        // 重新配对、就绪
        new VdCompensation(store).resume(sys);
        assertFalse(sys.grant);
        assertFalse(sys.idle);
        assertNull(store.auto);
    }

    /** 解除时只收回了一项：待办留着，不当成都收回了。 */
    @Test
    public void unpairPartialRevokeKeepsThePending() {
        sys.grant = true;
        sys.idle = true;
        sys.idleFails = true;
        new VdCompensation(store).beginUnpair();
        assertEquals(Result.PARTIAL, new VdCompensation(store).setAuto(sys, false));
        assertTrue(new VdCompensation(store).autoPending());
        assertTrue(sys.idle);
    }

    /** 被系统拒绝：拒绝、关开关、清待办一次落盘。 */
    @Test
    public void refusalIsPersistedInOneCommit() {
        sys.grantFails = true;
        sys.grantCode = VdCompensation.GRANT_REFUSED;
        new VdCompensation(store).beginAuto(true);
        store.commits.clear();
        assertEquals(Result.REFUSED, new VdCompensation(store).setAuto(sys, true));
        assertTrue(store.refused);
        assertEquals(Boolean.FALSE, store.target);
        assertNull(store.auto);
        // 预写待办一次，拒绝一次；拒绝的三项不分开写
        assertEquals(java.util.Arrays.asList("pending", "refuse"), store.commits);
    }

    /** 待办写不进去：不动系统。 */
    @Test
    public void failedPendingWriteDoesNotTouchTheSystem() throws Exception {
        store.failWrites = true;
        assertFalse(new VdCompensation(store).beginAuto(true));
        assertEquals(Result.FAILED, new VdCompensation(store).setAuto(sys, true));
        assertFalse(sys.grant);
        assertFalse(sys.idle);
        assertEquals(Result.SAVE_FAILED, new VdCompensation(store).noExpiryOn(sys));
        assertEquals("604800000", sys.timeout);
    }

    // ---- 夜间复检 M4 ----

    /** 解除时只撤回一项（权限撤了、白名单没移掉）：就绪补撤仍没撤完，开关又是开的，也不能授予、覆盖撤销待办。 */
    @Test
    public void unfinishedRevokeIsNotOverriddenByTheGrantWhenReady() {
        sys.grant = true;
        sys.idle = true;
        sys.idleFails = true;
        new VdCompensation(store).beginUnpair();
        assertEquals(Result.PARTIAL, new VdCompensation(store).setAuto(sys, false));
        assertFalse(sys.grant);
        // 下次就绪：补撤仍只撤得掉权限，白名单还是失败；开关开着、实际没授予
        assertNull(new VdCompensation(store).afterReady(sys, () -> !sys.grant));
        assertFalse("撤销没做完时不授予", sys.grant);
        assertEquals(Boolean.FALSE, store.auto);
        // 白名单能撤了：撤完之后才按开关授予
        sys.idleFails = false;
        assertEquals(Result.OK, new VdCompensation(store).afterReady(sys, () -> !sys.grant));
        assertTrue(sys.grant);
        assertTrue(sys.idle);
        assertNull(store.auto);
    }

    /** 补做的本来就是授予：不再授予第二次。 */
    @Test
    public void resumedGrantIsNotRepeated() {
        new VdCompensation(store).beginAuto(true);
        int[] calls = new int[1];
        assertNull(new VdCompensation(store).afterReady(sys, () -> {
            calls[0]++;
            return true;
        }));
        assertTrue(sys.grant);
        assertEquals(0, calls[0]);
    }

    /** 拒绝记录没落盘：不按「已拒绝」报，待办留着下次再试。 */
    @Test
    public void unrecordedRefusalIsReportedAsFailed() {
        sys.grantFails = true;
        sys.grantCode = VdCompensation.GRANT_REFUSED;
        new VdCompensation(store).beginAuto(true);
        store.failRefuse = true;
        assertEquals(Result.FAILED, new VdCompensation(store).setAuto(sys, true));
        assertFalse(store.refused);
        assertEquals(Boolean.TRUE, store.auto);
    }

    @Test public void userChangedTimeoutAfterCrashProperty() {
        com.jinyule.mirror.proto.testing.Prop.forAll("pending ON", 100, r -> {
            Mem mem = new Mem();
            FakeSystem system = new FakeSystem();
            system.putFails = true;
            try {
                assertEquals(Result.UNVERIFIED, new VdCompensation(mem).noExpiryOn(system));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            system.putFails = false;
            String changed = r.nextBoolean() ? null : Integer.toString(r.nextInt(1, 604799999));
            system.timeout = changed;
            VdCompensation recovered = new VdCompensation(mem);
            assertTrue(recovered.resumeNoExpiry(system));
            assertTrue(recovered.resumeNoExpiry(system));
            assertEquals(changed, system.timeout);
            assertFalse(mem.byUs);
        });
    }
}
