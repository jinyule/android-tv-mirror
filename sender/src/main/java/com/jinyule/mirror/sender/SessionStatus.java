package com.jinyule.mirror.sender;

/**
 * 某一时刻的会话状态快照（不可变，BEHAVIOR-SPEC §4）。首页、通知都只从它派生界面（见 {@link SessionUi}），
 * 界面不直接读 {@link MirrorSession} 的内部字段。
 */
final class SessionStatus {
    /** 手机端会话状态。SWITCHING 不是独立的值：切换时 {@link #switching} 不为 null，叠在 CONNECTED / RECONNECTING 上。 */
    enum Phase {
        /** 首次连接中（含等电视就绪）。 */
        CONNECTING,
        /** 首次连接时电视回 need_confirm：等电视上按确认。 */
        WAIT_CONFIRM,
        /** 首次连接时电视回 busy：电视正在处理另一台手机的请求。 */
        BUSY,
        CONNECTED,
        /** 投屏中断线，正在重连（30 秒预算）。 */
        RECONNECTING,
        /** 已结束，见 {@link #endReason}。 */
        STOPPED,
    }

    /** 声音状态（A28）。 */
    enum Audio {
        ON,
        /** 会话开始时没有录音权限（A28 b 常驻提示、A28 c 中途接上的条件）。 */
        NO_PERMISSION,
        /** 有权限但采集创建 / 启动失败（不重试）。 */
        UNAVAILABLE,
        /** A28 c：会话开始时没有权限，中途授权后试过一次但没接上（不再试，常驻「这次没能接上声音」）。 */
        JOIN_FAILED,
    }

    /** 切换中旧电视的情况（A20.5）。 */
    enum Old {
        /** 旧电视照常在播。 */
        CASTING,
        /** 旧电视断线，正在并行重连。 */
        RECONNECTING,
        /** 旧电视已经没了（重连预算用完 / 发来 BYE）：只剩新电视，「取消切换」变「停止投屏」（n4）。 */
        GONE,
    }

    /** A20 切换中的候选电视。 */
    static final class Switching {
        final Target to;
        /** 候选的等待状态：CONNECTING / WAIT_CONFIRM / BUSY。 */
        final Phase phase;
        final long waitedMs;
        final long budgetMs;
        final ConnectFailure failure;
        final Old old;
        /** old == GONE 时：旧电视是自己结束的（BYE：电视上按了返回 / 主页，或被别的手机顶掉），不是重连失败（检视 PH-M6）。 */
        final boolean oldEndedByTv;

        Switching(Target to, Phase phase, long waitedMs, long budgetMs, ConnectFailure failure, Old old) {
            this(to, phase, waitedMs, budgetMs, failure, old, false);
        }

        Switching(Target to, Phase phase, long waitedMs, long budgetMs, ConnectFailure failure, Old old,
                  boolean oldEndedByTv) {
            this.to = to;
            this.phase = phase;
            this.waitedMs = waitedMs;
            this.budgetMs = budgetMs;
            this.failure = failure;
            this.old = old;
            this.oldEndedByTv = oldEndedByTv;
        }
    }

    final Phase phase;
    /** 当前（旧）电视。 */
    final Target target;
    /** 当前这轮等待已过去的时间 / 预算（CONNECTING、WAIT_CONFIRM、BUSY、RECONNECTING 有意义）。 */
    final long waitedMs;
    final long budgetMs;
    /** 最近一次连接失败的分类（等待中显示原因用），没有时为 null。 */
    final ConnectFailure failure;
    final Switching switching;
    final String mode;
    final String fit;
    final int resolution;
    final Audio audio;
    /** 第一次连上的墙钟时刻（通知计时用），0 表示还没连上过。 */
    final long castingSinceWallMs;
    /** A13：电视改用了兼容播放（这条连接内有效）。 */
    final boolean compatPlayback;
    final EndReason endReason;
    /** 当前模式的目标帧率（银幕卡标签），不知道时为 0。 */
    final int targetFps;

    SessionStatus(Phase phase, Target target, long waitedMs, long budgetMs, ConnectFailure failure, Switching switching,
                  String mode, String fit, int resolution, Audio audio, long castingSinceWallMs, boolean compatPlayback,
                  EndReason endReason) {
        this(phase, target, waitedMs, budgetMs, failure, switching, mode, fit, resolution, audio, castingSinceWallMs,
                compatPlayback, endReason, 0);
    }

    SessionStatus(Phase phase, Target target, long waitedMs, long budgetMs, ConnectFailure failure, Switching switching,
                  String mode, String fit, int resolution, Audio audio, long castingSinceWallMs, boolean compatPlayback,
                  EndReason endReason, int targetFps) {
        this.phase = phase;
        this.target = target;
        this.waitedMs = waitedMs;
        this.budgetMs = budgetMs;
        this.failure = failure;
        this.switching = switching;
        this.mode = mode;
        this.fit = fit;
        this.resolution = resolution;
        this.audio = audio;
        this.castingSinceWallMs = castingSinceWallMs;
        this.compatPlayback = compatPlayback;
        this.endReason = endReason;
        this.targetFps = targetFps;
    }

    boolean running() {
        return phase != Phase.STOPPED;
    }

    /** 首次连接阶段（还没在电视上出过画面）：A20.1 里点另一台 = 放弃当前目标、改连新的。 */
    boolean firstConnection() {
        return phase == Phase.CONNECTING || phase == Phase.WAIT_CONFIRM || phase == Phase.BUSY;
    }

    /** 只剩候选（n4）：「取消切换」= 停止投屏。 */
    boolean onlyCandidateLeft() {
        return switching != null && switching.old == Old.GONE;
    }

    /** m7：只剩候选时又选回了旧电视（候选就是当前电视，正在重新连它）。 */
    boolean reconnectingGoneOld() {
        return onlyCandidateLeft() && switching.to.sameAddress(target);
    }
}
