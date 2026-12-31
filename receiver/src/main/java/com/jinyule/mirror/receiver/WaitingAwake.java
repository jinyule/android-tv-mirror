package com.jinyule.mirror.receiver;

import android.view.KeyEvent;

/**
 * 等待页使用单调时钟。酷开屏保可能强停镜投，先常亮，闲置后自行变暗并漂移，满两小时才交还系统。
 * 手机和按键可叫醒，网络事件只对亮着的页面续时。半透明配对页覆盖期间即使等待页不可见也不放手。
 */
final class WaitingAwake {
    // debug 可通过 debug.mirror.dim_s / hold_s 调整，非正数恢复默认值。
    static final long DIM_AFTER_MS = TvTokens.Dim.DIM_AFTER_MS, HOLD_MS = TvTokens.Dim.HOLD_MS;
    /** 变暗时按了主页键，松手后过多久页面还在前台就当系统没接走、把页面叫醒（第 39 轮）。 */
    static final long HOME_WAKE_MS = 1000;
    /** 兜底：最后一次按下（含长按重复）之后这么久还没收到抬起（被系统拿走）、页面还在前台，也叫醒，不能一直黑着。 */
    static final long HOME_HELD_WAKE_MS = 5000;

    private long dimAfterMs = DIM_AFTER_MS;
    private long holdMs = HOLD_MS;
    private boolean visible, dimmed;
    /** 二维码配对页开着（{@link #onQrShown} 到 {@link #onQrHidden}）。不随等待页可见与否变。 */
    private boolean qrShowing;
    private long idleSince, dimSince;
    /** 正在吞掉的按键（按键唤醒的那一次）；没有时为 KEYCODE_UNKNOWN。 */
    private int swallowing = KeyEvent.KEYCODE_UNKNOWN;

    void setDimAfterMs(long ms) { dimAfterMs = ms > 0 ? ms : DIM_AFTER_MS; }
    void setHoldMs(long ms) { holdMs = ms > 0 ? ms : HOLD_MS; }
    long dimAfterMs() { return dimAfterMs; }
    long holdMs() { return holdMs; }

    private void wake(long now) {
        dimmed = false;
        idleSince = now;
    }

    /** 等待页显示出来（onResume）：亮着，开始计时。 */
    void onVisible(long now) {
        visible = true;
        wake(now);
        swallowing = KeyEvent.KEYCODE_UNKNOWN;
    }

    /** 等待页不可见了（onPause）：不再亮屏，也不算变暗。 */
    void onHidden() {
        visible = false;
        dimmed = false;
        swallowing = KeyEvent.KEYCODE_UNKNOWN;
    }

    /** 返回是否从暗场恢复，调用方据此立即换码。 */
    boolean onPhone(long now) {
        if (!visible) return false;
        boolean woke = dimmed(now);
        wake(now);
        return woke;
    }

    /** 配对页连同后续状态都保持常亮，关闭时重新计时。 */
    boolean onQrShown(long now) {
        boolean woke = visible && dimmed(now);
        qrShowing = true;
        wake(now);
        return woke;
    }

    /** 二维码配对页关掉了：变暗和放手都从现在重新计时。 */
    void onQrHidden(long now) {
        if (!qrShowing) return;
        qrShowing = false;
        wake(now);
    }

    boolean qrShowing() { return qrShowing; }

    /** 网络变化、监听状态变化等后台事件：没变暗时重新计时，已经变暗的不叫醒。 */
    void onActivity(long now) {
        if (visible && !dimmed(now)) idleSince = now;
    }

    enum KeyResult { PASS, WOKE, WOKE_PASS, HOME_PASS, SWALLOW }

    /**
     * 先于页面分派。普通唤醒键吞到抬起；信源、设置唤醒并交给系统（WOKE_PASS）。
     * 主页按下、重复、抬起均放行且保持变暗（HOME_PASS），避免回桌面前闪屏。
     * 调用方抬起后等 HOME_WAKE_MS，收不到抬起时等 HOME_HELD_WAKE_MS，再查 onHomeIgnored。
     */
    KeyResult onKey(int action, int keyCode, long now) {
        if (!visible) return KeyResult.PASS;
        if (swallowing != KeyEvent.KEYCODE_UNKNOWN && keyCode == swallowing) {
            if (action == KeyEvent.ACTION_UP) swallowing = KeyEvent.KEYCODE_UNKNOWN;
            idleSince = now;
            return KeyResult.SWALLOW;
        }
        if (keyCode == KeyEvent.KEYCODE_HOME && dimmed(now)) return KeyResult.HOME_PASS;
        if (action != KeyEvent.ACTION_DOWN) return KeyResult.PASS;
        if (dimmed(now)) {
            wake(now);
            if (PlayerKeys.leavesPage(keyCode)) return KeyResult.WOKE_PASS;
            swallowing = keyCode;
            return KeyResult.WOKE;
        }
        // 叫醒后又按了别的键：别的键照常处理，原来那个键的抬起仍然吞掉
        idleSince = now;
        return KeyResult.PASS;
    }

    /** 系统没接走主页键，仍在前台且变暗时才叫醒。 */
    boolean onHomeIgnored(long now) {
        if (!visible || !dimmed(now)) return false;
        wake(now);
        return true;
    }

    boolean keepOn(long now) { return qrShowing || (visible && now - idleSince < holdMs); }

    /** 离放手还有多少毫秒；已经放手或页面不可见时为 0。 */
    long msUntilRelease(long now) {
        if (qrShowing) return visible ? holdMs : 0;
        return keepOn(now) ? idleSince + holdMs - now : 0;
    }

    /** 现在是不是变暗了（到点就进入变暗状态，直到被叫醒）。 */
    boolean dimmed(long now) {
        if (qrShowing) return false;
        if (visible && !dimmed && now - idleSince >= dimAfterMs) {
            dimmed = true;
            dimSince = idleSince + dimAfterMs;
        }
        return dimmed;
    }

    /** 离变暗还有多少毫秒；已经变暗或页面不可见时为 0。 */
    long msUntilDim(long now) {
        if (!visible || dimmed(now)) return 0;
        if (qrShowing) return dimAfterMs;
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
