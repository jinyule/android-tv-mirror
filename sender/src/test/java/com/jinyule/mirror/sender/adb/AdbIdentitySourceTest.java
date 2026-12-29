package com.jinyule.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.security.KeyStoreException;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.AEADBadTagException;

/**
 * 钥匙来源（检视 A8、A6）：暂时读不出不换钥匙；永久读不出时新钥匙只在内存里，配对成功提交后才替换旧文件；
 * 连接不造钥匙；解除配对（代次加一）后，之前取的配对钥匙提交不了、不写已配对标记。
 */
public class AdbIdentitySourceTest {
    /** 内存里的钥匙存储；可以设成「读的时候抛」。 */
    private static final class MemStore implements AdbKeyStore {
        byte[] bytes;
        AdbKeyUnreadableException readError;
        int writes;
        int clears;

        @Override
        public byte[] read() throws AdbKeyUnreadableException {
            if (readError != null) throw readError;
            return bytes == null ? null : bytes.clone();
        }

        @Override
        public void write(byte[] pkcs8) {
            writes++;
            bytes = pkcs8.clone();
        }

        @Override
        public ClearResult clear() {
            clears++;
            bytes = null;
            return ClearResult.CLEARED;
        }
    }

    private static AdbKeyUnreadableException temporary() {
        return new AdbKeyUnreadableException("keystore busy", new KeyStoreException("busy"), true);
    }

    private static AdbKeyUnreadableException permanent() {
        return new AdbKeyUnreadableException("bad tag", new AEADBadTagException("tag"), false);
    }

    private static MemStore storedKey() throws IOException {
        MemStore m = new MemStore();
        m.bytes = AdbIdentity.generate("jingtou@x").keyPair().getPrivate().getEncoded();
        return m;
    }

    @Test public void temporaryReadErrorKeepsOldKeyAndRetriesLater() throws Exception {
        MemStore m = storedKey();
        byte[] old = m.bytes.clone();
        m.readError = temporary();
        AdbIdentitySource src = new AdbIdentitySource(m, "jingtou@x");
        AdbKeyUnreadableException e = assertThrows(AdbKeyUnreadableException.class, src::forPairing);
        assertTrue(e.temporary);
        assertEquals(0, m.clears);
        assertEquals(0, m.writes);
        assertTrue(Arrays.equals(old, m.bytes));
        // Keystore 好了：读回原来那把
        m.readError = null;
        AdbIdentitySource.PairingKey k = src.forPairing();
        assertFalse(k.fresh);
        assertEquals(AdbIdentitySource.State.LOADED, src.state());
        assertTrue(Arrays.equals(old, k.identity.keyPair().getPrivate().getEncoded()));
    }

    @Test public void permanentReadErrorUsesInMemoryKeyUntilPairingSucceeds() throws Exception {
        MemStore m = storedKey();
        byte[] old = m.bytes.clone();
        m.readError = permanent();
        AdbIdentitySource src = new AdbIdentitySource(m, "jingtou@x");
        AdbIdentitySource.PairingKey k = src.forPairing();
        assertTrue(k.fresh);
        // 还没配上：旧文件不动、不写盘；再取一次是同一把（预先准备和填码后用的一致）
        assertEquals(0, m.clears);
        assertEquals(0, m.writes);
        assertTrue(Arrays.equals(old, m.bytes));
        assertSame(k.identity, src.forPairing().identity);
        // 连接不会拿到这把没配上的
        assertThrows(AdbKeyUnreadableException.class, src::forConnect);
        // 配对成功：这时才替换旧文件，并在同一把锁里写已配对标记
        AtomicInteger marked = new AtomicInteger();
        assertTrue(src.commitPairing(k, mark(marked)));
        assertEquals(1, marked.get());
        assertEquals(1, m.writes);
        assertTrue(Arrays.equals(k.identity.keyPair().getPrivate().getEncoded(), m.bytes));
        assertEquals(AdbIdentitySource.State.CREATED, src.state());
        assertSame(k.identity, src.forConnect());
    }

    /** 写已配对标记：计一次数，返回落盘成功。 */
    private static java.util.function.BooleanSupplier mark(AtomicInteger marked) {
        return () -> {
            marked.incrementAndGet();
            return true;
        };
    }

    /**
     * 集成复检 F13：已配对标记没落盘时 commitPairing 返回 false（按实际落盘结算）。新造的那把这时已经替换了旧文件
     * （设备也认下了），留着，再配对时用的还是它。
     */
    @Test public void markNotPersistedIsNotCommitted() throws Exception {
        MemStore m = storedKey();
        m.readError = permanent();
        AdbIdentitySource src = new AdbIdentitySource(m, "jingtou@x");
        AdbIdentitySource.PairingKey k = src.forPairing();
        assertTrue(k.fresh);
        AtomicInteger tries = new AtomicInteger();
        assertFalse(src.commitPairing(k, () -> {
            tries.incrementAndGet();
            return false;
        }));
        assertEquals(1, tries.get());
        assertTrue(Arrays.equals(k.identity.keyPair().getPrivate().getEncoded(), m.bytes));
        assertSame(k.identity, src.forPairing().identity);
        // 再配一次、标记落了盘：这次算
        assertTrue(src.commitPairing(src.forPairing(), mark(tries)));
        assertEquals(2, tries.get());

        // 存着的那把（不是新造的）同样按标记的落盘结果算
        MemStore n = storedKey();
        AdbIdentitySource src2 = new AdbIdentitySource(n, "jingtou@x");
        AdbIdentitySource.PairingKey same = src2.forPairing();
        assertFalse(same.fresh);
        assertFalse(src2.commitPairing(same, () -> false));
        assertTrue(src2.commitPairing(same, () -> true));
    }

    @Test public void connectNeverCreatesAKey() {
        MemStore m = new MemStore();
        AdbIdentitySource src = new AdbIdentitySource(m, "jingtou@x");
        AdbKeyUnreadableException e = assertThrows(AdbKeyUnreadableException.class, src::forConnect);
        assertTrue(e.missing());
        assertFalse(e.temporary);
        assertFalse(AdbKeyUnreadableException.isTemporary(e));
        assertNull(m.bytes);
        assertEquals(0, m.writes);
    }

    @Test public void forgetMakesEarlierPairingKeyUncommittable() throws Exception {
        MemStore m = storedKey();
        AdbIdentitySource src = new AdbIdentitySource(m, "jingtou@x");
        AdbIdentitySource.PairingKey k = src.forPairing();
        long e0 = src.epoch();
        src.forget();
        assertEquals(e0 + 1, src.epoch());
        AtomicInteger marked = new AtomicInteger();
        // 解除配对后才回来的配对结果：不提交、不写已配对标记（检视 A6）
        assertFalse(src.commitPairing(k, mark(marked)));
        assertEquals(0, marked.get());
        assertNull(m.bytes);
        // 新取的一把能提交
        AdbIdentitySource.PairingKey k2 = src.forPairing();
        assertNotSame(k.identity, k2.identity);
        assertTrue(src.commitPairing(k2, mark(marked)));
        assertEquals(1, marked.get());
        assertFalse(src.commitPairing(null, mark(marked)));
    }

    /** O40：解除配对先在锁里清已配对标记（代次已加一）再清钥匙，两步之间不会出现「已配对、没钥匙」。 */
    @Test public void forgetClearsTheMarkBeforeTheKey() throws Exception {
        MemStore m = storedKey();
        AdbIdentitySource src = new AdbIdentitySource(m, "jingtou@x");
        AdbIdentitySource.PairingKey k = src.forPairing();
        long e0 = src.epoch();
        boolean[] keyAtMark = new boolean[1];
        long[] epochAtMark = new long[1];
        src.forget(() -> {
            keyAtMark[0] = m.bytes != null;
            epochAtMark[0] = src.epoch(); // 同一线程重入锁
            return true;
        });
        assertTrue("清标记时钥匙还在（先标记后清钥匙）", keyAtMark[0]);
        assertEquals("清标记前代次已加一", e0 + 1, epochAtMark[0]);
        assertNull(m.bytes);
        assertEquals(1, m.clears);
        assertFalse(src.commitPairing(k, () -> true));
    }

    /** 清标记出错也照样清钥匙（解除配对不能留下钥匙）。 */
    @Test public void forgetStillClearsTheKeyWhenClearingTheMarkThrows() throws Exception {
        MemStore m = storedKey();
        AdbIdentitySource src = new AdbIdentitySource(m, "jingtou@x");
        src.forPairing();
        assertThrows(IllegalStateException.class, () -> src.forget(() -> {
            throw new IllegalStateException("模拟：清标记出错");
        }));
        assertNull(m.bytes);
        assertEquals(1, m.clears);
    }

    /** 清标记和配对提交互斥：forget 卡在清标记时，解除前取的钥匙提交不进来，放行后也不写标记。 */
    @Test public void commitWaitsForTheWholeForget() throws Exception {
        MemStore m = storedKey();
        AdbIdentitySource src = new AdbIdentitySource(m, "jingtou@x");
        AdbIdentitySource.PairingKey k = src.forPairing();
        java.util.concurrent.CountDownLatch inMark = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread f = new Thread(() -> src.forget(() -> {
            inMark.countDown();
            try {
                release.await(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return true;
        }));
        f.start();
        assertTrue(inMark.await(5, java.util.concurrent.TimeUnit.SECONDS));
        AtomicInteger marked = new AtomicInteger();
        java.util.concurrent.atomic.AtomicReference<Boolean> ok = new java.util.concurrent.atomic.AtomicReference<>();
        Thread c = new Thread(() -> ok.set(src.commitPairing(k, mark(marked))));
        c.start();
        c.join(200);
        assertTrue("forget 没做完时提交要等着", c.isAlive());
        release.countDown();
        f.join(5_000);
        c.join(5_000);
        assertEquals(Boolean.FALSE, ok.get());
        assertEquals(0, marked.get());
        assertNull(m.bytes);
    }

    @Test public void failedWriteOfFreshKeyIsNotCommitted() throws Exception {
        MemStore m = new MemStore();
        m.readError = permanent();
        AdbKeyStore failing = new AdbKeyStore() {
            @Override
            public byte[] read() throws AdbKeyUnreadableException {
                return m.read();
            }

            @Override
            public void write(byte[] pkcs8) throws IOException {
                throw new IOException("disk full");
            }

            @Override
            public ClearResult clear() {
                return m.clear();
            }
        };
        AdbIdentitySource src = new AdbIdentitySource(failing, "jingtou@x");
        AdbIdentitySource.PairingKey k = src.forPairing();
        AtomicInteger marked = new AtomicInteger();
        assertFalse(src.commitPairing(k, mark(marked)));
        assertEquals(0, marked.get());
        // 新钥匙还留在内存里，换新码重配会再试提交
        assertSame(k.identity, src.forPairing().identity);
    }
}
