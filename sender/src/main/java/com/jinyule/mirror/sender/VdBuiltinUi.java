package com.jinyule.mirror.sender;

import com.jinyule.mirror.sender.vd.ShizukuStartWatch;
import com.jinyule.mirror.sender.vd.ShizukuStatus;
import com.jinyule.mirror.sender.vd.VdRoute;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot;

import java.util.Objects;

/**
 * 界面这一侧看到的内置配对 / 镜投助手（IMPL-SPEC §12.10.13 #21、#23、#26、#27）。
 *
 * <p>页面只认这里的 {@link State}（按页面要的样子整理过）和 {@link Engine}。正式实现 {@link Real} 把 ENG-A 的
 * {@link VdBuiltinSnapshot} / {@link VdBuiltinActions} 转过来（{@link #from}）；debug 夹具和单测用 {@link Fake}。
 */
final class VdBuiltinUi {
    private VdBuiltinUi() {}

    /**
     * 配对会话的子状态（第 3 步：配对码版 V41–V45，二维码版 V62–V66，DESIGN-qr-pairing §3.2、§5.1）。
     * 顺序有用：{@link #error()} 从 {@link #ERR_CODE} 起算。
     */
    enum Pair {
        /** 没有会话（V41 / V62）。 */
        NONE,
        /** 二维码版：已连电视、发了显示请求，等电视回话（V63）。 */
        TV_PENDING,
        /** 二维码版：电视已显示二维码，等扫码（V64；锁过屏、见过陌生码是 {@link State} 里的标志）。 */
        QR_WAITING,
        /** 二维码版：找到了自己的配对服务，正在配对（V65）。 */
        QR_WORKING,
        /** 会话中，还没找到配对码弹框（V42）。 */
        WAITING,
        /** 找到了本机的配对服务（V43）。 */
        FOUND,
        /** 收到填码，正在配对（V44）。 */
        WORKING,
        /** P2 码不对或已失效；会话还在，通知里的输入框还在。 */
        ERR_CODE,
        /** P3 填码后 5 秒内找不到弹框；会话还在。 */
        ERR_WINDOW,
        /** P3 变体 locked：配对时锁了屏，系统关掉了配对码弹框（POC 实测）；会话还在，要重新打开弹框。 */
        ERR_LOCKED,
        /** P4 10 分钟没成功，会话已结束。 */
        ERR_TIMEOUT,
        /** P6 会话中断了 Wi‑Fi，会话已结束。 */
        ERR_NOWIFI,
        /** 其他失败，会话已结束。 */
        ERR_UNKNOWN,
        // 二维码版出错（V66 各变体，会话都已结束；§5.3）
        /** 5 分钟没扫到（V66 timeout）。 */
        ERR_QR_TIMEOUT,
        /** 扫到了、找到了服务，但没配上（V66 failed）。 */
        ERR_QR_FAILED,
        /** 疑似被别的设备抢先（V66 hijack，§8.2）。 */
        ERR_QR_HIJACK,
        /** 电视上的二维码被关掉（遥控器返回、切走；V66 tvclosed）。 */
        ERR_QR_TVCLOSED,
        /** 到电视的连接断了、重连没接上（V66 tvlost，第 29 轮 N1）。 */
        ERR_QR_TVLOST,
        /** 会话中断了 Wi‑Fi（V66 nowifi）。 */
        ERR_QR_NOWIFI,
        /** 连不上电视 / 电视没回话（V66 tvoff）。 */
        ERR_QR_TVOFF,
        /** 电视的接收端不认识二维码（老版本；V66 tvold）。 */
        ERR_QR_TVOLD,
        /** 电视正给别的手机显示、正在处理别的请求或限频（V66 tvbusy）。 */
        ERR_QR_TVBUSY;

        boolean error() { return ordinal() >= ERR_CODE.ordinal(); }

        /** 会话还开着（通知还在，可以接着在原通知里填 / 电视上的码还在）。 */
        boolean live() { return this == WAITING || this == FOUND || this == WORKING || this == ERR_CODE || this == ERR_WINDOW
                || this == ERR_LOCKED || this == TV_PENDING || this == QR_WAITING || this == QR_WORKING; }

        /** 二维码版的会话或结果。 */
        boolean qr() { return this == TV_PENDING || this == QR_WAITING || this == QR_WORKING || ordinal() >= ERR_QR_TIMEOUT.ordinal(); }

        /** 二维码版出错时，问题出在「电视用不了」上：主按钮是「用配对码配对」（§3.2 主次规则）。 */
        boolean tvUnusable() { return this == ERR_QR_TVOFF || this == ERR_QR_TVOLD || this == ERR_QR_TVBUSY; }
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
            if (!(o instanceof QrTv)) return false;
            QrTv x = (QrTv) o;
            return name.equals(x.name) && host.equals(x.host) && port == x.port && Objects.equals(tvId, x.tvId);
        }

        @Override public int hashCode() { return Objects.hash(name, host, port, tvId); }

        @Override public String toString() { return name + "@" + host + ":" + port; }
    }

    /** 镜投助手（#23）。 */
    enum Helper {
        /** 没在运行，也没在准备。 */
        IDLE,
        /** 正在准备（第 {@link State#attempt} 次）。 */
        PREPARING,
        /** 收到 Binder，确认 2.5 秒中。 */
        CONFIRMING,
        /** 就绪。 */
        READY,
        /** 这一轮 5 次都没起来，主要原因是连不上 / 起不来。 */
        FAILED,
        /** 这一轮 5 次都没起来，多数是「启动后 2.5 秒内断开」。 */
        FAILED_STOPPED;

        boolean launching() { return this == PREPARING || this == CONFIRMING; }
        boolean failed() { return this == FAILED || this == FAILED_STOPPED; }
    }

    /**
     * 助手准备失败的原因（引擎 {@code failCause} 归成界面要分的几种；集成检视 M2、M5）。
     * 不在 Wi‑Fi、无线调试关着这两种引擎不自动重试，界面要让用户做对应那一步，不能当「试了 5 次都没准备好」。
     */
    enum Cause {
        NONE,
        /** 不在 Wi‑Fi（P6）。 */
        NO_WIFI,
        /** 无线调试读到关着，或自动打开没开成（P10）。 */
        WIRELESS_OFF,
        /** 连不上本机无线调试（无线调试读不到时据此当作关着）。 */
        CONNECT_FAILED,
        /** 其他（起不来、起来又停了……）。 */
        OTHER
    }

    /** 通知能不能用（#26，§12.10.6 P5）。 */
    enum Notif {
        OK,
        /** P5a：Android 13+ 没给通知权限，还能弹系统授权框。 */
        PERM,
        /** P5a：被永久拒绝，只能去 App 通知设置。 */
        PERM_DENIED,
        /** P5b：「配对码」频道或整个 App 通知被关。 */
        OFF,
        /** P5c：频道被调到 HIGH 以下（读得到时才报）。 */
        LOW
    }

    /** 引擎快照（不可变）。 */
    static final class State {
        final boolean paired, keyBad, revoked;
        final Pair pair;
        final Helper helper;
        /** 正在准备时是第几次（1–5）。 */
        final int attempt;
        final Notif notif;
        /** 这个 Wi‑Fi 没被「始终允许」（按 BSSID）。 */
        final boolean notAllowed;
        /** 持有 WRITE_SECURE_SETTINGS 且「重启后自动准备」开着。 */
        final boolean autoOn;
        /** P14：系统不让镜投拿「自动打开无线调试」的授权。 */
        final boolean autoRefused;
        /** 授权超时已经是 0（不管是谁改的）：V10 的「不让配对过期」卡不显示。 */
        final boolean expireOff;
        /** 授权超时是 0、且不是镜投改的（ON_BY_SYSTEM）：V10 卡副文说「系统里已设置」（走查 #7）。 */
        final boolean expireBySystem;
        /** 上一次准备失败的原因（没失败为 NONE）。 */
        final Cause cause;
        /** 上一次连本机无线调试连不上（无线调试读不到时据此当作关着，落到 V50）。 */
        final boolean connectFailed;
        /** 热点开着；null = 读不到（#27）。 */
        final Boolean hotspot;
        /** 手动填码后 5 秒内没找到弹框：手动填码面板出现端口框（V47 变体 port）。 */
        final boolean askPort;
        /** 这台手机没有无线调试（P12）。 */
        final boolean noWd;
        /** POC 写死的不可用 ROM（§12.10.14）。 */
        final boolean romBlocked;
        /** 二维码会话：在哪台电视上显示（显示名；没有二维码会话时 null）。 */
        final String qrTv;
        /** 二维码显示期到点（{@code SystemClock.elapsedRealtime()}；没有时 0）。界面自己每秒算剩余。 */
        final long qrDeadline;
        /** 二维码会话中锁过屏（V64 locked）。 */
        final boolean qrLocked;
        /** 镜投醒着时见过不是自己的二维码配对服务（V64 foreign，§8.3）。 */
        final boolean qrForeign;
        /** 点了几次通知「扫完二维码后点这里」。 */
        final int qrKicks;
        /** 二维码刚配对成功：扫码设置任务和画中画小窗据此回到镜投。 */
        final boolean justPaired;

        State(Builder b) {
            paired = b.paired;
            keyBad = b.keyBad;
            revoked = b.revoked;
            pair = b.pair;
            helper = b.helper;
            attempt = b.attempt;
            notif = b.notif;
            notAllowed = b.notAllowed;
            autoOn = b.autoOn;
            autoRefused = b.autoRefused;
            expireOff = b.expireOff;
            expireBySystem = b.expireBySystem;
            cause = b.cause;
            connectFailed = b.cause == Cause.CONNECT_FAILED;
            hotspot = b.hotspot;
            askPort = b.askPort;
            noWd = b.noWd;
            romBlocked = b.romBlocked;
            qrTv = b.qrTv;
            qrDeadline = b.qrDeadline;
            qrLocked = b.qrLocked;
            qrForeign = b.qrForeign;
            qrKicks = b.qrKicks;
            justPaired = b.justPaired;
        }

        Builder toBuilder() {
            Builder b = new Builder();
            b.paired = paired;
            b.keyBad = keyBad;
            b.revoked = revoked;
            b.pair = pair;
            b.helper = helper;
            b.attempt = attempt;
            b.notif = notif;
            b.notAllowed = notAllowed;
            b.autoOn = autoOn;
            b.autoRefused = autoRefused;
            b.expireOff = expireOff;
            b.expireBySystem = expireBySystem;
            b.cause = cause;
            b.hotspot = hotspot;
            b.askPort = askPort;
            b.noWd = noWd;
            b.romBlocked = romBlocked;
            b.qrTv = qrTv;
            b.qrDeadline = qrDeadline;
            b.qrLocked = qrLocked;
            b.qrForeign = qrForeign;
            b.qrKicks = qrKicks;
            b.justPaired = justPaired;
            return b;
        }

        /** 配对可用：有钥匙、读得出、没被收回。 */
        boolean pairOk() { return paired && !keyBad && !revoked; }

        @Override public boolean equals(Object o) {
            if (!(o instanceof State)) return false;
            State x = (State) o;
            return paired == x.paired && keyBad == x.keyBad && revoked == x.revoked && pair == x.pair
                    && helper == x.helper && attempt == x.attempt && notif == x.notif && notAllowed == x.notAllowed
                    && autoOn == x.autoOn && autoRefused == x.autoRefused && expireOff == x.expireOff
                    && expireBySystem == x.expireBySystem
                    && cause == x.cause && Objects.equals(hotspot, x.hotspot) && askPort == x.askPort
                    && noWd == x.noWd && romBlocked == x.romBlocked && Objects.equals(qrTv, x.qrTv)
                    && qrDeadline == x.qrDeadline && qrLocked == x.qrLocked && qrForeign == x.qrForeign
                    && qrKicks == x.qrKicks && justPaired == x.justPaired;
        }

        @Override public int hashCode() {
            return Objects.hash(paired, keyBad, revoked, pair, helper, attempt, notif, notAllowed, autoOn,
                    autoRefused, expireOff, expireBySystem, cause, hotspot, askPort, noWd, romBlocked, qrTv, qrDeadline, qrLocked,
                    qrForeign, qrKicks, justPaired);
        }
    }

    static final class Builder {
        boolean paired, keyBad, revoked;
        Pair pair = Pair.NONE;
        Helper helper = Helper.IDLE;
        int attempt = 1;
        Notif notif = Notif.OK;
        boolean notAllowed;
        boolean autoOn = true;
        boolean autoRefused, expireOff, expireBySystem;
        Cause cause = Cause.NONE;
        Boolean hotspot;
        boolean askPort, noWd, romBlocked;
        String qrTv;
        long qrDeadline;
        boolean qrLocked, qrForeign;
        int qrKicks;
        boolean justPaired;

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
        Builder expireOff(boolean v) { expireOff = v; return this; }
        Builder expireBySystem(boolean v) { expireBySystem = v; return this; }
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
        State build() { return new State(this); }
    }

    /** 系统开关（界面自己读，夹具可覆盖）。 */
    static final class Sys {
        final boolean wifi, dev;
        final VdRoute.Wd wd;

        Sys(boolean wifi, boolean dev, VdRoute.Wd wd) {
            this.wifi = wifi;
            this.dev = dev;
            this.wd = wd;
        }

        @Override public boolean equals(Object o) {
            return o instanceof Sys && ((Sys) o).wifi == wifi && ((Sys) o).dev == dev && ((Sys) o).wd == wd;
        }

        @Override public int hashCode() { return Objects.hash(wifi, dev, wd); }
    }

    /**
     * 界面用的动作（#21、#23）。正式实现 {@link Real} 转给 ENG-A 的 {@link VdBuiltinActions}；实现要幂等：页面每次重画都可能
     * 再调一次「准备」。
     */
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
        /**
         * 启动镜投助手（AUTO_ENABLE 时由引擎先写开无线调试，BEHAVIOR §5「用途」）；这一轮失败过就清掉失败记录重来一轮。
         */
        void prepare(VdBuiltinActions.Trigger why);
        /** 回到配对那一步时调：10 分钟滑动窗口重新计时（P4）。 */
        void touchPairing();
        /** 离开内置页：看过的配对结果（成功、失败）清掉，下次进第 3 步不再显示旧结论（检视 m1）。 */
        void acknowledgePairing();
        /** 持久化的配对会话读回来以后在主线程上执行（冷启动时点通知回到镜投用；检视 M3）。 */
        void whenPairingRestored(Runnable r);
        /** 重新实时读一次通知能不能用（回到前台、通知授权框回来时调）。 */
        default void refreshNotif() {}
        /**
         * 第 3 步「在电视上显示二维码」/「再显示一次」：开二维码会话，快照立刻到 {@link Pair#TV_PENDING}
         * （DESIGN-qr-pairing §3.1 第 2 条、§12.3 C2；通知权限由页面先查）。
         */
        void startQrPairing(QrTv tv);
        /** 「改用配对码」/「用配对码配对」：撤掉电视上的码、开配对码会话（第 3 步变成 V42；§3.2 末）。 */
        void switchToCode();
        /** 二维码会话里的「我已扫码」（和点通知 N11 一样：按名字找自己的配对服务）。 */
        void kickQr();
        /** 画中画进成没有（只记录，不改流程；§12.3 C2）。 */
        void setQrPip(boolean on);
    }

    /**
     * 内置路径的总开关。ENG-A 的接口已接上（{@link Real}）；引擎、配对会话还是占位实现的时候，12+ 的用户会进首次设置却配不上，
     * 所以协调者合并 P1 各包之前可以在这里关掉（关掉 = 和 p1-base 一样走 Shizuku）。单测里用 {@link #override} 切换。
     */
    static final boolean ENABLED = true;
    /** 单测用：非 null 时盖过 {@link #ENABLED}。 */
    static Boolean override;

    static boolean enabled() { return override != null ? override : ENABLED; }

    /** 正式实现：读 ENG-A 的快照、调它的动作；通知能不能用（#26）先由界面自己读（ENG-B 给了以后换成它的）。 */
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

    /** 通知能不能用（§12.10.6 P5）：权限 → App 通知总开关 → 「配对码」频道的重要程度。 */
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

    /**
     * ENG-A 快照 → 界面状态。{@code notifNow} 是界面实时读到的通知状态，非 null 时盖过快照里的。
     * 集成检视 m11：会话以 P5 结束不再强制显示提醒卡（V46），只看实时读到的通知状态；第 3 步回到「还没开始」。
     */
    static State from(VdBuiltinSnapshot snap, Notif notifNow) {
        Notif notif = notifNow != null ? notifNow : notif(snap.notifUsable);
        Pair pair = snap.pairMode == VdBuiltinSnapshot.PairMode.QR ? qrPair(snap.pairSession, snap.pairError)
                : pair(snap.pairSession, snap.pairError);
        boolean qr = pair.qr();
        Builder b = new Builder().paired(snap.paired()).keyBad(snap.keyBad()).revoked(snap.revoked())
                .pair(pair).notif(notif)
                .qrTv(qr && !snap.qrTvName.isEmpty() ? snap.qrTvName : null).qrDeadline(qr ? snap.qrDeadline : 0)
                .qrLocked(qr && snap.qrLocked).qrForeign(qr && snap.qrForeign).qrKicks(qr ? snap.qrKicks : 0)
                .justPaired(snap.pairMode == VdBuiltinSnapshot.PairMode.QR
                        && snap.pairSession == VdBuiltinSnapshot.PairSession.PAIRED)
                // P3 找不到弹框之后，手动填码面板多出端口框（V47 变体 port）；锁屏那种要重新打开弹框，不问端口
                .askPort(pair(snap.pairSession, snap.pairError) == Pair.ERR_WINDOW)
                .autoOn(snap.canAutoEnableWireless())
                .noWd(snap.noWd).romBlocked(snap.romBlocked).notAllowed(snap.notAllowed)
                .hotspot(snap.hotspot == VdBuiltinSnapshot.Tri.ON ? Boolean.TRUE
                        : snap.hotspot == VdBuiltinSnapshot.Tri.OFF ? Boolean.FALSE : null)
                .autoRefused(snap.secureSettings == VdBuiltinSnapshot.Grant.REFUSED)
                .expireOff(snap.noExpiryOn())
                .expireBySystem(snap.noExpiry == VdBuiltinSnapshot.NoExpiry.ON_BY_SYSTEM)
                .cause(snap.helper == VdBuiltinSnapshot.Helper.FAILED ? cause(snap.failCause) : Cause.NONE);
        switch (snap.helper) {
            case PREPARING:
                b.helper(snap.confirming ? Helper.CONFIRMING : Helper.PREPARING).attempt(Math.max(1, snap.attempt));
                break;
            case READY: b.helper(Helper.READY); break;
            case FAILED: b.helper(snap.failedMostlyStopped() ? Helper.FAILED_STOPPED : Helper.FAILED); break;
            default: b.helper(Helper.IDLE); break;
        }
        return b.build();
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

    /** 二维码模式的会话 → 界面（DESIGN-qr-pairing §5.1、§5.3；超时、断网复用 TIMEOUT / NO_WIFI）。 */
    static Pair qrPair(VdBuiltinSnapshot.PairSession session, VdBuiltinSnapshot.PairError error) {
        switch (session) {
            case TV_PENDING: return Pair.TV_PENDING;
            case WAITING:
            case FOUND: return Pair.QR_WAITING;
            case WORKING: return Pair.QR_WORKING;
            case ERROR:
                switch (error) {
                    case TIMEOUT: return Pair.ERR_QR_TIMEOUT;
                    case NO_WIFI: return Pair.ERR_QR_NOWIFI;
                    case QR_TV_UNREACHABLE: return Pair.ERR_QR_TVOFF;
                    case QR_TV_UNSUPPORTED: return Pair.ERR_QR_TVOLD;
                    case QR_TV_BUSY: return Pair.ERR_QR_TVBUSY;
                    case QR_TV_CLOSED: return Pair.ERR_QR_TVCLOSED;
                    case QR_TV_LOST: return Pair.ERR_QR_TVLOST;
                    case QR_HIJACK: return Pair.ERR_QR_HIJACK;
                    // P5 通知不能用：没开始成，页面显示 V46（同配对码版）
                    case NOTIF_PERMISSION:
                    case NOTIF_OFF: return Pair.NONE;
                    // QR_FAILED、其他：按 V66 failed 显示
                    default: return Pair.ERR_QR_FAILED;
                }
            default: return Pair.NONE;
        }
    }

    static Pair pair(VdBuiltinSnapshot.PairSession session, VdBuiltinSnapshot.PairError error) {
        switch (session) {
            case TV_PENDING: return Pair.TV_PENDING;
            case WAITING: return Pair.WAITING;
            case FOUND: return Pair.FOUND;
            case WORKING: return Pair.WORKING;
            case ERROR:
                switch (error) {
                    case BAD_CODE: return Pair.ERR_CODE;
                    case NO_WINDOW: return Pair.ERR_WINDOW;
                    case SCREEN_LOCKED: return Pair.ERR_LOCKED;
                    case TIMEOUT: return Pair.ERR_TIMEOUT;
                    case NO_WIFI: return Pair.ERR_NOWIFI;
                    // P1 格式不对只在通知里原地提示，会话照常
                    case BAD_FORMAT: return Pair.WAITING;
                    // P5 通知不能用：没开始成，页面显示 V46
                    case NOTIF_PERMISSION:
                    case NOTIF_OFF: return Pair.NONE;
                    default: return Pair.ERR_UNKNOWN;
                }
            default: return Pair.NONE; // NONE、PAIRED（之后看助手）
        }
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

    /**
     * 拼选路输入。Shizuku 只认「已授权并且稳定」（§12.10.2：在运行但没授权镜投时不弹框，走内置；版本太旧当作没有）。
     * 无线调试读不到、上一次又连不上本机无线调试时，当作关着（§12.10.2 补充规则：落到 V50）。
     * <p>集成检视 M2：这两种情况不能再走「自动打开」——引擎读不到开关时不会去写开（读不到按开着算），
     * 引擎报「无线调试关着」时已经试过自动打开、没开成；再交给引擎只会同样失败，首页一直「正在准备」。
     * 所以都让用户自己去开（V50）。
     */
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
