package com.jinyule.mirror.sender;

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

import com.jinyule.mirror.proto.Protocol;

/**
 * 前台服务（整屏 mediaProjection，独立屏 connectedDevice）：持有投屏会话；通知随会话状态更新（A29），投屏中带切模式按钮（A30），
 * 异常结束时另留一条结果通知（A31）；通知是普通前台通知，不申请状态栏提升（A32 用户决定去掉）。
 * 界面通过静态方法查询状态（同进程，足够简单）。
 */
public class MirrorService extends Service implements MirrorSession.Callback {
    private static final String TAG = "镜投.服务";
    /** IMPL-SPEC §3.3：通知强调色（日间 amber），不 setColorized。 */
    static final int NOTIFY_COLOR = 0xFFE9A93A;
    static final String ACTION_START = "com.jinyule.mirror.sender.START";
    static final String ACTION_STOP = "com.jinyule.mirror.sender.STOP";
    static final String ACTION_VD_MEDIA = "com.jinyule.mirror.sender.VD_MEDIA";
    static final String ACTION_VD_TEST_NOTIFICATION = "com.jinyule.mirror.sender.VD_TEST_NOTIFICATION";
    private static final String EXTRA_APP = "castApp";
    private static final String EXTRA_APP_LABEL = "castAppLabel";
    private static final String EXTRA_VD_AUDIO = "castAppAudio";
    private static final int VD_TEST_NOTIFICATION_ID = 23;
    static final String ACTION_MODE = "com.jinyule.mirror.sender.MODE";
    static final String ACTION_CANCEL_SWITCH = "com.jinyule.mirror.sender.CANCEL_SWITCH";
    /** 电视在这部手机上改了名，通知重画一次。 */
    static final String ACTION_NAME_CHANGED = "com.jinyule.mirror.sender.NAME_CHANGED";
    /** 第 53 节「网络有点慢」通知的两个按钮。 */
    static final String ACTION_TIP_USE = "com.jinyule.mirror.sender.TIP_USE";
    static final String ACTION_TIP_NO = "com.jinyule.mirror.sender.TIP_NO";
    /** 答的是哪条「网络有点慢」（{@link CastTips.Kind} 的名字）。 */
    static final String EXTRA_TIP = "tip";
    static final String EXTRA_HOST = "host";
    static final String EXTRA_PORT = "port";
    static final String EXTRA_NAME = "name";
    static final String EXTRA_TV_ID = "tvId";
    static final String EXTRA_MODE = "mode";
    static final String EXTRA_RESULT_CODE = "resultCode";
    static final String EXTRA_RESULT_DATA = "resultData";

    private static final String CHANNEL_ID = "mirror";
    private static final String RESULT_CHANNEL_ID = "mirror_result";
    private static final int NOTIFICATION_ID = 1;
    private static final int RESULT_NOTIFICATION_ID = 2;
    /** 通知最快每秒刷新一次（状态变化时立即）。 */
    private static final long TICK_MS = 1000;

    private static volatile MirrorSession session;
    private static volatile EndReason lastEnd;
    /** 结果卡已被用户关掉（或下一次开始了）。 */
    private static volatile boolean lastEndDismissed = true;

    /** 已经叫服务开始投、会话还没建起来的那台，和叫的时刻（elapsedRealtime）。 */
    private static volatile Target starting;
    private static volatile long startingAtMs;
    /** 系统没把服务拉起来时，不能一直算「正在开始」。 */
    private static final long STARTING_MAX_MS = 10_000;

    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean updatePosted;
    private Intent queuedStart;
    private final TipNotifier tips = new TipNotifier(this);
    private long lastUpdateMs;
    private SessionStatus.Phase lastPhase;
    private boolean lastSwitching;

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

    /** 正在开始投、{@link #session} 里还看不到的电视；没有为 null。 */
    static Target starting() {
        Target t = starting;
        return t == null || SystemClock.elapsedRealtime() - startingAtMs > STARTING_MAX_MS ? null : t;
    }

    private static void starting(Target t) {
        startingAtMs = SystemClock.elapsedRealtime();
        starting = t;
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
                .putExtra(EXTRA_TV_ID, target.tvId)
                .putExtra(EXTRA_RESULT_CODE, resultCode).putExtra(EXTRA_RESULT_DATA, data);
        starting(target);
        ctx.startForegroundService(i);
    }

    static void startVd(Context ctx, Target target, String mode, VdUi.App app) {
        startVd(ctx, target, mode, app, true);
    }

    static void startVd(Context ctx, Target target, String mode, VdUi.App app, boolean audio) {
        Intent i = new Intent(ctx, MirrorService.class).setAction(ACTION_START)
                .putExtra(EXTRA_HOST, target.host).putExtra(EXTRA_PORT, target.port)
                .putExtra(EXTRA_NAME, target.nameIsAddress() ? null : target.name).putExtra(EXTRA_MODE, mode)
                .putExtra(EXTRA_TV_ID, target.tvId)
                .putExtra(EXTRA_APP, app.pkg).putExtra(EXTRA_APP_LABEL, app.label).putExtra(EXTRA_VD_AUDIO, audio);
        starting(target);
        ctx.startForegroundService(i);
    }

    static void testVdNotification(Context context, boolean show) {
        Intent intent = new Intent(context, MirrorService.class).setAction(ACTION_VD_TEST_NOTIFICATION)
                .putExtra("show", show);
        context.startService(intent);
    }

    static void stop(Context ctx) {
        MirrorSession s = session;
        if (s != null) s.stopByUser("界面停止");
    }

    /** 用户给电视改了名：正在投时通知马上换成新名字。 */
    static void nameChanged(Context ctx) {
        if (session != null) ctx.startService(new Intent(ctx, MirrorService.class).setAction(ACTION_NAME_CHANGED));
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
        TvNames.load(this);
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            stop(this);
            if (session == null) stopSelf();
            return START_NOT_STICKY;
        }
        if (BuildConfig.DEBUG && ACTION_VD_TEST_NOTIFICATION.equals(action)
                && TestExtras.enabled(getApplicationInfo().flags)) {
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (intent.getBooleanExtra("show", false)) {
                TestExtras.VdCase sample = TestExtras.VdCase.V22;
                nm.notify(VD_TEST_NOTIFICATION_ID, buildNotification(SessionUi.notification(sample.status(), sample.live()), true));
            } else {
                nm.cancel(VD_TEST_NOTIFICATION_ID);
            }
            if (session == null) stopSelf(startId);
            return START_NOT_STICKY;
        }
        if (ACTION_VD_MEDIA.equals(action)) {
            MirrorSession s = session;
            VdCaptureSources vd = VdCaptureSources.of(s);
            // 从通知上按的，镜投页面多半没开着：没发出去时用系统轻提示说
            if (vd != null) {
                vd.key(android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, text -> main.post(
                        () -> android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_LONG).show()));
            }
            if (s == null) stopSelf();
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
        if (ACTION_NAME_CHANGED.equals(action)) {
            if (session == null) stopSelf();
            else updateNotification(true);
            return START_NOT_STICKY;
        }
        if (ACTION_CANCEL_SWITCH.equals(action)) {
            cancelSwitch();
            if (session == null) stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_TIP_USE.equals(action) || ACTION_TIP_NO.equals(action)) {
            MirrorSession s = session;
            boolean use = ACTION_TIP_USE.equals(action);
            CastTips.Kind kind = CastTips.Kind.SLOW_QUALITY.name().equals(intent.getStringExtra(EXTRA_TIP))
                    ? CastTips.Kind.SLOW_QUALITY : CastTips.Kind.SLOW_720;
            if (s == null) {
                tips.clear();
                stopSelf();
            } else {
                boolean fits = s.slowTipFits(kind);
                s.answerSlowTip(kind, use);
                if (use && fits) tips.done(kind);
                else tips.clear();
            }
            return START_NOT_STICKY;
        }
        if (!ACTION_START.equals(action)) {
            if (session == null) stopSelf();
            return START_NOT_STICKY;
        }
        MirrorSession old = session;
        if (old != null && (old.vd() != null || intent.hasExtra(EXTRA_APP))) {
            // UserService tag 是进程内共享的。等旧会话完整收尾再绑定同名服务。
            queuedStart = intent;
            old.stop(EndReason.localStop(old.target(), SystemClock.elapsedRealtime(), "开始了新的投屏"),
                    Protocol.BYE_USER);
            return START_NOT_STICKY;
        }
        return startSession(intent);
    }

    private int startSession(Intent intent) {
        try {
            return buildSession(intent);
        } finally {
            starting = null;
        }
    }

    private int buildSession(Intent intent) {
        String host = intent.getStringExtra(EXTRA_HOST);
        int port = intent.getIntExtra(EXTRA_PORT, 27183);
        Target target = Target.of(intent.getStringExtra(EXTRA_NAME), host, port)
                .withId(intent.getStringExtra(EXTRA_TV_ID));
        String mode = intent.getStringExtra(EXTRA_MODE);
        int resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED);
        Intent data = resultData(intent);
        String app = intent.getStringExtra(EXTRA_APP);
        boolean virtual = app != null && VdUi.supported(Build.VERSION.SDK_INT);

        // 下一次开始投屏时撤掉上次的结果通知和结果卡（A31、A25）
        getSystemService(NotificationManager.class).cancel(RESULT_NOTIFICATION_ID);
        tips.clear();
        lastEndDismissed = true;
        lastPhase = null;

        // 整屏须先进入 mediaProjection 类型的前台状态。独立屏只连电视，不使用 MediaProjection。
        SessionStatus placeholder = new SessionStatus(SessionStatus.Phase.CONNECTING, target, 0,
                RetryPolicy.FIRST_BUDGET_MS, null, null, mode, Protocol.FIT_CONTAIN, 1080, SessionStatus.Audio.ON, 0,
                false, null);
        startForeground(NOTIFICATION_ID, buildNotification(SessionUi.notification(placeholder)),
                virtual ? ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                        : ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION);

        MirrorSession old = session;
        if (old != null) old.stop(EndReason.localStop(old.target(), SystemClock.elapsedRealtime(), "开始了新的投屏"),
                Protocol.BYE_USER);

        if (virtual) {
            lastEnd = null;
            VdCaptureSources source = new VdCaptureSources(this, app, intent.getStringExtra(EXTRA_APP_LABEL),
                    intent.getBooleanExtra(EXTRA_VD_AUDIO, true));
            MirrorSession next = MirrorSessionAndroid.create(this, source, target, mode, this);
            session = next;
            next.start();
            return START_NOT_STICKY;
        }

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
            tips.sync(s.tip());
            updateNotification(true);
        });
    }

    @Override
    public void onSessionEnded(MirrorSession s, EndReason reason) {
        main.post(() -> {
            if (session != s) return;
            session = null;
            tips.clear();
            Intent next = queuedStart;
            queuedStart = null;
            if (next != null) {
                startSession(next);
                return;
            }
            lastEnd = reason;
            lastEndDismissed = reason.byLocalUser();
            main.removeCallbacks(ticker);
            stopForeground(STOP_FOREGROUND_REMOVE);
            postResultNotification(reason);
            stopSelf();
        });
    }

    @Override
    public void onDestroy() {
        main.removeCallbacks(ticker);
        tips.clear();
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
        SessionUi.Notif n = SessionUi.notification(st, s.vd() == null ? null : s.vd().snapshot());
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

    private Notification buildNotification(SessionUi.Notif n) { return buildNotification(n, false); }

    private Notification buildNotification(SessionUi.Notif n, boolean fixture) {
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
                .setContentIntent(openAppIntent());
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
                case VD_PAUSE:
                case VD_PLAY:
                case VD_TOGGLE:
                    pi = serviceIntent(6, ACTION_VD_MEDIA, null);
                    break;
                case CANCEL_SWITCH:
                    pi = serviceIntent(4, ACTION_CANCEL_SWITCH, null);
                    break;
                default:
                    pi = serviceIntent(1, ACTION_STOP, null);
                    break;
            }
            b.addAction(new Notification.Action.Builder(null, SessionUi.actionLabel(a, n.modeTarget),
                    fixture ? openAppIntent() : pi).build());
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
