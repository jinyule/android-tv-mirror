package com.jinyule.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * O40：解除配对（{@link AndroidAdb#forget}）清钥匙和清已配对标记是两步，两步之间别的线程不能看到「已配对、钥匙却没了」
 * （连接器握手前复核只看标记，看到已配对就会拿先前装入的旧身份去握下一个候选）。用一个清钥匙时卡住的钥匙存储
 * 把 forget 停在两步之间，看这时读到的标记。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class AdbForgetOrderTest {
    /** 内存钥匙：{@link #clear} 真清掉以后报一声，再等放行（模拟清钥匙落盘慢、forget 停在两步之间）。 */
    static final class SlowClearKeys implements AdbKeyStore {
        volatile byte[] bytes;
        volatile CountDownLatch cleared;
        volatile CountDownLatch release;

        @Override
        public byte[] read() {
            byte[] b = bytes;
            return b == null ? null : b.clone();
        }

        @Override
        public void write(byte[] pkcs8) {
            bytes = pkcs8.clone();
        }

        @Override
        public ClearResult clear() {
            bytes = null;
            CountDownLatch c = cleared;
            CountDownLatch r = release;
            if (c == null || r == null) return ClearResult.CLEARED;
            c.countDown();
            try {
                r.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return ClearResult.CLEARED;
        }
    }

    private Context app;
    private SlowClearKeys keys;
    private AdbIdentitySource old;

    @Before public void setUp() {
        app = RuntimeEnvironment.getApplication();
        keys = new SlowClearKeys();
        old = AndroidAdb.swapIdentitiesForTest(new AdbIdentitySource(keys, "jingtou@test"));
    }

    @After public void tearDown() {
        CountDownLatch r = keys.release;
        if (r != null) r.countDown();
        AndroidAdb.swapIdentitiesForTest(old);
    }

    private AdbIdentitySource.PairingKey pairNow(int session) throws Exception {
        AdbIdentitySource.PairingKey key = AndroidAdb.pairingKey(app);
        assertTrue(AndroidAdb.commitPairing(app, key, session));
        assertTrue(AndroidAdb.paired(app));
        assertNotNull(keys.bytes);
        return key;
    }

    /** 卡在清钥匙那一步时开 forget 线程；返回线程（调用方放行后 join）。 */
    private Thread forgetStuckAtKeyClear() throws InterruptedException {
        keys.cleared = new CountDownLatch(1);
        keys.release = new CountDownLatch(1);
        Thread t = new Thread(() -> AndroidAdb.forget(app), "测试-解除配对");
        t.start();
        assertTrue("forget 没走到清钥匙", keys.cleared.await(5, TimeUnit.SECONDS));
        return t;
    }

    /** 修前失败：旧顺序先清钥匙后清标记，停在两步之间时标记还是「已配对」。 */
    @Test public void keyClearedMeansNotPairedAnymore() throws Exception {
        pairNow(7);
        Thread t = forgetStuckAtKeyClear();
        try {
            assertTrue("钥匙这时已经清掉", keys.bytes == null);
            assertFalse("钥匙清掉的那一刻别的线程不能还看到「已配对」", AndroidAdb.paired(app));
            assertEquals(-1, AndroidAdb.pairedSession(app));
        } finally {
            keys.release.countDown();
            t.join(5_000);
        }
        assertFalse(t.isAlive());
        assertFalse(AndroidAdb.paired(app));
        assertTrue(keys.bytes == null);
    }

    /**
     * 先清标记不能开出另一条缝：解除前取的配对钥匙在 forget 中途提交，不能把已配对标记写回去
     * （标记、代次和钥匙在同一把锁里一起清）。修前同样失败在中途那一下（两步之间还看到已配对）。
     */
    @Test public void commitDuringForgetCannotWriteThePairedMarkBack() throws Exception {
        AdbIdentitySource.PairingKey key = pairNow(7);
        Thread t = forgetStuckAtKeyClear();
        AtomicReference<Boolean> committed = new AtomicReference<>();
        Thread commit = new Thread(() -> committed.set(AndroidAdb.commitPairing(app, key, 8)), "测试-晚到的配对结果");
        try {
            commit.start();
            commit.join(300);
            assertFalse("forget 中途标记不能被写回", AndroidAdb.paired(app));
        } finally {
            keys.release.countDown();
            t.join(5_000);
            commit.join(5_000);
        }
        assertEquals(Boolean.FALSE, committed.get());
        assertFalse(AndroidAdb.paired(app));
        assertEquals(-1, AndroidAdb.pairedSession(app));
        assertTrue(keys.bytes == null);
    }

    /** 清完以后重新配对照常能写标记（代次只挡解除前取的钥匙）。 */
    @Test public void pairingAgainAfterForgetWorks() throws Exception {
        pairNow(7);
        AndroidAdb.forget(app);
        assertFalse(AndroidAdb.paired(app));
        pairNow(9);
        assertEquals(9, AndroidAdb.pairedSession(app));
    }
}
