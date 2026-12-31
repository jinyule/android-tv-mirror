package com.jinyule.mirror.sender.adb;

import android.content.Context;

import com.jinyule.mirror.sender.vd.builtin.VdBuiltin;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot;

/** 引擎负责准备助手，会话只用助手阶段决定 N7–N9。 */
public interface AdbPairingHelperBridge {
    enum Stage { IDLE, PREPARING, READY, FAILED, FAILED_STOPPED, REVOKED }

    interface Listener {
        /** 主线程只投递。roundStartedAt 和 stage 取自同一份快照，未知为 0。 */
        void onHelperStage(Stage stage, long roundStartedAt);

        default void onHelperStage(Stage stage) { onHelperStage(stage, 0); }
    }

    final class Observed {
        public final Stage stage;
        public final long roundStartedAt;

        /** 引擎推迟启动的累计次数。 */
        public final int deferrals;

        public Observed(Stage stage, long roundStartedAt) { this(stage, roundStartedAt, 0); }

        public Observed(Stage stage, long roundStartedAt, int deferrals) {
            this.stage = stage;
            this.roundStartedAt = roundStartedAt;
            this.deferrals = deferrals;
        }
    }

    default Observed observe() { return new Observed(stage(), 0); }

    long FOREGROUND = Long.MAX_VALUE;

    /** 前台传 FOREGROUND。后台由引擎判断预算，不够则推迟；广播结束前须关闭返回的窗口。 */
    VdBuiltin.Window startAfterPairing(long safeWindowMs);

    /** 正式实现将成功凭据传入引擎，排队的准备动作启动前必须复核。 */
    default VdBuiltin.Window startAfterPairing(long safeWindowMs, long pairedToken) {
        return startAfterPairing(safeWindowMs);
    }

    Stage stage();

    void setListener(Listener l);

    static AdbPairingHelperBridge standard(Context context) {
        Context app = AdbPairingEnv.application(context);
        return new AdbPairingHelperBridge() {
            private volatile Listener listener;
            // 用送来的这份快照算阶段（按变化的先后），不再回头读最新的
            private final VdBuiltinActions.Listener snap = s -> fire(ofSnapshot(s), roundOf(s));

            private void fire(Stage st, long round) {
                Listener l = listener;
                if (l != null) l.onHelperStage(st, round);
            }

            @Override public Observed observe() {
                VdBuiltinSnapshot s = VdBuiltin.get(app).snapshot();
                return new Observed(ofSnapshot(s), roundOf(s), s == null ? 0 : s.deferrals);
            }

            @Override public VdBuiltin.Window startAfterPairing(long safeWindowMs) {
                return startAfterPairing(safeWindowMs, 0);
            }

            @Override public VdBuiltin.Window startAfterPairing(long safeWindowMs, long pairedToken) {
                VdBuiltin.reportPaired(app);
                if (safeWindowMs == FOREGROUND) {
                    VdBuiltin.get(app).prepare(VdBuiltinActions.Trigger.SETUP);
                    return () -> { };
                }
                return VdBuiltin.prepareWithin(app, android.os.SystemClock.elapsedRealtime() + Math.max(0, safeWindowMs),
                        pairedToken);
            }

            @Override public Stage stage() { return ofSnapshot(VdBuiltin.get(app).snapshot()); }

            @Override public synchronized void setListener(Listener l) {
                VdBuiltinActions a = VdBuiltin.get(app);
                a.removeListener(snap);
                listener = l;
                if (l != null) a.addListener(snap);
            }
        };
    }

    static long roundOf(VdBuiltinSnapshot s) { return s == null ? 0 : s.roundStartedAt; }

    static Stage ofSnapshot(VdBuiltinSnapshot s) {
        if (s == null || s.helper == null) return Stage.IDLE;
        return switch (s.helper) {
            case READY -> Stage.READY;
            case PREPARING -> Stage.PREPARING;
            case FAILED -> {
                if (s.failCause == VdBuiltinSnapshot.FailCause.STOPPED_AGAIN) yield Stage.FAILED_STOPPED;
                yield s.failCause == VdBuiltinSnapshot.FailCause.REVOKED ? Stage.REVOKED : Stage.FAILED;
            }
            case IDLE -> Stage.IDLE;
        };
    }

    static AdbPairingFailure failureOf(Stage s) {
        return switch (s) {
            case FAILED_STOPPED -> AdbPairingFailure.HELPER_STOPPED;
            case REVOKED -> AdbPairingFailure.REVOKED;
            default -> AdbPairingFailure.HELPER_FAILED;
        };
    }
}
