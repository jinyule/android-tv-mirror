package com.jinyule.mirror.sender.adb;

import android.Manifest;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;

/**
 * 「配对码」通知能不能用（IMPL-SPEC §12.10.13 #26，§12.10.6 P5，供 V46）：通知权限、整个 App 的通知开关、
 * 频道的重要程度、用户有没有自己改过重要程度。{@link #decide} 是纯逻辑（JVM 单测见 AdbPairingNotifCheckTest），
 * {@link #read} 从系统读。
 *
 * <p>OriginOS 等另有的「横幅 / 悬浮通知」开关读不到，所以 OK 不保证一定弹出来：第 3 步正文一律写「没弹出来就下拉」。
 */
public final class AdbPairingNotifCheck {
    public enum Result {
        /** 能用（重要程度 HIGH 及以上；频道还没建也算，建的时候就是 HIGH）。 */
        OK,
        /** P5a：Android 13+ 没给通知权限，还能弹系统授权框。 */
        NO_PERMISSION,
        /** P5a：Android 13+ 没给通知权限，而且被永久拒绝（问过、系统不再弹框）：按钮改成打开 App 通知设置。 */
        PERMISSION_BLOCKED,
        /** P5b：整个 App 的通知被关，或「配对码」频道被关（IMPORTANCE_NONE）。 */
        OFF,
        /** P5c：频道被调到 HIGH 以下，不会弹横幅；不挡流程。 */
        LOW
    }

    /** 读到的原始情况（界面要细分「被用户改过」时用）。 */
    public static final class Facts {
        /** Android 13+ 的 POST_NOTIFICATIONS；更早的系统恒为 true。 */
        public final boolean permission;
        /** {@code NotificationManager.areNotificationsEnabled()}。 */
        public final boolean appEnabled;
        /** 频道的重要程度；频道还没建为 null。 */
        public final Integer importance;
        /** 用户在系统设置里改过这个频道的重要程度（{@code NotificationChannel.hasUserSetImportance()}）。 */
        public final boolean userSet;

        /** 权限被永久拒绝（问过，并且 {@code shouldShowRequestPermissionRationale} 为假）；只有拿着 Activity 读时才知道。 */
        public final boolean permissionBlocked;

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

        @Override
        public String toString() {
            return "权限 " + permission + "，App 通知 " + appEnabled + "，频道重要程度 " + importance + (userSet ? "（用户改过）" : "");
        }
    }

    private AdbPairingNotifCheck() {
    }

    /** 判定顺序：权限 → 总开关 → 频道关了 → 频道低了。 */
    public static Result decide(Facts f) {
        if (!f.permission) return f.permissionBlocked ? Result.PERMISSION_BLOCKED : Result.NO_PERMISSION;
        if (!f.appEnabled) return Result.OFF;
        if (f.importance == null) return Result.OK;
        if (f.importance == NotificationManager.IMPORTANCE_NONE) return Result.OFF;
        if (f.importance < NotificationManager.IMPORTANCE_HIGH) return Result.LOW;
        return Result.OK;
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

    /** 带 Activity 读：能分出「被永久拒绝」（V46 perm 的按钮用哪个）。 */
    public static Result read(android.app.Activity activity) {
        try {
            Facts f = facts(activity);
            boolean asked = activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ASKED, false);
            boolean rationale = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    && activity.shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS);
            return decide(new Facts(f.permission, blocked(f.permission, asked, rationale), f.appEnabled, f.importance, f.userSet));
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
        Integer importance = null;
        boolean userSet = false;
        if (nm != null) {
            NotificationChannel ch = nm.getNotificationChannel(AdbPairingNotifier.channelId(context));
            if (ch != null) {
                importance = ch.getImportance();
                userSet = ch.hasUserSetImportance();
            }
        }
        return new Facts(perm, app, importance, userSet);
    }

    /** 不带 Activity 读（分不出永久拒绝，一律 NO_PERMISSION）。 */
    public static Result read(Context context) {
        try {
            return decide(facts(context));
        } catch (RuntimeException e) {
            AdbLog.w("镜投.配对", "读通知设置失败，按能用处理", e);
            return Result.OK;
        }
    }
}
