package com.local.mirror.sender;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;

import com.local.mirror.proto.Protocol;

/**
 * 前台服务（mediaProjection 类型）：持有投屏会话；通知随会话状态更新（A29），投屏中带切模式按钮（A30），
 * 异常结束时另留一条结果通知（A31），进行中的状态申请 Live Update 胶囊（A32）。
 * 界面通过静态方法查询状态（同进程，足够简单）。
 */
public class MirrorService extends Service implements MirrorSession.Callback {
    private static final String TAG = "镜投.服务";
    /** IMPL-SPEC §3.3：通知强调色（日间 amber），不 setColorized。 */
    private static final int NOTIFY_COLOR = 0xFFE9A93A;
    static final String ACTION_START = "com.local.mirror.sender.START";
    static final String ACTION_STOP = "com.local.mirror.sender.STOP";
    static final String ACTION_MODE = "com.local.mirror.sender.MODE";
    static final String ACTION_CANCEL_SWITCH = "com.local.mirror.sender.CANCEL_SWITCH";
    static final String ACTION_NOTIFICATION_DELETED = "com.local.mirror.sender.NOTIFICATION_DELETED";
    static final String EXTRA_HOST = "host";
    static final String EXTRA_PORT = "port";
    static final String EXTRA_NAME = "name";
    static final String EXTRA_MODE = "mode";
    static final String EXTRA_RESULT_CODE = "resultCode";
    static final String EXTRA_RESULT_DATA = "resultData";

    private static final String CHANNEL_ID = "mirror";
    private static final String RESULT_CHANNEL_ID = "mirror_result";
    private static final int NOTIFICATION_ID = 1;
    private static final int RESULT_NOTIFICATION_ID = 2;
    /**
     * A32：Notification.EXTRA_REQUEST_PROMOTED_ONGOING（36.1 API，等价于 Builder#setRequestPromotedOngoing(true)）。
     * compileSdk 36 里没有这个常量，用字面量（BEHAVIOR-SPEC A32，不升 compileSdk）。
     */
    static final String EXTRA_REQUEST_PROMOTED_ONGOING = "android.requestPromotedOngoing";
    /** 通知最快每秒刷新一次（状态变化时立即）。 */
    private static final long TICK_MS = 1000;

    private static volatile MirrorSession session;
    private static volatile EndReason lastEnd;
    /** 结果卡已被用户关掉（或下一次开始了）。 */
    private static volatile boolean lastEndDismissed = true;

    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean updatePosted;
    private long lastUpdateMs;
    private SessionStatus.Phase lastPhase;
    private boolean lastSwitching;
    /** A32：用户在通知栏把胶囊划掉后，本次会话内不再申请提升。 */
    private boolean promotionDismissed;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            updateNotification(false);
        }
    };

    /** 当前会话，没有时返回 null。 */
    static MirrorSession session() {
        return session;
    }

    /** 上一次会话的结束原因（结构化，§4），没有时为 null。 */
    static EndReason lastEnd() {
        return lastEnd;
    }

    static boolean lastEndDismissed() {
        return lastEndDismissed;
    }

    /** 用户关掉了结果卡（A25）。 */
    static void dismissLastEnd() {
        lastEndDismissed = true;
    }

    /** 录屏授权阶段的结果只在首页显示，此时还没有前台投屏服务。 */
    static void showStartResult(EndReason.Kind kind, Target target) {
        lastEnd = EndReason.of(kind, target, SystemClock.elapsedRealtime());
        lastEndDismissed = false;
    }

    static void start(Context ctx, Target target, String mode, int resultCode, Intent data) {
        Intent i = new Intent(ctx, MirrorService.class).setAction(ACTION_START)
                .putExtra(EXTRA_HOST, target.host).putExtra(EXTRA_PORT, target.port)
                .putExtra(EXTRA_NAME, target.nameIsAddress() ? null : target.name).putExtra(EXTRA_MODE, mode)
                .putExtra(EXTRA_RESULT_CODE, resultCode).putExtra(EXTRA_RESULT_DATA, data);
        ctx.startForegroundService(i);
    }

    static void stop(Context ctx) {
        MirrorSession s = session;
        if (s != null) s.stopByUser("界面停止");
    }

    static void setMode(String mode) {
        MirrorSession s = session;
        if (s != null) s.setMode(mode);
    }

    static void setFit(String fit) {
        MirrorSession s = session;
        if (s != null) s.setFit(fit);
    }

    static void setResolution(int res) {
        MirrorSession s = session;
        if (s != null) s.setResolution(res);
    }

    static void setAutoCrop(boolean on) {
        MirrorSession s = session;
        if (s != null) s.setAutoCrop(on);
    }

    /** A20：投屏中切换到另一台电视。 */
    static void switchTo(Target t) {
        MirrorSession s = session;
        if (s != null) s.switchTo(t);
    }

    static void cancelSwitch() {
        MirrorSession s = session;
        if (s != null) s.cancelSwitch();
    }

    /** A28 c：回到前台发现已授权录音时，本次会话中途接上声音。 */
    static void enableAudio() {
        MirrorSession s = session;
        if (s != null) s.enableAudio();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        FileLog.init(this);
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stop(this);
            if (session == null) stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_MODE.equals(action)) {
            // A30：通知里切模式，同时保存（和界面切换一致）
            String m = intent.getStringExtra(EXTRA_MODE);
            if (m != null && session != null) {
                DeviceHistory.saveMode(this, m);
                setMode(m);
            }
            // 检视 m12：会话刚结束时点了通知按钮，服务被重新拉起 → 不空挂着
            if (session == null) stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_CANCEL_SWITCH.equals(action)) {
            cancelSwitch();
            if (session == null) stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_NOTIFICATION_DELETED.equals(action)) {
            // A32：用户划掉了通知（胶囊），本次会话内不再申请提升
            promotionDismissed = true;
            if (session == null) stopSelf();
            return START_NOT_STICKY;
        }
        if (!ACTION_START.equals(action)) {
            if (session == null) stopSelf();
            return START_NOT_STICKY;
        }
        String host = intent.getStringExtra(EXTRA_HOST);
        int port = intent.getIntExtra(EXTRA_PORT, 27183);
        Target target = Target.of(intent.getStringExtra(EXTRA_NAME), host, port);
        String mode = intent.getStringExtra(EXTRA_MODE);
        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED);
        Intent data = resultData(intent);

        // 下一次开始投屏时撤掉上次的结果通知和结果卡（A31、A25）
        getSystemService(NotificationManager.class).cancel(RESULT_NOTIFICATION_ID);
        lastEndDismissed = true;
        promotionDismissed = false;
        lastPhase = null;

        // 必须先进入 mediaProjection 类型的前台状态，才能拿 MediaProjection
        SessionStatus placeholder = new SessionStatus(SessionStatus.Phase.CONNECTING, target, 0,
                RetryPolicy.FIRST_BUDGET_MS, null, null, mode, Protocol.FIT_CONTAIN, 1080, SessionStatus.Audio.ON, 0,
                false, null);
        startForeground(NOTIFICATION_ID, buildNotification(SessionUi.notification(placeholder)),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);

        MirrorSession old = session;
        if (old != null) old.stop(EndReason.localStop(old.target(), SystemClock.elapsedRealtime(), "开始了新的投屏"),
                Protocol.BYE_USER);

        MediaProjection projection = null;
        try {
            MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
            if (data != null && resultCode == Activity.RESULT_OK) projection = mpm.getMediaProjection(resultCode, data);
        } catch (Exception e) {
            Log.e(TAG, "获取 MediaProjection 失败", e);
        }
        if (projection == null) {
            lastEnd = EndReason.of(EndReason.Kind.NO_CAPTURE_GRANT, target, SystemClock.elapsedRealtime());
            lastEndDismissed = false;
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        lastEnd = null;
        MirrorSession s = MirrorSessionAndroid.create(this, ProjectionCaptureSources.create(this, projection), target,
                mode, this);
        session = s;
        s.start();
        return START_NOT_STICKY;
    }

    @SuppressWarnings("deprecation")
    private static Intent resultData(Intent intent) {
        if (Build.VERSION.SDK_INT >= 33) return intent.getParcelableExtra(EXTRA_RESULT_DATA, Intent.class);
        return intent.getParcelableExtra(EXTRA_RESULT_DATA);
    }

    // ---------------- MirrorSession.Callback ----------------

    @Override
    public void onStateChanged(MirrorSession s) {
        main.post(() -> {
            if (session != s) return;
            updateNotification(true);
        });
    }

    @Override
    public void onSessionEnded(MirrorSession s, EndReason reason) {
        main.post(() -> {
            lastEnd = reason;
            lastEndDismissed = reason.byLocalUser();
            if (session != s) return;
            session = null;
            main.removeCallbacks(ticker);
            stopForeground(STOP_FOREGROUND_REMOVE);
            postResultNotification(reason);
            stopSelf();
        });
    }

    @Override
    public void onDestroy() {
        main.removeCallbacks(ticker);
        MirrorSession s = session;
        if (s != null) {
            s.stop(EndReason.of(EndReason.Kind.SERVICE_DESTROYED, s.target(), SystemClock.elapsedRealtime()), Protocol.BYE_USER);
        }
        super.onDestroy();
    }

    // ---------------- 通知 ----------------

    /** 状态变化立即刷新（最快每秒一次），等待类状态每秒走字。 */
    private void updateNotification(boolean stateChanged) {
        MirrorSession s = session;
        if (s == null) return;
        SessionStatus st = s.status();
        if (!st.running()) return;
        long now = SystemClock.elapsedRealtime();
        boolean phaseChanged = st.phase != lastPhase || (st.switching != null) != lastSwitching;
        if (stateChanged && !phaseChanged && now - lastUpdateMs < TICK_MS) {
            // 同一状态里的小变化：合并到下一次刷新
            if (!updatePosted) {
                updatePosted = true;
                main.postDelayed(() -> {
                    updatePosted = false;
                    updateNotification(false);
                }, TICK_MS - (now - lastUpdateMs));
            }
            return;
        }
        lastPhase = st.phase;
        lastSwitching = st.switching != null;
        lastUpdateMs = now;
        SessionUi.Notif n = SessionUi.notification(st);
        getSystemService(NotificationManager.class).notify(NOTIFICATION_ID, buildNotification(n));
        main.removeCallbacks(ticker);
        if (n.ticking) main.postDelayed(ticker, TICK_MS);
    }

    private void ensureChannels(NotificationManager nm) {
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(new NotificationChannel(CHANNEL_ID, Copy.N_CHANNEL_STATUS, NotificationManager.IMPORTANCE_LOW));
        }
        if (nm.getNotificationChannel(RESULT_CHANNEL_ID) == null) {
            nm.createNotificationChannel(new NotificationChannel(RESULT_CHANNEL_ID, Copy.N_CHANNEL_RESULT,
                    NotificationManager.IMPORTANCE_LOW));
        }
    }

    private PendingIntent openAppIntent() {
        return PendingIntent.getActivity(this, 2, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
    }

    private PendingIntent serviceIntent(int requestCode, String action, String mode) {
        Intent i = new Intent(this, MirrorService.class).setAction(action);
        if (mode != null) i.putExtra(EXTRA_MODE, mode);
        return PendingIntent.getService(this, requestCode, i,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }

    private Notification buildNotification(SessionUi.Notif n) {
        NotificationManager nm = getSystemService(NotificationManager.class);
        ensureChannels(nm);
        String firstLine = n.text;
        int nl = firstLine.indexOf('\n');
        if (nl >= 0) firstLine = firstLine.substring(0, nl);
        Notification.Builder b = new Notification.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notify)
                .setColor(NOTIFY_COLOR)
                .setContentTitle(n.title)
                .setContentText(firstLine)
                .setStyle(new Notification.BigTextStyle().bigText(n.text))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openAppIntent())
                .setDeleteIntent(serviceIntent(5, ACTION_NOTIFICATION_DELETED, null));
        if (n.progressMax > 0) b.setProgress(n.progressMax, n.progress, n.progressIndeterminate);
        if (n.chronometerSinceWallMs > 0) {
            b.setWhen(n.chronometerSinceWallMs).setShowWhen(true).setUsesChronometer(true);
        } else {
            b.setShowWhen(false);
        }
        for (SessionUi.NotifAction a : n.actions) {
            PendingIntent pi;
            switch (a) {
                case MODE:
                    pi = serviceIntent(3, ACTION_MODE, n.modeTarget);
                    break;
                case CANCEL_SWITCH:
                    pi = serviceIntent(4, ACTION_CANCEL_SWITCH, null);
                    break;
                default:
                    pi = serviceIntent(1, ACTION_STOP, null);
                    break;
            }
            b.addAction(new Notification.Action.Builder(null, SessionUi.actionLabel(a, n.modeTarget), pi).build());
        }
        if (Build.VERSION.SDK_INT >= 36) {
            // A32：申请 Live Update 胶囊。不支持 / 用户关掉 / OEM 不认时系统自动当普通通知显示，代码不分支
            if (!promotionDismissed) b.getExtras().putBoolean(EXTRA_REQUEST_PROMOTED_ONGOING, true);
            if (n.shortCritical != null) b.setShortCriticalText(n.shortCritical);
        }
        return b.build();
    }

    /** A31：异常结束时另发一条普通通知（单独渠道、可划掉、点开回首页、不自动开始）。 */
    private void postResultNotification(EndReason reason) {
        String[] tb = SessionUi.resultNotification(reason);
        if (tb == null) return;
        String text = tb[1];
        NotificationManager nm = getSystemService(NotificationManager.class);
        ensureChannels(nm);
        Notification n = new Notification.Builder(this, RESULT_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_notify)
                .setColor(NOTIFY_COLOR)
                .setContentTitle(tb[0])
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .setContentIntent(openAppIntent())
                .build();
        nm.notify(RESULT_NOTIFICATION_ID, n);
    }
}
