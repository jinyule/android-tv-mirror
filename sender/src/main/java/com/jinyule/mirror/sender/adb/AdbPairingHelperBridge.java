package com.jinyule.mirror.sender.adb;

import android.content.Context;

import com.jinyule.mirror.sender.vd.builtin.VdBuiltin;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot;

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
        /**
         * 主线程回调：只做投递，别在这里拿锁、落盘或发通知（集成复检 F10）。
         *
         * @param roundStartedAt 同一份快照里这一轮准备开始的 elapsedRealtime（{@link VdBuiltinSnapshot#roundStartedAt}），
         *                       不知道为 0（今晚复检 M7：配对侧据此认失败是不是配对成功之后那一轮的）
         */
        void onHelperStage(Stage stage, long roundStartedAt);

        /** 不知道是哪一轮时。 */
        default void onHelperStage(Stage stage) {
            onHelperStage(stage, 0);
        }
    }

    /** 同一份快照里的阶段和这一轮的开始时刻（今晚复检 M7）。 */
    final class Observed {
        public final Stage stage;
        /** 不知道为 0。 */
        public final long roundStartedAt;

        /** 引擎到目前为止推迟过几次启动（只增不减，见 {@code VdBuiltinSnapshot#deferrals}）；不知道为 0。 */
        public final int deferrals;

        public Observed(Stage stage, long roundStartedAt) {
            this(stage, roundStartedAt, 0);
        }

        public Observed(Stage stage, long roundStartedAt, int deferrals) {
            this.stage = stage;
            this.roundStartedAt = roundStartedAt;
            this.deferrals = deferrals;
        }
    }

    /** 此刻的阶段和这一轮的开始时刻（同一份快照）；默认只有阶段。 */
    default Observed observe() {
        return new Observed(stage(), 0);
    }

    /** 镜投在前台（页面里手动填码等）：不受冻结限制。 */
    long FOREGROUND = Long.MAX_VALUE;

    /**
     * 配对刚成功：回报引擎，并开始准备镜投助手。后台（填码广播里）时窗口够不够由引擎的
     * {@link VdBuiltin#prepareWithin} 判断（{@code AdbdGate.LAUNCH_WINDOW_MS}），不够就推迟到用户回到镜投。
     *
     * @param safeWindowMs 确定不会被冻结的剩余时间；在前台为 {@link #FOREGROUND}
     * @return 这次唤醒给引擎的窗口（集成复检 F5）：填码广播结束时调用方 {@link VdBuiltin.Window#close} 撤掉，
     *         排着的步骤不再开始；前台时是一个什么都不做的窗口
     */
    VdBuiltin.Window startAfterPairing(long safeWindowMs);

    /**
     * 同上，带上这次配对成功的凭据（{@link AdbPairingCoordinator#pairedToken}，今晚夜检 Major 3）：引擎排着的准备真正开始前
     * 用 {@link AdbPairingCoordinator#pairedStillCurrent} 核对，那次成功不算数了（停止、换会话、解除）就不起。
     * 默认不带凭据；正式接法（{@link #standard}）带给引擎的 {@code VdBuiltin.prepareWithin(context, until, token)}。
     */
    default VdBuiltin.Window startAfterPairing(long safeWindowMs, long pairedToken) {
        return startAfterPairing(safeWindowMs);
    }

    Stage stage();

    void setListener(Listener l);

    /**
     * 正式接法：配对成功 → {@link VdBuiltin#reportPaired}，前台时 {@code prepare(SETUP)}，后台（填码广播里）时
     * {@link VdBuiltin#prepareWithin}（引擎只在安全窗口里起，来不及就等回到镜投）；结果从 {@link VdBuiltinSnapshot#helper} 读。
     * （集成时删掉了过渡期额外调 POC {@code VdHelperConnector.start()} 和用连接器状态兜底的两处。）
     */
    static AdbPairingHelperBridge standard(Context context) {
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        return new AdbPairingHelperBridge() {
            private volatile Listener listener;
            // 用送来的这份快照算阶段（按变化的先后），不再回头读最新的
            private final VdBuiltinActions.Listener snap = s -> fire(ofSnapshot(s), roundOf(s));

            private void fire(Stage st, long round) {
                Listener l = listener;
                if (l != null) l.onHelperStage(st, round);
            }

            @Override
            public Observed observe() {
                VdBuiltinSnapshot s = VdBuiltin.get(app).snapshot();
                return new Observed(ofSnapshot(s), roundOf(s), s == null ? 0 : s.deferrals);
            }

            @Override
            public VdBuiltin.Window startAfterPairing(long safeWindowMs) {
                return startAfterPairing(safeWindowMs, 0);
            }

            @Override
            public VdBuiltin.Window startAfterPairing(long safeWindowMs, long pairedToken) {
                VdBuiltin.reportPaired(app);
                if (safeWindowMs == FOREGROUND) {
                    VdBuiltin.get(app).prepare(VdBuiltinActions.Trigger.SETUP);
                    return () -> { };
                }
                // 后台（填码广播的窗口里）：交给引擎判断窗口够不够（ENG-A b6afc02，检视 M7）；窗口交回调用方，
                // 广播结束时撤掉（集成复检 F5）
                // 夜间复检 Major 3：带上这次成功的凭据，引擎起助手前核对（night-eng-a 的 prepareWithin 重载）
                return VdBuiltin.prepareWithin(app, android.os.SystemClock.elapsedRealtime() + Math.max(0, safeWindowMs),
                        pairedToken);
            }

            @Override
            public Stage stage() {
                return ofSnapshot(VdBuiltin.get(app).snapshot());
            }

            @Override
            public synchronized void setListener(Listener l) {
                VdBuiltinActions a = VdBuiltin.get(app);
                a.removeListener(snap);
                listener = l;
                if (l != null) a.addListener(snap);
            }
        };
    }

    /** 快照里这一轮准备开始的时刻；没有快照为 0（不知道）。 */
    static long roundOf(VdBuiltinSnapshot s) {
        return s == null ? 0 : s.roundStartedAt;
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
