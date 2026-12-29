package com.jinyule.mirror.sender;

import com.jinyule.mirror.proto.Protocol;

import java.util.UUID;

/**
 * 连接重试策略（纯 Java，便于单测）。时间都用调用方给的单调时钟毫秒数。见 DESIGN 第 6 节"连接等待"。
 *
 * <ul>
 *   <li>首次连接（本次投屏还没连上过）：总预算 {@value #FIRST_BUDGET_MS}ms，约每 2 秒试一次（按尝试开始时刻算间隔：
 *       被拒立即返回就再等约 2 秒，连接超时本身 3 秒就几乎立刻再试）。电视冷开机后接收端要等首页出现（约 60–65 秒）
 *       才被拉起，这段时间连接会被拒，所以要耐心等。</li>
 *   <li>投屏中断线后的重连：从断线时刻起总预算 {@value #RECONNECT_BUDGET_MS}ms，间隔 1、2、3、3… 秒。</li>
 *   <li>预算从等待开始算起，用完就放弃；最后一次尝试最晚在预算到点时开始。连上之后再断线，预算重新计算。</li>
 * </ul>
 */
final class RetryPolicy {
    static final long FIRST_BUDGET_MS = 120_000;
    static final long FIRST_INTERVAL_MS = 2_000;
    static final long RECONNECT_BUDGET_MS = 30_000;
    static final long RECONNECT_MAX_DELAY_MS = 3_000;
    /**
     * 电视正在投另一台手机（need_confirm）或正为另一台手机显示提示（busy）时的请求间隔：
     * 电视上的确认提示在最后一次请求 5 秒后消失，要持续请求。
     */
    static final long NEED_CONFIRM_INTERVAL_MS = 1_000;
    /** 两次尝试之间至少歇这么久（连接超时之后不必再多等）。 */
    static final long MIN_DELAY_MS = 200;

    /** 断线后第一次重连前等多久。 */
    static final long RECONNECT_FIRST_DELAY_MS = 1_000;

    // 控制线程写，界面线程读（状态文字），所以用 volatile
    private volatile boolean everConnected;
    private volatile long waitStartMs;
    private volatile long attemptStartMs;
    private volatile int attempts;
    /** 暂停计时的时刻（0 = 没暂停）。 */
    private volatile long pausedAtMs;
    private enum Confirmation { NONE, WAITING, WITHDRAWN, SENT }
    private Confirmation confirmation = Confirmation.NONE;
    /** P8：每轮等待一个值，重试不换。它不是设备身份或凭据。 */
    private volatile String waitId = newWaitId();

    private static String newWaitId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    String waitId() {
        return waitId;
    }

    /** 取走发送权的同时定格旧轮次，不能让异步撤回读到唤醒后的新值。 */
    synchronized String withdrawWaitId(boolean firstOnly) {
        boolean send = firstOnly ? withdrawFirstConfirmationRequest() : withdrawConfirmationRequest();
        return send ? waitId : null;
    }

    RetryPolicy(long nowMs) {
        waitStartMs = nowMs;
        attemptStartMs = nowMs;
    }

    /** 本次投屏是否还没连上过。 */
    boolean firstConnection() {
        return !everConnected;
    }

    /** P8：排队也已在电视上登记。只认实际拒绝的原因，网络错误和终止性拒绝不新建请求。 */
    static boolean isConfirmationRequest(String reason) {
        return Protocol.REASON_BUSY.equals(reason) || Protocol.REASON_NEED_CONFIRM.equals(reason);
    }

    boolean sawRejection(String reason) {
        return isConfirmationRequest(reason) && sawConfirmationRequest();
    }

    /** busy 转 need_confirm 仍属同一轮；取消与回复无论谁先到都只撤回一次。 */
    synchronized boolean sawConfirmationRequest() {
        if (confirmation == Confirmation.WITHDRAWN) {
            confirmation = Confirmation.SENT;
            return true;
        }
        if (confirmation == Confirmation.NONE) confirmation = Confirmation.WAITING;
        return false;
    }

    /** 首连改投或取消候选。候选提交后这份策略归当前电视，旧取消不能再碰它的重连。 */
    synchronized boolean withdrawFirstConfirmationRequest() {
        return !everConnected && withdrawConfirmationRequest();
    }

    /** 停止、关屏或切换已提交：撤回当前这轮，包括重连。 */
    synchronized boolean withdrawConfirmationRequest() {
        if (confirmation == Confirmation.WAITING) {
            confirmation = Confirmation.SENT;
            return true;
        }
        if (confirmation == Confirmation.NONE) confirmation = Confirmation.WITHDRAWN;
        return false;
    }

    /** 当前这轮等待的总预算。 */
    long budgetMs() {
        return everConnected ? RECONNECT_BUDGET_MS : FIRST_BUDGET_MS;
    }

    /** 当前这轮等待（首次连接从投屏开始算，重连从断线算）已经过去的时间；暂停期间不增长。 */
    long waitedMs(long nowMs) {
        long paused = pausedAtMs;
        return Math.max(0, (paused != 0 ? paused : nowMs) - waitStartMs);
    }

    /**
     * 检视 m2：暂停这轮计时（Android 11–12 虚拟屏关着时不重连，也不把等待时间算进去）。
     * 下一次 {@link #onLost} 重新开始一轮并解除暂停。
     */
    void pause(long nowMs) {
        if (pausedAtMs == 0) pausedAtMs = Math.max(1, nowMs);
    }

    boolean paused() {
        return pausedAtMs != 0;
    }

    /** 当前这轮等待里已失败的次数。 */
    int attempts() {
        return attempts;
    }

    synchronized void onAttemptStart(long nowMs) {
        // 取消只与当时在途的回复配对；未撤回的 WAITING 则要跨重试保留。
        if (confirmation != Confirmation.WAITING) confirmation = Confirmation.NONE;
        attemptStartMs = nowMs;
    }

    synchronized void onConnected(long nowMs) {
        everConnected = true;
        pausedAtMs = 0;
        attempts = 0;
        // P8：连上后电视上的确认提示已经没了，下一轮（断线重连）的等确认从头算（检视 m7）
        confirmation = Confirmation.NONE;
    }

    /** 投屏中断线：开始新一轮（重连）等待，返回第一次重连前要等的毫秒数。 */
    synchronized long onLost(long nowMs) {
        waitId = newWaitId();
        confirmation = Confirmation.NONE;
        pausedAtMs = 0;
        waitStartMs = nowMs;
        attemptStartMs = nowMs;
        attempts = 0;
        return RECONNECT_FIRST_DELAY_MS;
    }

    /** 一次尝试失败后调用：返回下一次尝试前要等的毫秒数，-1 表示预算用完、放弃。 */
    long onFailure(long nowMs) {
        return onFailure(nowMs, null);
    }

    /** 同上；failure 为 need_confirm / busy（{@link ConnectFailure#retryEverySecond}）时约每 1 秒再试（预算不变）。 */
    long onFailure(long nowMs, ConnectFailure failure) {
        attempts++;
        long elapsed = nowMs - waitStartMs;
        long budget = budgetMs();
        if (elapsed >= budget) return -1;
        long delay;
        if (failure != null && failure.retryEverySecond()) {
            delay = Math.max(MIN_DELAY_MS, NEED_CONFIRM_INTERVAL_MS - (nowMs - attemptStartMs));
        } else if (everConnected) {
            delay = Math.min(RECONNECT_MAX_DELAY_MS, 1000L * attempts);
        } else {
            delay = Math.max(MIN_DELAY_MS, FIRST_INTERVAL_MS - (nowMs - attemptStartMs));
        }
        return Math.max(0, Math.min(delay, budget - elapsed));
    }
}
