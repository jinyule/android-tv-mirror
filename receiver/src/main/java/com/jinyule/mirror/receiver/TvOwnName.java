package com.jinyule.mirror.receiver;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;

/**
 * 用户在电视设置里起的名字（BEHAVIOR-SPEC 第 67 节）：什么时候去读，读到的放在哪。跟着 {@link MirrorService} 开始和停止。
 *
 * <p>读到的存下来，下次启动先用它，第一屏和头几次应答就是对的，读到新的再换。等待页、搜索应答、连接应答每次都经
 * {@link DeviceInfo#deviceName} 现取，不用另外通知。
 *
 * <p>对方一直不回答时，那次调用中断不了，线程只能一直等着。所以「正在读」是一个进程一份：服务重建、回到等待页都不会再开一个。
 *
 * <p>两把锁：对象的管调度，{@link #NAME_LOCK} 只管名字。只许拿着对象的再拿 NAME_LOCK，反过来不行；拿着 NAME_LOCK 时不再拿别的。
 * 问电视、存盘时都不拿锁，主线程不会等它们。
 */
final class TvOwnName {
    private static final String TAG = "TvOwnName";
    static final String FILE = "tv_own_name";
    /** 最多这么多个字，多的截掉。 */
    static final int MAX_CHARS = 24;

    /** 真的去读，会等；没读到返回 null 或抛异常；电视明确说没有名字时返回空的。 */
    interface Source {
        String read() throws Exception;
    }

    interface Scheduler {
        void postDelayed(Runnable r, long ms);

        void cancel(Runnable r);

        long nowMs();

        /** 另开一个线程跑。 */
        void inThread(Runnable r);
    }

    /** 收到「改名了」等这么久再读：短时间来好几条只读一次。 */
    static final long MERGE_MS = 500;
    /** 两次读至少隔这么久：广播谁都能发，一直发也不会一直问。 */
    static final long MIN_GAP_MS = 2_000;
    /** 没读到就隔这么久再试，一共约 4 分钟：刚开机时电视的系统服务可能还没准备好。 */
    static final long[] RETRY_MS = {3_000, 10_000, 30_000, 60_000, 120_000};
    /** 上一次卡了这么久还没回来，这时电视又说改名了，才另开一个线程再问。 */
    static final long STUCK_MS = 10 * 60_000;
    /** 没回来的读最多这么多个，到顶不再开。 */
    static final int MAX_READING = 2;

    private static final Object NAME_LOCK = new Object();
    private static volatile String name;
    private static volatile boolean loaded;
    private static volatile TvOwnName instance;

    private final Source source;
    private final Scheduler scheduler;
    private final TextStorage storage;
    private boolean active;
    private boolean pending;
    /** 等着的这一次不急（没读到之后的重试、等卡住的满时间），有新的请求就提前。 */
    private boolean waiting;
    /** 等着的这一次是因为电视说改名了。 */
    private boolean told;
    /** 正在读的回来以后再读一次。 */
    private boolean again;
    private int reading;
    /** 最近开始的那一次；更早的回来了也不要。 */
    private int latest;
    private int failures;
    private long lastReadMs = Long.MIN_VALUE / 2;

    private Runnable onStop;

    private final Runnable task = new Runnable() {
        @Override
        public void run() {
            TvOwnName.this.run();
        }
    };

    TvOwnName(Source source, Scheduler scheduler, TextStorage storage) {
        this.source = source;
        this.scheduler = scheduler;
        this.storage = storage;
    }

    /** 电视回答的名字，清理过；没读到过、电视说没有是 null。 */
    static String get(Context ctx) {
        if (!loaded) load(ctx);
        return name;
    }

    private static void load(Context ctx) {
        String saved = null;
        try {
            saved = clean(new TextStorage.Prefs(ctx, FILE).load());
        } catch (RuntimeException e) {
            // 存的坏了：当作没存过，读到新的会盖掉
            Log.w(TAG, "存的电视名读不出来：" + e.getClass().getSimpleName());
        }
        synchronized (NAME_LOCK) {
            // 这会儿已经从电视读到了：以读到的为准
            if (loaded) return;
            name = saved;
            loaded = true;
        }
    }

    private static void set(String n) {
        synchronized (NAME_LOCK) {
            name = n;
            loaded = true;
        }
    }

    /** 清理过的名字；空的、只有空白的是 null。 */
    private static String clean(String raw) {
        String n = TakeoverPolicy.cleanName(raw, "", MAX_CHARS, "");
        return n.isEmpty() ? null : n;
    }

    /** 像进程刚起来一样。 */
    static void resetForTest() {
        name = null;
        loaded = false;
        instance = null;
    }

    /** 这台电视两个入口都没有时返回 null，什么都不做。 */
    static TvOwnName start(Context ctx) {
        final Context app = ctx.getApplicationContext();
        if (!SkyTvName.available(app)) return null;
        final TvOwnName n = shared(app);
        n.stop();
        get(app);
        final BroadcastReceiver changed = new BroadcastReceiver() {
            @Override
            public void onReceive(Context c, Intent i) {
                if (SkyTvName.isNameChanged(i)) n.onChanged();
            }
        };
        SkyTvName.register(app, changed);
        n.begin(new Runnable() {
            @Override
            public void run() {
                app.unregisterReceiver(changed);
            }
        });
        return n;
    }

    /** 一个进程一份。只在这里拿类的锁，拿着时不碰别的锁。 */
    private static synchronized TvOwnName shared(final Context app) {
        if (instance == null) {
            instance = new TvOwnName(new Source() {
                @Override
                public String read() throws Exception {
                    return SkyTvName.read(app);
                }
            }, new MainScheduler(), new TextStorage.Prefs(app, FILE));
        }
        return instance;
    }

    private static final class MainScheduler implements Scheduler {
        private final Handler main = new Handler(Looper.getMainLooper());

        @Override
        public void postDelayed(Runnable r, long ms) {
            main.postDelayed(r, ms);
        }

        @Override
        public void cancel(Runnable r) {
            main.removeCallbacks(r);
        }

        @Override
        public long nowMs() {
            return SystemClock.elapsedRealtime();
        }

        @Override
        public void inThread(Runnable r) {
            Thread t = new Thread(r, "镜投-读电视名");
            t.setDaemon(true);
            t.start();
        }
    }

    synchronized void begin(Runnable onStop) {
        this.onStop = onStop;
        active = true;
        failures = 0;
        ask(0, false);
    }

    synchronized void stop() {
        if (!active) return;
        active = false;
        pending = false;
        told = false;
        scheduler.cancel(task);
        if (onStop != null) onStop.run();
    }

    /** 电视说名字变了。 */
    synchronized void onChanged() {
        failures = 0;
        ask(MERGE_MS, true);
    }

    /** 等待页回到前台：用户可能刚从电视设置改完名回来，广播没收到也能跟上。 */
    static void onPageShown() {
        TvOwnName n = instance;
        if (n != null) n.ask(0, false);
    }

    synchronized void ask(long delayMs, boolean toldByTv) {
        if (!active) return;
        told |= toldByTv;
        if (pending && waiting) {
            scheduler.cancel(task);
            pending = false;
        }
        schedule(delayMs, false);
    }

    private void schedule(long delayMs, boolean canWait) {
        if (pending) return;
        pending = true;
        waiting = canWait;
        scheduler.postDelayed(task, Math.max(delayMs, lastReadMs + MIN_GAP_MS - scheduler.nowMs()));
    }

    private void run() {
        final int id;
        synchronized (this) {
            if (!active) return;
            pending = false;
            boolean byTv = told;
            told = false;
            long now = scheduler.nowMs();
            if (reading > 0) {
                long left = lastReadMs + STUCK_MS - now;
                if (!byTv || reading >= MAX_READING || left > 0) {
                    again = true;
                    if (byTv && reading < MAX_READING) {
                        // 还没卡够久：到时候还没回来再另开
                        told = true;
                        schedule(left, true);
                    }
                    return;
                }
            }
            again = false;
            lastReadMs = now;
            reading++;
            id = ++latest;
        }
        scheduler.inThread(new Runnable() {
            @Override
            public void run() {
                readNow(id);
            }
        });
    }

    private void readNow(int id) {
        String got = null;
        try {
            got = source.read();
        } catch (Exception e) {
            Log.w(TAG, "读电视名出错：" + e.getClass().getSimpleName());
        }
        boolean save = false;
        String n = clean(got);
        synchronized (this) {
            if (got != null && id == latest) {
                save = n == null ? name != null : !n.equals(name);
                // 名字是用户自己写的，不进日志
                if (save) Log.i(TAG, n == null ? "电视说没有名字" : "读到电视名，" + n.length() + " 个字");
                set(n);
            }
        }
        // 有的电视一离开前台就杀掉镜投：写进闪存才算完
        if (save) storage.saveNow(n == null ? "" : n);
        synchronized (this) {
            reading--;
            if (id != latest) return;
            if (got != null) failures = 0;
            if (!active) return;
            if (again) {
                again = false;
                ask(MERGE_MS, false);
            } else if (got == null) {
                // 没读到：以前读到过的（包括存下来的）接着用
                if (failures < RETRY_MS.length) schedule(RETRY_MS[failures++], true);
                else Log.i(TAG, "没读到电视名，不再试");
            }
        }
    }
}
