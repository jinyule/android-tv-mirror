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

/** 进程启动、网络变化和前台刷新时，将无线调试、热点和通知环境回报给引擎。 */
public final class AdbPairingEnv {
    private static final String TAG = "镜投.配对环境";
    private static volatile boolean installed;
    private static Handler handler;

    private AdbPairingEnv() {}

    static Context application(Context context) {
        Context app = context.getApplicationContext();
        return app == null ? context : app;
    }

    static NetworkRequest wifiRequest() {
        return new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build();
    }

    public static synchronized void install(Context context) {
        if (installed) return;
        installed = true;
        Context app = application(context);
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
        if (cm == null) return;
        try {
            cm.registerNetworkCallback(wifiRequest(), new ConnectivityManager.NetworkCallback() {
                @Override public void onAvailable(Network network) { onNetwork(app); }
                @Override public void onLost(Network network) { onNetwork(app); }
            }, handler);
        } catch (RuntimeException e) {
            AdbLog.w(TAG, "监听网络变化失败", e);
        }
    }

    private static void onNetwork(Context app) {
        // 换了网络：限频从头算（记下的网络不动），并重新看当前网络在不在「没被允许」的记录里
        WirelessDebugSwitch.get(app).onNetworkChanged();
        refresh(app);
    }

    public static void refresh(Context context) {
        Context app = application(context);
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

    public static AdbPairingNotifCheck.Result refreshNotif(Activity activity) {
        AdbPairingNotifCheck.Result r = AdbPairingNotifCheck.read(activity);
        VdBuiltin.reportNotifUsable(activity, notif(r));
        return r;
    }

    static VdBuiltin.WirelessAutoOn.Outcome enableWireless(Context app) throws InterruptedException {
        VdBuiltinSnapshot s = VdBuiltin.get(app).snapshot();
        WirelessDebugAutoOn.Outcome o = WirelessDebugSwitch.get(app).request(s.autoPrepare, !s.noWd);
        refresh(app);
        return outcome(o);
    }

    /** 写入被拒按这个网络不允许处理。 */
    static VdBuiltin.WirelessAutoOn.Outcome outcome(WirelessDebugAutoOn.Outcome o) {
        if (o == null) return VdBuiltin.WirelessAutoOn.Outcome.FAILED;
        return switch (o) {
            case ON -> VdBuiltin.WirelessAutoOn.Outcome.ON;
            case NOT_ALLOWED, REFUSED -> VdBuiltin.WirelessAutoOn.Outcome.NOT_ALLOWED;
            default -> VdBuiltin.WirelessAutoOn.Outcome.SKIPPED;
        };
    }

    static VdBuiltinSnapshot.NotifUsable notif(AdbPairingNotifCheck.Result r) {
        if (r == null) return VdBuiltinSnapshot.NotifUsable.UNKNOWN;
        return switch (r) {
            case OK -> VdBuiltinSnapshot.NotifUsable.OK;
            case NO_PERMISSION -> VdBuiltinSnapshot.NotifUsable.NO_PERMISSION;
            case PERMISSION_BLOCKED -> VdBuiltinSnapshot.NotifUsable.PERMISSION_DENIED_FOREVER;
            case OFF -> VdBuiltinSnapshot.NotifUsable.CHANNEL_OFF;
            case LOW -> VdBuiltinSnapshot.NotifUsable.CHANNEL_LOW;
        };
    }

    static VdBuiltinSnapshot.Tri tri(HotspotProbe.State s) {
        if (s == HotspotProbe.State.ON) return VdBuiltinSnapshot.Tri.ON;
        if (s == HotspotProbe.State.OFF) return VdBuiltinSnapshot.Tri.OFF;
        return VdBuiltinSnapshot.Tri.UNKNOWN;
    }
}
