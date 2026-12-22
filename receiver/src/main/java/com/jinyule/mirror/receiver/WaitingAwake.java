package com.jinyule.mirror.receiver;

import android.view.KeyEvent;

/**
 * 等待页常亮 + 闲置自己变暗（用户 12-19 拍板；取代原来「限时亮屏 10 分钟后放开让系统屏保出现」）：纯逻辑，时间由调用方给（单调时钟）。
 * <p>
 * 原因：酷开 / 创维的系统屏保一出现，「电视管家」就会把镜投 force-stop（WP-receiver-api19 §10.5），之后手机连不上。
 * 所以等待页可见时一直保持亮屏（FLAG_KEEP_SCREEN_ON，屏保不出现），改成自己变暗防烧屏：
 * <ul>
 *   <li>最后一次按键 / 手机连接之后闲置 {@link #DIM_AFTER_MS}（10 分钟）变暗；网络变化、监听状态变化也重新计时，但不会把已经变暗的页面叫醒；</li>
 *   <li>变暗后每 {@link TvTokens.Dim#DRIFT_MS} 换一个位置（{@link #driftStep}），由界面按 {@link #driftOffset} 平移；</li>
 *   <li>遥控器任意键或有手机连上来立刻恢复；按键唤醒时这次按键（按下、长按重复、抬起）整个吞掉，不再触发别的操作；
 *       主页、信源、设置这几个「离开当前页」的键（{@link PlayerKeys#leavesPage}）例外，照常交给系统（第 37 轮）：信源、设置同时叫醒；
 *       主页先不叫醒（免得回桌面前闪一下等待页），松手后过 {@link #HOME_WAKE_MS} 页面还在前台才叫醒（第 39 轮）。</li>
 * </ul>
 * 闲置满 {@link #HOLD_MS}（2 小时）放手：清掉常亮标志，让电视按自己的设置进屏保、待机（用户 12-19 拍板）；
 * 之后任意键或手机连上来照样叫醒，并重新常亮。
 * 页面不可见时不亮屏、不变暗。播放页自己一直保持亮屏，不归这里管。
 * <p>
 * 二维码配对（手机扫电视，{@link QrPairHub}）：二维码页一出来就叫醒暗场；码显示期间（含配好 / 过期 / 失败的后续页）
 * 不变暗、不放手——二维码页是半透明页，盖在等待页上时等待页不可见也照样保持常亮；页面关掉后两个时长都重新计时。
 */
final class WaitingAwake {
    /** 闲置多久变暗：10 分钟。debug 包可以用 {@code setprop debug.mirror.dim_s 30} 临时缩短（见 MainActivity）。 */
    static final long DIM_AFTER_MS = TvTokens.Dim.DIM_AFTER_MS;
    /** 闲置多久放手（清掉常亮）：2 小时。debug 包可以用 {@code setprop debug.mirror.hold_s 90} 临时缩短。 */
    static final long HOLD_MS = TvTokens.Dim.HOLD_MS;

    /** 变暗时按了主页键，松手后过多久页面还在前台就当系统没接走、把页面叫醒（第 39 轮）。 */
    static final long HOME_WAKE_MS = 1000;
    /** 兜底：最后一次按下（含长按重复）之后这么久还没收到抬起（被系统拿走）、页面还在前台，也叫醒，不能一直黑着。 */
    static final long HOME_HELD_WAKE_MS = 5000;

    private long dimAfterMs = DIM_AFTER_MS;
    private long holdMs = HOLD_MS;
    private boolean visible;
    private boolean dimmed;
    /** 二维码配对页开着（{@link #onQrShown} 到 {@link #onQrHidden}）。不随等待页可见与否变。 */
    private boolean qrShowing;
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

    /** 改放手时长（debug 开关用）；≤ 0 时恢复默认。 */
    void setHoldMs(long ms) {
        holdMs = ms > 0 ? ms : HOLD_MS;
    }

    long holdMs() {
        return holdMs;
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

    /**
     * 二维码配对页出来了（PAIR_QR show 到达，页面将盖在等待页上）：变暗的立刻恢复；之后直到 {@link #onQrHidden} 都不变暗、不放手。
     *
     * @return 这次是不是把变暗的等待页叫醒了（调用方恢复正常等待页、换新码）
     */
    boolean onQrShown(long now) {
        boolean woke = visible && dimmed(now);
        qrShowing = true;
        dimmed = false;
        idleSince = now;
        return woke;
    }

    /** 二维码配对页关掉了：变暗和放手都从现在重新计时。 */
    void onQrHidden(long now) {
        if (!qrShowing) return;
        qrShowing = false;
        dimmed = false;
        idleSince = now;
    }

    boolean qrShowing() {
        return qrShowing;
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
        /**
         * 第 37 轮：信源、设置把变暗的页面叫醒了：调用方同样恢复正常等待页、换新码，但这次按键**不吞**，照常交给系统。抬起也不吞。
         * 这两个键在创维 4.4 / 5.0 上不离开等待页（信源只盖一层系统浮层，设置没反应），所以立刻叫醒，不跟主页键一样延后。
         */
        WOKE_PASS,
        /**
         * 变暗时按了主页键：**不吞也不叫醒**，照常交给系统（酷开 / 创维先把主页键交给应用，吞掉的话要按两次才回桌面，
         * 第 37 轮；先叫醒的话回桌面前会闪一下等待页，第 39 轮）。按下、长按重复、抬起都返回它；
         * 调用方抬起后过 {@link #HOME_WAKE_MS}（没收到抬起时过 {@link #HOME_HELD_WAKE_MS}）调 {@link #onHomeIgnored}。
         */
        HOME_PASS,
        /** 叫醒那次按键的后续（长按重复、抬起）：吞掉。 */
        SWALLOW
    }

    /**
     * 遥控器按键（在 dispatchKeyEvent 里调，先于页面自己的按键处理）。
     * 变暗时任意键按下 → {@link KeyResult#WOKE}；同一个键的重复和抬起都 {@link KeyResult#SWALLOW}，直到抬起为止。
     * 信源、设置按下 → {@link KeyResult#WOKE_PASS}，重复和抬起都照常 PASS（第 37 轮）；
     * 主页按下、重复、抬起 → {@link KeyResult#HOME_PASS}，保持变暗（第 39 轮）。
     * 没变暗时的按下重新计时、照常处理。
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
            dimmed = false;
            idleSince = now;
            if (PlayerKeys.leavesPage(keyCode)) return KeyResult.WOKE_PASS;
            swallowing = keyCode;
            return KeyResult.WOKE;
        }
        // 叫醒后又按了别的键：别的键照常处理，原来那个键的抬起仍然吞掉
        idleSince = now;
        return KeyResult.PASS;
    }

    /**
     * {@link KeyResult#HOME_PASS} 之后到点了：等待页还在前台、还暗着，说明系统没接走这个键 → 叫醒，重新计时。
     *
     * @return 这次是不是把变暗的页面叫醒了（调用方恢复正常等待页、换新码）
     */
    boolean onHomeIgnored(long now) {
        if (!visible || !dimmed(now)) return false;
        dimmed = false;
        idleSince = now;
        return true;
    }

    /**
     * 现在该不该常亮：二维码配对页开着；或者等待页可见，而且离最后一次按键 / 手机连接还不到 2 小时（放手时长）。
     * 网络、监听状态变化不算（变暗以后它们本来就不重新计时，所以也不会把放手撤回）。
     */
    boolean keepOn(long now) {
        if (qrShowing) return true;
        return visible && now - idleSince < holdMs;
    }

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
