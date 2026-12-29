package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.testing.Prop;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions.Result;

import org.junit.Test;

/** 在真实补偿流程每次读写助手、每次同步提交之后丢掉进程。只保留系统值和存储。 */
public class VdExpiryCrashTest {
    private enum Cut {
        READ, PLAN, CHECK, WRITE_ZERO, CONFIRM, PLAN_UNPAIR, REVOKE_AUTO,
        PLAN_RESTORE, READ_RESTORE, RESTORE, CLEAR
    }

    // 与普通助手异常区分，确保 resumeNoExpiry 的 catch 不能让流程继续。
    private static final class Crash extends Error {}

    private static final class Fixture extends VdCompensationTest.Mem {
        final Cut cut;
        int index;
        int writes;

        Fixture(Cut cut) { this.cut = cut; }

        void reached(Cut node) {
            if (index > cut.ordinal()) return; // 已经重启
            assertEquals(Cut.values()[index++], node);
            if (node == cut) throw new Crash();
        }

        final VdCompensationTest.FakeSystem system = new VdCompensationTest.FakeSystem() {
            @Override public String getConnectionTimeout() {
                String result = super.getConnectionTimeout();
                reached(writes > 0 ? Cut.READ_RESTORE : step == null ? Cut.READ : Cut.CHECK);
                return result;
            }

            @Override public boolean putConnectionTimeout(String v) {
                boolean ok = super.putConnectionTimeout(v);
                writes++;
                reached("0".equals(v) ? Cut.WRITE_ZERO : Cut.RESTORE);
                return ok;
            }
        };

        @Override public boolean recordNoExpiry(String original, boolean confirmed, String pending) {
            boolean ok = super.recordNoExpiry(original, confirmed, pending);
            if (pending == null) reached(confirmed ? Cut.CONFIRM : Cut.CLEAR);
            else if (VdCompensation.ON.equals(pending)) reached(Cut.PLAN);
            else reached(auto == null ? Cut.PLAN_UNPAIR : Cut.PLAN_RESTORE);
            return ok;
        }

        @Override public boolean setAutoPending(Boolean value) {
            boolean ok = super.setAutoPending(value);
            reached(Cut.REVOKE_AUTO);
            return ok;
        }

        void interrupt(String original) {
            system.timeout = original;
            VdCompensation comp = new VdCompensation(this);
            assertThrows(cut.name(), Crash.class, () -> {
                assertEquals(Result.OK, comp.noExpiryOn(system));
                assertTrue(comp.beginUnpair());
                assertTrue(comp.resumeNoExpiry(system));
            });
        }

        void recover(boolean reopen) {
            VdCompensation comp = new VdCompensation(this);
            // 写指令已记录但没有确认时，当前的 0 可能由任一方写入。
            boolean unresolved = "0".equals(system.timeout) && VdCompensation.ON.equals(step);
            String saved = original;
            if (reopen) assertEquals(!unresolved, comp.resumeNoExpiry(system));
            assertTrue(comp.beginUnpair());
            assertEquals(!unresolved, comp.resumeNoExpiry(system));
            assertEquals(!unresolved, comp.resumeNoExpiry(system));
            assertEquals(unresolved, comp.noExpiryPending());
            if (unresolved) {
                assertEquals(VdCompensation.VERIFY, step);
                assertEquals(saved, original);
            }
            assertFalse(byUs);
        }
    }

    @Test public void everyInterruptionWithoutExternalChange() {
        for (Cut cut : Cut.values()) {
            for (String original : new String[]{null, "604800000"}) {
                for (boolean reopen : new boolean[]{true, false}) {
                    Fixture f = new Fixture(cut);
                    f.interrupt(original);
                    f.recover(reopen);
                    // 系统已写入但确认尚未落盘，与用户写 0 无法区分。
                    assertEquals(cut.name(), cut == Cut.WRITE_ZERO ? "0" : original, f.system.timeout);
                }
            }
        }
    }

    @Test public void interruptedTimeoutOwnershipProperty() {
        Prop.forAll("timeout ownership", 100, r -> {
            String original = r.nextBoolean() ? null : Integer.toString(r.nextInt(1, 604800000));
            String changed = Integer.toString(r.nextInt(604800001, 1000000000));
            for (Cut cut : Cut.values()) {
                for (boolean reopen : new boolean[]{true, false}) {
                    assertPreserved(cut, original, changed, reopen);
                    if (cut.ordinal() < Cut.CONFIRM.ordinal() || cut == Cut.CLEAR) {
                        assertPreserved(cut, original, "0", reopen);
                    }
                }
            }
        });
    }

    private static void assertPreserved(Cut cut, String original, String changed, boolean reopen) {
        Fixture f = new Fixture(cut);
        f.interrupt(original);
        int before = f.writes;
        f.system.timeout = changed;
        f.recover(reopen);
        assertEquals(cut.name(), changed, f.system.timeout);
        assertEquals(cut.name(), before, f.writes);
    }

    @Test public void explicitOffOfAnUnconfirmedZeroUsesTheSystemDefault() throws Exception {
        Fixture f = new Fixture(Cut.WRITE_ZERO);
        f.interrupt("604800000");
        assertEquals(Result.DEFAULTED, new VdCompensation(f).noExpiryOff(f.system));
        assertNull(f.system.timeout);
        assertFalse(f.byUs);
    }

    @Test public void changeDuringIntentCommitPreventsTheWrite() throws Exception {
        for (String changed : new String[]{"0", "123456"}) {
            VdCompensationTest.FakeSystem system = new VdCompensationTest.FakeSystem();
            system.dieBeforePut = true;
            VdCompensationTest.Mem disk = new VdCompensationTest.Mem() {
                @Override public boolean recordNoExpiry(String original, boolean confirmed, String step) {
                    if (VdCompensation.ON.equals(step)) system.timeout = changed;
                    return super.recordNoExpiry(original, confirmed, step);
                }
            };
            VdCompensation comp = new VdCompensation(disk);
            assertEquals("0".equals(changed) ? Result.UNVERIFIED : Result.FAILED, comp.noExpiryOn(system));
            assertFalse(disk.byUs);
            assertEquals("0".equals(changed) ? VdCompensation.VERIFY : null, disk.step);
            assertEquals(changed, system.timeout);
        }
    }

    @Test public void failedConfirmationCommitRetainsEvidenceWithoutOwnership() throws Exception {
        VdCompensationTest.Mem disk = new VdCompensationTest.Mem() {
            @Override public boolean recordNoExpiry(String original, boolean confirmed, String step) {
                return !confirmed && super.recordNoExpiry(original, false, step);
            }
        };
        VdCompensationTest.FakeSystem system = new VdCompensationTest.FakeSystem();
        assertEquals(Result.SAVE_FAILED, new VdCompensation(disk).noExpiryOn(system));
        assertEquals(VdCompensation.VERIFY, disk.step);
        assertEquals("604800000", disk.original);
        assertFalse(disk.byUs);
        VdCompensation restart = new VdCompensation(disk);
        assertFalse(restart.resumeNoExpiry(system));
        assertTrue(restart.beginUnpair());
        assertFalse(restart.resumeNoExpiry(system));
        assertEquals("0", system.timeout);
        assertFalse(disk.byUs);
    }
}
