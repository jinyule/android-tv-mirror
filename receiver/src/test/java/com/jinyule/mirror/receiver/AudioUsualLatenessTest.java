package com.jinyule.mirror.receiver;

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
                    }
                    if (i % 1000 == 999) targets.append(stats.audioTargetMs).append('/').append(stats.audioLatencyMs).append(' ');
                }
                breaks = breaks();
                missing = missing();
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

        int breaksAfter() {
            return breaks - breaksBefore;
        }

        @Override
        public String toString() {
            return (quality ? "观影 " : "跟手 ") + name + " 平时晚 " + usualMs + "：全程断 " + breaks + " 次 " + missing + "ms，恢复以后断 "
                    + breaksAfter() + " 次 " + (missing - missingBefore) + "ms，切补 " + stats.audioJumps.get() + "，晚睡 " + overslept
                    + "ms\n    每 10 秒 目标/实际 " + targets;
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
    }
}
