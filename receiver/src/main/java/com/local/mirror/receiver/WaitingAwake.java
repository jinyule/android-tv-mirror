package com.local.mirror.receiver;

import android.view.KeyEvent;

/**
 * 等待页常亮 + 闲置自己变暗（用户 12-19 拍板；取代原来「限时亮屏 10 分钟后放开让系统屏保出现」）：纯逻辑，时间由调用方给（单调时钟）。
 * <p>
 * 原因：酷开 / 创维的系统屏保一出现，「电视管家」就会把镜投 force-stop（WP-receiver-api19 §10.5），之后手机连不上。
 * 所以等待页可见时一直保持亮屏（FLAG_KEEP_SCREEN_ON，屏保不出现），改成自己变暗防烧屏：
 * <ul>
 *   <li>最后一次按键 / 手机连接之后闲置 {@link #DIM_AFTER_MS}（10 分钟）变暗；网络变化、监听状态变化也重新计时，但不会把已经变暗的页面叫醒；</li>
 *   <li>变暗后每 {@link TvTokens.Dim#DRIFT_MS} 换一个位置（{@link #driftStep}），由界面按 {@link #driftOffset} 平移；</li>
 *   <li>遥控器任意键或有手机连上来立刻恢复；按键唤醒时这次按键（按下、长按重复、抬起）整个吞掉，不再触发别的操作。</li>
 * </ul>
 * 页面不可见时不亮屏、不变暗。播放页自己一直保持亮屏，不归这里管。
 */
final class WaitingAwake {
    /** 闲置多久变暗：10 分钟。debug 包可以用 {@code setprop debug.mirror.dim_s 30} 临时缩短（见 MainActivity）。 */
    static final long DIM_AFTER_MS = 10 * 60 * 1000L;

    private long dimAfterMs = DIM_AFTER_MS;
    private boolean visible;
    private boolean dimmed;
    private long idleSince;
    private long dimSince;
    /** 正在吞掉的按键（按键唤醒的那一次）；没有时为 KEYCODE_UNKNOWN。 */
    private int swallowing = KeyEvent.KEYCODE_UNKNOWN;

    /** 改闲置时长（debug 开关用）；≤ 0 时恢复默认。 */
    void setDimAfterMs(long ms) {
        dimAfterMs = ms > 0 ? ms : DIM_AFTER_MS;
    }

    long dimAfterMs() {
        return dimAfterMs;
    }

    /** 等待页显示出来（onResume）：亮着，开始计时。 */
    void onVisible(long now) {
        visible = true;
        dimmed = false;
        idleSince = now;
        swallowing = KeyEvent.KEYCODE_UNKNOWN;
    }

    /** 等待页不可见了（onPause）：不再亮屏，也不算变暗。 */
    void onHidden() {
        visible = false;
        dimmed = false;
        swallowing = KeyEvent.KEYCODE_UNKNOWN;
    }

    /**
     * 有手机连上来（HELLO、会话开始 / 结束）：已经变暗的立刻恢复，并重新计时。
     *
     * @return 这次是不是把变暗的页面叫醒了（调用方要马上换一个新码）
     */
    boolean onPhone(long now) {
        if (!visible) return false;
        boolean woke = dimmed(now);
        dimmed = false;
        idleSince = now;
        return woke;
    }

    /** 网络变化、监听状态变化等后台事件：没变暗时重新计时，已经变暗的不叫醒。 */
    void onActivity(long now) {
        if (visible && !dimmed(now)) idleSince = now;
    }

    /** 按键的处理结果。 */
    enum KeyResult {
        /** 照常处理。 */
        PASS,
        /** 这次按键把变暗的页面叫醒了：吞掉，调用方恢复正常等待页并换新码。 */
        WOKE,
        /** 叫醒那次按键的后续（长按重复、抬起）：吞掉。 */
        SWALLOW
    }

    /**
     * 遥控器按键（在 dispatchKeyEvent 里调，先于页面自己的按键处理）。
     * 变暗时任意键按下 → {@link KeyResult#WOKE}；同一个键的重复和抬起都 {@link KeyResult#SWALLOW}，直到抬起为止。
     * 没变暗时的按下重新计时、照常处理。
     */
    KeyResult onKey(int action, int keyCode, long now) {
        if (!visible) return KeyResult.PASS;
        if (swallowing != KeyEvent.KEYCODE_UNKNOWN && keyCode == swallowing) {
            if (action == KeyEvent.ACTION_UP) swallowing = KeyEvent.KEYCODE_UNKNOWN;
            idleSince = now;
            return KeyResult.SWALLOW;
        }
        if (action != KeyEvent.ACTION_DOWN) return KeyResult.PASS;
        if (dimmed(now)) {
            dimmed = false;
            idleSince = now;
            swallowing = keyCode;
            return KeyResult.WOKE;
        }
        // 叫醒后又按了别的键：别的键照常处理，原来那个键的抬起仍然吞掉
        idleSince = now;
        return KeyResult.PASS;
    }

    /** 等待页可见时一直保持亮屏，让系统屏保不出现。 */
    boolean keepOn() {
        return visible;
    }

    /** 现在是不是变暗了（到点就进入变暗状态，直到被叫醒）。 */
    boolean dimmed(long now) {
        if (visible && !dimmed && now - idleSince >= dimAfterMs) {
            dimmed = true;
            dimSince = idleSince + dimAfterMs;
        }
        return dimmed;
    }

    /** 离变暗还有多少毫秒；已经变暗或页面不可见时为 0。 */
    long msUntilDim(long now) {
        if (!visible || dimmed(now)) return 0;
        return idleSince + dimAfterMs - now;
    }

    /** 变暗以来换过几次位置（每 {@link TvTokens.Dim#DRIFT_MS} 一次）；没变暗时为 0。 */
    int driftStep(long now) {
        if (!dimmed(now)) return 0;
        return (int) Math.max(0, (now - dimSince) / TvTokens.Dim.DRIFT_MS);
    }

    /** 变暗时离下一次换位置还有多少毫秒（至少 1）；没变暗时为 0。 */
    long msUntilNextDrift(long now) {
        if (!dimmed(now)) return 0;
        long into = Math.max(0, now - dimSince) % TvTokens.Dim.DRIFT_MS;
        return Math.max(1, TvTokens.Dim.DRIFT_MS - into);
    }

    /**
     * 第 step 个位置相对原位的偏移 {dx, dy}，都在 ±{@link TvTokens.Dim#DRIFT_PX} 以内：
     * 0 号在原位，之后沿 8 个点的环走（相邻两步最多差一格，移动幅度小），走完一圈重来。
     */
    static int[] driftOffset(int step) {
        int r = TvTokens.Dim.DRIFT_PX;
        int[][] ring = {{0, 0}, {r, -r / 2}, {r / 2, r}, {-r / 2, r / 2}, {-r, -r}, {0, -r}, {r, r / 2}, {-r, r}};
        int[] p = ring[((step % ring.length) + ring.length) % ring.length];
        return new int[] {p[0], p[1]};
    }
}
