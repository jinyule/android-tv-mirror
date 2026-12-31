package com.jinyule.mirror.sender.vd.builtin;

import android.content.Context;

import com.jinyule.mirror.sender.adb.AdbPairingCoordinator;

import java.util.concurrent.Callable;
import java.util.function.Consumer;

/** 内置引擎入口。ENG-B 注册会话，任意线程均可回报环境和配对状态。 */
public final class VdBuiltin {
    private VdBuiltin() {}

    /** 引擎按顺序在配对线程调。kickQr 可能阻塞几秒。 */
    public interface PairingSessions {
        void begin();
        void end();
        void submit(String code, Integer port);
        void touch();
        default void beginQr(VdBuiltinActions.QrTarget target) {}
        default void switchToCode() { begin(); }
        default void kickQr() {}
        default void setQrPip(boolean inPip) {}
    }

    /** 自动打开无线调试。引擎线程阻塞调用，实现负责限频、观察 3 秒及按 BSSID 记录被拨回。 */
    public interface WirelessAutoOn {
        enum Outcome { ON, NOT_ALLOWED, SKIPPED, FAILED }
        Outcome enable(long timeoutMs) throws InterruptedException;
    }

    private static volatile WirelessAutoOn wirelessAutoOn;

    public static void setWirelessAutoOn(WirelessAutoOn w) { wirelessAutoOn = w; }

    static WirelessAutoOn wirelessAutoOn() { return wirelessAutoOn; }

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
        void update(Consumer<VdBuiltinSnapshot.Builder> change, boolean qrPaired);
    }

    private static void update(Context context, Consumer<VdBuiltinSnapshot.Builder> change) {
        update(context, change, false);
    }

    private static void update(Context context, Consumer<VdBuiltinSnapshot.Builder> change, boolean qrPaired) {
        if (get(context) instanceof Reports reports) reports.update(change, qrPaired);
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

    public static void setPairingSessions(PairingSessions s) { sessions = s; }

    static PairingSessions pairingSessions() { return sessions; }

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

    /** 填码广播唤醒，窗口不足则推迟到回前台。兼容入口不绑定凭据，新调用必须传入当次成功的 token。 */
    public static Window prepareWithin(Context context, long untilElapsedRealtime) {
        return prepareWithin(context, untilElapsedRealtime, 0);
    }

    /** 启动前复核成功凭据，0 表示不绑定。截止使用 elapsedRealtime，结果看快照。 */
    public static Window prepareWithin(Context context, long untilElapsedRealtime, long pairedToken) {
        if (get(context) instanceof WindowedStart start) return start.prepareWithin(untilElapsedRealtime, pairedToken);
        return () -> { };
    }

    /** 绝对截止时自动失效。广播或任务提前结束时 close，排队及后续候选不再开始。 */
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

    /** 当前或上次单独投是否经助手，决定断开结果卡 V59 / V24。进程初始为 false。 */
    public static boolean castViaHelper() { return VdBuiltinEngine.lastCastViaHelper; }
}
