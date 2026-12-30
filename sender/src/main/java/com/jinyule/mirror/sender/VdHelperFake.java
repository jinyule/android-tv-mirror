package com.jinyule.mirror.sender;

import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.Grant;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.Helper;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.NoExpiry;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.Pairing;

import java.util.ArrayList;
import java.util.List;

/**
 * 假的镜投助手引擎（IMPL-SPEC §12.10.13；WP-P1-UI-B）：实现 P1-ENG-A 的 {@link VdBuiltinActions}，状态都在内存里，
 * 动作按设定的延时成功或失败。debug 夹具（{@link VdHelperFixture}）和单测用它；正式界面直接用
 * {@link com.jinyule.mirror.sender.vd.builtin.VdBuiltin#get}。
 */
final class VdHelperFake implements VdBuiltinActions {
    /** 延时执行（主线程）；单测里直接执行。 */
    interface Scheduler {
        void later(long delayMs, Runnable r);
    }

    private final Scheduler scheduler;
    private final List<Listener> listeners = new ArrayList<>();
    private VdBuiltinSnapshot snapshot;

    /** 准备要多久（毫秒）、能不能成。 */
    long prepareMs = 1200;
    boolean prepareSucceeds = true;
    /** 经助手执行的几项结果（单测用来模拟失败）。 */
    Result expiryResult = Result.OK;
    Result grantResult = Result.OK;
    Result stopResult = Result.OK;
    long stopMs;
    Result unpairResult = Result.OK;
    final java.util.EnumSet<UnpairIssue> unpairIssues = java.util.EnumSet.noneOf(UnpairIssue.class);
    /** 动作记录（单测核对顺序）。 */
    final List<String> log = new ArrayList<>();

    VdHelperFake(Scheduler scheduler, VdBuiltinSnapshot initial) {
        this.scheduler = scheduler;
        this.snapshot = initial;
    }

    /** 夹具用：主线程延时。 */
    static VdHelperFake onMain(VdBuiltinSnapshot initial) {
        android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
        return new VdHelperFake((ms, r) -> main.postDelayed(r, ms), initial);
    }

    void set(VdBuiltinSnapshot s) {
        snapshot = s;
        for (Listener l : new ArrayList<>(listeners)) l.onSnapshot(s);
    }

    private VdBuiltinSnapshot.Builder b() {
        return snapshot.toBuilder();
    }

    private void reply(Done done, Result r, long delay) {
        if (done != null) scheduler.later(delay, () -> done.onDone(r));
    }

    /** 助手没在运行就先准备一轮，再做 {@code then}；准备不成回 NOT_READY（同正式接口的约定）。 */
    private void withHelper(Done done, Runnable then) {
        if (snapshot.ready()) {
            then.run();
            return;
        }
        if (!snapshot.paired() || snapshot.revoked() || snapshot.keyBad()) {
            reply(done, Result.NOT_READY, 0);
            return;
        }
        set(b().helper(Helper.PREPARING, 1, false, false, VdBuiltinSnapshot.FailCause.NONE).stoppedByUser(false).build());
        scheduler.later(prepareMs, () -> {
            if (!prepareSucceeds) {
                set(b().helper(Helper.FAILED, 0, false, false, VdBuiltinSnapshot.FailCause.NO_HANDOFF).build());
                if (done != null) done.onDone(Result.NOT_READY);
                return;
            }
            set(b().helper(Helper.READY, 0, false, false, VdBuiltinSnapshot.FailCause.NONE).build());
            then.run();
        });
    }

    @Override public VdBuiltinSnapshot snapshot() { return snapshot; }

    @Override public void addListener(Listener l) {
        if (!listeners.contains(l)) listeners.add(l);
        VdBuiltinSnapshot s = snapshot;
        scheduler.later(0, () -> l.onSnapshot(s));
    }

    @Override public void removeListener(Listener l) { listeners.remove(l); }

    @Override public void prepare(Trigger why) {
        log.add("prepare:" + why);
        if (snapshot.ready() || snapshot.launching()) return;
        withHelper(null, () -> { });
    }

    @Override public void stopHelper(Done done) {
        log.add("stop");
        if (stopResult != Result.FAILED) {
            set(b().helper(Helper.IDLE, 0, false, false, VdBuiltinSnapshot.FailCause.NONE).stoppedByUser(true).build());
        }
        reply(done, stopResult, stopMs);
    }

    @Override public void setAutoPrepare(boolean on, Done done) {
        log.add(on ? "grant" : "revoke");
        // 同正式引擎：先记下选择（助手准备不成回 NOT_READY，选择留着；开的那一半由引擎在助手就绪后补上）
        set(b().autoPrepare(on).build());
        withHelper(done, () -> scheduler.later(300, () -> {
            if (on && grantResult == Result.REFUSED) set(b().autoPrepare(true).secureSettings(Grant.REFUSED).build());
            else if (grantResult == Result.OK) {
                set(b().autoPrepare(on).secureSettings(on ? Grant.GRANTED : Grant.NOT_GRANTED).idleWhitelisted(on)
                        .build());
            }
            if (done != null) done.onDone(grantResult);
        }));
    }

    @Override public void setNoExpiry(boolean on, Done done) {
        log.add(on ? "expiry0" : "expiryRestore");
        withHelper(done, () -> scheduler.later(300, () -> {
            if (expiryResult == Result.UNVERIFIED && on) {
                set(b().noExpiry(NoExpiry.ON_UNVERIFIED, System.currentTimeMillis()).build());
            } else if (expiryResult == Result.OK || expiryResult == Result.DEFAULTED) {
                set(b().noExpiry(on ? NoExpiry.ON_BY_MIRROR : NoExpiry.OFF, System.currentTimeMillis()).build());
            }
            if (done != null) done.onDone(expiryResult);
        }));
    }

    @Override public void refreshNoExpiry() {
        log.add("readExpiry");
    }

    @Override public void setSilentRenew(boolean on) {
        set(b().silentRenew(on).build());
    }

    @Override public void unpair(Done done) {
        log.add("unpair");
        Runnable finish = () -> {
            // 模拟清掉配对标记；「重启后自动准备」这个选择回到默认（开）
            VdBuiltinSnapshot.Builder n = b().pairing(Pairing.UNPAIRED)
                    .helper(Helper.IDLE, 0, false, false, VdBuiltinSnapshot.FailCause.NONE).autoPrepare(true);
            if (unpairResult == Result.OK) {
                n.secureSettings(Grant.NOT_GRANTED).idleWhitelisted(false);
                if (snapshot.noExpiry == NoExpiry.ON_BY_MIRROR) n.noExpiry(NoExpiry.OFF, System.currentTimeMillis());
            }
            set(n.build());
        };
        if (!snapshot.ready() && (!snapshot.paired() || snapshot.revoked() || snapshot.keyBad() || !prepareSucceeds)) {
            finish.run();
            reply(done, Result.PARTIAL, 300);
            return;
        }
        withHelper(done, () -> scheduler.later(300, () -> {
            finish.run();
            if (done != null) {
                java.util.EnumSet<UnpairIssue> issues = unpairIssues.clone();
                if (unpairResult == Result.OK && snapshot.noExpiry == NoExpiry.ON_UNVERIFIED) {
                    issues.add(UnpairIssue.EXPIRY);
                }
                if (!issues.isEmpty()) done.onUnpaired(issues);
                else done.onDone(unpairResult);
            }
        }));
    }

    @Override public void beginPairing() { log.add("beginPairing"); }

    @Override public void endPairing() { log.add("endPairing"); }

    @Override public void touchPairing() { log.add("touchPairing"); }

    @Override public void submitPairingCode(String code, Integer port) { log.add("submit"); }
}
