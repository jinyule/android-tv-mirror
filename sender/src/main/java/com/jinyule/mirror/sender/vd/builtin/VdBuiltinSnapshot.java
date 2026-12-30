package com.jinyule.mirror.sender.vd.builtin;

/**
 * 内置配对 + 镜投助手的只读快照：界面只读它（IMPL-SPEC §12.10.13 #21、#23、#25、#28、#29；wp-p1-common「引擎和界面之间的约定」）。
 *
 * <p>不可变；引擎每次状态变化发一份新的（{@link VdBuiltinActions.Listener}，主线程）。所有时间都是
 * {@code System.currentTimeMillis()}（墙上时钟，跨重启可比），没有时为 0；唯一例外是 {@link #qrDeadline}（elapsedRealtime）。
 *
 * <p>界面要的「选路」输入（§12.10.2）里，本快照给：{@code paired}、{@code keyBad}、{@code revoked}（{@link #pairing}）；
 * {@code helper}、{@code launching}、{@code launchFailed}（{@link #helper}）；{@code autoOn} 的「设置页开着」一半
 * （{@link #autoPrepare}，另一半是 {@link #secureSettings} == GRANTED）。Wi‑Fi、开发者选项、无线调试、
 * {@code notAllowed} 由 ENG-B / 界面自己读。
 */
public final class VdBuiltinSnapshot {

    // ---- 配对（#21 的钥匙部分 + 选路的 paired / keyBad / revoked）----

    public enum Pairing {
        /** 没有配对过的钥匙（首次设置 SETUP）。 */
        UNPAIRED,
        /** 有钥匙，最近一次连接没被拒。 */
        PAIRED,
        /** 配对失效：连本机无线调试时 TLS 被拒（P7）。粘住，直到重新配对成功才清掉。 */
        REVOKED,
        /** 钥匙读不出来：解密失败（P8）。 */
        KEY_BAD,
    }

    // ---- 环境（选路输入；#24、#26、#27 由 ENG-B 回报，noWd / romBlocked 由引擎填）----

    /** 通知能不能用（#26，V46）。 */
    public enum NotifUsable {
        UNKNOWN,
        OK,
        /** P5a 权限没给（还能弹授权框）。 */
        NO_PERMISSION,
        /** P5a 权限被永久拒绝（只能去 App 通知设置）。 */
        PERMISSION_DENIED_FOREVER,
        /** P5b 频道或整个 App 通知被关。 */
        CHANNEL_OFF,
        /** P5c 频道低于 HIGH，不弹横幅。 */
        CHANNEL_LOW,
    }

    /** 开 / 关 / 读不到。 */
    public enum Tri { UNKNOWN, ON, OFF }

    // ---- 配对会话（#21；由 ENG-B 的会话填，本包只透传）----

    /**
     * 第 3 步用哪种方式配（DESIGN-qr-pairing §5.1 {@code mode}）。没有会话时保持上一次会话的模式（界面选变体看
     * {@link #pairSession} 是不是 NONE，不看这里）。
     */
    public enum PairMode {
        /** 配对码版（V41–V47）。 */
        CODE,
        /** 二维码版（V62–V67）：电视显示二维码、手机系统扫码配对。 */
        QR,
    }

    /**
     * 配对会话子状态。括号里是页面编号：配对码版 / 二维码版（{@link #pairMode}，DESIGN-qr-pairing §5.1 的表）。
     */
    public enum PairSession {
        /** 没有会话：V41（配对码版还没开始）/ V62（二维码版还没开始）。 */
        NONE,
        /**
         * 只有二维码版：已连电视、发了显示请求，等电视回「已显示」（最长约 8 秒）→ V63「正在让电视显示」。
         * {@link VdBuiltinActions#beginQrPairing} 调用后立即进这个状态。
         */
        TV_PENDING,
        /**
         * 会话中，等用户：V42（还没找到配对码弹框）/ V64（电视已显示二维码，等扫码；倒计时看 {@link #qrDeadline}，
         * 变体 {@code locked} 看 {@link #qrLocked}，{@code foreign} 看 {@link #qrForeign}）。
         */
        WAITING,
        /** 只有配对码版：已找到本机配对服务（V43）。 */
        FOUND,
        /** 正在配对：V44（收到填码）/ V65（找到了自己的二维码配对服务，正在握手）。 */
        WORKING,
        /** 出错：V45 / V66，原因见 {@link #pairError}。 */
        ERROR,
        /** 刚配对成功（之后看 {@link #helper}，第 4 步：V48 / V10 / V49）。两种模式一样。 */
        PAIRED,
    }

    /**
     * 配对会话的失败原因（§12.10.6 的 P 编号；二维码版见 DESIGN-qr-pairing §5.3，括号里是 V66 的变体名）。
     */
    public enum PairError {
        NONE,
        /** P1 填的不是 6 位数字（通知原地提示，页面一般不显示）。只有配对码版。 */
        BAD_FORMAT,
        /** P2 码不对或已失效。只有配对码版。 */
        BAD_CODE,
        /** P3 找不到配对弹框。只有配对码版。 */
        NO_WINDOW,
        /** P4 等太久：配对码版 10 分钟滑动窗口（V45）；二维码版 5 分钟没扫到（V66 {@code timeout}，不滑动）。 */
        TIMEOUT,
        /** P5a 通知权限没给（13+，V46 变体 perm）。两种模式都在开始前检查。 */
        NOTIF_PERMISSION,
        /** P5b 「配对」频道或整个 App 通知被关（V46 变体 off）。 */
        NOTIF_OFF,
        /** P6 不在 Wi‑Fi / 会话中断网（V45；二维码版 V66 {@code nowifi}）。 */
        NO_WIFI,
        /**
         * 配对时锁了屏：系统关掉了配对窗口（POC 实测，iQOO 12 / OriginOS 6），下一步是重新打开配对弹框。
         * 只有配对码版；二维码版锁屏不结束会话，只置 {@link #qrLocked}（V64 {@code locked}）。
         */
        SCREEN_LOCKED,
        /** P15 连不上电视 / 电视 5 秒没回包（V66 {@code tvoff}，主按钮「用配对码配对」）。只有二维码版。 */
        QR_TV_UNREACHABLE,
        /** P15 电视的接收端是旧版本：连上后没回包就断开，或回了 refused version（V66 {@code tvold}）。只有二维码版。 */
        QR_TV_UNSUPPORTED,
        /** P15 电视正在给另一台手机显示、正在显示换手机请求，或限频（refused busy / prompt / rate；V66 {@code tvbusy}）。 */
        QR_TV_BUSY,
        /** P16 电视上的二维码被关掉：遥控器返回、切到别的页、换手机提示盖上来（V66 {@code tvclosed}）。 */
        QR_TV_CLOSED,
        /**
         * P16b 到电视的连接断了（被系统冻住时连接被重置、醒着时 2 次 PING 没回），重连电视也没接上（V66 {@code tvlost}，
         * 第 29 轮 N1）。
         */
        QR_TV_LOST,
        /** P17 扫到了、找到了自己的服务，但没配上；或进程被杀后会话接不下去（V66 {@code failed}，N12）。 */
        QR_FAILED,
        /** P18 疑似被同一 Wi‑Fi 里的别的设备抢先：服务连不上 / 握手前被关 / 连上前消失 / 密码不对（V66 {@code hijack}，N12 hijack）。 */
        QR_HIJACK,
        /** 其他（V45 变体 unknown；二维码版按 V66 {@code failed} 显示）。 */
        UNKNOWN,
    }

    // ---- 镜投助手（#23）----

    public enum Helper {
        /** 没在运行（已配对或未配对都可能；用户停了、开机后还没准备、后台时死了都是这个）。 */
        IDLE,
        /** 正在准备：第 {@link #attempt} 次；{@link #confirming} 表示已收到 Binder、正在确认 2.5 秒（V48 confirm）。 */
        PREPARING,
        /** 就绪：Binder 在手、交接后稳定 ≥ 2.5 秒且到点 ping 通。 */
        READY,
        /** 这一轮失败（5 次用完，或遇到不会自动重试的原因），主因见 {@link #failCause}。 */
        FAILED,
    }

    /** 这一轮失败的主因（V49 文案、选路的落点）。 */
    public enum FailCause {
        NONE,
        /** 交接后、确认前断开（含确认时 ping 不通）：「起来又停了」（vd_hs4_failed_stopped）。 */
        STOPPED_AGAIN,
        /** 连不上本机无线调试（端口找不到、握手失败；无线调试读到「开着」或读不到时）。界面可落到 V50。 */
        CONNECT_FAILED,
        /** 连上了，但 15 秒内没等到助手交接（起不来）。 */
        NO_HANDOFF,
        /** 无线调试读到是关着的：不自动重试（P10），界面进 V50。 */
        WIRELESS_OFF,
        /** 不在 Wi‑Fi：不自动重试（P6），界面进 V51。 */
        NO_WIFI,
        /** TLS 被拒（P7），同时 {@link #pairing} = REVOKED。 */
        REVOKED,
        /** 钥匙读不出（P8），同时 {@link #pairing} = KEY_BAD。 */
        KEY_BAD,
        /** 没配对过就被要求启动。 */
        UNPAIRED,
        /** Android 11 及以下。 */
        UNSUPPORTED,
        /** 其他意外错误。 */
        OTHER,
    }

    // ---- 自动恢复授权（#25；「重启后自动准备」）----

    /** 「修改安全设置」授权（WRITE_SECURE_SETTINGS）的实际状态。 */
    public enum Grant {
        /** 还没读到。 */
        UNKNOWN,
        GRANTED,
        NOT_GRANTED,
        /** 经助手 {@code pm grant} 被系统拒绝（P14：小米、OPPO 系常见）。开关不可拨。 */
        REFUSED,
    }

    // ---- 不让配对过期（#25 读写 adb_allowed_connection_time；§12.10.8 显示以系统实际值为准）----

    public enum NoExpiry {
        /** 从没读到过实际值（助手一直没运行）。 */
        UNKNOWN,
        /** 实际值不是 0（或键不存在 = 系统默认 7 天）：开关关，副文 vd_hm_expire_sub_off。 */
        OFF,
        /** 实际值 0，是镜投改的：开关开，vd_hm_expire_sub_on。 */
        ON_BY_MIRROR,
        /** 实际值 0，不是镜投改的（用户自己在开发者选项里开的）：开关开，vd_hm_expire_sub_system。 */
        ON_BY_SYSTEM,
        /** 已读到 0，但旧记录或未确认的写入无法证明来源。 */
        ON_UNVERIFIED;

        public boolean on() {
            return this == ON_BY_MIRROR || this == ON_BY_SYSTEM || this == ON_UNVERIFIED;
        }
    }

    // ---- 开机 / 更新后恢复（#28）----

    public enum BootTrigger { NONE, BOOT, PACKAGE_REPLACED, APP_OPENED }

    public enum BootOutcome {
        NONE,
        /** 条件不满足没做（没配对、投什么不是单独投、自动准备关着、配对失效……），见 {@link #bootSkipReason}。 */
        SKIPPED,
        /** 50 秒内就绪。 */
        READY,
        /** 50 秒内没就绪（结果按 {@link #failCause}）。 */
        FAILED,
    }

    // ---- 静默续期（#29）----

    public enum RenewOutcome {
        NONE,
        /** 连上了再断开，刷新了「最近连接时间」。是否真能续期以 POC-5 为准。 */
        OK,
        /** 连不上 / 被拒。 */
        FAILED,
        /** 这次没去连（窗口不够、握手退避中），不算失败，不节流（集成检视 a2）。 */
        DEFERRED,
    }

    // ===== 字段 =====

    public final Pairing pairing;
    /** 这台手机没有「无线调试」（P12：adb_wifi_enabled 不存在且解析不到无线调试页）。 */
    public final boolean noWd;
    /** 这个 ROM 上内置助手不可用（POC 名单，默认空；§12.10.14 R1 兜底）。 */
    public final boolean romBlocked;
    /** 当前 Wi‑Fi 不在「始终允许」名单（#24，按 BSSID 记，换网络清掉；ENG-B 回报）。 */
    public final boolean notAllowed;
    public final NotifUsable notifUsable;
    /** 手机热点（#27，读不到 UNKNOWN；ENG-B 回报）。 */
    public final Tri hotspot;
    public final PairSession pairSession;
    public final PairError pairError;

    // ---- 二维码配对（DESIGN-qr-pairing §5.1；只在 pairMode == QR 时有意义，CODE 时都是默认值）----

    /** 当前（或最近一次）会话的模式。 */
    public final PairMode pairMode;
    /** 二维码显示在哪台电视上（显示名，V63 / V64 / V66 文案里的「{tv}」）；没有为空串。 */
    public final String qrTvName;
    /**
     * 二维码显示期到点的时刻，<b>{@code SystemClock.elapsedRealtime()} 时基</b>（和本快照其他字段不同）；
     * 界面每秒自己算剩余（V64 倒计时、V67 小窗）。还没收到电视的「已显示」（TV_PENDING）或不在会话中为 0。不滑动。
     */
    public final long qrDeadline;
    /** 用户点了几次 N11「扫完二维码后点这里」（V64 点了 3 次还没找到时多一行 vd_hq_help_stuck 自动展开）。 */
    public final int qrKicks;
    /** 画中画进成了、小窗还在（{@link VdBuiltinActions#setQrPip} 记的；只记录，不改流程）。 */
    public final boolean qrPip;
    /** 会话中醒着时见过不是自己的二维码配对服务（V64 变体 {@code foreign}，§8.3）。 */
    public final boolean qrForeign;
    /** 会话中锁过屏，扫码页被系统关掉了（V64 变体 {@code locked}，N11 locked）。 */
    public final boolean qrLocked;

    public final Helper helper;
    /** PREPARING 时第几次（1～{@link #maxAttempts}）；其他状态为 0。 */
    public final int attempt;
    public final int maxAttempts;
    /** PREPARING 中已收到 Binder、正在确认（V48 变体 confirm）。 */
    public final boolean confirming;
    /** PREPARING 中正在退避等下一次（界面仍显示「第 n 次」，n 是下一次）。 */
    public final boolean retryWaiting;
    public final FailCause failCause;
    /** READY 的起始时间。 */
    public final long readySince;
    /**
     * 快照里这一轮助手准备（{@link #helper}、{@link #failCause} 说的那一轮）开始时的 elapsedRealtime；没有为 0。
     * 每开一轮都换成新的时刻（含预检就失败的那一轮）。ENG-B 据此判断失败是不是配对成功之后那一轮的（今晚复检 M7）。
     * 字段由 ENG-B 加，赋值归 ENG-A（HelperRound 开始时）。
     */
    public final long roundStartedAt;
    /**
     * 连接器到目前为止推迟过几次启动（后台窗口不够、推迟到打开镜投；只增不减）。填码广播起助手前记下，之后变大就说明
     * 这次已经推迟、不会在广播里就绪了，广播不再干等（走查 WALK-P1 #1，第 25 轮）。
     */
    public final int deferrals;
    /** 用户在设置页点过「停止镜投助手」且之后还没再准备过。 */
    public final boolean stoppedByUser;
    /** 当前进程的手动停止。没有本代请求时为空，核对中 result 为空；停止意图本身不证明退出。 */
    public record ManualStop(long generation, VdBuiltinActions.Result result) {}
    public final ManualStop manualStop;
    /** 当前有单独投会话在用镜投助手（投屏中断开要走「重绑」，结束时 V59）。 */
    public final boolean inCast;
    /**
     * 最近一次（或当前）单独投会话走的是镜投助手，而不是 Shizuku：投屏中途助手停了、重绑也救不回来时，结果卡用 V59
     * （内置版），否则沿用 V24。
     */
    public final boolean castViaHelper;

    /** 「重启后自动准备」开关（Q1：默认开，可关）。 */
    public final boolean autoPrepare;
    public final Grant secureSettings;
    /** 镜投在电池优化白名单里（读系统 isIgnoringBatteryOptimizations）。 */
    public final boolean idleWhitelisted;

    public final NoExpiry noExpiry;
    /** {@link #noExpiry} 最近一次可靠读到实际值的时间（0 = 没读到过，显示的是上次记下的状态）。 */
    public final long noExpiryReadAt;
    /** 最近一次刷新失败，开关只能显示上一次的读数。 */
    public final boolean noExpiryReadFailed;

    /** 静默续期开关（Q5：默认开）。 */
    public final boolean silentRenew;
    /** 最近一次成功连上本机无线调试的时间（任何连接都算，启动助手也算）。 */
    public final long lastConnectAt;
    /** 最近一次静默续期的时间和结果。 */
    public final long lastRenewAt;
    public final RenewOutcome lastRenew;

    public final BootTrigger bootTrigger;
    public final BootOutcome bootOutcome;
    public final long bootAt;
    /** SKIPPED 时的原因（调试和报告用，不给用户看）。 */
    public final String bootSkipReason;

    /** 调试用的一行说明（不给用户看）。 */
    public final String detail;

    private VdBuiltinSnapshot(Builder b) {
        pairing = b.pairing;
        noWd = b.noWd;
        romBlocked = b.romBlocked;
        notAllowed = b.notAllowed;
        notifUsable = b.notifUsable;
        hotspot = b.hotspot;
        pairSession = b.pairSession;
        pairError = b.pairError;
        pairMode = b.pairMode;
        qrTvName = b.qrTvName;
        qrDeadline = b.qrDeadline;
        qrKicks = b.qrKicks;
        qrPip = b.qrPip;
        qrForeign = b.qrForeign;
        qrLocked = b.qrLocked;
        helper = b.helper;
        attempt = b.attempt;
        maxAttempts = b.maxAttempts;
        confirming = b.confirming;
        retryWaiting = b.retryWaiting;
        failCause = b.failCause;
        readySince = b.readySince;
        roundStartedAt = b.roundStartedAt;
        deferrals = b.deferrals;
        stoppedByUser = b.stoppedByUser;
        manualStop = b.manualStop;
        inCast = b.inCast;
        castViaHelper = b.castViaHelper;
        autoPrepare = b.autoPrepare;
        secureSettings = b.secureSettings;
        idleWhitelisted = b.idleWhitelisted;
        noExpiry = b.noExpiry;
        noExpiryReadAt = b.noExpiryReadAt;
        noExpiryReadFailed = b.noExpiryReadFailed;
        silentRenew = b.silentRenew;
        lastConnectAt = b.lastConnectAt;
        lastRenewAt = b.lastRenewAt;
        lastRenew = b.lastRenew;
        bootTrigger = b.bootTrigger;
        bootOutcome = b.bootOutcome;
        bootAt = b.bootAt;
        bootSkipReason = b.bootSkipReason;
        detail = b.detail;
    }

    // ---- 便捷判断（选路用）----

    public boolean paired() {
        return pairing != Pairing.UNPAIRED;
    }

    public boolean keyBad() {
        return pairing == Pairing.KEY_BAD;
    }

    public boolean revoked() {
        return pairing == Pairing.REVOKED;
    }

    public boolean ready() {
        return helper == Helper.READY;
    }

    public boolean launching() {
        return helper == Helper.PREPARING;
    }

    public boolean launchFailed() {
        return helper == Helper.FAILED;
    }

    /** V49 用哪句：这一轮的主因是「起来又停了」。 */
    public boolean failedMostlyStopped() {
        return helper == Helper.FAILED && failCause == FailCause.STOPPED_AGAIN;
    }

    /** 二维码会话开着（TV_PENDING / WAITING / WORKING）：界面不中途换变体（DESIGN-qr-pairing §2.1）。 */
    public boolean qrSessionOpen() {
        return pairMode == PairMode.QR && (pairSession == PairSession.TV_PENDING
                || pairSession == PairSession.WAITING || pairSession == PairSession.WORKING);
    }

    /** 「不让配对过期」开关显示为开（实际值为 0）。 */
    public boolean noExpiryOn() {
        return noExpiry.on();
    }

    /** 选路里的 autoOn 的镜投这一半：有授权且开关开着。 */
    public boolean canAutoEnableWireless() {
        return autoPrepare && secureSettings == Grant.GRANTED;
    }

    public Builder toBuilder() {
        return new Builder(this);
    }

    private static final VdBuiltinSnapshot INITIAL = new Builder().build();

    /** 引擎第一次发布前的只读占位值。不能据此断定上次的配对已经解除。 */
    public static VdBuiltinSnapshot initial() {
        return INITIAL;
    }

    public boolean isInitial() {
        return this == INITIAL;
    }

    @Override
    public String toString() {
        return "VdBuiltinSnapshot{" + pairing + ", session " + pairSession + "/" + pairError
                + (pairMode == PairMode.QR ? " qr(deadline " + qrDeadline + ", kicks " + qrKicks
                + (qrPip ? ", pip" : "") + (qrForeign ? ", foreign" : "") + (qrLocked ? ", locked" : "") + ")" : "")
                + ", helper " + helper + (helper == Helper.PREPARING ? " #" + attempt + "/" + maxAttempts
                + (confirming ? " confirming" : "") + (retryWaiting ? " waiting" : "") : "")
                + (failCause != FailCause.NONE ? ", cause " + failCause : "")
                + (inCast ? ", inCast" : "") + (stoppedByUser ? ", stoppedByUser" : "")
                + ", auto " + autoPrepare + "/" + secureSettings + (idleWhitelisted ? "/idleWl" : "")
                + ", noExpiry " + noExpiry + ", renew " + silentRenew + "/" + lastRenew
                + ", boot " + bootTrigger + "/" + bootOutcome + "}";
    }

    public static final class Builder {
        private Pairing pairing = Pairing.UNPAIRED;
        private boolean noWd;
        private boolean romBlocked;
        private boolean notAllowed;
        private NotifUsable notifUsable = NotifUsable.UNKNOWN;
        private Tri hotspot = Tri.UNKNOWN;
        private PairSession pairSession = PairSession.NONE;
        private PairError pairError = PairError.NONE;
        private PairMode pairMode = PairMode.CODE;
        private String qrTvName = "";
        private long qrDeadline;
        private int qrKicks;
        private boolean qrPip;
        private boolean qrForeign;
        private boolean qrLocked;
        private Helper helper = Helper.IDLE;
        private int attempt;
        private int maxAttempts = 5;
        private boolean confirming;
        private boolean retryWaiting;
        private FailCause failCause = FailCause.NONE;
        private long readySince;
        private long roundStartedAt;
        private int deferrals;
        private boolean stoppedByUser;
        private ManualStop manualStop;
        private boolean inCast;
        private boolean castViaHelper;
        private boolean autoPrepare = true;
        private Grant secureSettings = Grant.UNKNOWN;
        private boolean idleWhitelisted;
        private NoExpiry noExpiry = NoExpiry.UNKNOWN;
        private long noExpiryReadAt;
        private boolean noExpiryReadFailed;
        private boolean silentRenew = true;
        private long lastConnectAt;
        private long lastRenewAt;
        private RenewOutcome lastRenew = RenewOutcome.NONE;
        private BootTrigger bootTrigger = BootTrigger.NONE;
        private BootOutcome bootOutcome = BootOutcome.NONE;
        private long bootAt;
        private String bootSkipReason = "";
        private String detail = "";

        public Builder() {
        }

        Builder(VdBuiltinSnapshot s) {
            pairing = s.pairing;
            noWd = s.noWd;
            romBlocked = s.romBlocked;
            notAllowed = s.notAllowed;
            notifUsable = s.notifUsable;
            hotspot = s.hotspot;
            pairSession = s.pairSession;
            pairError = s.pairError;
            pairMode = s.pairMode;
            qrTvName = s.qrTvName;
            qrDeadline = s.qrDeadline;
            qrKicks = s.qrKicks;
            qrPip = s.qrPip;
            qrForeign = s.qrForeign;
            qrLocked = s.qrLocked;
            helper = s.helper;
            attempt = s.attempt;
            maxAttempts = s.maxAttempts;
            confirming = s.confirming;
            retryWaiting = s.retryWaiting;
            failCause = s.failCause;
            readySince = s.readySince;
            roundStartedAt = s.roundStartedAt;
            deferrals = s.deferrals;
            stoppedByUser = s.stoppedByUser;
            manualStop = s.manualStop;
            inCast = s.inCast;
            castViaHelper = s.castViaHelper;
            autoPrepare = s.autoPrepare;
            secureSettings = s.secureSettings;
            idleWhitelisted = s.idleWhitelisted;
            noExpiry = s.noExpiry;
            noExpiryReadAt = s.noExpiryReadAt;
            noExpiryReadFailed = s.noExpiryReadFailed;
            silentRenew = s.silentRenew;
            lastConnectAt = s.lastConnectAt;
            lastRenewAt = s.lastRenewAt;
            lastRenew = s.lastRenew;
            bootTrigger = s.bootTrigger;
            bootOutcome = s.bootOutcome;
            bootAt = s.bootAt;
            bootSkipReason = s.bootSkipReason;
            detail = s.detail;
        }

        public Builder pairing(Pairing v) { pairing = nn(v); return this; }
        public Builder noWd(boolean v) { noWd = v; return this; }
        public Builder romBlocked(boolean v) { romBlocked = v; return this; }
        public Builder notAllowed(boolean v) { notAllowed = v; return this; }
        public Builder notifUsable(NotifUsable v) { notifUsable = nn(v); return this; }
        public Builder hotspot(Tri v) { hotspot = nn(v); return this; }
        public Builder pairSession(PairSession v, PairError e) { pairSession = nn(v); pairError = nn(e); return this; }
        public Builder pairMode(PairMode v) { pairMode = nn(v); return this; }
        /**
         * 二维码字段一起改（ENG-B 回报用）。{@code deadline} 是 elapsedRealtime 时基；tvName 为 null 当空串。
         */
        public Builder qr(String tvName, long deadline, int kicks, boolean pip, boolean foreign, boolean locked) {
            qrTvName = tvName == null ? "" : tvName;
            qrDeadline = deadline;
            qrKicks = kicks;
            qrPip = pip;
            qrForeign = foreign;
            qrLocked = locked;
            return this;
        }
        public Builder qrPip(boolean v) { qrPip = v; return this; }
        /** 二维码字段回到默认值（模式不动）。 */
        public Builder clearQr() { return qr("", 0, 0, false, false, false); }
        /** 助手状态四件套一起改，免得留下上一个状态的残值。 */
        public Builder helper(Helper v, int attemptNo, boolean confirmingNow, boolean waiting, FailCause cause) {
            helper = nn(v);
            attempt = v == Helper.PREPARING ? attemptNo : 0;
            confirming = v == Helper.PREPARING && confirmingNow;
            retryWaiting = v == Helper.PREPARING && waiting;
            failCause = nn(cause);
            return this;
        }
        public Builder maxAttempts(int v) { maxAttempts = v; return this; }
        public Builder readySince(long v) { readySince = v; return this; }
        public Builder roundStartedAt(long v) { roundStartedAt = v; return this; }
        public Builder deferrals(int v) { deferrals = v; return this; }
        public Builder manualStop(ManualStop v) { manualStop = v; return this; }
        public Builder stoppedByUser(boolean v) { stoppedByUser = v; return this; }
        public Builder inCast(boolean v) { inCast = v; return this; }
        public Builder castViaHelper(boolean v) { castViaHelper = v; return this; }
        public Builder autoPrepare(boolean v) { autoPrepare = v; return this; }
        public Builder secureSettings(Grant v) { secureSettings = nn(v); return this; }
        public Builder idleWhitelisted(boolean v) { idleWhitelisted = v; return this; }
        public Builder noExpiryReadFailed(boolean v) { noExpiryReadFailed = v; return this; }
        public Builder noExpiry(NoExpiry v, long readAt) { noExpiry = nn(v); noExpiryReadAt = readAt; return this; }
        public Builder silentRenew(boolean v) { silentRenew = v; return this; }
        public Builder lastConnectAt(long v) { lastConnectAt = v; return this; }
        public Builder lastRenew(RenewOutcome v, long at) { lastRenew = nn(v); lastRenewAt = at; return this; }
        public Builder boot(BootTrigger t, BootOutcome o, long at, String skipReason) {
            bootTrigger = nn(t);
            bootOutcome = nn(o);
            bootAt = at;
            bootSkipReason = skipReason == null ? "" : skipReason;
            return this;
        }
        public Builder detail(String v) { detail = v == null ? "" : v; return this; }

        public VdBuiltinSnapshot build() {
            return new VdBuiltinSnapshot(this);
        }

        private static <T> T nn(T v) {
            if (v == null) throw new NullPointerException();
            return v;
        }
    }
}
