package com.jinyule.mirror.sender.vd.builtin;

import com.jinyule.mirror.sender.vd.ShellOps;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions.Result;

/**
 * 系统授权和授权超时的补偿（集成检视 A9）：动系统之前先把「要做成什么」和原值落盘，做完、并按实际系统状态确认之后才清掉；
 * 中途失败、进程被杀，下次助手就绪时按实际状态重试或回滚。纯逻辑，单测用内存存储和假助手。
 *
 * <ul>
 *   <li>「重启后自动准备」：待办 = 目标开 / 关。授权和电池白名单两项都成（或授予被系统拒绝）才清。</li>
 *   <li>「不让配对过期」开：先记原值、记「是镜投改的」、记待办 ON，再写 0；就绪时实际已是 0 就算完成，否则再写一次。</li>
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

        boolean setNoExpiryPending(String step);

        boolean noExpiryByUs();

        boolean setNoExpiryByUs(boolean v);

        /** 原值：null = 键不存在（系统默认）。 */
        String noExpiryOriginal();

        boolean saveNoExpiryOriginal(String v);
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
            // 已经是 0（不管是谁改的）：不动，按实际值显示（设计决策 8）
            store.setNoExpiryPending(null);
            return Result.OK;
        }
        // 先落盘原值、「是镜投改的」和待办，再动系统：写完之前被杀也能恢复原值
        if (!store.saveNoExpiryOriginal(actual) || !store.setNoExpiryByUs(true) || !store.setNoExpiryPending(ON)) {
            return Result.FAILED;
        }
        if (!h.putConnectionTimeout("0")) return Result.FAILED;
        store.setNoExpiryPending(null);
        return Result.OK;
    }

    Result noExpiryOff(Helper h) throws Exception {
        if (!store.setNoExpiryPending(OFF)) return Result.FAILED;
        String restore = RecoveryPolicy.restoreValue(store.noExpiryByUs(), store.noExpiryOriginal());
        if (!h.putConnectionTimeout(restore)) return Result.FAILED;
        store.setNoExpiryByUs(false);
        store.setNoExpiryPending(null);
        return Result.OK;
    }

    /** 读到实际值后更新「是镜投改的」：有待办时不动（还没确认完）；实际不是 0 就不是镜投改的了。返回显示用的 byUs。 */
    boolean observe(String actual) {
        boolean zero = RecoveryPolicy.isZero(actual);
        if (store.noExpiryPending() == null && !zero && store.noExpiryByUs()) store.setNoExpiryByUs(false);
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
            String actual = h.getConnectionTimeout();
            boolean zero = RecoveryPolicy.isZero(actual);
            if (ON.equals(step)) {
                // 崩溃期间用户改过值，不能把旧的开启意图重放到新设置上。
                if (!zero && !java.util.Objects.equals(actual, store.noExpiryOriginal())) {
                    if (store.setNoExpiryByUs(false)) store.setNoExpiryPending(null);
                } else if (zero || h.putConnectionTimeout("0")) {
                    store.setNoExpiryPending(null);
                }
            } else if (!zero) {
                // 已经不是 0：恢复其实做成了（或别人改了），不再动
                store.setNoExpiryByUs(false);
                store.setNoExpiryPending(null);
            } else {
                noExpiryOff(h);
            }
        } catch (Exception ignored) {
            // 留着待办，下次就绪再试
        }
        return store.noExpiryPending() == null;
    }

    /**
     * 复检 F11 / M4：解除配对开始时（取助手之前）把属于镜投的授权超时状态转成「恢复原值」待办，并登记撤销授权和白名单：是镜投写的 0（不论写完没有），
     * 待办改成 OFF，原值留着。这样拿不到助手、收回中途失败或被杀，下次配对就绪后都会恢复原值，而不是丢掉原值或补写 0。
     */
    boolean beginUnpair() {
        boolean ok = true;
        if (store.noExpiryByUs() || ON.equals(store.noExpiryPending())) ok = store.setNoExpiryPending(OFF);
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
