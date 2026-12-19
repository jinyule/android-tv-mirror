package com.local.mirror.sender.adb;

import android.content.Context;
import android.os.Looper;
import android.os.SystemClock;

import org.robolectric.Shadows;
import org.robolectric.shadows.ShadowLooper;

import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * 给别的包的接缝单测用（集成 WP-P1-int 检视修复合并）：配对层包内可见的几个钩子。只在测试源码里。
 */
public final class AdbSeamAccess {
    private AdbSeamAccess() {
    }

    /** 内存里的钥匙存储。 */
    public static final class MemKeys implements AdbKeyStore {
        byte[] bytes;

        @Override
        public byte[] read() {
            return bytes == null ? null : bytes.clone();
        }

        @Override
        public void write(byte[] pkcs8) {
            bytes = pkcs8.clone();
        }

        @Override
        public void clear() {
            bytes = null;
        }

        public boolean empty() {
            return bytes == null;
        }
    }

    /** 换成内存钥匙；返回的 Runnable 恢复原来的来源和配对钥匙钩子。 */
    public static Runnable useMemoryKeys(MemKeys keys) {
        AdbIdentitySource old = AndroidAdb.swapIdentitiesForTest(new AdbIdentitySource(keys, "jingtou@test"));
        AdbPairingCoordinator.PairingKeys oldKeys = AdbPairingCoordinator.pairingKeys;
        return () -> {
            AndroidAdb.swapIdentitiesForTest(old);
            AdbPairingCoordinator.pairingKeys = oldKeys;
        };
    }

    /** 按这个用例的 Application 新建协调者并接进引擎；用例结束再调一次 {@link #dropCoordinator}。 */
    public static AdbPairingCoordinator freshCoordinator(Context ctx) {
        AdbPairingCoordinator.resetForTest();
        return AdbPairingCoordinator.install(ctx);
    }

    public static void dropCoordinator() {
        AdbPairingCoordinator.resetForTest();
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
}
