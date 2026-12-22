package com.local.mirror.receiver;

import static org.junit.Assert.*;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** 读解码器清单的几种情况：马上读到、读得慢、一直读不到、报错、卡住以后又读到。时间用假的钟。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 21)
public class MediaCheckTest {
    /** 早就开好机了。 */
    private final AtomicLong now = new AtomicLong(3_600_000);
    private final MediaCheck check = new MediaCheck(now::get);
    private final CountDownLatch release = new CountDownLatch(1);
    private final CountDownLatch done = new CountDownLatch(1);
    private final AtomicInteger reads = new AtomicInteger();

    private void startBlocked() {
        check.start(() -> {
            reads.incrementAndGet();
            release.await();
            return "avc,hevc";
        }, done::countDown);
    }

    private void finish() throws Exception {
        release.countDown();
        assertTrue(done.await(5, TimeUnit.SECONDS));
    }

    @Test(timeout = 20000)
    public void readyAsSoonAsRead() throws Exception {
        assertEquals(MediaCheck.State.IDLE, check.state());
        startBlocked();
        assertEquals(MediaCheck.State.READING, check.state());
        assertEquals("没读到时按最基本的报", "avc", check.decoders());
        finish();
        assertEquals(MediaCheck.State.READY, check.awaitSettled());
        assertEquals("avc,hevc", check.decoders());
        now.addAndGet(MediaCheck.BOOT_SETTLE_MS);
        assertEquals("读到以后不再变", MediaCheck.State.READY, check.state());
    }

    @Test(timeout = 20000)
    public void stuckAfterTenSecondsThenRecovers() throws Exception {
        startBlocked();
        now.addAndGet(MediaCheck.STUCK_AFTER_MS - 1);
        assertEquals(MediaCheck.State.READING, check.state());
        now.addAndGet(1);
        assertEquals(MediaCheck.State.STUCK, check.awaitSettled());
        finish();
        assertEquals(MediaCheck.State.READY, check.state());
        assertEquals("avc,hevc", check.decoders());
    }

    /** 刚开机本来就慢：不到 90 秒不下结论；开机很久了只等 10 秒。 */
    @Test
    public void waitsForBootToSettle() {
        assertEquals(90_000, MediaCheck.stuckAtMs(41_000));
        assertEquals(90_000, MediaCheck.stuckAtMs(80_000));
        assertEquals(95_000, MediaCheck.stuckAtMs(85_000));
        assertEquals(3_610_000, MediaCheck.stuckAtMs(3_600_000));
        now.set(41_000);
        startBlocked();
        now.set(89_999);
        assertEquals(MediaCheck.State.READING, check.state());
        now.set(90_000);
        assertEquals(MediaCheck.State.STUCK, check.state());
        release.countDown();
    }

    /** 等着的线程到点自己醒，不靠别人叫。 */
    @Test(timeout = 20000)
    public void awaitWakesByItself() throws Exception {
        MediaCheck real = new MediaCheck(() -> 3_600_000 + System.nanoTime() / 1_000_000 * 20);
        real.start(() -> {
            release.await();
            return "avc";
        }, done::countDown);
        assertEquals(MediaCheck.State.STUCK, real.awaitSettled());
        release.countDown();
    }

    /** 报错说明有回应，不算卡住。 */
    @Test(timeout = 20000)
    public void errorIsNotStuck() throws Exception {
        check.start(() -> {
            throw new IllegalStateException("x");
        }, done::countDown);
        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertEquals(MediaCheck.State.READY, check.state());
        assertEquals("avc", check.decoders());
    }

    /** 服务重建也不再问一次：每多问一次就多占住系统一个线程。 */
    @Test(timeout = 20000)
    public void readsOnlyOnce() throws Exception {
        startBlocked();
        startBlocked();
        finish();
        startBlocked();
        assertEquals(1, reads.get());
    }
}
