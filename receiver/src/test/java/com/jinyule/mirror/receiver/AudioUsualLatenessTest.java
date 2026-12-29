package com.jinyule.mirror.receiver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.Protocol;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.Assume;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * 真手机的声音平时就比采集晚几十毫秒到（只投一个 App 时采音本身晚约 85ms），基准目标在 5.0 电视上站不住。存货加深过再收回，
 * 不能收到站不住的地方一直欠载。假输出每 85ms 整块取走 4096 帧，按虚拟时钟跑，几场同时跑。
 *
 * <p>长的那组（每场五分多钟）只在设了环境变量 AUDIO_LONG=low 或 quality 时跑。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 21)
public class AudioUsualLatenessTest {
    /**
     * 76d8dff7 的播放策略接同一控时接口实跑。每行依次为无停顿、开头两次、70 秒后两次、五轮停顿。
     * 三列都是上限（欠载次数、缺帧总数、切补次数）。允许改善，不能用整数毫秒掩盖不足 1ms 的回退。
     * 这些是模拟 HAL 的回归界限，不是听感或真机零欠载保证。
     */
    private static final int[][] LOW = {
            {0, 0, 0}, {4, 25181, 0}, {2, 26225, 0}, {12, 134783, 1},        // 15ms
            {85, 20296, 2}, {16, 33430, 3}, {87, 48738, 2}, {24, 143315, 3}, // 60ms
            {148, 32998, 2}, {15, 34512, 3}, {139, 60851, 2}, {23, 144397, 3}, // 85ms
            {8, 31392, 12}, {9, 43404, 11}, {10, 59626, 12}, {17, 153289, 11} // 110ms
    };
    private static final int[][] QUALITY = {
            {0, 0, 0}, {2, 18311, 0}, {2, 19773, 0}, {10, 99945, 0},
            {45, 8740, 2}, {11, 22993, 2}, {47, 29751, 2}, {19, 109004, 2},
            {105, 23472, 2}, {11, 25070, 2}, {107, 43999, 2}, {19, 111081, 2},
            {167, 52451, 9}, {14, 29610, 4}, {151, 71674, 9}, {22, 115621, 4}
    };

    /** 一场：平时晚 usualMs；stalls 里每一项是一次停顿开始的时刻（秒），停 350ms。 */
    private static final class Scene extends Thread {
        final int usualMs;
        final String name;
        final boolean quality;
        final int seconds;
        final int[] stalls;
        /** 最后一次停顿过去这么久以后算「恢复以后」。 */
        final int settleSec;
        final List<AudioRealClockTest.HalSink> sinks = new CopyOnWriteArrayList<>();
        final Stats stats = new Stats();
        final StringBuilder targets = new StringBuilder();
        int breaksBefore;
        long missingBefore;
        long lostFramesBefore, lostFrames;
        int breaks;
        long missing;
        long overslept;
        Throwable error;

        Scene(String name, int usualMs, boolean quality, int seconds, int settleSec, int... stalls) {
            this.name = name;
            this.usualMs = usualMs;
            this.quality = quality;
            this.seconds = seconds;
            this.settleSec = settleSec;
            this.stalls = stalls;
        }

        @Override
        public void run() {
            try {
                play();
            } catch (Throwable e) {
                error = e;
            }
        }

        private void play() throws InterruptedException {
            AudioTimeline time = new AudioTimeline();
            PlayoutClock clock = new PlayoutClock();
            long now = time.nowUs();
            clock.addPong(now, now, now, now);
            AudioPipeline.Host host = new AudioPipeline.Host() {
                @Override public boolean isQualityMode() { return quality; }
                @Override public boolean audioIsMasterClock() { return false; }
                @Override public void onAudioPlaying() {}
            };
            AudioPipeline p = new AudioPipeline(host, stats, clock, null, (rate, ch) -> {
                AudioRealClockTest.HalSink s = new AudioRealClockTest.HalSink(time);
                s.drains = true;
                sinks.add(s);
                return s;
            }, time);
            time.start(p);
            try {
                long t0 = time.nowUs();
                int from = (stalls.length == 0 ? 0 : stalls[stalls.length - 1]) + settleSec;
                long lastHead = 0;
                for (int i = 0; i < seconds * 100; i++) {
                    long pts = i * 10L;
                    long at = pts + usualMs + i * 7 % 13;
                    for (int s : stalls) {
                        if (pts >= s * 1000L && pts < s * 1000L + 350) at = Math.max(at, s * 1000L + 350 + usualMs);
                    }
                    time.until(t0 + at * 1000L);
                    overslept = Math.max(overslept, (time.nowUs() - t0) / 1000 - at);
                    p.enqueue(new Message(Protocol.AUDIO_DATA, 0, t0 + pts * 1000L, tone(i)));
                    if (i == from * 100) {
                        breaksBefore = breaks();
                        missingBefore = missing();
                        lostFramesBefore = missingFrames();
                    }
                    if (i % 1000 == 999) {
                        targets.append(stats.audioTargetMs).append('/').append(stats.audioLatencyMs).append(' ');
                        assertTrue("播放头停住：" + this, stats.audioHeadFrames > lastHead);
                        lastHead = stats.audioHeadFrames;
                    }
                }
                breaks = breaks();
                missing = missing();
                lostFrames = missingFrames();
            } finally {
                time.stop(p);
            }
        }

        private int breaks() {
            int n = 0;
            for (AudioRealClockTest.HalSink s : sinks) n += s.underruns();
            return n;
        }

        private long missing() {
            long n = 0;
            for (AudioRealClockTest.HalSink s : sinks) n += s.missingMs();
            return n;
        }

        private long missingFrames() {
            long n = 0;
            for (AudioRealClockTest.HalSink s : sinks) n += s.missingFrames();
            return n;
        }

        int breaksAfter() {
            return breaks - breaksBefore;
        }

        @Override
        public String toString() {
            return (quality ? "观影 " : "跟手 ") + name + " 平时晚 " + usualMs + "：全程断 " + breaks + " 次 " + missing + "ms，恢复以后断 "
                    + breaksAfter() + " 次 " + (missing - missingBefore) + "ms，切补 " + stats.audioJumps.get() + "，晚睡 " + overslept
                    + "ms\n    每 10 秒 目标/实际 " + targets
                    + "\n    帧 " + lostFrames + " 恢复后 " + (lostFrames - lostFramesBefore)
                    + " 丢块 " + stats.audioDropped.get() + " 积压 " + stats.audioBacklogDrops.get()
                    + " 重建 " + stats.audioResyncs.get() + " 输出 " + sinks.size() + " 深 " + stats.audioDeepMs
                    + " 目标 " + stats.audioTargetMs + " 头 " + stats.audioHeadFrames;
        }
    }

    private static byte[] tone(int block) {
        byte[] pcm = new byte[480 * 4];
        for (int i = 0; i < 480; i++) {
            short v = (short) (5000 * Math.sin(2 * Math.PI * 440 * (block * 480L + i) / 48000.0));
            pcm[4 * i] = pcm[4 * i + 2] = (byte) v;
            pcm[4 * i + 1] = pcm[4 * i + 3] = (byte) (v >> 8);
        }
        return pcm;
    }

    private static void runAll(List<Scene> scenes) throws Exception {
        for (Scene s : scenes) s.start();
        for (Scene s : scenes) s.join();
        for (Scene s : scenes) {
            if (s.error != null) throw new AssertionError(s.error);
            System.out.println(s);
        }
    }

    /** 平时就晚的手机停两次加深，25 秒后收回：收到站得住的地方为止，不再断。 */
    @Test
    public void releaseStopsWhereThisPhoneNeeds() throws Exception {
        List<Scene> all = new ArrayList<>();
        for (int late : new int[] {15, 60, 85, 110}) {
            all.add(new Scene("停两次", late, false, 60, 5, 5, 8));
            all.add(new Scene("停两次", late, true, 60, 5, 5, 8));
        }
        runAll(all);
        for (Scene s : all) assertTrue("投递超过预定时刻：" + s, s.overslept <= 25);
        for (Scene s : all) {
            // 保留原场景按毫秒累计的 5ms 欠载容差。
            assertTrue("恢复以后不断：" + s, s.missing - s.missingBefore <= 5);
            int need = Math.max(s.quality ? 220 : 200, s.usualMs + 13 + 171);
            assertTrue("收到该收的地方：" + s, s.stats.audioTargetMs <= need + 10 && s.stats.audioDeepMs == 0);
        }
    }

    @Test
    public void longComparison() throws Exception {
        String mode = System.getenv("AUDIO_LONG");
        Assume.assumeTrue("low".equals(mode) || "quality".equals(mode));
        boolean q = "quality".equals(mode);
        List<Scene> all = new ArrayList<>();
        for (int late : new int[] {15, 60, 85, 110}) {
            all.add(new Scene("正常 5 分钟", late, q, 300, 0));
            all.add(new Scene("刚开始就停两次", late, q, 190, 5, 5, 8));
            all.add(new Scene("70 秒后停两次", late, q, 255, 5, 70, 73));
            all.add(new Scene("停停好好 5 轮", late, q, 330, 5, 5, 8, 65, 68, 125, 128, 185, 188, 245, 248));
        }
        runAll(all);
        int[][] limits = q ? QUALITY : LOW;
        assertEquals(limits.length, all.size());
        for (int i = 0; i < all.size(); i++) checkLong(all.get(i), limits[i]);
    }

    private static void checkLong(Scene s, int[] limit) {
        String label = s.toString();
        assertEquals(label, 0, s.overslept);
        assertEquals(label, s.seconds * 100L, s.stats.audioChunks.get());
        assertEquals(label, 1, s.sinks.size());
        assertEquals(label, 0, s.stats.audioDropped.get());
        assertEquals(label, 0, s.stats.audioBacklogDrops.get());
        assertEquals(label, 0, s.stats.audioResyncs.get());
        assertTrue("欠载次数增加：" + label, s.breaks <= limit[0]);
        assertTrue("缺帧增加：" + label, s.lostFrames <= limit[1]);
        assertTrue("切补增加：" + label, s.stats.audioJumps.get() <= limit[2]);
        // 防止不写声音时欠载也碰巧是零。给起播、缓冲与最后一次整周期取数留 1 秒。
        assertTrue("播放不足：" + label, s.stats.audioHeadFrames + s.lostFrames >= (s.seconds - 1L) * 48000);
        if (s.stalls.length > 0) {
            assertEquals("恢复后再次欠载：" + label, 0, s.breaksAfter());
            assertEquals("恢复后仍缺帧：" + label, 0, s.lostFrames - s.lostFramesBefore);
        }
        int base = s.quality ? 220 : 200;
        int need = Math.max(base, s.usualMs + 13 + 171);
        assertEquals("未收回：" + label, 0, s.stats.audioDeepMs);
        assertTrue("最终目标偏离：" + label, s.stats.audioTargetMs >= base && s.stats.audioTargetMs <= need + 10);
        assertTrue("实际延迟未跟上：" + label, Math.abs(s.stats.audioLatencyMs - s.stats.audioTargetMs) <= 10);
    }
}
