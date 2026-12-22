package com.jinyule.mirror.receiver;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;

/** {@link QrPairHub} 在真机上的依赖：elapsedRealtime、MirrorHub 的状态、拉起二维码页、单线程计时器、主线程。 */
final class QrPairEnv implements QrPairHub.Env {
    private static final String TAG = "QrPairEnv";
    /** 二维码页（DESIGN-qr-pairing §4.1）。清单里没注册（或被停用）时 {@link #uiAvailable} 为 false，电视不宣称能显示二维码。 */
    static final String ACTIVITY = QrPairActivity.class.getName();

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(new ThreadFactory() {
        @Override
        public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "镜投-二维码计时");
            t.setDaemon(true);
            return t;
        }
    });

    QrPairEnv(Context ctx) {
        app = ctx.getApplicationContext();
    }

    /** 二维码页在清单里注册了（能拉起）。 */
    static boolean uiAvailable(Context ctx) {
        try {
            Intent i = new Intent().setComponent(new ComponentName(ctx.getPackageName(), ACTIVITY));
            return ctx.getPackageManager().resolveActivity(i, 0) != null;
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Override
    public long nowMs() {
        return SystemClock.elapsedRealtime();
    }

    @Override
    public boolean takeoverPromptVisible() {
        return MirrorHub.takeoverPromptVisible();
    }

    @Override
    public boolean casting() {
        Session s = MirrorHub.current();
        return s != null && !s.isClosed();
    }

    @Override
    public String castingPhoneId() {
        Session s = MirrorHub.current();
        if (s == null || s.isClosed()) return null;
        String id = s.deviceId;
        return id == null ? "" : id;
    }

    /** NEW_TASK | SINGLE_TOP，默认 taskAffinity：落到接收端自己的任务里，叠在等待页或播放页上（§4.1）。二维码不经 Intent 传。 */
    @Override
    public boolean launchUi() {
        try {
            Intent i = new Intent().setComponent(new ComponentName(app.getPackageName(), ACTIVITY));
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
            app.startActivity(i);
            return true;
        } catch (RuntimeException e) {
            Log.w(TAG, "拉不起二维码页：" + e);
            return false;
        }
    }

    @Override
    public QrPairHub.Cancellable schedule(Runnable r, long delayMs) {
        final ScheduledFuture<?> f = timer.schedule(r, Math.max(0, delayMs), TimeUnit.MILLISECONDS);
        return new QrPairHub.Cancellable() {
            @Override
            public void cancel() {
                f.cancel(false);
            }
        };
    }

    @Override
    public void postUi(Runnable r) {
        main.post(r);
    }
}
