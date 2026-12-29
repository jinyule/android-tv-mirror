package com.jinyule.mirror.sender.vd.builtin;

/**
 * 开机 / 更新后恢复（#28）、静默续期（#29）、「不让配对过期」显示与撤销（#25，设计决策 8）的纯判定。全部是静态纯函数。
 */
public final class RecoveryPolicy {
    private RecoveryPolicy() {
    }

    // ---- #28 开机 / 更新后恢复 ----

    /** 广播里最多做多久（§12.10.2：最长 50 秒；后台广播 60 秒才 ANR）。 */
    public static final long BOOT_BUDGET_MS = 50_000;

    /**
     * 开机 / 更新后要不要准备助手。返回 null 表示要做；否则返回不做的原因（记进快照，不给用户看）。
     * §12.10.2：已配对；「投什么」= 单独投；「重启后自动准备」开着。配对失效、钥匙坏了时连了也白连，不做。
     */
    public static String bootSkipReason(boolean supported, VdBuiltinSnapshot.Pairing pairing, boolean singleApp,
            boolean autoPrepare) {
        if (!supported) return "Android 11 及以下";
        if (pairing == VdBuiltinSnapshot.Pairing.UNPAIRED) return "没配对";
        if (pairing == VdBuiltinSnapshot.Pairing.REVOKED) return "配对失效";
        if (pairing == VdBuiltinSnapshot.Pairing.KEY_BAD) return "钥匙读不出";
        if (!singleApp) return "投什么不是单独投";
        if (!autoPrepare) return "重启后自动准备关着";
        return null;
    }

    /** 开机计数读不到时，开机多久以后到的 BOOT_COMPLETED 当补发（真开机一般几十秒内到，慢的 ROM 也在几分钟内）。 */
    public static final long BOOT_REPLAY_AFTER_MS = 10 * 60_000L;

    /**
     * 这条 BOOT_COMPLETED 是不是系统补发的、不是这次开机（走查 WALK-P1 #21，第 25 轮）：OriginOS 在 App 被强行停止后、
     * 下次进程启动时补发一条只给这个包的 BOOT_COMPLETED（紧接着 PACKAGE_UNSTOPPED），开机早就过了。
     * 按开机计数认：这次开机已经记过（开机恢复、更新后恢复或打开镜投时记下的开机计数和现在一样）就是补发；
     * 读不到开机计数（-1）时退到开机时长，超过 {@link #BOOT_REPLAY_AFTER_MS} 算补发。
     *
     * @param bootCount         现在的开机计数（Settings.Global.BOOT_COUNT；读不到为 -1）
     * @param recordedBootCount 上次记下的开机计数（没记过为负）
     * @param sinceBootMs       {@code SystemClock.elapsedRealtime()}
     */
    public static boolean bootReplay(int bootCount, int recordedBootCount, long sinceBootMs) {
        if (bootCount >= 0) return recordedBootCount == bootCount;
        return sinceBootMs > BOOT_REPLAY_AFTER_MS;
    }

    // ---- #29 静默续期 ----

    /** 距上次成功连接多久要续一次（§12.10.7：≥ 5 天；系统 7 天收回）。 */
    public static final long RENEW_AFTER_MS = 5L * 24 * 3600_000;
    /** 续期失败后至少隔多久再试（免得每次回前台都去连 adbd，R1b）。 */
    public static final long RENEW_RETRY_MS = 12L * 3600_000;

    public enum Renew {
        GO,
        DISABLED,
        /** 「不让配对过期」已经开着（实际值 0），不用续。 */
        NO_EXPIRY,
        NOT_PAIRED,
        /** 无线调试读到是关着的（读不到时按开着处理，连不上也只是一次失败）。 */
        WIRELESS_OFF,
        NOT_DUE,
        /** 上次续期失败不久。 */
        THROTTLED,
    }

    /**
     * @param wireless      无线调试：TRUE 开、FALSE 关、null 读不到
     * @param lastConnectAt 最近一次成功连上本机无线调试（墙上时间，0 = 没有记录）
     * @param lastTryAt     最近一次静默续期尝试（墙上时间，0 = 没有）
     */
    public static Renew renew(boolean enabled, VdBuiltinSnapshot.Pairing pairing, boolean noExpiryOn, Boolean wireless,
            long now, long lastConnectAt, long lastTryAt, boolean lastTryFailed) {
        if (!enabled) return Renew.DISABLED;
        if (pairing != VdBuiltinSnapshot.Pairing.PAIRED) return Renew.NOT_PAIRED;
        if (noExpiryOn) return Renew.NO_EXPIRY;
        if (Boolean.FALSE.equals(wireless)) return Renew.WIRELESS_OFF;
        // 时钟被往回拨过（lastConnectAt 在将来）：当作刚连过，等它走过去
        if (lastConnectAt > 0 && now - lastConnectAt < RENEW_AFTER_MS) return Renew.NOT_DUE;
        if (lastTryFailed && lastTryAt > 0 && now >= lastTryAt && now - lastTryAt < RENEW_RETRY_MS) return Renew.THROTTLED;
        return Renew.GO;
    }

    // ---- #25「不让配对过期」（adb_allowed_connection_time）----

    /**
     * 按系统实际值和「是不是镜投改的」算开关状态（§12.10.8 表）。
     *
     * @param actual       读到的实际值；null = 键不存在（系统默认 7 天）
     * @param changedByUs  记着「是镜投写的 0」
     */
    public static VdBuiltinSnapshot.NoExpiry noExpiry(String actual, boolean changedByUs) {
        if (!isZero(actual)) return VdBuiltinSnapshot.NoExpiry.OFF;
        return changedByUs ? VdBuiltinSnapshot.NoExpiry.ON_BY_MIRROR : VdBuiltinSnapshot.NoExpiry.ON_BY_SYSTEM;
    }

    /** 与助手的 settings get 解析约束一致。App 直读的 null 和非规范值都不是缺键证据。 */
    static boolean validTimeout(String value) {
        return value != null && value.matches("[0-9]{1,18}");
    }

    public static boolean isZero(String v) {
        if (v == null) return false;
        try {
            return Long.parseLong(v.trim()) == 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /**
     * 拨关时写回什么：是镜投改的就写回原值（原来是「系统默认」= null → 删键）；不是镜投改的（用户自己在开发者选项里开的）
     * 恢复成「系统默认」（删键），§12.10.8 表第 3 行。返回 null 表示删键。
     */
    public static String restoreValue(boolean changedByUs, String savedOriginal) {
        if (!changedByUs) return null;
        if (savedOriginal == null || isZero(savedOriginal)) return null;
        return savedOriginal.trim();
    }

    // ---- 选路输入：这台手机有没有无线调试（P12）、ROM 名单 ----

    /**
     * 这台手机有没有无线调试（P12；集成检视 M1）。照 Mika {@code WirelessDebuggingAvailability}：两条同时成立才算没有——
     * 解析不到无线调试设置页，并且 {@code adb_wifi_enabled} 这个键不存在。
     * <ul>
     * <li>键的值是 0 只说明此刻关着（原版安卓开机、断开 Wi‑Fi 时都会写 0），不算没有，走「要打开无线调试」；</li>
     * <li>读的时候抛异常（targetSdk 高时读隐藏键可能被拒）记为「不知道」，也不算没有；</li>
     * <li>不再按厂商（华为 / 荣耀）判断：有没有看设置页解析不解析得到。</li>
     * </ul>
     *
     * @param adbWifiEnabled 读到的值；键不存在时为 null
     * @param readFailed 读取抛了异常（这时 {@code adbWifiEnabled} 不作数）
     * @param canResolveWdPage 解析得到无线调试设置页（{@code Settings$WirelessDebuggingActivity}，或开发者选项里那一项）
     */
    public static boolean noWirelessDebugging(String adbWifiEnabled, boolean readFailed, boolean canResolveWdPage) {
        return !canResolveWdPage && !readFailed && adbWifiEnabled == null;
    }

    /** POC 结论写死的「内置助手不可用」名单（§12.10.14 R1 兜底）。POC-2 出结论前为空。 */
    public static boolean romBlocked(String manufacturer, String model, int sdk) {
        return false;
    }
}
