package com.jinyule.mirror.sender.adb;

import android.app.Activity;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.os.Handler;
import android.os.HandlerThread;

import com.jinyule.mirror.sender.vd.builtin.VdBuiltin;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot;

/**
 * ENG-B 读的几项环境，回填进引擎快照（ENG-A a6943ac）：「这个 Wi‑Fi 没被允许」（#24）、通知能不能用（#26）、
 * 热点（#27）；并把「自动打开无线调试」接成引擎的钩子 {@link VdBuiltin#setWirelessAutoOn}。
 *
 * <p>什么时候刷新：进程起来（{@link #install}）、网络变了（常驻的网络回调）、页面回到前台（{@code touchPairing}）、
 * 配对会话变化、自动打开无线调试做完之后。
 */
public final class AdbPairingEnv {
    private static final String TAG = "镜投.配对环境";
    private static volatile boolean installed;
    private static Handler handler;

    private AdbPairingEnv() {
    }

    /** 幂等。 */
    public static synchronized void install(Context context) {
        if (installed) return;
        installed = true;
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        HandlerThread t = new HandlerThread("镜投-配对环境");
        t.start();
        handler = new Handler(t.getLooper());
        VdBuiltin.setWirelessAutoOn(timeoutMs -> enableWireless(app));
        // 注册网络回调是跨进程调用：放到后台线程（install 可能在主线程上被调；检视 A7）
        handler.post(() -> watchNetwork(app));
        refresh(app);
    }

    private static void watchNetwork(Context app) {
        ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
        if (cm != null) {
            try {
                cm.registerNetworkCallback(new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                        .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), new ConnectivityManager.NetworkCallback() {
                            @Override
                            public void onAvailable(Network network) {
                                onNetwork(app);
                            }

                            @Override
                            public void onLost(Network network) {
                                onNetwork(app);
                            }
                        }, handler);
            } catch (RuntimeException e) {
                AdbLog.w(TAG, "监听网络变化失败", e);
            }
        }
    }

    private static void onNetwork(Context app) {
        // 换了网络：限频从头算（记下的网络不动），并重新看当前网络在不在「没被允许」的记录里
        WirelessDebugSwitch.get(app).onNetworkChanged();
        refresh(app);
    }

    /** 在后台线程上重新读并回报（任何线程调）。 */
    public static void refresh(Context context) {
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        Handler h = handler;
        Runnable r = () -> {
            try {
                WirelessDebugSwitch sw = WirelessDebugSwitch.get(app);
                if (Boolean.TRUE.equals(WirelessDebugSwitch.read(app))) sw.onSawOn();
                VdBuiltin.reportNotAllowed(app, sw.notAllowedHere());
                VdBuiltin.reportHotspot(app, tri(HotspotProbe.read(app)));
                VdBuiltin.reportNotifUsable(app, notif(AdbPairingNotifCheck.read(app)));
            } catch (RuntimeException e) {
                AdbLog.w(TAG, "读环境失败", e);
            }
        };
        if (h != null) h.post(r);
        else r.run();
    }

    /** 页面拿着 Activity 时调：能分出「被永久拒绝」（主线程调，读很快）。 */
    public static AdbPairingNotifCheck.Result refreshNotif(Activity activity) {
        AdbPairingNotifCheck.Result r = AdbPairingNotifCheck.read(activity);
        VdBuiltin.reportNotifUsable(activity, notif(r));
        return r;
    }

    /** 引擎钩子（引擎线程上调，阻塞）。 */
    static VdBuiltin.WirelessAutoOn.Outcome enableWireless(Context app) throws InterruptedException {
        VdBuiltinSnapshot s = VdBuiltin.get(app).snapshot();
        WirelessDebugAutoOn.Outcome o = WirelessDebugSwitch.get(app).request(s.autoPrepare, !s.noWd);
        refresh(app);
        return outcome(o);
    }

    /** 纯函数（单测）：ENG-B 的结果 → 引擎钩子的结果。写入被拒也按「这个 Wi‑Fi 没被允许」处理（协调者 12-19）。 */
    static VdBuiltin.WirelessAutoOn.Outcome outcome(WirelessDebugAutoOn.Outcome o) {
        if (o == null) return VdBuiltin.WirelessAutoOn.Outcome.FAILED;
        switch (o) {
            case ON:
                return VdBuiltin.WirelessAutoOn.Outcome.ON;
            case NOT_ALLOWED:
            case REFUSED:
                return VdBuiltin.WirelessAutoOn.Outcome.NOT_ALLOWED;
            case WAIT:
            case SKIPPED:
            case NO_WIFI:
            case UNSUPPORTED:
            default:
                return VdBuiltin.WirelessAutoOn.Outcome.SKIPPED;
        }
    }

    /** 纯函数（单测）。 */
    static VdBuiltinSnapshot.NotifUsable notif(AdbPairingNotifCheck.Result r) {
        if (r == null) return VdBuiltinSnapshot.NotifUsable.UNKNOWN;
        switch (r) {
            case OK:
                return VdBuiltinSnapshot.NotifUsable.OK;
            case NO_PERMISSION:
                return VdBuiltinSnapshot.NotifUsable.NO_PERMISSION;
            case PERMISSION_BLOCKED:
                return VdBuiltinSnapshot.NotifUsable.PERMISSION_DENIED_FOREVER;
            case OFF:
                return VdBuiltinSnapshot.NotifUsable.CHANNEL_OFF;
            case LOW:
                return VdBuiltinSnapshot.NotifUsable.CHANNEL_LOW;
            default:
                return VdBuiltinSnapshot.NotifUsable.UNKNOWN;
        }
    }

    /** 纯函数（单测）。 */
    static VdBuiltinSnapshot.Tri tri(HotspotProbe.State s) {
        if (s == HotspotProbe.State.ON) return VdBuiltinSnapshot.Tri.ON;
        if (s == HotspotProbe.State.OFF) return VdBuiltinSnapshot.Tri.OFF;
        return VdBuiltinSnapshot.Tri.UNKNOWN;
    }
}
