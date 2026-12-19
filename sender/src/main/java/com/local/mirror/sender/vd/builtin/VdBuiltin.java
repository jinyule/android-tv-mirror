package com.local.mirror.sender.vd.builtin;

import android.content.Context;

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
        void update(java.util.function.Consumer<VdBuiltinSnapshot.Builder> change);
    }

    private static void update(Context context, java.util.function.Consumer<VdBuiltinSnapshot.Builder> change) {
        VdBuiltinActions a = get(context);
        if (a instanceof Reports) ((Reports) a).update(change);
    }

    private static volatile VdBuiltinActions instance;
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

    /**
     * 进程起来后调一次 ENG-B 的 {@code AdbPairingCoordinator.install(Context)}（幂等：注册 PairingSessions、恢复持久化的会话）。
     * 两个包合并前那个方法在本分支上还不存在，所以先按名字反射调用；合并后换成直接调用。
     */
    private static void installPairing(Context context) {
        try {
            Class.forName("com.local.mirror.sender.adb.AdbPairingCoordinator")
                    .getMethod("install", Context.class)
                    .invoke(null, context.getApplicationContext() != null ? context.getApplicationContext() : context);
        } catch (ReflectiveOperationException | RuntimeException e) {
            // 本分支上没有 install（ENG-B 未合并）：配对会话由调试页自己驱动
        }
    }

    public static void setPairingSessions(PairingSessions s) {
        sessions = s;
    }

    static PairingSessions pairingSessions() {
        return sessions;
    }

    /**
     * ENG-B：配对的 TLS 握手经这里串行（检视 M6），和启动助手、静默续期不同时握手。body 在调用方线程上跑；
     * 等锁期间线程被中断时抛 InterruptedException。
     */
    public static <T> T withAdbdHandshake(Callable<T> body) throws Exception {
        VdBuiltinLocks.HANDSHAKE.lockInterruptibly();
        try {
            return body.call();
        } finally {
            VdBuiltinLocks.HANDSHAKE.unlock();
        }
    }

    /**
     * ENG-B：配对成功后在接收器里调（协调者对检视 M7 的决定）。只在 {@code untilElapsedRealtime}（{@code SystemClock.elapsedRealtime()}
     * 时基）之前确定镜投不会被冻的窗口里启动助手（连接 → 交接 → 确认，约 4～5 秒）；剩余时间不够、或者已经被冻过，
     * 就记一个待办，等用户回到镜投（首次设置页 onResume 调 {@code prepare(SETUP)}）时再起，那是正常路径。
     * 立即返回；结果看快照。
     */
    public static void prepareWithin(Context context, long untilElapsedRealtime) {
        VdBuiltinActions a = get(context);
        if (a instanceof WindowedStart) ((WindowedStart) a).prepareWithin(untilElapsedRealtime);
    }

    /** 引擎实现：在给定窗口内启动。 */
    interface WindowedStart {
        void prepareWithin(long untilElapsedRealtime);
    }

    /** ENG-B：配对会话子状态变了（任何线程）。 */
    public static void reportPairing(Context context, VdBuiltinSnapshot.PairSession state, VdBuiltinSnapshot.PairError error) {
        update(context, b -> b.pairSession(state, error));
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
