package com.jinyule.mirror.sender.vd.builtin;

import android.content.Context;

import com.jinyule.mirror.sender.adb.AdbPairingCoordinator;

import java.util.concurrent.Callable;

/**
 * 内置配对 + 镜投助手的入口：界面用 {@link #get} 拿 {@link VdBuiltinActions}；ENG-B 的配对会话用
 * {@link #setPairingSessions} 接进来、用 {@link #reportPairing} / {@link #reportPaired} 回报。
 */
public final class VdBuiltin {
    private VdBuiltin() {
    }

    /** 配对会话（ENG-B 实现，#21、#22）。所有方法主线程调，立即返回。 */
    public interface PairingSessions {
        void begin();

        void end();

        void submit(String code, Integer port);

        /** 滑动窗口重新计时；没有会话时什么都不做。 */
        void touch();

        // 二维码配对（DESIGN-qr-pairing §12.3 C2；ENG-B 的 AdbPairingCoordinator 实现）

        default void beginQr(VdBuiltinActions.QrTarget target) {
        }

        default void switchToCode() {
            begin();
        }

        /** 「我已扫码」；可能阻塞几秒，调用方不在主线程。 */
        default void kickQr() {
        }

        default void setQrPip(boolean inPip) {
        }
    }

    /** ENG-B #24：自动打开无线调试。阻塞调用，在引擎线程上调；实现自己做写入、看 3 秒、notAllowed 按 BSSID 记、限频。 */
    public interface WirelessAutoOn {
        enum Outcome {
            /** 已经开着，或写开后 3 秒内没被拨回。 */
            ON,
            /** 写开后被系统拨回（这个 Wi‑Fi 没被「始终允许」）。 */
            NOT_ALLOWED,
            /** 没有 WRITE_SECURE_SETTINGS，或者限频中，没写。 */
            SKIPPED,
            FAILED,
        }

        Outcome enable(long timeoutMs) throws InterruptedException;
    }

    private static volatile WirelessAutoOn wirelessAutoOn;

    public static void setWirelessAutoOn(WirelessAutoOn w) {
        wirelessAutoOn = w;
    }

    static WirelessAutoOn wirelessAutoOn() {
        return wirelessAutoOn;
    }

    /** ENG-B #24：当前 Wi‑Fi 是否没被「始终允许」（换网络时报 false）。任何线程。 */
    public static void reportNotAllowed(Context context, boolean notAllowed) {
        update(context, b -> b.notAllowed(notAllowed));
    }

    /** ENG-B #26：通知能不能用。任何线程。 */
    public static void reportNotifUsable(Context context, VdBuiltinSnapshot.NotifUsable state) {
        update(context, b -> b.notifUsable(state));
    }

    /** ENG-B #27：热点开关。任何线程。 */
    public static void reportHotspot(Context context, VdBuiltinSnapshot.Tri state) {
        update(context, b -> b.hotspot(state));
    }

    /** 引擎实现：外部回报的环境字段并进快照。 */
    interface Reports {
        void update(java.util.function.Consumer<VdBuiltinSnapshot.Builder> change, boolean qrPaired);
    }

    private static void update(Context context, java.util.function.Consumer<VdBuiltinSnapshot.Builder> change) {
        update(context, change, false);
    }

    private static void update(Context context, java.util.function.Consumer<VdBuiltinSnapshot.Builder> change, boolean qrPaired) {
        VdBuiltinActions a = get(context);
        if (a instanceof Reports) ((Reports) a).update(change, qrPaired);
    }

    private static volatile VdBuiltinActions instance;

    /** 单测用：换上假的引擎，返回原来的（接缝测试结束时换回）。 */
    static VdBuiltinActions swapForTest(VdBuiltinActions a) {
        VdBuiltinActions old = instance;
        instance = a;
        return old;
    }

    private static volatile PairingSessions sessions;

    /** 每个进程一份。 */
    public static VdBuiltinActions get(Context context) {
        VdBuiltinActions a = instance;
        if (a != null) return a;
        synchronized (VdBuiltin.class) {
            if (instance == null) {
                instance = VdBuiltinEngine.get(context);
                installPairing(context);
            }
            return instance;
        }
    }

    /** 进程起来后调一次 ENG-B 的 {@link AdbPairingCoordinator#install}（幂等：注册 PairingSessions、恢复持久化的会话）。 */
    private static void installPairing(Context context) {
        AdbPairingCoordinator.install(context.getApplicationContext() != null ? context.getApplicationContext() : context);
    }

    public static void setPairingSessions(PairingSessions s) {
        sessions = s;
    }

    static PairingSessions pairingSessions() {
        return sessions;
    }

    /** 配对握手前等退避最多等多久；再长就这次不握手（报连接失败，由配对流程照常处理）。 */
    static final long PAIR_BACKOFF_WAIT_MS = 5_000;

    /**
     * ENG-B：配对的 TLS 握手经这里串行（检视 M6），和启动助手、静默续期不同时握手。body 在调用方线程上跑；
     * 等锁期间线程被中断时抛 InterruptedException。
     *
     * <p>集成检视 A2：和启动、续期共用同一个闸门。取得锁之后如果还在握手退避中，最多等 {@link #PAIR_BACKOFF_WAIT_MS}，
     * 还不行就抛 {@code AdbPairingException(CONNECT_FAILED)}；body 抛 TLS 失败、协议错误时记进共享退避，码填错
     * （WRONG_CODE）、端口连不上不记。配对是用户在前台（或填码广播里）发起的，不按窗口拦。
     */
    public static <T> T withAdbdHandshake(Callable<T> body) throws Exception {
        VdBuiltinLocks.HANDSHAKE.lockInterruptibly();
        try {
            long left = VdBuiltinLocks.GATE.backoffLeft(android.os.SystemClock.elapsedRealtime());
            if (left > PAIR_BACKOFF_WAIT_MS) {
                throw new com.jinyule.mirror.sender.adb.AdbPairingException(
                        com.jinyule.mirror.sender.adb.AdbPairingException.Reason.CONNECT_FAILED,
                        "握手退避中（还要 " + left + " ms），这次不握手");
            }
            if (left > 0) Thread.sleep(left);
            try {
                return body.call();
            } catch (com.jinyule.mirror.sender.adb.AdbPairingException e) {
                if (pairingHandshakeFailure(e.reason)) {
                    VdBuiltinLocks.GATE.onHandshakeFailed(android.os.SystemClock.elapsedRealtime());
                }
                throw e;
            }
        } finally {
            VdBuiltinLocks.HANDSHAKE.unlock();
        }
    }

    /** 配对失败里哪些算一次握手失败（要记进共享退避）。 */
    static boolean pairingHandshakeFailure(com.jinyule.mirror.sender.adb.AdbPairingException.Reason r) {
        return r == com.jinyule.mirror.sender.adb.AdbPairingException.Reason.TLS_FAILED
                || r == com.jinyule.mirror.sender.adb.AdbPairingException.Reason.PROTOCOL;
    }

    /**
     * ENG-B：配对成功后在接收器里调（协调者对检视 M7 的决定）。只在 {@code untilElapsedRealtime}（{@code SystemClock.elapsedRealtime()}
     * 时基）之前确定镜投不会被冻的窗口里启动助手（连接 → 交接 → 确认，约 4～5 秒）；剩余时间不够、或者已经被冻过，
     * 就记一个待办，等用户回到镜投（首次设置页 onResume 调 {@code prepare(SETUP)}）时再起，那是正常路径。
     * 立即返回；结果看快照。
     */
    public static Window prepareWithin(Context context, long untilElapsedRealtime) {
        // 仅兼容：新调用必须带配对那次成功的 token（下面的重载，夜间复检 Major 3）
        return prepareWithin(context, untilElapsedRealtime, 0);
    }

    /**
     * 同上，绑定产生这次准备的那一次配对成功（{@code pairedToken}，配对侧的 pairedToken()；夜间复检 Major 3）：排着的准备
     * 真正起助手之前核对它还算数，A 的广播替不了 B 起。0 表示不绑定。
     */
    public static Window prepareWithin(Context context, long untilElapsedRealtime, long pairedToken) {
        VdBuiltinActions a = get(context);
        if (a instanceof WindowedStart) return ((WindowedStart) a).prepareWithin(untilElapsedRealtime, pairedToken);
        return () -> { };
    }

    /**
     * 一次唤醒给的窗口（集成检视 A3）：绝对截止时间到了自动失效；调用方的广播 / 任务提前结束时调 {@link #close()} 撤销，
     * 排着的等待和后续候选不再开始。不调也行（到点自动失效）。
     */
    public interface Window extends AutoCloseable {
        @Override
        void close();
    }

    /** 引擎实现：在给定窗口内启动。 */
    interface WindowedStart {
        Window prepareWithin(long untilElapsedRealtime, long pairedToken);
    }

    /** ENG-B：配对会话子状态变了（任何线程）。 */
    public static void reportPairing(Context context, VdBuiltinSnapshot.PairSession state, VdBuiltinSnapshot.PairError error) {
        update(context, b -> b.pairSession(state, error));
    }

    /**
     * ENG-B：配对会话子状态变了，带上模式和二维码字段（任何线程；DESIGN-qr-pairing §5.1）。
     * {@code qrDeadline} 是 elapsedRealtime 时基；不在二维码会话中传 0 / 空串 / false。
     */
    public static void reportPairing(Context context, VdBuiltinSnapshot.PairSession state, VdBuiltinSnapshot.PairError error,
            VdBuiltinSnapshot.PairMode mode, String qrTvName, long qrDeadline, int qrKicks, boolean qrPip, boolean qrForeign,
            boolean qrLocked) {
        reportPairing(context, state, error, mode, qrTvName, qrDeadline, qrKicks, qrPip, qrForeign, qrLocked, false);
    }

    /** {@code qrPaired} 只在这一轮二维码配对成功、已提交钥匙时传 true。 */
    public static void reportPairing(Context context, VdBuiltinSnapshot.PairSession state, VdBuiltinSnapshot.PairError error,
            VdBuiltinSnapshot.PairMode mode, String qrTvName, long qrDeadline, int qrKicks, boolean qrPip, boolean qrForeign,
            boolean qrLocked, boolean qrPaired) {
        update(context, b -> b.pairSession(state, error).pairMode(mode)
                .qr(qrTvName, qrDeadline, qrKicks, qrPip, qrForeign, qrLocked), qrPaired);
    }

    /** ENG-B：配对成功、钥匙已存好（任何线程）。引擎清掉 revoked / keyBad，并开始准备助手。 */
    public static void reportPaired(Context context) {
        reportPairing(context, VdBuiltinSnapshot.PairSession.PAIRED, VdBuiltinSnapshot.PairError.NONE);
    }

    /**
     * 当前（或刚结束的）单独投会话是不是经镜投助手（不用 Context，给 MirrorSession.onVdLost 用）：
     * {@code EndReason.vdLost(target, now, VdBuiltin.castViaHelper())} → 真时结果卡 V59，否则 V24（WP-P1-UI-B 接口）。
     * 进程刚起、还没开始过单独投时为 false。
     */
    public static boolean castViaHelper() {
        return VdBuiltinEngine.lastCastViaHelper;
    }
}
