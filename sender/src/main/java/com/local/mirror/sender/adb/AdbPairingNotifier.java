/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）app/src/main/java/com/wangzan101/mika/cap/phone/setup/PairingNotifier.kt@c1d5ff108，Kotlin→Java。
 * 删去/改动：只取 PairingNotifier（发通知、静默分组、RemoteInput、锁屏免解锁、超时消失、通知开关和频道检查）；
 * 删去旧频道迁移（PairingChannel.plan、ChannelSnapshot）：镜投只有一个频道 adb_pairing_alert，没有旧版本要换；
 * 日志改走 AdbLog；点通知打开 debug 配对页（release 没有时打开镜投主界面）；加了 VISIBILITY_PUBLIC。
 *
 * Mika
 * Copyright 2026 wangzan101
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.local.mirror.sender.adb;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.drawable.Icon;
import android.os.Build;

import com.local.mirror.sender.R;

/**
 * 配对通知：高优先级、带振动（勿扰时听系统的），在系统设置的配对窗口上方弹出来；
 * 输入框用 RemoteInput，用户不用离开配对窗口。填的码交给 {@link AdbPairingCodeReceiver}。
 */
public final class AdbPairingNotifier {
    public static final String CHANNEL_ID = "adb_pairing_alert";
    /** RemoteInput 结果的键。 */
    public static final String KEY_CODE = "pairing_code";
    /** 填码时带上的配对端口（还没找到就不带）。 */
    public static final String EXTRA_PORT = "pairing_port";
    /** 点通知打开的页面（POC 阶段是 debug 配对页，只在 debug 构建里有）。 */
    public static final String OPEN_ACTIVITY = "com.local.mirror.sender.AdbPairDebugActivity";

    private static final String TAG = "镜投.配对";
    /** 和 MirrorService 的 1、2、23 不重。 */
    private static final int ID = 4401;
    private static final long DONE_TIMEOUT_MS = 8_000L;
    /** 填码通知最多留这么久（和找配对窗口的时限一样），镜投被杀了也不会一直挂着。 */
    private static final long INPUT_TIMEOUT_MS = 10 * 60_000L;
    /**
     * 静静备好的填码通知单放一组、只让组摘要出声：组里没有摘要，它就不响不弹（minSdk 29 没有 setSilent，
     * 和 AndroidX 的 setSilent 在旧系统上的做法一样）。不另建低优先级频道：有的系统把低优先级通知折进「不重要的通知」，不好找。
     */
    private static final String QUIET_GROUP = "adb_pairing_quiet";

    private AdbPairingNotifier() {
    }

    /** 确保有配对频道（高优先级、振动）。重要程度建好后 App 改不了：用户调低或关掉的不改回去，只记日志。 */
    public static void ensureChannel(Context context) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return;
        NotificationChannel ch = new NotificationChannel(CHANNEL_ID, AdbPairingNotice.CHANNEL_NAME, NotificationManager.IMPORTANCE_HIGH);
        ch.setDescription(AdbPairingNotice.CHANNEL_DESCRIPTION);
        ch.enableVibration(true);
        ch.setShowBadge(false);
        nm.createNotificationChannel(ch);
    }

    public static void show(Context context, AdbPairingNotice notice) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        ensureChannel(context);
        Notification.Builder b = new Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notify)
                .setCategory(Notification.CATEGORY_STATUS)
                // 内容里没有秘密（配对码是用户填的、不显示），锁屏上也完整显示，方便锁着屏直接填
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(openIntent(context));
        if (notice instanceof AdbPairingNotice.EnterCode) {
            AdbPairingNotice.EnterCode e = (AdbPairingNotice.EnterCode) notice;
            RemoteInput input = new RemoteInput.Builder(KEY_CODE)
                    .setLabel(AdbPairingNotice.INPUT_LABEL)
                    .setAllowFreeFormInput(true)
                    .build();
            Intent target = new Intent(context, AdbPairingCodeReceiver.class);
            if (e.port != null) target.putExtra(EXTRA_PORT, e.port.intValue());
            // RemoteInput 要往 Intent 里填结果，必须是可变的（Android 12 起要明确写 FLAG_MUTABLE；之前默认就是可变）
            int mutable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? PendingIntent.FLAG_MUTABLE : 0;
            PendingIntent reply = PendingIntent.getBroadcast(context, 1, target, mutable | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification.Action.Builder action = new Notification.Action.Builder(
                    Icon.createWithResource(context, R.drawable.ic_notify), AdbPairingNotice.ACTION, reply)
                    .addRemoteInput(input)
                    .setAllowGeneratedReplies(false)
                    .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY);
            // 锁着屏也能直接填，不先要求解锁
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) action.setAuthenticationRequired(false);
            String text = e.text();
            b.setContentTitle(AdbPairingNotice.ENTER_TITLE)
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setOngoing(true)
                    // 每次发都要振动、弹出，包括没人填时的再次提醒和填错后的提示
                    .setOnlyAlertOnce(false)
                    .setTimeoutAfter(INPUT_TIMEOUT_MS)
                    .addAction(action.build());
            if (e.port != null) b.setSubText(AdbPairingNotice.WINDOW_FOUND);
            // 静静备好的那个：放进通知栏，不响不弹（高优先级频道上也是，minSdk 29 没有 setSilent）
            if (e.quiet) {
                b.setOnlyAlertOnce(true).setGroup(QUIET_GROUP).setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY);
            }
        } else if (notice == AdbPairingNotice.WORKING) {
            b.setContentTitle(AdbPairingNotice.WORKING_TITLE).setOngoing(true).setOnlyAlertOnce(true).setProgress(0, 0, true);
        } else if (notice == AdbPairingNotice.DONE) {
            b.setContentTitle(AdbPairingNotice.DONE_TITLE).setContentText(AdbPairingNotice.DONE_TEXT)
                    .setAutoCancel(true).setOnlyAlertOnce(true).setTimeoutAfter(DONE_TIMEOUT_MS);
        } else if (notice instanceof AdbPairingNotice.Problem) {
            b.setContentTitle(((AdbPairingNotice.Problem) notice).title).setContentText(AdbPairingNotice.PROBLEM_TEXT).setAutoCancel(true);
        }
        try {
            nm.notify(ID, b.build());
        } catch (RuntimeException ex) {
            AdbLog.w(TAG, "配对通知没发出去", ex);
        }
        // 发出去了也可能不弹：总开关、频道的重要程度都记一句（厂商另外的「悬浮通知 / 横幅」开关读不到）
        if (!nm.areNotificationsEnabled()) {
            AdbLog.w(TAG, "镜投的通知被关掉了（或没授权），配对通知会被系统丢掉");
        } else {
            NotificationChannel ch = nm.getNotificationChannel(CHANNEL_ID);
            if (ch != null && ch.getImportance() < NotificationManager.IMPORTANCE_HIGH) {
                AdbLog.w(TAG, "配对通知频道的重要程度被调低为 " + ch.getImportance() + "（低于 IMPORTANCE_HIGH），不会弹出横幅");
            }
        }
    }

    public static void cancel(Context context) {
        context.getSystemService(NotificationManager.class).cancel(ID);
    }

    /** 点通知：debug 构建打开配对调试页；没有这个页面（release）就打开镜投主界面。 */
    private static PendingIntent openIntent(Context context) {
        Intent open = new Intent().setClassName(context, OPEN_ACTIVITY);
        try {
            context.getPackageManager().getActivityInfo(new ComponentName(context, OPEN_ACTIVITY), 0);
        } catch (PackageManager.NameNotFoundException notDebug) {
            open = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
            if (open == null) open = new Intent().setPackage(context.getPackageName());
        }
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }
}
