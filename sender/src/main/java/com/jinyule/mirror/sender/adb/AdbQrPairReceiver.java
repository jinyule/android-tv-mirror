package com.jinyule.mirror.sender.adb;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;

import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 二维码配对通知 N11 的落点（DESIGN-qr-pairing §3.5）：点正文 = 「我已扫码」（{@link #ACTION_KICK}）、
 * 「改用配对码」（{@link #ACTION_TOCODE}）、「不配了」（{@link #ACTION_CANCEL}）。不导出，只收自己的
 * PendingIntent（显式、FLAG_IMMUTABLE，Intent 里没有任何秘密）。
 *
 * <p>复检 m5：三个动作都带着发通知时的会话号（{@link AdbPairingNotifier#EXTRA_SESSION}，不是秘密），每个会话一套
 * PendingIntent（Intent 的 identifier 带会话号）。旧通知的动作落到新会话上时（广播排队期间又开了一次二维码），
 * 协调者在锁里核对会话号，对不上就不动。
 *
 * <p>为什么 goAsync：OriginOS 的 fast_freezer 会冻结后台的镜投；广播让系统解冻进程，但广播一结束又可能马上冻住。
 * 所以「我已扫码」挂着广播做完：按服务名找（≤ 5 秒）→ 配对（≤ 2 秒）→ 发 hide paired，整个最多 {@link #HOLD_MS}；
 * 找不到就把 N11 换成 retry，不结束会话。配好后由引擎准备助手，广播在剩余时限内等结果。
 */
public final class AdbQrPairReceiver extends BroadcastReceiver {
    private static final String TAG = "镜投.二维码";
    public static final String ACTION_KICK = "com.jinyule.mirror.sender.adb.QR_KICK";
    public static final String ACTION_TOCODE = "com.jinyule.mirror.sender.adb.QR_TOCODE";
    public static final String ACTION_CANCEL = "com.jinyule.mirror.sender.adb.QR_CANCEL";
    /** 同 {@link AdbPairingCodeReceiver#HOLD_MS}：前台广播 10 秒不结束算无响应，留 2 秒余量。 */
    static final long HOLD_MS = 8_000L;

    @Override
    public void onReceive(Context context, Intent intent) {
        long t0 = SystemClock.elapsedRealtime();
        PendingResult pending = goAsync();
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        Thread t = new Thread(() -> {
            String how = null;
            try {
                how = handle(app, intent, t0);
            } catch (RuntimeException e) {
                how = "出错：" + e;
                AdbLog.w(TAG, "处理二维码通知的广播出错", e);
            } finally {
                pending.finish();
            }
            if (how != null) {
                AdbLog.i(TAG, "二维码通知广播挂了 " + AdbPairingCoordinator.sec(SystemClock.elapsedRealtime() - t0) + " 秒后结束：" + how);
            }
        }, "镜投-二维码广播");
        t.setDaemon(true);
        t.start();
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
        // 同填码广播（集成复检 F5）：整个广播一个绝对截止时间，配对本身也按它；到点还没配完就撤掉这份工作
        AdbPairingDeadline deadline = new AdbPairingDeadline(t0 + HOLD_MS);
        Future<Boolean> job = c.kickQr(session, deadline);
        if (job == null) return "不在等扫码，或没找到自己的服务";
        try {
            Boolean ok = job.get(Math.max(0, deadline.left()), TimeUnit.MILLISECONDS);
            if (Boolean.TRUE.equals(ok)) return "配对成功，助手 " + c.awaitQrHelper(job, deadline.left());
            return "配对没成功";
        } catch (TimeoutException e) {
            c.abandon(job, deadline);
            return "等满 " + HOLD_MS / 1000 + " 秒还没配完，撤掉这次配对";
        } catch (CancellationException e) {
            return "配对被停止";
        } catch (ExecutionException e) {
            return "配对出错：" + e.getCause();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "等待被打断";
        }
    }

    static PendingIntent kickIntent(Context context, int session) {
        return broadcast(context, ACTION_KICK, 3, session);
    }

    static PendingIntent toCodeIntent(Context context, int session) {
        return broadcast(context, ACTION_TOCODE, 4, session);
    }

    static PendingIntent cancelIntent(Context context, int session) {
        return broadcast(context, ACTION_CANCEL, 5, session);
    }

    static Intent intent(Context context, String action, int session) {
        return new Intent(context, AdbQrPairReceiver.class).setAction(action)
                // identifier 参与 PendingIntent 的比较：每个会话一套，新会话不会改写旧通知上那套的会话号
                .setIdentifier("qr-" + session)
                .putExtra(AdbPairingNotifier.EXTRA_SESSION, session);
    }

    private static PendingIntent broadcast(Context context, String action, int requestCode, int session) {
        return PendingIntent.getBroadcast(context, requestCode, intent(context, action, session),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
    }
}
