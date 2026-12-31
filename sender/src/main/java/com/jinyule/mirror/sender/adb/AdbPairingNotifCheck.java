package com.jinyule.mirror.sender.adb;

import android.Manifest;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

/** V46 通知可用性。系统读不到厂商的独立横幅开关，OK 也可能需要下拉通知栏。 */
public final class AdbPairingNotifCheck {
    public enum Result { OK, NO_PERMISSION, PERMISSION_BLOCKED, OFF, LOW }

    public static final class Facts {
        public final boolean permission, appEnabled;
        /** 频道的重要程度；频道还没建为 null。 */
        public final Integer importance;
        public final boolean userSet, permissionBlocked;

        public Facts(boolean permission, boolean appEnabled, Integer importance, boolean userSet) {
            this(permission, false, appEnabled, importance, userSet);
        }

        public Facts(boolean permission, boolean permissionBlocked, boolean appEnabled, Integer importance, boolean userSet) {
            this.permission = permission;
            this.permissionBlocked = !permission && permissionBlocked;
            this.appEnabled = appEnabled;
            this.importance = importance;
            this.userSet = userSet;
        }

        @Override public String toString() {
            return "权限 " + permission + "，App 通知 " + appEnabled + "，频道重要程度 " + importance + (userSet ? "（用户改过）" : "");
        }
    }

    private AdbPairingNotifCheck() {}

    /** 判定顺序：权限 → 总开关 → 频道关了 → 频道低了。 */
    public static Result decide(Facts f) {
        if (!f.permission) return f.permissionBlocked ? Result.PERMISSION_BLOCKED : Result.NO_PERMISSION;
        if (!f.appEnabled) return Result.OFF;
        return f.importance == null ? Result.OK : channel(f.importance);
    }

    static Result channel(int importance) {
        if (importance == NotificationManager.IMPORTANCE_NONE) return Result.OFF;
        return importance < NotificationManager.IMPORTANCE_HIGH ? Result.LOW : Result.OK;
    }

    private static final String PREFS = "adb_pairing";
    private static final String KEY_ASKED = "notif_perm_asked";

    /** 页面弹过一次系统的通知授权框后调（用来分「还能问」和「被永久拒绝」）。 */
    public static void markAsked(Context context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ASKED, true).apply();
    }

    /** 纯函数（单测）：问过、没给、系统也不建议再解释 → 永久拒绝。 */
    static boolean blocked(boolean granted, boolean asked, boolean showRationale) {
        return !granted && asked && !showRationale;
    }

    /** 仅 Activity 重载有权限请求上下文，能区分永久拒绝。 */
    public static Result read(android.app.Activity activity) { return read(activity, activity); }
    public static Result read(Context context) { return read(context, null); }

    private static Result read(Context context, android.app.Activity activity) {
        try {
            Facts f = facts(context);
            if (activity == null) return decide(f);
            boolean asked = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ASKED, false);
            boolean rationale = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    && activity.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS);
            return blocked(f.permission, asked, rationale) ? Result.PERMISSION_BLOCKED : decide(f);
        } catch (RuntimeException e) {
            AdbLog.w("镜投.配对", "读通知设置失败，按能用处理", e);
            return Result.OK;
        }
    }

    /** 从系统读（频道 id 按 {@link AdbPairingChannelPlan} 选出的那个，见 {@link AdbPairingNotifier#channelId}）。 */
    public static Facts facts(Context context) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        boolean perm = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
                || context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
        boolean app = nm == null || nm.areNotificationsEnabled();
        NotificationChannel ch = nm == null ? null : nm.getNotificationChannel(AdbPairingNotifier.channelId(context));
        return new Facts(perm, app, ch == null ? null : ch.getImportance(), ch != null && ch.hasUserSetImportance());
    }
}
