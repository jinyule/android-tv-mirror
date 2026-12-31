package com.jinyule.mirror.sender.adb;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

import java.util.concurrent.Future;

/** N11 使用显式不可变广播，identifier 区分会话，协调者在锁内复查。Intent 不含密码。 */
public final class AdbQrPairReceiver extends BroadcastReceiver {
    private static final String TAG = "镜投.二维码";
    public static final String ACTION_KICK = "com.jinyule.mirror.sender.adb.QR_KICK";
    public static final String ACTION_TOCODE = "com.jinyule.mirror.sender.adb.QR_TOCODE";
    public static final String ACTION_CANCEL = "com.jinyule.mirror.sender.adb.QR_CANCEL";
    /** 同 {@link AdbPairingCodeReceiver#HOLD_MS}：前台广播 10 秒不结束算无响应，留 2 秒余量。 */
    static final long HOLD_MS = AdbPairingCodeReceiver.HOLD_MS;

    @Override public void onReceive(Context context, Intent intent) {
        long t0 = SystemClock.elapsedRealtime();
        AdbPairingCodeReceiver.dispatch(context, intent, t0, goAsync(), true);
    }

    /** 后台线程上处理；返回记日志用的结局。 */
    static String handle(Context app, Intent intent, long t0) {
        String action = intent == null ? null : intent.getAction();
        int session = intent == null ? -1 : intent.getIntExtra(AdbPairingNotifier.EXTRA_SESSION, -1);
        if (session < 0) {
            AdbLog.i(TAG, "二维码通知的广播没带会话号，不处理");
            return null;
        }
        AdbPairingCoordinator c = AdbPairingCoordinator.install(app);
        if (ACTION_CANCEL.equals(action)) {
            AdbLog.i(TAG, "通知上点了「不配了」（会话 " + session + "）");
            c.endQr(session);
            return null;
        }
        if (ACTION_TOCODE.equals(action)) {
            AdbLog.i(TAG, "通知上点了「改用配对码」（会话 " + session + "）");
            c.switchToCode(session);
            return null;
        }
        if (!ACTION_KICK.equals(action)) return null;
        AdbLog.i(TAG, "通知上点了「扫完二维码后点这里」（会话 " + session + "）");
        // 配对沿用广播的绝对截止时间，超时撤掉对应任务。
        AdbPairingDeadline deadline = new AdbPairingDeadline(t0 + HOLD_MS);
        Future<Boolean> job = c.kickQr(session, deadline);
        return job == null ? "不在等扫码，或没找到自己的服务" : AdbPairingCodeReceiver.await(c, job, deadline, true);
    }

    static PendingIntent kickIntent(Context c, int session) { return broadcast(c, ACTION_KICK, 3, session); }
    static PendingIntent toCodeIntent(Context c, int session) { return broadcast(c, ACTION_TOCODE, 4, session); }
    static PendingIntent cancelIntent(Context c, int session) { return broadcast(c, ACTION_CANCEL, 5, session); }

    static Intent intent(Context context, String action, int session) {
        return new Intent(context, AdbQrPairReceiver.class).setAction(action)
                .setIdentifier("qr-" + session)
                .putExtra(AdbPairingNotifier.EXTRA_SESSION, session);
    }

    private static PendingIntent broadcast(Context context, String action, int requestCode, int session) {
        return PendingIntent.getBroadcast(context, requestCode, intent(context, action, session),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }
}
