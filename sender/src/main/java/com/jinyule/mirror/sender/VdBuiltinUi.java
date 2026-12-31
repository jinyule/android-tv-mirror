package com.jinyule.mirror.sender;

import com.jinyule.mirror.sender.vd.ShizukuStartWatch;
import com.jinyule.mirror.sender.vd.ShizukuStatus;
import com.jinyule.mirror.sender.vd.VdRoute;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.NoExpiry;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.PairError;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.PairMode;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.PairSession;

import java.util.Objects;

/** 把已发布的引擎快照投影到 VD 页面。正式实现见 Real，夹具和测试使用 Fake。 */
final class VdBuiltinUi {
    private VdBuiltinUi() {}

    /** 配对状态和对应的文案同表。P2/P3 与锁屏仍能在原通知填码；V66 都已结束会话。 */
    private enum Phase { IDLE, CODE, QR, RETRY_CODE, FAILED_CODE, FAILED_QR, TV_UNAVAILABLE }

    enum Pair {
        NONE(null, Phase.IDLE),
        TV_PENDING(CopyVdSetup.VD_HQ_ASKING, Phase.QR),
        QR_WAITING(CopyVdSetup.VD_HQ_WAITING, Phase.QR),
        QR_WORKING(CopyVdSetup.VD_HQ_WORKING, Phase.QR),
        WAITING(CopyVdSetup.VD_HP_WAITING, Phase.CODE),
        FOUND(CopyVdSetup.VD_HP_FOUND, Phase.CODE),
        WORKING(CopyVdSetup.VD_HP_WORKING, Phase.CODE),
        ERR_CODE(CopyVdSetup.VD_HP_ERR_CODE, Phase.RETRY_CODE),
        ERR_WINDOW(CopyVdSetup.VD_HP_ERR_WINDOW, Phase.RETRY_CODE),
        ERR_LOCKED(CopyVdSetup.VD_HP_ERR_LOCKED, Phase.RETRY_CODE),
        ERR_TIMEOUT(CopyVdSetup.VD_HP_ERR_TIMEOUT, Phase.FAILED_CODE),
        ERR_NOWIFI(CopyVdSetup.VD_HP_ERR_NOWIFI, Phase.FAILED_CODE),
        ERR_UNKNOWN(CopyVdSetup.VD_HP_ERR_UNKNOWN, Phase.FAILED_CODE),
        ERR_QR_TIMEOUT(CopyVdSetup.VD_HQ_ERR_TIMEOUT, Phase.FAILED_QR),
        ERR_QR_FAILED(CopyVdSetup.VD_HQ_ERR_FAILED, Phase.FAILED_QR),
        ERR_QR_HIJACK(CopyVdSetup.VD_HQ_ERR_HIJACK, Phase.FAILED_QR),
        ERR_QR_TVCLOSED(CopyVdSetup.VD_HQ_ERR_TVCLOSED, Phase.FAILED_QR),
        ERR_QR_TVLOST(CopyVdSetup.VD_HQ_ERR_TVLOST, Phase.FAILED_QR),
        ERR_QR_NOWIFI(CopyVdSetup.VD_HQ_ERR_NOWIFI, Phase.FAILED_QR),
        ERR_QR_TVOFF(CopyVdSetup.VD_HQ_ERR_TVOFF, Phase.TV_UNAVAILABLE),
        ERR_QR_TVOLD(CopyVdSetup.VD_HQ_ERR_TVOLD, Phase.TV_UNAVAILABLE),
        ERR_QR_TVBUSY(CopyVdSetup.VD_HQ_ERR_TVBUSY, Phase.TV_UNAVAILABLE);

        final String status;
        private final Phase phase;

        Pair(String status, Phase phase) {
            this.status = status;
            this.phase = phase;
        }

        boolean error() { return phase != Phase.IDLE && phase != Phase.CODE && phase != Phase.QR; }
        boolean live() { return phase == Phase.CODE || phase == Phase.RETRY_CODE || phase == Phase.QR; }
        boolean qr() { return phase == Phase.QR || phase == Phase.FAILED_QR || tvUnusable(); }
        boolean tvUnusable() { return phase == Phase.TV_UNAVAILABLE; }
    }

    /** 能显示二维码的一台电视（发现应答带 pairQr；DESIGN-qr-pairing §2.1）。 */
    static final class QrTv {
        final String name, host, tvId;
        final int port;

        QrTv(String name, String host, int port, String tvId) {
            this.name = name;
            this.host = host;
            this.port = port;
            this.tvId = tvId;
        }

        /** 和首页电视列表同一种键：有 tvId 用 tvId，否则地址加端口。 */
        String key() { return tvId != null ? tvId : Target.key(host, port); }

        @Override public boolean equals(Object o) {
            if (!(o instanceof QrTv x)) return false;
            return name.equals(x.name) && host.equals(x.host) && port == x.port && Objects.equals(tvId, x.tvId);
        }

        @Override public int hashCode() { return Objects.hash(name, host, port, tvId); }

        @Override public String toString() { return name + "@" + host + ":" + port; }
    }

    /** 镜投助手（#23）。 */
    enum Helper {
        IDLE, PREPARING, CONFIRMING, READY, // 收到 Binder 后确认 2.5 秒
        FAILED, FAILED_STOPPED; // 5 次没起来，后者多数是启动后 2.5 秒内断开

        boolean launching() { return this == PREPARING || this == CONFIRMING; }
        boolean failed() { return this == FAILED || this == FAILED_STOPPED; }
    }

    /** M2、M5：断网或无线调试关闭时引擎不自动重试，不能显示「试了 5 次都没准备好」。 */
    enum Cause {
        NONE, NO_WIFI, WIRELESS_OFF, CONNECT_FAILED, OTHER
    }

    /** V46 的配对码、扫码说明与修复入口。N11 不要求横幅；永久拒绝后按钮指向通知设置。 */
    enum Notif {
        OK(null, null, null),
        PERM(CopyVdSetup.VD_HP_NOTIF_PERM, CopyVdSetup.VD_HQ_NOTIF_PERM, CopyVdSetup.VD_HP_NOTIF_PERM_BTN),
        PERM_DENIED(CopyVdSetup.VD_HP_NOTIF_PERM, CopyVdSetup.VD_HQ_NOTIF_PERM, CopyVdSetup.VD_HP_NOTIF_DENIED_BTN),
        OFF(CopyVdSetup.VD_HP_NOTIF_OFF, CopyVdSetup.VD_HQ_NOTIF_OFF, CopyVdSetup.VD_HP_NOTIF_OFF_BTN),
        LOW(CopyVdSetup.VD_HP_NOTIF_LOW, null, CopyVdSetup.VD_HP_NOTIF_LOW_BTN);

        final String codeText, qrText, button;
        Notif(String codeText, String qrText, String button) {
            this.codeText = codeText;
            this.qrText = qrText;
            this.button = button;
        }
    }

    /** 引擎快照（不可变）。 */
    static final class State {
        final boolean paired, keyBad, revoked;
        final Pair pair;
        final Helper helper;
        final int attempt; // 准备次数 1–5
        final Notif notif;
        final boolean notAllowed; // 这个 BSSID 没被「始终允许」
        final boolean autoOn, autoRefused; // 有授权且开自动准备 / P14 系统拒绝授权
        final NoExpiry expiry;
        final boolean expireOff, expiryReadFailed; // 超时已经为 0 时不显示 V10 开关卡
        final Cause cause;
        final boolean connectFailed; // 无线调试读不到时据此当作关着，落到 V50
        final Boolean hotspot; // null = 读不到（#27）
        final boolean askPort, noWd, romBlocked; // V47 端口框、P12 无无线调试、§12.10.14 不支持的 ROM
        final String qrTv; // 显示名；非二维码会话为 null
        final long qrDeadline; // elapsedRealtime 时间，界面每秒算剩余
        final boolean qrLocked, qrForeign; // V64 锁过屏 / 醒着时见过陌生码
        final int qrKicks; // 点「扫完二维码后点这里」次数
        final boolean justPaired; // 仅扫码成功时设置任务和小窗回到镜投

        // 正式路径直接读快照，Builder 仅供夹具与单测独立指定各标志。
        private State(VdBuiltinSnapshot s, Notif live, Builder b) {
            boolean qrMode = s != null && s.pairMode == PairMode.QR;
            paired = s == null ? b.paired : s.paired();
            keyBad = s == null ? b.keyBad : s.keyBad();
            revoked = s == null ? b.revoked : s.revoked();
            pair = s == null ? b.pair : project(s.pairSession, s.pairError, qrMode);
            notif = s == null ? b.notif : live != null ? live : notif(s.notifUsable);
            helper = s == null ? b.helper : switch (s.helper) {
                case PREPARING -> s.confirming ? Helper.CONFIRMING : Helper.PREPARING;
                case READY -> Helper.READY;
                case FAILED -> s.failedMostlyStopped() ? Helper.FAILED_STOPPED : Helper.FAILED;
                default -> Helper.IDLE;
            };
            attempt = s == null ? b.attempt : helper.launching() ? Math.max(1, s.attempt) : 1;
            cause = s == null ? b.cause : helper.failed() ? cause(s.failCause) : Cause.NONE;
            connectFailed = cause == Cause.CONNECT_FAILED;
            notAllowed = s == null ? b.notAllowed : s.notAllowed;
            autoOn = s == null ? b.autoOn : s.canAutoEnableWireless();
            autoRefused = s == null ? b.autoRefused : s.secureSettings == VdBuiltinSnapshot.Grant.REFUSED;
            expiry = s == null ? b.expiry : s.noExpiry;
            expireOff = expiry.on();
            expiryReadFailed = s == null ? b.expiryReadFailed : s.noExpiryReadFailed;
            hotspot = s == null ? b.hotspot : switch (s.hotspot) {
                case ON -> Boolean.TRUE;
                case OFF -> Boolean.FALSE;
                default -> null;
            };
            // P3 手动填码后 5 秒找不到弹框才问端口，锁屏时只需重开弹框。
            askPort = s == null ? b.askPort : s.pairSession == PairSession.ERROR && s.pairError == PairError.NO_WINDOW;
            noWd = s == null ? b.noWd : s.noWd;
            romBlocked = s == null ? b.romBlocked : s.romBlocked;
            boolean qr = s != null && pair.qr();
            qrTv = s == null ? b.qrTv : qr && !s.qrTvName.isEmpty() ? s.qrTvName : null;
            qrDeadline = s == null ? b.qrDeadline : qr ? s.qrDeadline : 0;
            qrLocked = s == null ? b.qrLocked : qr && s.qrLocked;
            qrForeign = s == null ? b.qrForeign : qr && s.qrForeign;
            qrKicks = s == null ? b.qrKicks : qr ? s.qrKicks : 0;
            justPaired = s == null ? b.justPaired : qrMode && s.pairSession == PairSession.PAIRED;
        }

        Builder toBuilder() {
            return new Builder().paired(paired).keyBad(keyBad).revoked(revoked).pair(pair).helper(helper)
                    .attempt(attempt).notif(notif).notAllowed(notAllowed).autoOn(autoOn).autoRefused(autoRefused)
                    .expiry(expiry, expiryReadFailed).cause(cause).hotspot(hotspot).askPort(askPort)
                    .noWd(noWd).romBlocked(romBlocked).qrTv(qrTv).qrDeadline(qrDeadline)
                    .qrLocked(qrLocked).qrForeign(qrForeign).qrKicks(qrKicks).justPaired(justPaired);
        }

        /** 配对可用：有钥匙、读得出、没被收回。 */
        boolean pairOk() { return paired && !keyBad && !revoked; }

        @Override public boolean equals(Object o) {
            if (!(o instanceof State x)) return false;
            return paired == x.paired && keyBad == x.keyBad && revoked == x.revoked && pair == x.pair
                    && helper == x.helper && attempt == x.attempt && notif == x.notif && notAllowed == x.notAllowed
                    && autoOn == x.autoOn && autoRefused == x.autoRefused
                    && expiry == x.expiry && expiryReadFailed == x.expiryReadFailed
                    && cause == x.cause && Objects.equals(hotspot, x.hotspot) && askPort == x.askPort
                    && noWd == x.noWd && romBlocked == x.romBlocked && Objects.equals(qrTv, x.qrTv)
                    && qrDeadline == x.qrDeadline && qrLocked == x.qrLocked && qrForeign == x.qrForeign
                    && qrKicks == x.qrKicks && justPaired == x.justPaired;
        }

        @Override public int hashCode() {
            return Objects.hash(paired, keyBad, revoked, pair, helper, attempt, notif, notAllowed, autoOn,
                    autoRefused, expiry, expiryReadFailed, cause, hotspot, askPort, noWd, romBlocked, qrTv, qrDeadline, qrLocked,
                    qrForeign, qrKicks, justPaired);
        }
    }

    static final class Builder {
        boolean paired, keyBad, revoked, notAllowed, autoRefused, expiryReadFailed;
        boolean autoOn = true;
        boolean askPort, noWd, romBlocked, qrLocked, qrForeign, justPaired;
        Pair pair = Pair.NONE;
        Helper helper = Helper.IDLE;
        int attempt = 1;
        Notif notif = Notif.OK;
        NoExpiry expiry = NoExpiry.OFF;
        Cause cause = Cause.NONE;
        Boolean hotspot;
        String qrTv;
        long qrDeadline;
        int qrKicks;

        Builder paired(boolean v) { paired = v; return this; }
        Builder keyBad(boolean v) { keyBad = v; return this; }
        Builder revoked(boolean v) { revoked = v; return this; }
        Builder pair(Pair v) { pair = v; return this; }
        Builder helper(Helper v) { helper = v; return this; }
        Builder attempt(int v) { attempt = v; return this; }
        Builder notif(Notif v) { notif = v; return this; }
        Builder notAllowed(boolean v) { notAllowed = v; return this; }
        Builder autoOn(boolean v) { autoOn = v; return this; }
        Builder autoRefused(boolean v) { autoRefused = v; return this; }
        Builder expiry(NoExpiry v, boolean failed) { expiry = v; expiryReadFailed = failed; return this; }
        Builder cause(Cause v) { cause = v; return this; }
        Builder connectFailed(boolean v) { cause = v ? Cause.CONNECT_FAILED : Cause.NONE; return this; }
        Builder hotspot(Boolean v) { hotspot = v; return this; }
        Builder askPort(boolean v) { askPort = v; return this; }
        Builder noWd(boolean v) { noWd = v; return this; }
        Builder romBlocked(boolean v) { romBlocked = v; return this; }
        Builder qrTv(String v) { qrTv = v; return this; }
        Builder qrDeadline(long v) { qrDeadline = v; return this; }
        Builder qrLocked(boolean v) { qrLocked = v; return this; }
        Builder qrForeign(boolean v) { qrForeign = v; return this; }
        Builder qrKicks(int v) { qrKicks = v; return this; }
        Builder justPaired(boolean v) { justPaired = v; return this; }
        State build() { return new State(null, null, this); }
    }

    /** 系统开关（界面自己读，夹具可覆盖）。 */
    record Sys(boolean wifi, boolean dev, VdRoute.Wd wd) {}

    /** Real 转发给 VdBuiltinActions，重画可能再次请求准备，动作须幂等。 */
    interface Engine {
        /** false：内置不可用，选路按 romBlocked 走原 Shizuku 流程。 */
        boolean available();
        State state();
        void addListener(Runnable l);
        void removeListener(Runnable l);
        /** 第 3 步「开始配对」：静静放好填码通知、开前台服务、开始找配对弹框（通知权限由页面先查）。 */
        void startPairing();
        void cancelPairing();
        /** 手动填码（V47）；port 为 null = 不知道。 */
        void submitCode(String code, Integer port);
        /** AUTO_ENABLE 先写开无线调试。上轮失败则清掉失败记录重新准备（BEHAVIOR §5）。 */
        void prepare(VdBuiltinActions.Trigger why);
        /** 回到配对那一步时调：10 分钟滑动窗口重新计时（P4）。 */
        void touchPairing();
        /** 离开内置页：看过的配对结果（成功、失败）清掉，下次进第 3 步不再显示旧结论（检视 m1）。 */
        void acknowledgePairing();
        /** 持久化的配对会话读回来以后在主线程上执行（冷启动时点通知回到镜投用；检视 M3）。 */
        void whenPairingRestored(Runnable r);
        /** 重新实时读一次通知能不能用（回到前台、通知授权框回来时调）。 */
        default void refreshNotif() {}
        /** 页面先查通知权限，开会话后快照立即进入 TV_PENDING（§3.1、§12.3 C2）。 */
        void startQrPairing(QrTv tv);
        /** 「改用配对码」/「用配对码配对」：撤掉电视上的码、开配对码会话（第 3 步变成 V42；§3.2 末）。 */
        void switchToCode();
        /** 二维码会话里的「我已扫码」（和点通知 N11 一样：按名字找自己的配对服务）。 */
        void kickQr();
        /** 画中画进成没有（只记录，不改流程；§12.3 C2）。 */
        void setQrPip(boolean on);
    }

    /** 内置路径关掉时，按 romBlocked 走 Shizuku。 */
    static final boolean ENABLED = true;
    /** 单测用：非 null 时盖过 {@link #ENABLED}。 */
    static Boolean override;

    static boolean enabled() { return override != null ? override : ENABLED; }

    /** 读取已发布快照。通知状态必须带当前 Activity 查询，才能分辨权限永久拒绝。 */
    static final class Real implements Engine {
        private final android.app.Activity activity;
        private final VdBuiltinActions actions;
        private final java.util.Map<Runnable, VdBuiltinActions.Listener> wrapped = new java.util.HashMap<>();

        Real(android.app.Activity activity) {
            this.activity = activity;
            actions = com.jinyule.mirror.sender.vd.builtin.VdBuiltin.get(activity.getApplicationContext());
        }

        @Override public boolean available() { return enabled(); }
        /** 实时读到的通知状态（ENG-B 的检查）；回到前台、授权框回来、会话报 P5 时各读一次（集成检视 m9、m11）。 */
        private Notif notifNow;
        private boolean notifErrorSeen;

        @Override public State state() {
            VdBuiltinSnapshot snap = actions.snapshot();
            // 会话刚因为通知不能用（P5）停下：再实时读一次，用户已经给了权限就不显示提醒卡（m11）
            boolean notifError = snap.pairSession == VdBuiltinSnapshot.PairSession.ERROR
                    && (snap.pairError == VdBuiltinSnapshot.PairError.NOTIF_PERMISSION
                    || snap.pairError == VdBuiltinSnapshot.PairError.NOTIF_OFF);
            boolean first = notifError && !notifErrorSeen;
            notifErrorSeen = notifError; // 先记下：回报引擎会同步触发监听、再进到这里
            if (first) refreshNotif();
            return from(snap, notifNow);
        }

        @Override public void refreshNotif() {
            notifNow = notif(com.jinyule.mirror.sender.adb.AdbPairingEnv.refreshNotif(activity));
        }

        @Override public void addListener(Runnable l) {
            if (wrapped.containsKey(l)) return;
            VdBuiltinActions.Listener w = snap -> l.run();
            wrapped.put(l, w);
            actions.addListener(w);
        }

        @Override public void removeListener(Runnable l) {
            VdBuiltinActions.Listener w = wrapped.remove(l);
            if (w != null) actions.removeListener(w);
        }

        @Override public void startPairing() { actions.beginPairing(); }
        @Override public void cancelPairing() { actions.endPairing(); }
        @Override public void submitCode(String code, Integer port) { actions.submitPairingCode(code, port); }
        @Override public void prepare(VdBuiltinActions.Trigger why) { actions.prepare(why); }
        @Override public void touchPairing() { actions.touchPairing(); }
        @Override public void acknowledgePairing() {
            com.jinyule.mirror.sender.adb.AdbPairingCoordinator.get(activity).acknowledge();
        }
        @Override public void whenPairingRestored(Runnable r) {
            com.jinyule.mirror.sender.adb.AdbPairingCoordinator.get(activity).whenRestored(r);
        }
        @Override public void startQrPairing(QrTv tv) {
            VdBuiltinActions.QrTarget t;
            try {
                t = target(activity, tv);
            } catch (IllegalArgumentException e) {
                return; // 地址不对的应答（理论上不会）：不开会话，页面留在 V62
            }
            actions.beginQrPairing(t);
        }
        @Override public void switchToCode() { actions.switchToCodePairing(); }
        @Override public void kickQr() { actions.kickQrPairing(); }
        @Override public void setQrPip(boolean on) { actions.setQrPip(on); }
    }

    /** 界面的电视 → 引擎的显示目标；本机名字、id 和 HELLO 的 name / id 同源（§12.3 C2）。 */
    static VdBuiltinActions.QrTarget target(android.content.Context ctx, QrTv tv) {
        return new VdBuiltinActions.QrTarget(tv.host, tv.port, tv.name, tv.tvId,
                MirrorSessionAndroid.deviceName(ctx), DeviceHistory.deviceId(ctx));
    }

    static Notif notif(VdBuiltinSnapshot.NotifUsable n) {
        switch (n) {
            case NO_PERMISSION: return Notif.PERM;
            case PERMISSION_DENIED_FOREVER: return Notif.PERM_DENIED;
            case CHANNEL_OFF: return Notif.OFF;
            case CHANNEL_LOW: return Notif.LOW;
            default: return Notif.OK;
        }
    }

    /** ENG-B 的通知检查结果 → 界面（P5a / P5b / P5c）。 */
    static Notif notif(com.jinyule.mirror.sender.adb.AdbPairingNotifCheck.Result r) {
        switch (r) {
            case NO_PERMISSION: return Notif.PERM;
            case PERMISSION_BLOCKED: return Notif.PERM_DENIED;
            case OFF: return Notif.OFF;
            case LOW: return Notif.LOW;
            default: return Notif.OK;
        }
    }

    /** 实时通知检查优先。P5 结束会话后回到第 3 步未开始状态，只按最新结果决定是否显示 V46（m11）。 */
    static State from(VdBuiltinSnapshot snap, Notif notifNow) {
        return new State(Objects.requireNonNull(snap), notifNow, null);
    }

    static Cause cause(VdBuiltinSnapshot.FailCause c) {
        switch (c) {
            case NONE: return Cause.NONE;
            case NO_WIFI: return Cause.NO_WIFI;
            case WIRELESS_OFF: return Cause.WIRELESS_OFF;
            case CONNECT_FAILED: return Cause.CONNECT_FAILED;
            default: return Cause.OTHER;
        }
    }

    static Pair qrPair(PairSession session, PairError error) { return project(session, error, true); }
    static Pair pair(PairSession session, PairError error) { return project(session, error, false); }

    /** 两种模式共用会话阶段、P5 和超时 / 断网。二维码版未识别的错误一律按 V66 failed。 */
    private static Pair project(PairSession session, PairError error, boolean qr) {
        return switch (session) {
            case TV_PENDING -> Pair.TV_PENDING;
            case WAITING -> qr ? Pair.QR_WAITING : Pair.WAITING;
            case FOUND -> qr ? Pair.QR_WAITING : Pair.FOUND;
            case WORKING -> qr ? Pair.QR_WORKING : Pair.WORKING;
            case ERROR -> failure(error, qr);
            default -> Pair.NONE; // NONE、PAIRED（之后看助手）
        };
    }

    private static Pair failure(PairError error, boolean qr) {
        return switch (error) {
            case NOTIF_PERMISSION, NOTIF_OFF -> Pair.NONE; // V46 只看实时通知状态
            case TIMEOUT -> qr ? Pair.ERR_QR_TIMEOUT : Pair.ERR_TIMEOUT;
            case NO_WIFI -> qr ? Pair.ERR_QR_NOWIFI : Pair.ERR_NOWIFI;
            case QR_TV_UNREACHABLE -> qr ? Pair.ERR_QR_TVOFF : Pair.ERR_UNKNOWN;
            case QR_TV_UNSUPPORTED -> qr ? Pair.ERR_QR_TVOLD : Pair.ERR_UNKNOWN;
            case QR_TV_BUSY -> qr ? Pair.ERR_QR_TVBUSY : Pair.ERR_UNKNOWN;
            case QR_TV_CLOSED -> qr ? Pair.ERR_QR_TVCLOSED : Pair.ERR_UNKNOWN;
            case QR_TV_LOST -> qr ? Pair.ERR_QR_TVLOST : Pair.ERR_UNKNOWN;
            case QR_HIJACK -> qr ? Pair.ERR_QR_HIJACK : Pair.ERR_UNKNOWN;
            case BAD_CODE -> qr ? Pair.ERR_QR_FAILED : Pair.ERR_CODE;
            case NO_WINDOW -> qr ? Pair.ERR_QR_FAILED : Pair.ERR_WINDOW;
            case SCREEN_LOCKED -> qr ? Pair.ERR_QR_FAILED : Pair.ERR_LOCKED;
            case BAD_FORMAT -> qr ? Pair.ERR_QR_FAILED : Pair.WAITING; // P1 只在通知里原地提示
            default -> qr ? Pair.ERR_QR_FAILED : Pair.ERR_UNKNOWN;
        };
    }

    /** 假引擎：debug 夹具和界面单测用。状态由调用方直接设；动作只记次数，不推进状态。 */
    static final class Fake implements Engine {
        State state;
        int starts, cancels, prepares, touches, acks, qrStarts, toCode, kicks;
        QrTv lastQrTv;
        Boolean lastPip;
        VdBuiltinActions.Trigger lastTrigger;
        String lastCode;
        Integer lastPort;
        private final java.util.List<Runnable> listeners = new java.util.ArrayList<>();

        Fake(State state) { this.state = state; }

        void set(State s) {
            state = s;
            for (Runnable l : new java.util.ArrayList<>(listeners)) l.run();
        }

        @Override public boolean available() { return !state.romBlocked; }
        @Override public State state() { return state; }
        @Override public void addListener(Runnable l) { if (!listeners.contains(l)) listeners.add(l); }
        @Override public void removeListener(Runnable l) { listeners.remove(l); }
        @Override public void startPairing() { starts++; }
        @Override public void cancelPairing() { cancels++; }
        @Override public void submitCode(String code, Integer port) {
            lastCode = code;
            lastPort = port;
        }
        @Override public void prepare(VdBuiltinActions.Trigger why) {
            prepares++;
            lastTrigger = why;
        }
        @Override public void touchPairing() { touches++; }
        @Override public void acknowledgePairing() { acks++; }
        @Override public void whenPairingRestored(Runnable r) { r.run(); }
        @Override public void startQrPairing(QrTv tv) {
            qrStarts++;
            lastQrTv = tv;
        }
        @Override public void switchToCode() { toCode++; }
        @Override public void kickQr() { kicks++; }
        @Override public void setQrPip(boolean on) { lastPip = on; }
    }

    /** M2：只认已授权且稳定的 Shizuku。读不到无线调试且连接失败、或自动开启失败时走 V50，
     * 不能再交给引擎反复尝试，否则首页会一直显示准备中。 */
    static VdRoute.Input input(int sdk, boolean available, State s, Sys sys, ShizukuStatus shizuku,
            ShizukuStartWatch.Phase phase) {
        boolean guessedOff = sys.wd == VdRoute.Wd.UNKNOWN && s.connectFailed;
        VdRoute.Wd wd = guessedOff ? VdRoute.Wd.OFF : sys.wd;
        boolean autoOn = s.autoOn && !guessedOff && s.cause != Cause.WIRELESS_OFF;
        return new VdRoute.Builder().sdk(sdk).noWd(s.noWd)
                .helper(s.helper == Helper.READY)
                .shizuku(shizuku == ShizukuStatus.READY && phase != ShizukuStartWatch.Phase.CONFIRMING)
                .paired(s.paired).keyBad(s.keyBad).revoked(s.revoked)
                .launching(s.helper.launching()).launchFailed(s.helper.failed())
                .wifi(sys.wifi).dev(sys.dev).wd(wd).autoOn(autoOn).notAllowed(s.notAllowed)
                .romBlocked(s.romBlocked || !available).build();
    }
}
