package com.jinyule.mirror.sender.adb;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import com.jinyule.mirror.sender.vd.builtin.VdBuiltin;

import org.robolectric.Shadows;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * 给别的包的接缝单测用（集成 WP-P1-int 检视修复合并）：配对层包内可见的几个钩子。只在测试源码里。
 */
public final class AdbSeamAccess {
    private AdbSeamAccess() {
    }

    /** 内存里的钥匙存储。 */
    public static final class MemKeys implements AdbKeyStore {
        byte[] bytes;
        public ClearResult clearResult = ClearResult.CLEARED;

        @Override
        public byte[] read() {
            return bytes == null ? null : bytes.clone();
        }

        @Override
        public void write(byte[] pkcs8) {
            bytes = pkcs8.clone();
        }

        @Override
        public ClearResult clear() {
            if (clearResult.complete()) bytes = null;
            return clearResult;
        }

        public boolean empty() {
            return bytes == null;
        }
    }

    /** 只替换文件与别名操作，保留正式的 clearKeys 结果合并。 */
    public static Runnable useClearSteps(Supplier<AdbKeyStore.ClearResult> file, Supplier<AdbKeyStore.ClearResult> alias) {
        return useKeyStore(clearOnly(() -> AndroidAdb.clearKeys(clearOnly(file), alias::get)));
    }

    private static AdbKeyStore clearOnly(Supplier<AdbKeyStore.ClearResult> step) {
        return new AdbKeyStore() {
            @Override public byte[] read() { throw new AssertionError(); }
            @Override public void write(byte[] bytes) { throw new AssertionError(); }
            @Override public ClearResult clear() { return step.get(); }
        };
    }

    /** 换成内存钥匙；返回的 Runnable 恢复原来的来源和配对钥匙钩子。 */
    public static Runnable useMemoryKeys(MemKeys keys) {
        return useKeyStore(keys);
    }

    private static Runnable useKeyStore(AdbKeyStore keys) {
        AdbIdentitySource old = AndroidAdb.swapIdentitiesForTest(new AdbIdentitySource(keys, "jingtou@test"));
        AdbPairingCoordinator.PairingKeys oldKeys = AdbPairingCoordinator.pairingKeys;
        return () -> {
            AndroidAdb.swapIdentitiesForTest(old);
            AdbPairingCoordinator.pairingKeys = oldKeys;
        };
    }

    /** 按这个用例的 Application 新建协调者并接进引擎；用例结束再调一次 {@link #dropCoordinator}。 */
    public static AdbPairingCoordinator freshCoordinator(Context ctx) {
        dropCoordinator();
        return AdbPairingCoordinator.install(ctx);
    }

    /** 丢掉进程级的协调者（它绑着建它的那个用例的 Application），并让引擎快照能接着更新。 */
    public static void dropCoordinator() {
        AdbPairingCoordinator.resetForTest();
        unstickEngineSnapshots();
    }

    /**
     * 接缝用例正常结束（模拟进程被杀仍用 dropCoordinator，不能把会话改成已取消）。
     * end 从主线程投递给计时线程，回报又会排到引擎快照线程。getAllLoopers 顺序不定，
     * 若先扫快照再扫计时，最后一次读权限可能落在 Robolectric 已清空 ActivityThread 之后。
     */
    public static void finishCoordinator(AdbPairingCoordinator c) throws InterruptedException {
        if (c == null) return;
        Handler timer = ReflectionHelpers.getField(c, "timer");
        ExecutorService worker = ReflectionHelpers.getField(c, "worker");
        AdbPairingHelperBridge bridge = ReflectionHelpers.getField(c, "bridge");
        VdBuiltin.setPairingSessions(null);
        bridge.setListener(null);
        c.end();
        Shadows.shadowOf(timer.getLooper()).idle();
        // Future 被取消不代表配对 / 寻找线程已经返回，等它们交回最后的结果再拆夹具。
        worker.shutdown();
        if (!worker.awaitTermination(5, TimeUnit.SECONDS)) throw new AssertionError("配对任务没有结束");
        timer.getLooper().quitSafely();
        timer.getLooper().getThread().join(5_000);
        if (timer.getLooper().getThread().isAlive()) throw new AssertionError("配对计时线程没有结束");
        // 环境刷新等生产者也会触发拼装。最后按依赖顺序完成拼装和主线程投递，不能只重置排队标志。
        idleAll();
        snapshotLooper().idle();
        ShadowLooper.idleMainLooper();
        AdbPairingCoordinator.resetForTest();
    }

    public static ShadowLooper snapshotLooper() {
        return ShadowLooper.getAllLoopers().stream()
                .filter(l -> l.getThread().getName().equals("镜投-引擎快照"))
                .findFirst().map(Shadows::shadowOf).orElseThrow();
    }

    /**
     * 引擎也是每个进程一份，跨用例共用。Robolectric 在用例之间清空各线程的队列：上个用例结束时如果正好排着一次拼快照，那次就丢了，
     * 「已排着」的标志却一直留着，后面的用例再怎么回报快照都不更新。真机上队列不会被清，没有这回事。引擎还没起来时什么都不做。
     */
    private static void unstickEngineSnapshots() {
        Object engine;
        try {
            engine = ReflectionHelpers.getStaticField(
                    Class.forName("com.jinyule.mirror.sender.vd.builtin.VdBuiltinEngine"), "instance");
        } catch (ClassNotFoundException e) {
            throw new AssertionError(e);
        }
        if (engine == null) return;
        Object publisher = ReflectionHelpers.getField(engine, "publisher");
        synchronized (publisher) {
            // 万一真的还排着一次，多拼一遍也无妨
            ReflectionHelpers.setField(publisher, "buildQueued", false);
            ReflectionHelpers.setField(publisher, "deliverQueued", false);
        }
    }

    public static Context appOf(AdbPairingCoordinator c) {
        return c.appContext();
    }

    public static int pairGen(AdbPairingCoordinator c) {
        return c.pairGen();
    }

    /** 直接送一个「配对成功」结果（对方认下了钥匙）；返回协调者算不算配好。 */
    public static boolean deliverSuccess(AdbPairingCoordinator c, int session, int gen, AdbIdentitySource.PairingKey key) {
        AdbPairingCoordinator.Fallback.Result ok = new AdbPairingCoordinator.Fallback.Result(
                AdbPairingCoordinator.Fallback.Kind.SUCCESS, 40001, null, Collections.singletonList(40001), false);
        return c.onPairResult(session, gen, key, ok, SystemClock.elapsedRealtime(), false);
    }

    /** 一次卡在「拿配对钥匙」那一步的配对（模拟在途）。 */
    public static final class InFlight {
        public final int session;
        public final int gen;
        public final Future<Boolean> job;
        private final CountDownLatch release;

        InFlight(int session, int gen, Future<Boolean> job, CountDownLatch release) {
            this.session = session;
            this.gen = gen;
            this.job = job;
            this.release = release;
        }

        /** 放行：拿钥匙失败，配对线程随后报一个失败结果上来。 */
        public void release() {
            release.countDown();
        }
    }

    /** 从后台线程填码（同填码广播），让配对停在拿钥匙那一步。 */
    @SuppressWarnings("unchecked")
    public static InFlight startBlockedPairing(AdbPairingCoordinator c) throws InterruptedException {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AdbPairingCoordinator.pairingKeys = app -> {
            entered.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            throw new java.io.IOException("模拟：钥匙准备失败");
        };
        Future<Boolean>[] job = new Future[1];
        Thread t = new Thread(() -> job[0] = c.submit("123456", null, null, true));
        t.start();
        t.join();
        if (job[0] == null || !entered.await(5, TimeUnit.SECONDS)) throw new AssertionError("配对没开始");
        if (c.session().phase != AdbPairingSession.Phase.PAIRING) throw new AssertionError("不在配对中：" + c.session());
        return new InFlight(c.session().id, c.pairGen(), job[0], release);
    }

    public static void idleAll() {
        for (Looper l : ShadowLooper.getAllLoopers()) Shadows.shadowOf(l).idle();
    }

    // —— 二维码配对的假电视和假 mDNS（给 vd/builtin 的接缝单测；今晚总集成） ——

    /** 假电视：记下打开了几台、每台撤码的原因；{@link #shown} 让最后一台回「已显示」。 */
    public static final class QrFakes implements QrDisplay.Factory {
        public final java.util.List<java.util.List<String>> hides = new java.util.concurrent.CopyOnWriteArrayList<>();
        private final java.util.List<QrDisplay.Events> events = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override
        public QrDisplay open(String host, int port) {
            java.util.List<String> h = new java.util.concurrent.CopyOnWriteArrayList<>();
            hides.add(h);
            return new QrDisplay() {
                @Override
                public void show(String sid, String phoneId, String phoneName, char[] qr, long ttlMs, Events ev) {
                    events.add(ev);
                }

                @Override
                public void hide(String why) {
                    h.add(why);
                }

                @Override
                public void close() {
                }
            };
        }

        @Override
        public void hideOnce(String host, int port, String sid, String phoneId, String why) {
        }

        public int opened() {
            return hides.size();
        }

        public void shown(long ttlMs) {
            events.get(events.size() - 1).onShown(ttlMs);
        }
    }

    /** 装上假电视、找不到服务的假 mDNS、一直在 Wi‑Fi；返回的 Runnable 恢复。 */
    public static Runnable useQrFakes(QrFakes tvs) {
        AdbPairingCoordinator.qrDisplays = tvs;
        AdbPairingCoordinator.finderOverride = new AdbServiceFinder() {
            @Override
            public java.util.List<Integer> findPorts(String serviceType, long timeoutMs) {
                return Collections.emptyList();
            }

            @Override
            public java.util.List<Integer> findByName(String type, String name, long timeoutMs, OtherListener others)
                    throws InterruptedException {
                Thread.sleep(20);
                return Collections.emptyList();
            }
        };
        AdbPairingCoordinator.wifiProbe = app -> true;
        return () -> {
            AdbPairingCoordinator.qrDisplays = AdbQrTvLink.FACTORY;
            AdbPairingCoordinator.finderOverride = null;
            AdbPairingCoordinator.wifiProbe = WirelessDebugSwitch::onWifi;
        };
    }

    public static boolean qrDeferred(AdbPairingCoordinator c) {
        return c.qrDeferred();
    }
}
