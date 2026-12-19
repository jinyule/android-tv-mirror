package com.local.mirror.sender.vd.builtin;

import com.local.mirror.sender.vd.builtin.VdBuiltinActions.Result;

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

        void setAutoPending(Boolean target);

        /** 「不让配对过期」待办：{@link #ON}、{@link #OFF}，没有为 null。 */
        String noExpiryPending();

        void setNoExpiryPending(String step);

        boolean noExpiryByUs();

        void setNoExpiryByUs(boolean v);

        /** 原值：null = 键不存在（系统默认）。 */
        String noExpiryOriginal();

        void saveNoExpiryOriginal(String v);
    }

    /** 经助手做的几件事（正式是 IVdService）。 */
    interface Helper {
        boolean setSecureSettingsGrant(boolean grant) throws Exception;

        boolean setIdleWhitelist(boolean add) throws Exception;

        String getConnectionTimeout() throws Exception;

        boolean putConnectionTimeout(String value) throws Exception;
    }

    static final String ON = "ON";
    static final String OFF = "OFF";

    private final Store store;

    VdCompensation(Store store) {
        this.store = store;
    }

    // ---- 重启后自动准备 ----

    /** 先记待办；助手不在时留着待办，返回 NOT_READY。授予被系统拒绝返回 REFUSED（清待办，调用方关开关）。 */
    Result setAuto(Helper h, boolean on) {
        store.setAutoPending(on);
        if (h == null) return Result.NOT_READY;
        boolean grantOk;
        boolean idleOk;
        try {
            grantOk = h.setSecureSettingsGrant(on);
            idleOk = h.setIdleWhitelist(on);
        } catch (Exception e) {
            return Result.FAILED;
        }
        if (on && !grantOk) {
            store.setAutoPending(null);
            return Result.REFUSED;
        }
        if (grantOk && idleOk) {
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
        store.saveNoExpiryOriginal(actual);
        store.setNoExpiryByUs(true);
        store.setNoExpiryPending(ON);
        if (!h.putConnectionTimeout("0")) return Result.FAILED;
        store.setNoExpiryPending(null);
        return Result.OK;
    }

    Result noExpiryOff(Helper h) throws Exception {
        store.setNoExpiryPending(OFF);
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
        String step = store.noExpiryPending();
        if (step != null) {
            try {
                String actual = h.getConnectionTimeout();
                boolean zero = RecoveryPolicy.isZero(actual);
                if (ON.equals(step)) {
                    if (zero || h.putConnectionTimeout("0")) store.setNoExpiryPending(null);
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
        }
        return auto;
    }

    /** 有没有还没确认完的待办（解除配对时决定要不要保留这几项记录）。 */
    boolean noExpiryPending() {
        return store.noExpiryPending() != null;
    }
}
