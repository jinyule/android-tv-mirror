package com.jinyule.mirror.sender.vd.builtin;

import com.jinyule.mirror.sender.vd.ShellOps;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions.Result;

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

        /** 「不让配对过期」待办：{@link #ON}、{@link #OFF}，没有为 null。 */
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

        boolean putConnectionTimeout(String value) throws Exception;
    }

    static final String ON = "ON";
    static final String OFF = "OFF";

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
        // 复检 M4：待办没落盘就不动系统（否则做到一半被杀就没有记录可补）
        if (!store.setAutoPending(on)) return Result.FAILED;
        if (h == null) return Result.NOT_READY;
        int grant;
        boolean idleOk;
        try {
            grant = h.grantSecureSettings(on);
            if (on && grant != GRANT_OK) {
                if (grant == GRANT_REFUSED) {
                    // 复检 M4：拒绝、开关关掉和清待办一次落盘（调用方不再分两次写）；没落盘就按失败报（夜间复检 M4），
                    // 待办留着，下次就绪再试一次、再记一次
                    return store.refuseAuto() ? Result.REFUSED : Result.FAILED;
                }
                return Result.FAILED;
            }
            idleOk = h.setIdleWhitelist(on);
        } catch (Exception e) {
            return Result.FAILED;
        }
        if (grant == GRANT_OK && idleOk) {
            store.setAutoPending(null);
            return Result.OK;
        }
        return Result.PARTIAL;
    }

    // ---- 不让配对过期 ----

    Result noExpiryOn(Helper h) throws Exception {
        String actual = h.getConnectionTimeout();
        if (RecoveryPolicy.isZero(actual)) {
            // 已经是 0 不认领。用户重新拨开时，取消之前未完成的撤销。
            return record(store.noExpiryOriginal(), store.noExpiryByUs(), null);
        }
        if (!store.recordNoExpiry(actual, false, ON)) {
            // SharedPreferences 即使 commit 失败也已更新内存，不能留下可自动执行的开启意图。
            store.recordNoExpiry(null, false, null);
            return Result.FAILED;
        }
        return applyOn(h);
    }

    private Result applyOn(Helper h) throws Exception {
        // 落盘期间或崩溃后，用户可能自行改动。即便已是 0，也无法据此认领。
        String original = store.noExpiryOriginal();
        String actual = h.getConnectionTimeout();
        if (RecoveryPolicy.isZero(actual)) return record(null, false, null);
        if (!java.util.Objects.equals(actual, original)) {
            store.recordNoExpiry(null, false, null);
            return Result.FAILED;
        }
        if (!h.putConnectionTimeout("0")) return Result.FAILED;
        return record(original, true, null);
    }

    Result noExpiryOff(Helper h) throws Exception {
        // 只有用户明确拨关才允许把非本应用设置的 0 恢复为系统默认。
        boolean ours = store.noExpiryByUs();
        String original = store.noExpiryOriginal();
        if (!store.recordNoExpiry(original, ours, OFF)) return Result.FAILED;
        if (RecoveryPolicy.isZero(h.getConnectionTimeout())
                && !h.putConnectionTimeout(RecoveryPolicy.restoreValue(ours, original))) return Result.FAILED;
        return record(null, false, null);
    }

    private Result record(String original, boolean confirmed, String step) {
        return store.recordNoExpiry(original, confirmed, step) ? Result.OK : Result.FAILED;
    }

    /** 一旦看到外部改动就放弃归属，后面即使又读到 0 也不能认领。 */
    boolean observe(String actual) {
        boolean zero = RecoveryPolicy.isZero(actual);
        if (ON.equals(store.noExpiryPending())) {
            if (zero || !java.util.Objects.equals(actual, store.noExpiryOriginal())) {
                store.recordNoExpiry(null, false, null);
            }
            return false;
        }
        if (!zero && (store.noExpiryByUs() || OFF.equals(store.noExpiryPending()))) {
            store.recordNoExpiry(null, false, null);
        }
        return store.noExpiryByUs() && zero;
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

    /** 按实际状态补做「不让配对过期」的待办；返回待办是否已经清掉（解除配对用来判断收回成没成）。 */
    boolean resumeNoExpiry(Helper h) {
        String step = store.noExpiryPending();
        if (step == null) return true;
        try {
            if (ON.equals(step)) {
                applyOn(h);
            } else if (OFF.equals(step)) {
                return noExpiryOff(h) == Result.OK;
            }
        } catch (Exception ignored) {
            // 留着待办，下次就绪再试
        }
        return store.noExpiryPending() == null;
    }

    /** 解除时取消未确认的开启意图，只有已确认写入才新增自动恢复待办。用户明确拨关的待办保留。 */
    boolean beginUnpair() {
        boolean ok = true;
        if (ON.equals(store.noExpiryPending())) ok = store.recordNoExpiry(null, false, null);
        else if (store.noExpiryByUs()) ok = store.recordNoExpiry(store.noExpiryOriginal(), true, OFF);
        // 复检 M4：授权和电池白名单两项也在取助手之前登记撤销；按实际收回结果清（都收回才清），拿不到助手就留着
        return store.setAutoPending(false) && ok;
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
