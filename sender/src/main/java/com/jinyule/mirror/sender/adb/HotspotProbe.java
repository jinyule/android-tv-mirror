package com.jinyule.mirror.sender.adb;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.net.wifi.WifiManager;
import android.os.Build;

/**
 * 手机的热点开没开着（IMPL-SPEC §12.10.13 #27，§12.10.6 P13，供 V51）。普通 App 没有公开接口，按顺序试：
 * 系统的粘性广播 {@code WIFI_AP_STATE_CHANGED}（不用注册也能读到最后一次），再试隐藏的 {@code WifiManager.isWifiApEnabled}；
 * 都读不到返回 {@link State#UNKNOWN}（V51 只写一句说明，不断言）。
 */
public final class HotspotProbe {
    public enum State { ON, OFF, UNKNOWN }

    /** WifiManager 隐藏常量。 */
    static final String ACTION_AP_STATE = "android.net.wifi.WIFI_AP_STATE_CHANGED";
    static final String EXTRA_AP_STATE = "wifi_state";
    static final int AP_DISABLING = 10;
    static final int AP_DISABLED = 11;
    static final int AP_ENABLING = 12;
    static final int AP_ENABLED = 13;
    static final int AP_FAILED = 14;

    private HotspotProbe() {
    }

    /** 广播里的状态值 → 开关（纯函数，单测）；不认识的值（含 -1 = 没有这个 extra）为 UNKNOWN。 */
    static State ofApState(int v) {
        switch (v) {
            case AP_ENABLED:
            case AP_ENABLING:
                return State.ON;
            case AP_DISABLED:
            case AP_DISABLING:
            case AP_FAILED:
                return State.OFF;
            default:
                return State.UNKNOWN;
        }
    }

    /** 两路结果合起来：粘性广播读到就用它，否则用反射的，都没有为 UNKNOWN（纯函数，单测）。 */
    static State combine(State sticky, Boolean reflected) {
        if (sticky != null && sticky != State.UNKNOWN) return sticky;
        if (reflected != null) return reflected ? State.ON : State.OFF;
        return State.UNKNOWN;
    }

    public static State read(Context context) {
        State sticky = State.UNKNOWN;
        try {
            Intent i;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                i = context.registerReceiver(null, new IntentFilter(ACTION_AP_STATE), Context.RECEIVER_NOT_EXPORTED);
            } else {
                i = context.registerReceiver(null, new IntentFilter(ACTION_AP_STATE));
            }
            if (i != null) sticky = ofApState(i.getIntExtra(EXTRA_AP_STATE, -1));
        } catch (RuntimeException e) {
            AdbLog.w("镜投.热点", "读热点广播失败", e);
        }
        return combine(sticky, sticky == State.UNKNOWN ? reflect(context) : null);
    }

    /** 隐藏接口；被系统拦（隐藏 API 限制）或没有就返回 null。 */
    @SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi"}) // 读不到就是「未知」，不靠它做决定
    private static Boolean reflect(Context context) {
        try {
            WifiManager wm = context.getApplicationContext().getSystemService(WifiManager.class);
            if (wm == null) return null;
            Object v = WifiManager.class.getMethod("isWifiApEnabled").invoke(wm);
            return v instanceof Boolean ? (Boolean) v : null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }
}
