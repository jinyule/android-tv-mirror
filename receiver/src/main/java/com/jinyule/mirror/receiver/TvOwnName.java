package com.jinyule.mirror.receiver;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;

/**
 * 用户在电视设置里起的名字（BEHAVIOR-SPEC 第 66 节）：什么时候去读，读到的放在哪。跟着 {@link MirrorService} 开始和停止。
 *
 * <p>读在自己的线程上，一直没回答也只占住这一个线程，不会再问第二次。没读到时 {@link #get} 是 null，
 * {@link DeviceInfo#deviceName} 照原来的办法取名；等待页、搜索应答、连接应答每次都现取，不用另外通知。
 */
final class TvOwnName {
    private static final String TAG = "TvOwnName";

    /** 真的去读，会等；没读到返回 null 或抛异常。 */
    interface Source {
        String read() throws Exception;
    }

    interface Scheduler {
        void postDelayed(Runnable r, long ms);

        void cancel(Runnable r);

        long nowMs();
    }

    /** 收到「改名了」等这么久再读：短时间来好几条只读一次。 */
    static final long MERGE_MS = 500;
    /** 两次读至少隔这么久：广播谁都能发，一直发也不会一直问。 */
    static final long MIN_GAP_MS = 2_000;
    /** 没读到就隔这么久再试，一共约 4 分钟：刚开机时电视的系统服务可能还没准备好。 */
    static final long[] RETRY_MS = {3_000, 10_000, 30_000, 60_000, 120_000};

    /** 一个进程只有一份，服务重建时接着用上次读到的。 */
    private static volatile String name;

    private final Source source;
    private final Scheduler scheduler;
    private boolean pending;
    /** 等着的这一次是没读到之后的重试。 */
    private boolean retrying;
    private boolean stopped;
    private int failures;
    private long lastReadMs = Long.MIN_VALUE / 2;

    private Runnable onStop;

    private final Runnable task = new Runnable() {
        @Override
        public void run() {
            readNow();
        }
    };

    TvOwnName(Source source, Scheduler scheduler) {
        this.source = source;
        this.scheduler = scheduler;
    }

    /** 电视回答的名字，没清理过；没读到过是 null。 */
    static String get() {
        return name;
    }

    static void setForTest(String n) {
        name = n;
    }

    /** 这台电视没有这个服务时返回 null，什么都不做。 */
    static TvOwnName start(final Context ctx) {
        if (!SkyTvName.available(ctx)) return null;
        final HandlerThread thread = new HandlerThread("镜投-读电视名");
        thread.setDaemon(true);
        thread.start();
        final Handler h = new Handler(thread.getLooper());
        final TvOwnName n = new TvOwnName(new Source() {
            @Override
            public String read() throws Exception {
                return SkyTvName.read(ctx);
            }
        }, new Scheduler() {
            @Override
            public void postDelayed(Runnable r, long ms) {
                h.postDelayed(r, ms);
            }

            @Override
            public void cancel(Runnable r) {
                h.removeCallbacks(r);
            }

            @Override
            public long nowMs() {
                return SystemClock.elapsedRealtime();
            }
        });
        final BroadcastReceiver changed = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (SkyTvName.isNameChanged(i)) n.onChanged();
            }
        };
        SkyTvName.register(ctx, changed);
        n.onStop = new Runnable() {
            @Override
            public void run() {
                ctx.unregisterReceiver(changed);
                thread.quit();
            }
        };
        n.request(0, false);
        return n;
    }

    void stop() {
        synchronized (this) {
            if (stopped) return;
            stopped = true;
            scheduler.cancel(task);
        }
        if (onStop != null) onStop.run();
    }

    /** 电视说名字变了。 */
    synchronized void onChanged() {
        failures = 0;
        if (pending && retrying) {
            // 不用等到重试那么久
            scheduler.cancel(task);
            pending = false;
        }
        request(MERGE_MS, false);
    }

    synchronized void request(long delayMs, boolean retry) {
        if (stopped || pending) return;
        pending = true;
        retrying = retry;
        scheduler.postDelayed(task, Math.max(delayMs, lastReadMs + MIN_GAP_MS - scheduler.nowMs()));
    }

    private void readNow() {
        synchronized (this) {
            if (stopped) return;
            // 先清掉再读：读的时候又改名，会再读一次
            pending = false;
            lastReadMs = scheduler.nowMs();
        }
        String got = null;
        try {
            got = source.read();
        } catch (Exception e) {
            Log.w(TAG, "读电视名出错：" + e.getClass().getSimpleName());
        }
        synchronized (this) {
            if (stopped) return;
            if (got != null) {
                failures = 0;
                // 名字是用户自己写的，不进日志
                if (!got.equals(name)) Log.i(TAG, "读到电视名，" + got.length() + " 个字");
                name = got;
                return;
            }
            // 没读到：以前读到过的先留着，免得名字来回跳
            if (failures >= RETRY_MS.length) {
                Log.i(TAG, "没读到电视名，不再试");
                return;
            }
            request(RETRY_MS[failures++], true);
        }
    }
}
