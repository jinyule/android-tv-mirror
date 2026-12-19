package com.local.mirror.sender.vd.builtin;

/**
 * 界面对内置配对 + 镜投助手能做的全部动作（IMPL-SPEC §12.10.13 #21、#23、#25、#28、#29；wp-p1-common「引擎和界面之间的约定」）。
 * 拿实例用 {@link VdBuiltin#get}。
 *
 * <p>约定：
 * <ul>
 *   <li>所有方法都可以在主线程调，立即返回；耗时的事在引擎自己的线程上做。</li>
 *   <li>{@link Listener} 和 {@link Done} 都在主线程回调。</li>
 *   <li>动作的结果首先体现在下一份 {@link VdBuiltinSnapshot} 里；{@link Done} 只用来决定轻提示（snack）用哪句。</li>
 *   <li>界面上不出现 adb、shell、端口、Binder；这里的名字只给代码看。</li>
 * </ul>
 */
public interface VdBuiltinActions {

    /** 快照变化（主线程）。登记时马上回调一次当前快照。 */
    interface Listener {
        void onSnapshot(VdBuiltinSnapshot snapshot);
    }

    /** 动作结果（主线程）。 */
    interface Done {
        void onDone(Result result);
    }

    enum Result {
        /** 做成了。 */
        OK,
        /** 只做成一部分（解除配对：钥匙删了，但有几项没收回 → vd_hm_unpair_partial）。 */
        PARTIAL,
        /** 镜投助手没准备好，没改（vd_hc_fail）。 */
        NOT_READY,
        /** 系统拒绝（P14：pm grant 不让授予）。 */
        REFUSED,
        /** 其他失败（读回的值不对等）。 */
        FAILED,
    }

    /** 为什么要准备镜投助手（§12.10.2「什么时候自动启动镜投助手」）；影响要不要清掉「这一轮失败」。 */
    enum Trigger {
        /** 镜投回到前台（只在投什么 = 单独投、已配对时由界面调）。 */
        FOREGROUND,
        /** 在「投什么」面板选了单独投。 */
        PICK_APP,
        /** 点了「开始投屏」：就绪后由界面接着连接。 */
        START_CAST,
        /** 首次设置 / 重新配对的第 4 步（配对成功后引擎也会自己触发）。 */
        SETUP,
        /** 设置页「现在准备」、V49「再试一次」、V59「重新准备」：清掉 launchFailed 再试一轮。 */
        USER_RETRY,
        /** 镜投在前台时无线调试刚打开 / 刚连上 Wi‑Fi（NEED_WIRELESS、NEED_WIFI、LAUNCH_FAILED 时）：清掉 launchFailed。 */
        ENVIRONMENT_CHANGED,
    }

    VdBuiltinSnapshot snapshot();

    void addListener(Listener l);

    void removeListener(Listener l);

    // ---- 镜投助手（#23）----

    /**
     * 准备镜投助手。选路是 AUTO_ENABLE（无线调试关着、能自动打开）时界面也只调这个：引擎先调 ENG-B 的
     * 「自动打开无线调试」（{@link VdBuiltin#setWirelessAutoOn}），开成了再启动；没开成（notAllowed 等）快照给
     * {@code failCause = WIRELESS_OFF}，界面落到 V50。
     *
     * <p>幂等：已就绪或正在准备时什么都不做；这一轮已失败时只有 USER_RETRY / ENVIRONMENT_CHANGED 会清掉重来，
     * 其余触发保持 FAILED，免得在首页反复自动重试）。没配对、配对失效、钥匙坏了时不启动，快照里给原因。
     */
    void prepare(Trigger why);

    /**
     * 设置页「停止镜投助手」（§12.10.9 第 4 条）：让助手退出。投屏中的确认框（V56）和「先停止投屏」由界面负责，
     * 确认后再调这里。停了以后不会自己马上起来，下一次 {@link #prepare} 照常。
     */
    void stopHelper(Done done);

    // ---- 自动恢复的两项授权（#25；「重启后自动准备」，Q1 默认开）----

    /**
     * 拨开 / 拨关「重启后自动准备」。开：经助手 {@code pm grant WRITE_SECURE_SETTINGS} + {@code deviceidle whitelist +}；
     * 关：{@code pm revoke} + {@code whitelist -}。助手没在运行时先准备（最多一轮）。系统拒绝授予时结果 REFUSED，
     * 快照 {@code secureSettings = REFUSED}，开关保持关。开关的「想要」状态先记下，助手就绪后补做。
     */
    void setAutoPrepare(boolean on, Done done);

    // ---- 不让配对过期（#25；§12.10.8，必须先在 V54 里勾选并确认）----

    /**
     * on：经助手读当前 {@code adb_allowed_connection_time} 存下来（键不存在记为「系统默认」）、写 0、读回确认。
     * off：写回原值（原来是「系统默认」或不是镜投改的就删掉这个键）。助手准备不成 → NOT_READY，不改。
     * <b>只能在用户在同意面板里确认之后调 on</b>。
     */
    void setNoExpiry(boolean on, Done done);

    /** 经助手读一次实际值刷新 {@code noExpiry}（进 V55、V10 时调）；助手没在运行就不读，快照保持上次记下的状态。 */
    void refreshNoExpiry();

    // ---- 静默续期（#29，Q5 默认开；协调者裁定：只做内部标志，调试页用，不放到界面上）----

    void setSilentRenew(boolean on);

    // ---- 解除配对（§12.10.9 V57 确认后）----

    /**
     * 停投屏由界面先做；这里按顺序：助手不在就准备一次（最多 15 秒）→ 恢复授权超时（是镜投改的话）→ 收回两项授权 →
     * 停助手 → 删钥匙和 Keystore 条目 → 清掉 revoked、launchFailed、BSSID 记录（BSSID 由 ENG-B 那边清）。
     * 钥匙一定删；有没收回的 → PARTIAL。
     */
    void unpair(Done done);

    // ---- 配对会话（#21；实现由 ENG-B 的 AdbPairing* 提供，经 {@link VdBuiltin#setPairingSessions} 接进来）----

    /**
     * 第 3 步「开始配对」/「重新开始配对」：放好填码通知、开前台服务、找配对弹框（通知权限检查和跳转无线调试页由界面做）。
     * 会话状态进快照的 {@code pairSession} / {@code pairError}。配对成功后引擎自己开始准备助手（Trigger.SETUP）。
     */
    void beginPairing();

    /**
     * 配对的 10 分钟是滑动窗口（P4）：回到配对页（onResume）时调一次，重新计时；没有会话时什么都不做。
     * 点通知的重新计时由 ENG-B 在通知那边自己做。
     */
    void touchPairing();

    /** 用户放弃（「不配了」在通知里由 ENG-B 处理；页面上一般不需要调）。 */
    void endPairing();

    /** V47 手动填码；port 为 null 表示不带端口（P3 之后才出现端口框）。 */
    void submitPairingCode(String code, Integer port);
}
