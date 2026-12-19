package com.local.mirror.sender.adb;

import android.content.Context;

import com.local.mirror.sender.vd.VdHelperConnector;
import com.local.mirror.sender.vd.builtin.VdBuiltin;
import com.local.mirror.sender.vd.builtin.VdBuiltinActions;
import com.local.mirror.sender.vd.builtin.VdBuiltinSnapshot;

/**
 * 配对成功之后「准备镜投助手」那一段归引擎（P1-ENG-A）；配对会话只要知道它的结果，好把通知换成 N7 / N8 / N9。
 * 这是两边的接缝，默认实现见 {@link #standard}；需要时用 {@link AdbPairingCoordinator#setHelperBridge} 换掉。
 */
public interface AdbPairingHelperBridge {
    /** 引擎此刻在哪一段（只取配对通知要用的几种）。 */
    enum Stage {
        /** 还没开始准备（引擎空闲）。 */
        IDLE,
        /** 正在准备（连本机无线调试、启动、交接、确认 2.5 秒、退避重试中）。 */
        PREPARING,
        /** 就绪（交接后 2.5 秒没断开）。 */
        READY,
        /** 这一轮 5 次都没起来，多数是连不上 / 起不来。 */
        FAILED,
        /** 这一轮 5 次都没起来，多数是「起来又停了」。 */
        FAILED_STOPPED,
        /** 连接时对方不认钥匙（配对失效）。 */
        REVOKED
    }

    interface Listener {
        /** 主线程回调。 */
        void onHelperStage(Stage stage);
    }

    /** 镜投在前台（页面里手动填码等）：不受冻结限制。 */
    long FOREGROUND = Long.MAX_VALUE;
    /**
     * 后台被填码广播唤醒时，剩下的时间至少要这么多才去起助手（连接 + 交接 + 确认 2.5 秒，约 4～5 秒；协调者 12-19 决定 3）；
     * 不够就只回报已配对，等用户回到镜投（第 4 步 onResume）时由引擎起。
     */
    long MIN_START_WINDOW_MS = 4_500L;

    /**
     * 配对刚成功：回报引擎，并在 {@code safeWindowMs} 够用时开始准备镜投助手（ENG-A 的「只在安全窗口内启动」接口出来后，
     * 由它判断；在那之前这里按 {@link #MIN_START_WINDOW_MS} 判断）。
     *
     * @param safeWindowMs 确定不会被冻结的剩余时间；在前台为 {@link #FOREGROUND}
     */
    void startAfterPairing(long safeWindowMs);

    Stage stage();

    void setListener(Listener l);

    /**
     * 正式接法：配对成功 → {@link VdBuiltin#reportPaired}，前台时 {@code prepare(SETUP)}，后台（填码广播里）时
     * {@link VdBuiltin#prepareWithin}（引擎只在安全窗口里起，来不及就等回到镜投）；结果从 {@link VdBuiltinSnapshot#helper} 读。
     * 过渡期（ENG-A 0ac60a5 的占位实现不真的起助手）：{@code pocStart} 为真时再调一次 POC 的 {@link VdHelperConnector#start}
     * （幂等），快照里的助手还是 IDLE 时用连接器的状态。正式引擎接上后去掉这两处。
     */
    static AdbPairingHelperBridge standard(Context context, java.util.function.BooleanSupplier pocStart) {
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        return new AdbPairingHelperBridge() {
            private volatile Listener listener;
            private final VdHelperConnector.Listener relay = (state, detail) -> fire();
            private final VdBuiltinActions.Listener snap = s -> fire();

            private void fire() {
                Listener l = listener;
                if (l != null) l.onHelperStage(stage());
            }

            @Override
            public void startAfterPairing(long safeWindowMs) {
                VdBuiltin.reportPaired(app);
                if (safeWindowMs == FOREGROUND) {
                    VdBuiltin.get(app).prepare(VdBuiltinActions.Trigger.SETUP);
                } else {
                    // 后台（填码广播的窗口里）：交给引擎判断窗口够不够（ENG-A b6afc02，检视 M7）
                    VdBuiltin.prepareWithin(app, android.os.SystemClock.elapsedRealtime() + Math.max(0, safeWindowMs));
                }
                if (!pocStart.getAsBoolean()) return;
                if (safeWindowMs < MIN_START_WINDOW_MS) {
                    AdbLog.i("镜投.配对", "剩下的安全时间只有 " + safeWindowMs + " ms，不在后台起助手，等回到镜投时再起");
                    return;
                }
                VdHelperConnector.get(app).start();
            }

            @Override
            public Stage stage() {
                VdHelperConnector c = VdHelperConnector.get(app);
                return combine(ofSnapshot(VdBuiltin.get(app).snapshot()), map(c.state(), c.describe()));
            }

            @Override
            public synchronized void setListener(Listener l) {
                VdHelperConnector c = VdHelperConnector.get(app);
                VdBuiltinActions a = VdBuiltin.get(app);
                c.removeListener(relay);
                a.removeListener(snap);
                listener = l;
                if (l != null) {
                    c.addListener(relay);
                    a.addListener(snap);
                }
            }
        };
    }

    /** 引擎快照 → 这里的几段（纯函数，单测）。 */
    static Stage ofSnapshot(VdBuiltinSnapshot s) {
        if (s == null || s.helper == null) return Stage.IDLE;
        switch (s.helper) {
            case READY:
                return Stage.READY;
            case PREPARING:
                return Stage.PREPARING;
            case FAILED:
                if (s.failCause == VdBuiltinSnapshot.FailCause.STOPPED_AGAIN) return Stage.FAILED_STOPPED;
                if (s.failCause == VdBuiltinSnapshot.FailCause.REVOKED) return Stage.REVOKED;
                return Stage.FAILED;
            case IDLE:
            default:
                return Stage.IDLE;
        }
    }

    /** 引擎快照有结果就听它的；还是 IDLE（占位实现）时用 POC 连接器的。 */
    static Stage combine(Stage engine, Stage poc) {
        return engine != Stage.IDLE ? engine : poc;
    }

    /** POC 连接器的状态 → 这里的几段（纯函数，单测）。POC 的失败说明里带 UNAUTHORIZED 的是配对失效。 */
    static Stage map(VdHelperConnector.State s, String detail) {
        if (s == null) return Stage.IDLE;
        switch (s) {
            case READY:
                return Stage.READY;
            case FAILED:
                return detail != null && detail.contains("UNAUTHORIZED") ? Stage.REVOKED : Stage.FAILED;
            case CONNECTING:
            case LAUNCHING:
            case WAITING_HANDOFF:
            case VERIFYING:
            case RETRY_WAIT:
                return Stage.PREPARING;
            case IDLE:
            case STOPPED:
            default:
                return Stage.IDLE;
        }
    }

    /** 引擎结果 → 失败分类（准备没成时用）。 */
    static AdbPairingFailure failureOf(Stage s) {
        switch (s) {
            case FAILED_STOPPED:
                return AdbPairingFailure.HELPER_STOPPED;
            case REVOKED:
                return AdbPairingFailure.REVOKED;
            case FAILED:
            default:
                return AdbPairingFailure.HELPER_FAILED;
        }
    }
}
