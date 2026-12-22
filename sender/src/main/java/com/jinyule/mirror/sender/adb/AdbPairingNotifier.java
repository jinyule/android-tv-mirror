/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）app/src/main/java/com/wangzan101/mika/cap/phone/setup/PairingNotifier.kt@c1d5ff108，Kotlin→Java。
 * 删去/改动：只取 PairingNotifier（发通知、静默分组、RemoteInput、锁屏免解锁、超时消失、通知开关和频道检查）；
 * 频道选择按 AdbPairingChannelPlan（Mika PairingChannel.plan 的思路，镜投自己的 id）；日志改走 AdbLog；
 * 点通知打开镜投（带 EXTRA_OPEN_PAIRING，由页面接着显示配对）；加了 VISIBILITY_PUBLIC 和「不配了」按钮；
 * 通知内容按 N1–N9（AdbPairingNotice），文案在 CopyPairNotif。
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
package com.jinyule.mirror.sender.adb;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.RemoteInput;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;
import android.os.Build;

import com.jinyule.mirror.sender.CopyPairNotif;
import com.jinyule.mirror.sender.R;

import java.util.HashMap;
import java.util.Map;

/**
 * 配对通知（IMPL-SPEC §12.10.5；二维码版 N11、N12 见 DESIGN-qr-pairing §3.5）：频道「配对」，IMPORTANCE_HIGH、振动开、角标关。输入框用 RemoteInput，
 * 用户不用离开配对码弹框；填的码和「不配了」交给 {@link AdbPairingCodeReceiver}。
 */
public final class AdbPairingNotifier {
    /** RemoteInput 结果的键。 */
    public static final String KEY_CODE = "pairing_code";
    /** 填码时带上的配对端口（还没找到就不带）。 */
    public static final String EXTRA_PORT = "pairing_port";
    /** 填码时带上会话编号（旧会话的通知填的码照收，只用来记日志）。 */
    public static final String EXTRA_SESSION = "pairing_session";
    /** 「不配了」。 */
    public static final String ACTION_CANCEL = "com.jinyule.mirror.sender.adb.PAIRING_CANCEL";
    /** 填码。 */
    public static final String ACTION_CODE = "com.jinyule.mirror.sender.adb.PAIRING_CODE";
    /** 点通知正文打开镜投时带上：页面（UI-A）据此打开首次设置页 / 重新配对页的第 3 步，并调 touch()。 */
    public static final String EXTRA_OPEN_PAIRING = "com.jinyule.mirror.sender.extra.OPEN_PAIRING";

    private static final String TAG = "镜投.配对";
    private static final String MAIN_ACTIVITY = "com.jinyule.mirror.sender.MainActivity";
    /** 和 MirrorService 的 1、2、23 不重；防冻结前台服务也用它。 */
    public static final int ID = 4401;
    /**
     * 静静备好的填码通知单放一组、只让组摘要出声：组里没有摘要，它就不响不弹（minSdk 29 没有 setSilent，
     * 和 AndroidX 的 setSilent 在旧系统上的做法一样）。不另建低优先级频道：有的系统把低优先级通知折进「不重要的通知」，不好找。
     */
    private static final String QUIET_GROUP = "pairing_quiet";

    private static volatile String channelId;
    /** 最近一次发出的（给防冻结前台服务拿来 startForeground）。 */
    private static volatile Notification current;

    private AdbPairingNotifier() {
    }

    /** 单测：忘掉缓存的频道和最近一条（Robolectric 每个用例换一个 Application，频道要按新的重建）。 */
    static void resetForTest() {
        channelId = null;
        current = null;
    }

    /** 当前用的频道 id（没建过时按计划建好）。 */
    public static String channelId(Context context) {
        String id = channelId;
        if (id != null) return id;
        return ensureChannel(context);
    }

    /** 确保有「配对码」频道；用户调低或关掉的不改回去（交给 V46 提示），只记日志。 */
    public static synchronized String ensureChannel(Context context) {
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        Map<String, AdbPairingChannelPlan.Existing> existing = new HashMap<>();
        for (NotificationChannel ch : nm.getNotificationChannels()) {
            existing.put(ch.getId(), new AdbPairingChannelPlan.Existing(ch.getImportance(), ch.hasUserSetImportance()));
        }
        AdbPairingChannelPlan.Plan plan = AdbPairingChannelPlan.plan(existing);
        for (String old : plan.delete) {
            nm.deleteNotificationChannel(old);
            AdbLog.i(TAG, "删掉旧的配对频道 " + old);
        }
        if (plan.create) {
            NotificationChannel ch = new NotificationChannel(plan.id, CopyPairNotif.N_PAIR_CHANNEL, NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription(CopyPairNotif.N_PAIR_CHANNEL_DESC);
            ch.enableVibration(true);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
            AdbLog.i(TAG, "建好配对频道 " + plan.id);
        }
        NotificationChannel cur = nm.getNotificationChannel(plan.id);
        if (!plan.create && cur != null && (!CopyPairNotif.N_PAIR_CHANNEL.contentEquals(String.valueOf(cur.getName()))
                || !CopyPairNotif.N_PAIR_CHANNEL_DESC.equals(cur.getDescription()))) {
            // 频道名从「配对码」改成「配对」（DESIGN-qr-pairing §3.5）：对已有的频道再 create 一次只改名字和说明，
            // 重要程度按用户现在的设置传（系统不会因此调高），用户对频道的其他设置保留
            NotificationChannel ch = new NotificationChannel(plan.id, CopyPairNotif.N_PAIR_CHANNEL, cur.getImportance());
            ch.setDescription(CopyPairNotif.N_PAIR_CHANNEL_DESC);
            nm.createNotificationChannel(ch);
            AdbLog.i(TAG, "配对频道改名为「" + CopyPairNotif.N_PAIR_CHANNEL + "」");
        }
        channelId = plan.id;
        return plan.id;
    }

    /**
     * 按 N1–N9 发出；{@code notice} 为 null 撤掉。
     *
     * @param alert 这一次要不要响（同一条重发、进程重启后补发时不响；再提醒时响）
     */
    public static void show(Context context, AdbPairingNotice notice, int sessionId, boolean alert) {
        show(context, notice, sessionId, alert, notice != null ? notice.timeoutMs() : 0);
    }

    /**
     * @param timeoutMs 系统多久后自动撤掉（0 = 不撤）。带输入框的由协调者按会话剩下的窗口给（窗口会滑动延长；检视 M4）
     */
    public static void show(Context context, AdbPairingNotice notice, int sessionId, boolean alert, long timeoutMs) {
        if (notice == null) {
            cancel(context);
            return;
        }
        NotificationManager nm = context.getSystemService(NotificationManager.class);
        Notification n = build(context, notice, sessionId, alert, timeoutMs);
        current = n;
        try {
            nm.notify(ID, n);
        } catch (RuntimeException ex) {
            AdbLog.w(TAG, "配对通知没发出去", ex);
        }
        // 发出去了也可能不弹：读得到的都记一句（厂商另外的「悬浮通知 / 横幅」开关读不到）
        AdbPairingNotifCheck.Result r = AdbPairingNotifCheck.read(context);
        if (r != AdbPairingNotifCheck.Result.OK) AdbLog.w(TAG, "配对通知可能看不到：" + r);
    }

    static Notification build(Context context, AdbPairingNotice notice, int sessionId, boolean alert) {
        return build(context, notice, sessionId, alert, notice.timeoutMs());
    }

    static Notification build(Context context, AdbPairingNotice notice, int sessionId, boolean alert, long timeoutMs) {
        boolean qrWaiting = notice.isQrWaiting();
        Notification.Builder b = new Notification.Builder(context, channelId(context))
                .setSmallIcon(R.drawable.ic_notify)
                .setCategory(Notification.CATEGORY_STATUS)
                // 内容里没有秘密（配对码是用户填的、不显示；弹框只开几分钟），锁屏上也完整显示，方便锁着屏直接填。
                // 二维码版锁屏上不显示正文（锁屏本来就会关掉扫码页，不需要在锁屏上操作；DESIGN-qr-pairing §3.5）
                .setVisibility(qrWaiting ? Notification.VISIBILITY_PRIVATE : Notification.VISIBILITY_PUBLIC)
                // N11 点正文 = 「我已扫码」：广播（解冻镜投、按服务名找、配对），不跳页面，扫码页留在前台（第 ② 层）
                .setContentIntent(qrWaiting ? AdbQrPairReceiver.kickIntent(context, sessionId) : openIntent(context))
                .setContentTitle(notice.title())
                .setOngoing(notice.ongoing())
                .setShowWhen(false);
        String text = notice.text();
        if (text != null) b.setContentText(text).setStyle(new Notification.BigTextStyle().bigText(text));
        if (timeoutMs > 0) b.setTimeoutAfter(timeoutMs);
        if (notice.hasInput()) {
            b.addAction(codeAction(context, notice, sessionId));
            b.addAction(new Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_notify),
                    CopyPairNotif.N_PAIR_CANCEL, cancelIntent(context)).build());
        }
        if (qrWaiting) {
            // 按钮只是附加（OriginOS 默认把通知折叠、按钮藏起来；第 ② 层只靠点正文）
            b.addAction(new Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_notify),
                    CopyPairNotif.N_PAIR_QR_TOCODE, AdbQrPairReceiver.toCodeIntent(context, sessionId)).build());
            b.addAction(new Notification.Action.Builder(Icon.createWithResource(context, R.drawable.ic_notify),
                    CopyPairNotif.N_PAIR_CANCEL, AdbQrPairReceiver.cancelIntent(context, sessionId)).build());
        }
        if (notice.kind == AdbPairingNotice.Kind.N12_QR_FAILED || notice.kind == AdbPairingNotice.Kind.N12_QR_HIJACK) {
            b.setAutoCancel(true);
        }
        if (notice.kind == AdbPairingNotice.Kind.N6_WORKING || notice.kind == AdbPairingNotice.Kind.N7_PREPARING) {
            b.setProgress(0, 0, true);
        }
        if (notice.kind == AdbPairingNotice.Kind.N8_DONE || notice.kind == AdbPairingNotice.Kind.N9_PROBLEM) b.setAutoCancel(true);
        if (alert && notice.alerts()) {
            // 每次发都要振动、弹出，包括没人填时的再次提醒和填错后的提示
            b.setOnlyAlertOnce(false);
        } else {
            // 不响不弹：单独分组、只让组摘要出声（高优先级频道上也是，minSdk 29 没有 setSilent）
            b.setOnlyAlertOnce(true).setGroup(QUIET_GROUP).setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY);
        }
        return b.build();
    }

    /** 最近一次发出的那条；没发过为 null。 */
    static Notification buildCurrent(Context context) {
        return current;
    }

    public static void cancel(Context context) {
        current = null;
        context.getSystemService(NotificationManager.class).cancel(ID);
    }

    private static Notification.Action codeAction(Context context, AdbPairingNotice notice, int sessionId) {
        RemoteInput input = new RemoteInput.Builder(KEY_CODE)
                .setLabel(CopyPairNotif.N_PAIR_INPUT)
                .setAllowFreeFormInput(true)
                .build();
        Intent target = new Intent(context, AdbPairingCodeReceiver.class).setAction(ACTION_CODE)
                .putExtra(EXTRA_SESSION, sessionId);
        if (notice.port != null) target.putExtra(EXTRA_PORT, notice.port.intValue());
        // RemoteInput 要往 Intent 里填结果，必须是可变的（Android 12 起要明确写 FLAG_MUTABLE；之前默认就是可变）。
        // 显式 Intent 指向不导出的 receiver，别的 App 填不进来
        int mutable = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? PendingIntent.FLAG_MUTABLE : 0;
        PendingIntent reply = PendingIntent.getBroadcast(context, 1, target, mutable | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Action.Builder action = new Notification.Action.Builder(
                Icon.createWithResource(context, R.drawable.ic_notify), CopyPairNotif.N_PAIR_ACTION, reply)
                .addRemoteInput(input)
                .setAllowGeneratedReplies(false)
                .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY);
        // 锁着屏也能直接填，不先要求解锁
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) action.setAuthenticationRequired(false);
        return action.build();
    }

    private static PendingIntent cancelIntent(Context context) {
        Intent i = new Intent(context, AdbPairingCodeReceiver.class).setAction(ACTION_CANCEL);
        return PendingIntent.getBroadcast(context, 2, i, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** 点通知正文：打开镜投，带上 {@link #EXTRA_OPEN_PAIRING}（页面接着显示配对那一步）。 */
    private static PendingIntent openIntent(Context context) {
        return PendingIntent.getActivity(context, 0, openPairingIntent(context),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    /** 打开镜投首页并落到配对那一步的 Intent（二维码配好后自动回到镜投也用它）。 */
    static Intent openPairingIntent(Context context) {
        // 显式指向主界面（debug 构建里还有几个调试页也在桌面上，不能用 getLaunchIntentForPackage）
        Intent open = new Intent().setClassName(context, MAIN_ACTIVITY);
        open.putExtra(EXTRA_OPEN_PAIRING, true);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return open;
    }
}
