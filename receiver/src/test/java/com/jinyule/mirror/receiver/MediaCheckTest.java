package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import android.util.Log;

import com.jinyule.mirror.proto.Protocol;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** 读解码器清单的几种情况：马上读到、读得慢、一直读不到、报错、卡住以后又读到。时间用假的钟。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 21)
public class MediaCheckTest {
    /** 假的钟：醒着的时间和睡着的时间分开走。 */
    static final class FakeClock implements MediaCheck.Clock {
        final AtomicLong awake;
        final AtomicLong asleep = new AtomicLong();

        FakeClock(long awakeMs) {
            awake = new AtomicLong(awakeMs);
        }

        @Override public long awakeMs() {
            return awake.get();
        }

        @Override public long asleepMs() {
            return asleep.get();
        }
    }

    /** 早就开好机了，没待机过。 */
    private final FakeClock clock = new FakeClock(3_600_000);
    private final AtomicLong now = clock.awake;
    private final MediaCheck check = new MediaCheck(clock);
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
        assertNull(check.decodersIfReady());
        finish();
        assertEquals(MediaCheck.State.READY, check.awaitSettled());
        assertEquals("avc,hevc", check.decodersIfReady());
        now.addAndGet(MediaCheck.SETTLE_MS);
        assertEquals("读到以后不再变", MediaCheck.State.READY, check.state());
    }

    @Test(timeout = 20000)
    public void stuckAfterThirtySecondsThenRecovers() throws Exception {
        startBlocked();
        now.addAndGet(29_999);
        assertEquals(MediaCheck.State.READING, check.state());
        now.addAndGet(1);
        assertEquals(MediaCheck.State.STUCK, check.awaitSettled());
        assertNull(check.decodersIfReady());
        finish();
        assertEquals(MediaCheck.State.READY, check.state());
        assertEquals("avc,hevc", check.decodersIfReady());
    }

    /** 刚开机本来就慢：不到 100 秒不下结论；快到 100 秒才开始读的，也要读满 30 秒。 */
    @Test
    public void waitsForBootToSettle() {
        assertEquals(100_000, MediaCheck.stuckAtMs(41_000, 0));
        assertEquals(100_000, MediaCheck.stuckAtMs(70_000, 0));
        assertEquals(125_000, MediaCheck.stuckAtMs(95_000, 0));
        assertEquals(3_630_000, MediaCheck.stuckAtMs(3_600_000, 0));
        now.set(41_000);
        startBlocked();
        now.set(99_999);
        assertEquals(MediaCheck.State.READING, check.state());
        now.set(100_000);
        assertEquals(MediaCheck.State.STUCK, check.state());
        release.countDown();
    }

    /** 开电视的同时手机就点开始：桌面出来（约 65 秒）才起来的镜投，也要在手机放弃之前判定，留够手机再试几次的时间。 */
    @Test
    public void decidesBeforePhoneGivesUp() {
        long phoneGivesUp = Protocol.MAX_WAIT_LEFT_MS;
        for (long start = 40_000; start <= 65_000; start += 1000) {
            assertTrue("镜投 " + start + " 时开始读", MediaCheck.stuckAtMs(start, 0) <= phoneGivesUp - 15_000);
        }
    }

    /** 有设备一直来连：最多每秒刷新一次等待页，过了一秒又照常。 */
    @Test
    public void refusalsRefreshAtMostOncePerSecond() {
        assertTrue(check.refused());
        for (int i = 0; i < 50; i++) assertFalse(check.refused());
        now.addAndGet(MediaCheck.REFUSED_EVERY_MS - 1);
        assertFalse(check.refused());
        assertEquals("没刷新的不计数", 1, check.refusals());
        now.addAndGet(1);
        assertTrue("从上一次刷新算起，不被中间的往后推", check.refused());
        assertEquals(2, check.refusals());
    }

    /** 读到一半待机了：睡着的时间不算读，醒来以后重新给 100 秒宽限。 */
    @Test
    public void sleepWhileReadingStartsGraceOver() {
        startBlocked();
        now.addAndGet(20_000);
        assertEquals(MediaCheck.State.READING, check.state());
        clock.asleep.addAndGet(8 * 3_600_000);
        now.addAndGet(15_000);
        assertEquals("醒着的时间已经满 30 秒，但刚醒", MediaCheck.State.READING, check.state());
        now.addAndGet(MediaCheck.SETTLE_MS - 1);
        assertEquals(MediaCheck.State.READING, check.state());
        now.addAndGet(1);
        assertEquals(MediaCheck.State.STUCK, check.state());
        release.countDown();
    }

    /** 开机后待机过、镜投才启动：不知道什么时候醒的，当作刚醒。 */
    @Test
    public void startedAfterSleepGetsGrace() {
        clock.asleep.set(3_600_000);
        startBlocked();
        now.addAndGet(MediaCheck.SETTLE_MS - 1);
        assertEquals(MediaCheck.State.READING, check.state());
        now.addAndGet(1);
        assertEquals(MediaCheck.State.STUCK, check.state());
        release.countDown();
    }

    /** 两个钟不是同一瞬间读的，差几百毫秒不当成待机。 */
    @Test
    public void clockJitterIsNotSleep() {
        clock.asleep.set(300);
        startBlocked();
        now.addAndGet(20_000);
        clock.asleep.set(900);
        assertEquals(MediaCheck.State.READING, check.state());
        now.addAndGet(10_000);
        assertEquals(MediaCheck.State.STUCK, check.state());
        release.countDown();
    }

    /** 判定过卡住（端口已经开了）又待机：醒来不收回，还是写怎么办。 */
    @Test
    public void stuckSurvivesSleep() {
        startBlocked();
        now.addAndGet(MediaCheck.STUCK_AFTER_MS);
        assertEquals(MediaCheck.State.STUCK, check.state());
        clock.asleep.addAndGet(3_600_000);
        now.addAndGet(100);
        assertEquals(MediaCheck.State.STUCK, check.state());
        release.countDown();
    }

    /** 等着的线程到点自己醒，不靠别人叫；中间醒来看有没有待机过。 */
    @Test(timeout = 20000)
    public void awaitWakesByItself() throws Exception {
        final long t0 = System.nanoTime();
        MediaCheck real = new MediaCheck(new MediaCheck.Clock() {
            @Override public long awakeMs() {
                return 3_600_000 + (System.nanoTime() - t0) / 1_000_000 * 20;
            }

            @Override public long asleepMs() {
                return 0;
            }
        });
        real.start(() -> {
            release.await();
            return "avc";
        }, done::countDown);
        assertEquals(MediaCheck.State.STUCK, real.awaitSettled());
        release.countDown();
    }

    /** 以后靠这一行日志取电视冷开机时的真实耗时，正式包也要有。 */
    @Test(timeout = 20000)
    public void logsHowLongItTook() throws Exception {
        now.set(41_000);
        startBlocked();
        now.addAndGet(2_500);
        finish();
        boolean found = false;
        for (ShadowLog.LogItem i : ShadowLog.getLogsForTag("MediaCheck")) {
            found |= i.type == Log.INFO && i.msg.equals("读到解码器 avc,hevc，用时 2500ms，开机 41 秒时开始读，待机过 0 秒");
        }
        assertTrue(found);
    }

    /** 报错说明有回应，不算卡住。 */
    @Test(timeout = 20000)
    public void errorIsNotStuck() throws Exception {
        check.start(() -> {
            throw new IllegalStateException("x");
        }, done::countDown);
        assertTrue(done.await(5, TimeUnit.SECONDS));
        assertEquals(MediaCheck.State.READY, check.state());
        assertEquals("avc", check.decodersIfReady());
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
