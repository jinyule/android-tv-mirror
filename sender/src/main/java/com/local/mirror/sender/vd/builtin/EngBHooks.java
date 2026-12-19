package com.local.mirror.sender.vd.builtin;

import android.content.Context;

import com.local.mirror.sender.adb.AdbLog;
import com.local.mirror.sender.vd.IVdService;

import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.function.Supplier;

/**
 * 引擎调 ENG-B 的两处（WP-P1-eng-b 报告 §3）：助手就绪 / 停了时 {@code WirelessDebugSwitch.setHelperWriter}，
 * 解除配对时 {@code AdbPairingCoordinator.get(ctx).onUnpaired()}。两个包合并前那两个类在本分支上不存在，先按名字反射；
 * 合并后换成直接调用（找不到时什么都不做）。
 *
 * <p>经助手写设置只放行 {@code adb_wifi_enabled} 的 0 / 1（检视 M1：不开放任意命令），走 IVdService 写死的
 * {@code setWirelessDebugging}。
 */
final class EngBHooks {
    private static final String TAG = "镜投.引擎";
    static final String WIFI_KEY = "adb_wifi_enabled";

    private EngBHooks() {
    }

    /** 能经助手写的设置：只有无线调试开关的 0 / 1。返回 null 表示不放行，否则是要写的开关值。 */
    static Boolean allowedWrite(String key, String value) {
        if (!WIFI_KEY.equals(key) || value == null) return null;
        String v = value.trim();
        if (v.equals("1")) return Boolean.TRUE;
        if (v.equals("0")) return Boolean.FALSE;
        return null;
    }

    /** service 为 null 时传 null（助手停了）。 */
    static void setHelperWriter(Supplier<IVdService> service, boolean on) {
        try {
            Class<?> sw = Class.forName("com.local.mirror.sender.adb.WirelessDebugSwitch");
            Class<?> hw = Class.forName("com.local.mirror.sender.adb.WirelessDebugSwitch$HelperWriter");
            Object writer = null;
            if (on) {
                writer = Proxy.newProxyInstance(hw.getClassLoader(), new Class<?>[] {hw}, (proxy, m, args) -> {
                    switch (m.getName()) {
                        case "ready": {
                            IVdService s = service.get();
                            return s != null && s.asBinder().pingBinder();
                        }
                        case "putGlobal": {
                            Boolean v = allowedWrite((String) args[0], (String) args[1]);
                            if (v == null) {
                                AdbLog.w(TAG, "经助手写设置：不放行 " + args[0]);
                                return false;
                            }
                            IVdService s = service.get();
                            return s != null && s.setWirelessDebugging(v);
                        }
                        case "hashCode":
                            return System.identityHashCode(proxy);
                        case "equals":
                            return proxy == args[0];
                        case "toString":
                            return "镜投助手写入器";
                        default:
                            return null;
                    }
                });
            }
            Method set = sw.getMethod("setHelperWriter", hw);
            set.invoke(null, writer);
        } catch (ReflectiveOperationException | RuntimeException e) {
            // 本分支上没有 ENG-B 的类：不接
        }
    }

    static void onUnpaired(Context app) {
        try {
            Class<?> c = Class.forName("com.local.mirror.sender.adb.AdbPairingCoordinator");
            Object coord = c.getMethod("get", Context.class).invoke(null, app);
            c.getMethod("onUnpaired").invoke(coord);
        } catch (ReflectiveOperationException | RuntimeException e) {
            // 同上
        }
    }
}
