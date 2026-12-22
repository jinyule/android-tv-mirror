package com.jinyule.mirror.sender.vd.builtin;

import android.content.Context;

import com.jinyule.mirror.sender.adb.AdbLog;
import com.jinyule.mirror.sender.adb.AdbPairingCoordinator;
import com.jinyule.mirror.sender.adb.WirelessDebugSwitch;
import com.jinyule.mirror.sender.vd.IVdService;

import java.util.function.Supplier;

/**
 * 引擎调 ENG-B 的两处（WP-P1-eng-b 报告 §3）：助手就绪 / 停了时 {@code WirelessDebugSwitch.setHelperWriter}，
 * 解除配对时 {@code AdbPairingCoordinator.get(ctx).onUnpaired()}（同步，在引擎 work 线程上调；顺序见
 * {@link VdBuiltinEngine#realUnpairSteps}）。都是直接调用。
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

    /** on 为 false 时撤掉写入器（助手停了）。同时接上 / 拿掉无障碍的写入器（DAY-a11y-pairing「用时才打开」）。 */
    static void setHelperWriter(Supplier<IVdService> service, boolean on) {
        WirelessDebugSwitch.setHelperWriter(on ? writer(service) : null);
        com.jinyule.mirror.sender.a11y.A11ySwitch.setHelperWriter(on ? a11yWriter(service) : null);
    }

    /** 助手就绪后（work 线程）：首次设置时用户在系统里亲手开的无障碍，没在帮用户点时替用户拿掉（平时关着）。 */
    static void afterReadyA11y(Context app) {
        com.jinyule.mirror.sender.a11y.A11yAssist.helperReady(app);
    }

    /** 经助手开关镜投自己的无障碍（只走 IVdService 写死的 setOwnAccessibility，组件名由助手按包名拼）。 */
    static com.jinyule.mirror.sender.a11y.A11ySwitch.HelperWriter a11yWriter(Supplier<IVdService> service) {
        return new com.jinyule.mirror.sender.a11y.A11ySwitch.HelperWriter() {
            @Override public boolean ready() {
                IVdService s = service.get();
                return s != null && s.asBinder().pingBinder();
            }

            @Override public int setOwnAccessibility(boolean on) throws Exception {
                IVdService s = service.get();
                return s == null ? 2 : s.setOwnAccessibility(on);
            }
        };
    }

    /** 经助手写设置的写入器（单测用）。 */
    static WirelessDebugSwitch.HelperWriter writer(Supplier<IVdService> service) {
        return new HelperWriterImpl(service);
    }

    /** 返回 ENG-B 的「解除中」句柄（复检 F9），解除做完时 close。 */
    static AdbPairingCoordinator.Unpairing onUnpaired(Context app) {
        return AdbPairingCoordinator.get(app).onUnpaired();
    }

    /**
     * 今晚复检 M3：引擎 unpair 一开头（调用线程上，主线程也行，只拿一把小锁）就进入配对侧的「解除中」；封住在 work 线程上
     * 做（{@link AdbPairingCoordinator.Unpairing#seal}），清完引擎记录后 close。
     */
    static AdbPairingCoordinator.Unpairing beginUnpairing(Context app) {
        return AdbPairingCoordinator.get(app).beginUnpairing();
    }

    /**
     * 夜间复检 Major 3：配对侧那一次成功的凭据（协调器的 pairedToken / pairedStillCurrent，night-eng-b）。两个方法都不拿
     * 协调器的锁，引擎在 PrepareGate 锁里核对。
     */
    static PairedTokens pairedTokens(Context app) {
        return new PairedTokens() {
            // 第一次取凭据时（配对成功的回报里，不在 PrepareGate 锁里）记下协调器，锁里核对时不再走它的单例入口
            private volatile AdbPairingCoordinator coordinator;

            private AdbPairingCoordinator coordinator() {
                AdbPairingCoordinator c = coordinator;
                if (c == null) coordinator = c = AdbPairingCoordinator.get(app);
                return c;
            }

            @Override public long pairedToken() { return coordinator().pairedToken(); }

            @Override
            public boolean pairedStillCurrent(long token) {
                return token != 0 && coordinator().pairedStillCurrent(token);
            }
        };
    }

    /** 经助手写设置的那一半（ENG-B {@link WirelessDebugSwitch.HelperWriter}）：只走 IVdService 写死的 setWirelessDebugging。 */
    private static final class HelperWriterImpl implements WirelessDebugSwitch.HelperWriter {
        private final Supplier<IVdService> service;

        HelperWriterImpl(Supplier<IVdService> service) {
            this.service = service;
        }

        @Override
        public boolean ready() {
            IVdService s = service.get();
            return s != null && s.asBinder().pingBinder();
        }

        @Override
        public boolean putGlobal(String key, String value) throws Exception {
            Boolean v = allowedWrite(key, value);
            if (v == null) {
                AdbLog.w(TAG, "经助手写设置：不放行 " + key);
                return false;
            }
            IVdService s = service.get();
            return s != null && s.setWirelessDebugging(v);
        }

        @Override
        public String toString() {
            return "镜投助手写入器";
        }
    }
}
