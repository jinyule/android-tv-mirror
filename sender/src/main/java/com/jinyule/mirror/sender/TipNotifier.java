package com.jinyule.mirror.sender;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;

/**
 * 投屏提醒的通知（BEHAVIOR-SPEC 第 53 节），只在主线程用。单独一个频道：重要程度高（系统允许时从顶部弹出），不响、不振动。
 * 按钮走 {@link MirrorService}（投屏时它一直是前台服务），手机锁屏、镜投在后台时也能用。
 * 没有通知权限时系统直接丢掉，只剩投屏页的卡片。
 */
final class TipNotifier {
    static final String CHANNEL_ID = "mirror_tips";
    static final int ID = 3;
    private static final long DONE_MS = 8_000;

    private final Context context;
    private CastTips.Show seen = CastTips.NOTHING;
    private boolean posted;

    TipNotifier(Context context) {
        this.context = context;
    }

    /** 跟上会话此刻的提示：新弹的发一次，不再显示的撤掉。 */
    void sync(CastTips.Show show) {
        if (show == seen) return;
        seen = show;
        if (show.popup) {
            // 先撤再发：换成另一条时才会重新弹出来
            if (posted) manager().cancel(ID);
            post(build(show.kind));
            posted = true;
        } else if (posted) {
            clear();
        }
    }

    /** 从通知里点了「改用……」：原地换成一条说明，几秒后自己消失。 */
    void done(CastTips.Kind kind) {
        posted = false;
        boolean q = kind == CastTips.Kind.SLOW_QUALITY;
        post(base(q ? CopyTips.DONE_QUALITY_TITLE : CopyTips.DONE_720_TITLE,
                q ? CopyTips.DONE_QUALITY_BODY : CopyTips.DONE_720_BODY).setOnlyAlertOnce(true).setTimeoutAfter(DONE_MS).build());
    }

    void clear() {
        posted = false;
        manager().cancel(ID);
    }

    private void post(Notification n) {
        try {
            manager().notify(ID, n);
        } catch (RuntimeException e) {
            Log.w("镜投.服务", "投屏提醒没发出去", e);
        }
    }

    private Notification build(CastTips.Kind kind) {
        if (kind == CastTips.Kind.BLACK) return base(CopyTips.BLACK_TITLE, CopyTips.BLACK_BODY).build();
        boolean q = kind == CastTips.Kind.SLOW_QUALITY;
        return base(CopyTips.SLOW_TITLE, q ? CopyTips.SLOW_QUALITY_BODY : CopyTips.SLOW_720_BODY)
                .addAction(new Notification.Action.Builder(null, q ? CopyTips.SLOW_QUALITY_USE : CopyTips.SLOW_720_USE,
                        action(q ? 7 : 9, MirrorService.ACTION_TIP_USE, kind)).build())
                .addAction(new Notification.Action.Builder(null, CopyTips.SLOW_NO,
                        action(q ? 8 : 10, MirrorService.ACTION_TIP_NO, kind)).build())
                .build();
    }

    private Notification.Builder base(String title, String text) {
        NotificationManager nm = manager();
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, CopyTips.CHANNEL,
                    NotificationManager.IMPORTANCE_HIGH);
            ch.setDescription(CopyTips.CHANNEL_DESC);
            ch.setSound(null, null);
            ch.enableVibration(false);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        return new Notification.Builder(context, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notify)
                .setColor(MirrorService.NOTIFY_COLOR)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                // 没有隐私内容，锁屏上也完整显示，按钮才点得到
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setAutoCancel(true)
                .setContentIntent(PendingIntent.getActivity(context, 2, new Intent(context, MainActivity.class),
                        PendingIntent.FLAG_IMMUTABLE));
    }

    private PendingIntent action(int requestCode, String action, CastTips.Kind kind) {
        return PendingIntent.getService(context, requestCode, new Intent(context, MirrorService.class).setAction(action)
                        .putExtra(MirrorService.EXTRA_TIP, kind.name()),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private NotificationManager manager() {
        return context.getSystemService(NotificationManager.class);
    }
}
