package com.jinyule.mirror.sender.a11y;

import android.content.Context;
import android.content.pm.PackageManager;
import android.provider.Settings;

import com.jinyule.mirror.sender.adb.AdbLog;

/**
 * 「用时才打开」（用户 12-20 选定）：镜投的无障碍服务平时不在系统的已开列表里，要替用户点设置时临时加进去、用完拿掉。
 * 写的路径和 {@code WirelessDebugAutoOn} 一样分两条：镜投助手在跑就经助手（shell 身份）写；不在时镜投自己持有
 * WRITE_SECURE_SETTINGS（「重启后自动准备」给的）就自己写；都不行 → 只能请用户在系统里打开（首次设置）。
 * 只动镜投自己这一项，别的服务原样保留（{@link A11yList}）。阻塞，别在主线程调。
 */
public final class A11ySwitch {
    private static final String TAG = "镜投.无障碍";

    /** 经助手写（引擎在助手就绪 / 停了时接上、拿掉）。 */
    public interface HelperWriter {
        boolean ready();

        /** 返回 ShellOps.A11Y_*（0 成功）。 */
        int setOwnAccessibility(boolean on) throws Exception;
    }

    private static volatile HelperWriter helper;

    private A11ySwitch() {}

    public static void setHelperWriter(HelperWriter w) {
        helper = w;
    }

    public static String component(Context context) {
        return A11yList.component(context.getPackageName());
    }

    /** 系统列表里有没有镜投（不等于服务已经连上）。 */
    public static boolean listed(Context context) {
        try {
            return A11yList.contains(Settings.Secure.getString(context.getContentResolver(), A11yList.KEY),
                    component(context));
        } catch (RuntimeException e) {
            return false;
        }
    }

    static boolean appCanWrite(Context context) {
        return context.checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS)
                == PackageManager.PERMISSION_GRANTED;
    }

    static boolean helperReady() {
        HelperWriter h = helper;
        try {
            return h != null && h.ready();
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 此刻有没有办法替用户打开 / 拿掉（实时查，不缓存）。 */
    public static boolean canWrite(Context context) {
        return helperReady() || appCanWrite(context);
    }

    /** 加进（true）/ 拿掉（false）。成功返回 true。阻塞。 */
    public static boolean set(Context context, boolean on) {
        HelperWriter h = helper;
        if (helperReady()) {
            try {
                int r = h.setOwnAccessibility(on);
                AdbLog.i(TAG, "经助手" + (on ? "打开" : "拿掉") + "无障碍：" + r);
                if (r == 0) return true;
            } catch (Exception e) {
                AdbLog.w(TAG, "经助手写无障碍出错", e);
            }
        }
        if (appCanWrite(context)) {
            boolean ok = writeDirect(context, on);
            AdbLog.i(TAG, "镜投自己" + (on ? "打开" : "拿掉") + "无障碍：" + (ok ? "成功" : "失败"));
            return ok;
        }
        return false;
    }

    private static boolean writeDirect(Context context, boolean on) {
        try {
            android.content.ContentResolver cr = context.getContentResolver();
            String me = component(context);
            String now = Settings.Secure.getString(cr, A11yList.KEY);
            if (A11yList.contains(now, me) != on) {
                String next = on ? A11yList.with(now, me) : A11yList.without(now, me);
                Settings.Secure.putString(cr, A11yList.KEY, next.isEmpty() ? null : next);
                if (on || next.isEmpty()) Settings.Secure.putInt(cr, A11yList.ENABLED_KEY, on ? 1 : 0);
            } else if (on) {
                Settings.Secure.putInt(cr, A11yList.ENABLED_KEY, 1);
            }
            return A11yList.contains(Settings.Secure.getString(cr, A11yList.KEY), me) == on;
        } catch (RuntimeException e) {
            AdbLog.w(TAG, "镜投自己写无障碍被拒", e);
            return false;
        }
    }
}
