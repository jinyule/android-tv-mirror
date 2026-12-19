package com.local.mirror.sender;

import com.local.mirror.sender.vd.ShizukuStartWatch;
import com.local.mirror.sender.vd.ShizukuStatus;
import com.local.mirror.sender.vd.VdRoute;
import com.local.mirror.sender.vd.builtin.VdBuiltinActions;
import com.local.mirror.sender.vd.builtin.VdBuiltinSnapshot;

import java.util.Objects;

/**
 * 界面这一侧看到的内置配对 / 镜投助手（IMPL-SPEC §12.10.13 #21、#23、#26、#27）。
 *
 * <p>页面只认这里的 {@link State}（按页面要的样子整理过）和 {@link Engine}。正式实现 {@link Real} 把 ENG-A 的
 * {@link VdBuiltinSnapshot} / {@link VdBuiltinActions} 转过来（{@link #from}）；debug 夹具和单测用 {@link Fake}。
 */
final class VdBuiltinUi {
    private VdBuiltinUi() {}

    /** 配对会话的子状态（第 3 步 V41–V45）。 */
    enum Pair {
        /** 没有会话（V41）。 */
        NONE,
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
        ERR_UNKNOWN;

        boolean error() { return ordinal() >= ERR_CODE.ordinal(); }

        /** 会话还开着（通知还在，可以接着在原通知里填）。 */
        boolean live() { return this == WAITING || this == FOUND || this == WORKING || this == ERR_CODE || this == ERR_WINDOW
                || this == ERR_LOCKED; }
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
            connectFailed = b.connectFailed;
            hotspot = b.hotspot;
            askPort = b.askPort;
            noWd = b.noWd;
            romBlocked = b.romBlocked;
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
            b.connectFailed = connectFailed;
            b.hotspot = hotspot;
            b.askPort = askPort;
            b.noWd = noWd;
            b.romBlocked = romBlocked;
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
                    && connectFailed == x.connectFailed && Objects.equals(hotspot, x.hotspot) && askPort == x.askPort
                    && noWd == x.noWd && romBlocked == x.romBlocked;
        }

        @Override public int hashCode() {
            return Objects.hash(paired, keyBad, revoked, pair, helper, attempt, notif, notAllowed, autoOn,
                    autoRefused, expireOff, connectFailed, hotspot, askPort, noWd, romBlocked);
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
        boolean autoRefused, expireOff, connectFailed;
        Boolean hotspot;
        boolean askPort, noWd, romBlocked;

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
        Builder connectFailed(boolean v) { connectFailed = v; return this; }
        Builder hotspot(Boolean v) { hotspot = v; return this; }
        Builder askPort(boolean v) { askPort = v; return this; }
        Builder noWd(boolean v) { noWd = v; return this; }
        Builder romBlocked(boolean v) { romBlocked = v; return this; }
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
            actions = com.local.mirror.sender.vd.builtin.VdBuiltin.get(activity.getApplicationContext());
        }

        @Override public boolean available() { return enabled(); }
        @Override public State state() {
            VdBuiltinSnapshot snap = actions.snapshot();
            // 快照里还没有（ENG-B 在后台读完才回报）时，用 ENG-B 的检查直接读一次（只读不回报，免得回报又触发重画）
            return from(snap, snap.notifUsable == VdBuiltinSnapshot.NotifUsable.UNKNOWN
                    ? notif(com.local.mirror.sender.adb.AdbPairingNotifCheck.read(activity)) : null, locked(snap));
        }

        private boolean locked(VdBuiltinSnapshot snap) {
            if (snap.pairSession != VdBuiltinSnapshot.PairSession.ERROR
                    || snap.pairError != VdBuiltinSnapshot.PairError.NO_WINDOW) return false;
            try {
                return "locked".equals(com.local.mirror.sender.adb.AdbPairingCoordinator.get(activity)
                        .snapshot().pageReason());
            } catch (RuntimeException e) {
                return false;
            }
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
            com.local.mirror.sender.adb.AdbPairingCoordinator.get(activity).acknowledge();
        }
        @Override public void whenPairingRestored(Runnable r) {
            com.local.mirror.sender.adb.AdbPairingCoordinator.get(activity).whenRestored(r);
        }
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
    static Notif notif(com.local.mirror.sender.adb.AdbPairingNotifCheck.Result r) {
        switch (r) {
            case NO_PERMISSION: return Notif.PERM;
            case PERMISSION_BLOCKED: return Notif.PERM_DENIED;
            case OFF: return Notif.OFF;
            case LOW: return Notif.LOW;
            default: return Notif.OK;
        }
    }

    /** ENG-A 快照 → 界面状态。{@code ownNotif} 非 null 时盖过快照里的通知状态（ENG-B 还没回报时界面自己读的）。 */
    static State from(VdBuiltinSnapshot snap, Notif ownNotif) { return from(snap, ownNotif, false); }

    /**
     * @param locked ENG-B 的页面变体是 locked（ENG-A 加 PairError.SCREEN_LOCKED 之前，锁屏借 ERROR + NO_WINDOW 回报）
     */
    static State from(VdBuiltinSnapshot snap, Notif ownNotif, boolean locked) {
        Notif notif = ownNotif != null ? ownNotif : notif(snap.notifUsable);
        // 开始配对时通知不能用，会话报 P5：页面按通知状态显示 V46，第 3 步回到「还没开始」
        if (snap.pairSession == VdBuiltinSnapshot.PairSession.ERROR) {
            if (snap.pairError == VdBuiltinSnapshot.PairError.NOTIF_PERMISSION && notif == Notif.OK) notif = Notif.PERM;
            if (snap.pairError == VdBuiltinSnapshot.PairError.NOTIF_OFF && notif == Notif.OK) notif = Notif.OFF;
        }
        Builder b = new Builder().paired(snap.paired()).keyBad(snap.keyBad()).revoked(snap.revoked())
                .pair(pair(snap.pairSession, snap.pairError, locked)).notif(notif)
                // P3 找不到弹框之后，手动填码面板多出端口框（V47 变体 port）；锁屏那种要重新打开弹框，不问端口
                .askPort(pair(snap.pairSession, snap.pairError, locked) == Pair.ERR_WINDOW)
                .autoOn(snap.canAutoEnableWireless())
                .noWd(snap.noWd).romBlocked(snap.romBlocked).notAllowed(snap.notAllowed)
                .hotspot(snap.hotspot == VdBuiltinSnapshot.Tri.ON ? Boolean.TRUE
                        : snap.hotspot == VdBuiltinSnapshot.Tri.OFF ? Boolean.FALSE : null)
                .autoRefused(snap.secureSettings == VdBuiltinSnapshot.Grant.REFUSED)
                .expireOff(snap.noExpiryOn())
                .connectFailed(snap.helper == VdBuiltinSnapshot.Helper.FAILED
                        && snap.failCause == VdBuiltinSnapshot.FailCause.CONNECT_FAILED);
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

    static Pair pair(VdBuiltinSnapshot.PairSession session, VdBuiltinSnapshot.PairError error) {
        return pair(session, error, false);
    }

    static Pair pair(VdBuiltinSnapshot.PairSession session, VdBuiltinSnapshot.PairError error, boolean locked) {
        if (session == VdBuiltinSnapshot.PairSession.ERROR) {
            // ENG-A 加了 SCREEN_LOCKED 以后按它（按名字比，接口还没加时也能编译）；之前看 ENG-B 的页面变体
            if ("SCREEN_LOCKED".equals(error.name())) return Pair.ERR_LOCKED;
            if (locked && error == VdBuiltinSnapshot.PairError.NO_WINDOW) return Pair.ERR_LOCKED;
        }
        switch (session) {
            case WAITING: return Pair.WAITING;
            case FOUND: return Pair.FOUND;
            case WORKING: return Pair.WORKING;
            case ERROR:
                switch (error) {
                    case BAD_CODE: return Pair.ERR_CODE;
                    case NO_WINDOW: return Pair.ERR_WINDOW;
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
        int starts, cancels, prepares, touches, acks;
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
    }

    /**
     * 拼选路输入。Shizuku 只认「已授权并且稳定」（§12.10.2：在运行但没授权镜投时不弹框，走内置；版本太旧当作没有）。
     * 无线调试读不到、上一次又连不上本机无线调试时，当作关着（§12.10.2 补充规则：落到 V50）。
     */
    static VdRoute.Input input(int sdk, boolean available, State s, Sys sys, ShizukuStatus shizuku,
            ShizukuStartWatch.Phase phase) {
        VdRoute.Wd wd = sys.wd == VdRoute.Wd.UNKNOWN && s.connectFailed ? VdRoute.Wd.OFF : sys.wd;
        return new VdRoute.Builder().sdk(sdk).noWd(s.noWd)
                .helper(s.helper == Helper.READY)
                .shizuku(shizuku == ShizukuStatus.READY && phase != ShizukuStartWatch.Phase.CONFIRMING)
                .paired(s.paired).keyBad(s.keyBad).revoked(s.revoked)
                .launching(s.helper.launching()).launchFailed(s.helper.failed())
                .wifi(sys.wifi).dev(sys.dev).wd(wd).autoOn(s.autoOn).notAllowed(s.notAllowed)
                .romBlocked(s.romBlocked || !available).build();
    }
}
