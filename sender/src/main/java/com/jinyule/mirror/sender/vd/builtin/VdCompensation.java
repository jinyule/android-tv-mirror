package com.jinyule.mirror.sender.vd.builtin;

import com.jinyule.mirror.sender.vd.ShellOps;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions.Result;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions.UnpairIssue;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.NoExpiry;

import java.util.EnumSet;
import java.util.Objects;
import java.util.Set;

/**
 * 系统授权和授权超时的补偿（集成检视 A9）：动系统之前先把「要做成什么」和原值落盘，做完、并按实际系统状态确认之后才清掉；
 * 中途失败、进程被杀，下次助手就绪时按实际状态重试或回滚。纯逻辑，单测用内存存储和假助手。
 *
 * <ul>
 *   <li>「重启后自动准备」：待办 = 目标开 / 关。授权和电池白名单两项都成（或授予被系统拒绝）才清。</li>
 *   <li>「不让配对过期」开：原值和待办 ON 一次落盘，助手写入并读回成功后才能确认归属。</li>
 *   <li>「不让配对过期」关：先记待办 OFF，再写回原值；就绪时实际已不是 0 就算完成，否则再写一次。</li>
 * </ul>
 */
final class VdCompensation {
    /** 落盘的待办和记录（正式是引擎的 Prefs，commit 同步写）。 */
    interface Store {
        /** 「重启后自动准备」待办：目标值；没有待办为 null。 */
        Boolean autoPending();

        /** 返回是否落盘成功（复检 M4：动系统之前的预写失败就不动系统）。 */
        boolean setAutoPending(Boolean target);

        /**
         * 复检 M4：授予被系统明确拒绝时，「系统拒绝」、开关关掉和清待办在同一次落盘里写。返回是否落盘成功。
         */
        boolean refuseAuto();

        /**
         * 复检 F11：用户拨「重启后自动准备」时，开关的目标值和待办在同一次落盘里写（开时顺带清掉「系统拒绝」），在取助手之前做：
         * 之后不论在哪一步被杀，重启都能读到「要做成什么」并在就绪时补做。
         */
        boolean beginAuto(boolean on);

        /** 「不让配对过期」待办或待核实记录，没有为 null。 */
        String noExpiryPending();

        boolean noExpiryByUs();

        /** 原值：null = 键不存在（系统默认）。 */
        String noExpiryOriginal();

        /** 一次提交，避免崩溃后读到跨两次操作的原值、归属和待办。 */
        boolean recordNoExpiry(String original, boolean confirmed, String step);
    }

    /** 经助手做的几件事（正式是 IVdService）。 */
    interface Helper {
        /** 给 / 收回 WRITE_SECURE_SETTINGS，返回 {@link #GRANT_OK} 等（复检 F11：超时、失败和被系统拒绝分开）。 */
        int grantSecureSettings(boolean grant) throws Exception;

        boolean setIdleWhitelist(boolean add) throws Exception;

        String getConnectionTimeout() throws Exception;

        /** 命令成功后的读数，"null" 是缺键，null 是没有可靠读数。 */
        String putConnectionTimeoutReadback(String value) throws Exception;
    }

    static final String ON = "ON";
    static final String OFF = "OFF";
    /** 只有用户主动关闭（含可证明的旧 OFF）才允许在无法确认归属时恢复默认。 */
    static final String DEFAULT_OFF = "DEFAULT_OFF";
    /** 只保留线索，不是写指令。 */
    static final String VERIFY = "VERIFY";

    // 授予结果（就是助手经 IVdService.grantSecureSettings 传回的 ShellOps.GRANT_*）
    static final int GRANT_OK = ShellOps.GRANT_OK;
    /** 系统明确拒绝（有的 ROM 不让给这项权限）。 */
    static final int GRANT_REFUSED = ShellOps.GRANT_REFUSED;
    static final int GRANT_FAILED = ShellOps.GRANT_FAILED;
    static final int GRANT_TIMED_OUT = ShellOps.GRANT_TIMED_OUT;

    private final Store store;

    VdCompensation(Store store) {
        this.store = store;
    }

    // ---- 重启后自动准备 ----

    /** 用户拨开关：目标值和待办一起落盘（复检 F11），之后再取助手、调 {@link #setAuto}。 */
    boolean beginAuto(boolean on) {
        return store.beginAuto(on);
    }

    /**
     * 按目标做两项；待办由调用方先记（{@link #beginAuto}），这里再记一次（就绪补做的路径）。助手不在时留着待办，返回 NOT_READY。
     * 开：授予被系统明确拒绝返回 REFUSED（清待办，调用方关开关），白名单不动；授予超时或失败留着待办、白名单也不动，返回
     * FAILED（复检 F11：不能把超时当成拒绝，也不能在没授予时留下已生效的白名单）。关：两项都撤，都成才清待办。
     */
    Result setAuto(Helper h, boolean on) {
        return setAuto(h, on, null);
    }

    Result setAuto(Helper h, boolean on, Set<UnpairIssue> issues) {
        // 复检 M4：待办没落盘就不动系统（否则做到一半被杀就没有记录可补）
        if (!store.setAutoPending(on)) {
            if (issues != null) issues.add(UnpairIssue.STORAGE);
            return Result.FAILED;
        }
        if (h == null) return Result.NOT_READY;
        int grant;
        boolean idleOk;
        try {
            grant = h.grantSecureSettings(on);
            if (issues != null && grant == GRANT_OK) issues.remove(UnpairIssue.SECURE_SETTINGS);
            if (on && grant != GRANT_OK) {
                if (grant == GRANT_REFUSED) {
                    // 复检 M4：拒绝、开关关掉和清待办一次落盘（调用方不再分两次写）；没落盘就按失败报（夜间复检 M4），
                    // 待办留着，下次就绪再试一次、再记一次
                    return store.refuseAuto() ? Result.REFUSED : Result.FAILED;
                }
                return Result.FAILED;
            }
        } catch (Exception e) {
            if (on) return Result.FAILED;
            // 关闭时两次调用互不依赖。第一项应答丢失，仍要尝试移出白名单。
            grant = GRANT_FAILED;
        }
        try {
            idleOk = h.setIdleWhitelist(on);
            if (issues != null && idleOk) issues.remove(UnpairIssue.BATTERY);
        } catch (Exception e) {
            if (on) return Result.FAILED;
            idleOk = false;
        }
        if (grant == GRANT_OK && idleOk) {
            if (!store.setAutoPending(null)) {
                if (issues != null) issues.add(UnpairIssue.STORAGE);
                return Result.FAILED;
            }
            return Result.OK;
        }
        return Result.PARTIAL;
    }

    // ---- 不让配对过期 ----

    Result noExpiryOn(Helper h) throws Exception {
        String actual = h.getConnectionTimeout();
        if (RecoveryPolicy.isZero(actual)) {
            // 用户重新确认开：取消撤销，但不能把已有的 0 认作这次写入。
            boolean ours = store.noExpiryByUs() && "0".equals(actual);
            boolean uncertain = !ours && "0".equals(actual) && store.noExpiryPending() != null;
            if (!store.recordNoExpiry(ours || uncertain ? store.noExpiryOriginal() : null, ours,
                    uncertain ? VERIFY : null)) return Result.SAVE_FAILED;
            return uncertain ? Result.UNVERIFIED : Result.UNCHANGED;
        }
        if (!store.recordNoExpiry(actual, false, ON)) {
            // commit 失败时内存也可能变了，不留下可执行的开启计划。
            store.recordNoExpiry(null, false, null);
            return Result.SAVE_FAILED;
        }
        return applyOn(h);
    }

    private Result applyOn(Helper h) throws Exception {
        String original = store.noExpiryOriginal();
        String actual = h.getConnectionTimeout();
        if (!Objects.equals(actual, original)) {
            if (!observeChange(actual)) return Result.SAVE_FAILED;
            return RecoveryPolicy.isZero(actual) ? Result.UNVERIFIED : Result.FAILED;
        }
        Result write = writeTimeout(h, "0");
        if (write != Result.OK) return write;
        if (store.recordNoExpiry(original, true, null)) return Result.OK;
        // SharedPreferences 可能已经把 confirmed=true 暴露给当前进程。
        store.recordNoExpiry(original, false, VERIFY);
        return Result.SAVE_FAILED;
    }

    /** V55 主动关闭，无需再次确认。只有这个入口可以新建恢复默认的指令。 */
    Result noExpiryOff(Helper h) throws Exception {
        return restore(h, true);
    }

    private Result restore(Helper h, boolean manual) throws Exception {
        boolean ours = store.noExpiryByUs();
        String original = store.noExpiryOriginal();
        if (!manual && !ours && !DEFAULT_OFF.equals(store.noExpiryPending())) return Result.UNVERIFIED;
        // 也负责窄迁移旧主动 OFF。每次重试都先同步提交，失败时绝不执行。
        if (!store.recordNoExpiry(original, ours, ours ? OFF : DEFAULT_OFF)) return Result.SAVE_FAILED;
        String actual = h.getConnectionTimeout();
        Result result = Result.UNCHANGED;
        if ("0".equals(actual) || (manual && RecoveryPolicy.isZero(actual))) {
            // 镜投确认写入的是精确的 "0"。其他零字符串只能按当下主动拨关恢复默认。
            boolean restoreOriginal = ours && "0".equals(actual);
            if (!restoreOriginal && ours && !store.recordNoExpiry(null, false, DEFAULT_OFF)) {
                return Result.SAVE_FAILED;
            }
            Result write = writeTimeout(h, RecoveryPolicy.restoreValue(restoreOriginal, original));
            if (write != Result.OK) return write;
            result = restoreOriginal ? Result.OK : Result.DEFAULTED;
        }
        return store.recordNoExpiry(null, false, null) ? result : Result.SAVE_FAILED;
    }

    /** 在下一次刷新前同步失效旧计划。未读到有效值时仍按原来的补偿规则处理。 */
    private Result writeTimeout(Helper h, String target) throws Exception {
        String back = h.putConnectionTimeoutReadback(target);
        if (back == null) return Result.UNVERIFIED;
        if (String.valueOf(target).equals(back)) return Result.OK;
        String actual = "null".equals(back) ? null : back;
        return observeChange(actual) ? Result.UNVERIFIED : Result.SAVE_FAILED;
    }

    /** 只在引擎 work 队列上调用。助手返回 null 表示确实缺键；直读 null 不能传入。 */
    private boolean observeChange(String actual) {
        String pending = store.noExpiryPending();
        if (ON.equals(pending)) {
            if (Objects.equals(actual, store.noExpiryOriginal())) return true;
            if ("0".equals(actual)) return store.recordNoExpiry(store.noExpiryOriginal(), false, VERIFY);
        }
        if (!"0".equals(actual) && (store.noExpiryByUs() || pending != null)) {
            return store.recordNoExpiry(null, false, null);
        }
        return true;
    }

    NoExpiry observedState(String actual) {
        if (!observeChange(actual)) throw new IllegalStateException("授权超时记录保存失败");
        if ("0".equals(actual) && !store.noExpiryByUs() && store.noExpiryPending() != null) {
            return NoExpiry.ON_UNVERIFIED;
        }
        return RecoveryPolicy.noExpiry(actual, store.noExpiryByUs());
    }

    boolean observe(String actual) {
        return observedState(actual) == NoExpiry.ON_BY_MIRROR;
    }

    // ---- 就绪时补做 ----

    /**
     * 助手就绪时按实际状态补做没完成的待办。返回「重启后自动准备」这次的结果（没有待办为 null），REFUSED 由调用方关开关。
     */
    Result resume(Helper h) {
        Result auto = null;
        Boolean target = store.autoPending();
        if (target != null) auto = setAuto(h, target);
        resumeNoExpiry(h);
        return auto;
    }

    /**
     * 助手就绪时（复检 M4，夜间）：先按实际状态补做待办；补做的是撤销、而且撤完了（没有待办了），再由 wantGrant（就绪这一刻的
     * 开关、拒绝记录和实际授予状态）决定要不要授予。撤销还没做完时不授予，不覆盖撤销待办；补做的本来就是授予时不再授予一次。
     * 返回授予那一次的结果（没授予为 null）。
     */
    Result afterReady(Helper h, java.util.function.BooleanSupplier wantGrant) {
        Boolean target = store.autoPending();
        resume(h);
        if (Boolean.TRUE.equals(target)) return null;
        if (store.autoPending() != null) return null;
        return wantGrant.getAsBoolean() ? setAuto(h, true) : null;
    }

    /** VERIFY 只核实，不补写。未能排除遗留的 0 或保存失败，都不能报已恢复。 */
    boolean resumeNoExpiry(Helper h) {
        String step = store.noExpiryPending();
        if (step == null) return true;
        if (h == null) return false;
        try {
            if (VERIFY.equals(step)) {
                return observeChange(h.getConnectionTimeout()) && !noExpiryPending();
            }
            if (ON.equals(step)) {
                Result result = applyOn(h);
                return result != Result.SAVE_FAILED && !noExpiryPending();
            }
            if (OFF.equals(step) || DEFAULT_OFF.equals(step)) {
                Result result = restore(h, false);
                return result == Result.OK || result == Result.DEFAULTED || result == Result.UNCHANGED;
            }
        } catch (Exception ignored) {
            // 留着待办，下次就绪再试
        }
        return false;
    }

    /** 解除只撤销已确认的写入，保留主动关闭；未确认的开启只能转成只读核实。 */
    boolean beginUnpair() {
        return !planUnpair().contains(UnpairIssue.STORAGE);
    }

    EnumSet<UnpairIssue> planUnpair() {
        EnumSet<UnpairIssue> issues = EnumSet.of(UnpairIssue.SECURE_SETTINGS, UnpairIssue.BATTERY);
        boolean ok = true;
        String step = store.noExpiryPending();
        if (DEFAULT_OFF.equals(step)) ok = store.recordNoExpiry(store.noExpiryOriginal(), false, DEFAULT_OFF);
        else if (store.noExpiryByUs()) ok = store.recordNoExpiry(store.noExpiryOriginal(), true, OFF);
        else if (ON.equals(step)) ok = store.recordNoExpiry(store.noExpiryOriginal(), false, VERIFY);
        if (step != null || store.noExpiryByUs()) issues.add(UnpairIssue.EXPIRY);
        if (!store.setAutoPending(false) || !ok) issues.add(UnpairIssue.STORAGE);
        return issues;
    }

    /** 预写失败时不能据内存里的新状态执行，尤其不能在解除时重放开启。 */
    void revokeForUnpair(Helper h, Set<UnpairIssue> issues) {
        if (!issues.contains(UnpairIssue.STORAGE) && resumeNoExpiry(h)) issues.remove(UnpairIssue.EXPIRY);
        setAuto(h, false, issues);
    }

    /** 「重启后自动准备」有没有还没做完的待办（解除配对时决定要不要保留它）。 */
    boolean autoPending() {
        return store.autoPending() != null;
    }

    /** 有没有还没确认完的待办（解除配对时决定要不要保留这几项记录）。 */
    boolean noExpiryPending() {
        return store.noExpiryPending() != null;
    }
}
