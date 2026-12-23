package com.jinyule.mirror.receiver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.Protocol;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * quality + 视频层管线：声音存货加深、收回、换模式时画面跟不跟得上。真的声音管线配假输出，视频是一条假的视频层，按真电视（5.0）日志里的
 * 反应来做：写进去约 75ms 后显示，一秒写七十多帧也不积压；延迟每 250ms 读一次、慢慢平滑，读数比实际晚一秒多。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 21)
public class AvFollowTest {
    private static final long PIPE_US = 75000L;
    private static final long FRAME_US = 16667L;

    /** 每帧显示时声音比画面晚多少：正 = 声音晚。 */
    private static final class Shown {
        final long atUs;
        final long ptsUs;
        Shown(long atUs, long ptsUs) {
            this.atUs = atUs;
            this.ptsUs = ptsUs;
        }
    }

    /** 一场：声音、画面、每秒一次的控制各一个线程，按实时跑。 */
    private static final class Scene {
        final boolean oldWay;
        final long stallMs;
        final int stalls;
        volatile boolean quality;
        volatile boolean running = true;
        final PlayoutClock clock = new PlayoutClock();
        final Stats stats = new Stats();
        final List<AudioLowLatencyStallTest.CountingSink> sinks = new CopyOnWriteArrayList<>();
        final List<Shown> shown = new CopyOnWriteArrayList<>();
        final List<String> errors = new CopyOnWriteArrayList<>();
        final AvFollowCap cap = new AvFollowCap(stats, "测试", AvFollowCap.VO_MAX_US);
        final AvFollow follow = new AvFollow(clock, cap, 0, 60000L);
        /** 旧办法读到的偏差：每秒一格。 */
        final List<Integer> reported = new CopyOnWriteArrayList<>();
        /** 每块声音：采集时刻、听到的时刻。 */
        final List<long[]> heard = new CopyOnWriteArrayList<>();
        final List<String> breakAtMs = new CopyOnWriteArrayList<>();
        AudioPipeline pipeline;
        long t0;
        volatile long oldPaceUs;
        /** 电脑太忙，送晚了最多多少毫秒。 */
        volatile long lateMs;
        final List<Thread> threads = new ArrayList<>();

        Scene(boolean oldWay, boolean quality, long stallMs, int stalls) {
            this.oldWay = oldWay;
            this.quality = quality;
            this.stallMs = stallMs;
            this.stalls = stalls;
        }

        /** 采集时刻 ptsMs 的东西什么时候到：第 8 秒起每 3 秒停一次，停的时候憋着，停完一口气到。 */
        long arrivesMs(long ptsMs) {
            long at = ptsMs + 20;
            for (int i = 0; i < stalls; i++) {
                long from = 8000 + 3000L * i;
                if (at >= from && at < from + stallMs) at = from + stallMs;
            }
            return at;
        }

        void start() {
            long now = Protocol.nowUs();
            clock.addPong(now, now, now, now);
            pipeline = new AudioPipeline(new AudioPipeline.Host() {
                @Override public boolean isQualityMode() { return quality; }
                // 老办法那时收回不限速，和走 MediaCodec 时一样
                @Override public boolean audioIsMasterClock() { return oldWay && quality; }
                @Override public void onAudioPlaying() {}
            }, stats, clock, null, (rate, ch) -> {
                AudioLowLatencyStallTest.CountingSink s = new AudioLowLatencyStallTest.CountingSink();
                sinks.add(s);
                return s;
            });
            pipeline.start();
            t0 = Protocol.nowUs();
            run("声音", this::feedAudio);
            run("画面", this::writeVideo);
            run("控制", this::control);
            run("量", this::measure);
        }

        interface Job { void run() throws Exception; }

        void run(String name, Job j) {
            Thread t = new Thread(() -> {
                try {
                    j.run();
                } catch (InterruptedException ignored) {
                } catch (Exception e) {
                    errors.add(name + " " + e);
                }
            }, name);
            threads.add(t);
            t.start();
        }

        void feedAudio() throws Exception {
            for (long p = 0; running; p += 10) {
                sleepUntil(t0 + arrivesMs(p) * 1000L);
                lateMs = Math.max(lateMs, (Protocol.nowUs() - t0) / 1000 - arrivesMs(p));
                pipeline.enqueue(voice(t0 + p * 1000L, p));
            }
        }

        void writeVideo() throws Exception {
            for (long n = 0; running; n++) {
                long pts = t0 + n * FRAME_US;
                sleepUntil(t0 + arrivesMs((pts - t0) / 1000) * 1000L);
                if (oldWay) {
                    long wait = pts + oldPaceUs - Protocol.nowUs();
                    if (oldPaceUs > 0 && wait > 1000L && wait < 700000L) sleepUntil(pts + oldPaceUs);
                } else {
                    long since = Protocol.nowUs();
                    long wait;
                    while ((wait = follow.waitUs(pts, Protocol.nowUs(), since, quality)) > 0) {
                        Thread.sleep(wait / 1000, (int) (wait % 1000) * 1000);
                    }
                }
                shown.add(new Shown(Protocol.nowUs() + PIPE_US, pts));
            }
        }

        void control() throws Exception {
            double ema = -1;
            for (int i = 1; running; i++) {
                sleepUntil(t0 + i * 250000L);
                long now = Protocol.nowUs();
                Shown s = shownAt(now);
                if (s == null) continue;
                double ms = (now - s.ptsUs) / 1000.0;
                ema = ema < 0 ? ms : ema + (ms - ema) * 0.2;
                follow.shown(s.ptsUs, now);
                if (i % 4 != 0 || stats.audioLatencyMs <= 0) continue;
                long errUs = stats.audioErrMs * 1000L;
                long latency = Math.round(ema) * 1000L;
                long err = pipeline.latencyForVideoUs(errUs) - latency - (quality ? 0 : 60000L);
                if (!oldWay) {
                    follow.adapt(now, pipeline.latencyForVideoUs(errUs), latency, quality);
                } else if (err > 10000L || (err < -10000L && oldPaceUs > 0)) {
                    oldPaceUs = cap.apply(Session.nextAvPaceUs(oldPaceUs, err, quality), now);
                }
                reported.add((int) ((pipeline.targetUs() + errUs - latency) / 1000));
            }
        }

        Shown shownAt(long nowUs) {
            Shown last = null;
            for (int i = shown.size() - 1; i >= 0 && last == null; i--) {
                Shown s = shown.get(i);
                if (s.atUs <= nowUs) last = s;
            }
            return last;
        }

        void stop() throws Exception {
            running = false;
            for (Thread t : threads) t.interrupt();
            for (Thread t : threads) t.join(2000);
            pipeline.stop();
            assertTrue("线程出错 " + errors, errors.isEmpty());
        }

        void sleepTo(long ms) throws InterruptedException {
            sleepUntil(t0 + ms * 1000L);
        }

        long audioTargetAtEndMs() {
            return stats.audioLatencyMs;
        }

        long missingMs() {
            long n = 0;
            for (AudioLowLatencyStallTest.CountingSink s : sinks) n += s.missingMs();
            return n;
        }

        int breaks() {
            int n = 0;
            for (AudioLowLatencyStallTest.CountingSink s : sinks) n += s.underruns();
            return n;
        }

        /** 记下每块声音的采集时刻和听到的时刻。 */
        void measure() throws Exception {
            long[] last = {PlayoutClock.NO_PTS};
            while (running) {
                Thread.sleep(200);
                while (breakAtMs.size() < breaks()) breakAtMs.add("" + (Protocol.nowUs() - t0) / 1000 + "秒存" + stats.audioTargetMs + "差" + stats.audioErrMs + "晚" + lateMs + "少" + missingMs());
                for (long[] a : clock.audioHistory()) {
                    if (a[0] <= last[0]) continue;
                    heard.add(new long[]{a[0], a[0] + a[1]});
                    last[0] = a[0];
                }
            }
        }

        /**
         * 每 50ms 一格：正在响的声音比屏幕上那一帧晚多少毫秒（正 = 声音晚）。声音断着的时候没有错开这回事，记成 null。
         */
        List<Integer> offsets(long fromMs, long toMs) {
            List<Integer> r = new ArrayList<>();
            List<long[]> h = new ArrayList<>(heard);
            List<Shown> v = new ArrayList<>(shown);
            for (long ms = fromMs; ms < toMs; ms += 50) {
                long at = t0 + ms * 1000L;
                long best = Long.MAX_VALUE;
                long pts = 0;
                for (long[] a : h) {
                    if (a[1] <= at && at - a[1] < best) {
                        best = at - a[1];
                        pts = a[0] + best;
                    }
                }
                Shown on = null;
                for (Shown s : v) if (s.atUs <= at) on = s;
                r.add(best > 30000L || on == null ? null : (int) ((on.ptsUs + FRAME_US / 2 - pts) / 1000));
            }
            return r;
        }

        int worst(long fromMs, long toMs) {
            int m = 0;
            for (Integer o : offsets(fromMs, toMs)) if (o != null) m = Math.max(m, Math.abs(o));
            return m;
        }

        /** 平均错开多少（绝对值），稳住以后用。 */
        int mean(long fromMs, long toMs) {
            long sum = 0;
            int n = 0;
            for (Integer o : offsets(fromMs, toMs)) {
                if (o == null) continue;
                sum += o;
                n++;
            }
            return (int) Math.abs(sum / Math.max(1, n));
        }
    }

    private static Scene oldBack;
    private static Scene newBack;
    private static Scene new500;
    private static Scene newSwitch;
    /** 换到 quality 起、到换回来以后，断了几次。 */
    private static int switchBreaks;

    /** 四场一起跑，约 50 秒。 */
    @BeforeClass
    public static void runScenes() throws Exception {
        oldBack = new Scene(true, true, 350, 2);
        newBack = new Scene(false, true, 350, 2);
        new500 = new Scene(false, true, 500, 6);
        newSwitch = new Scene(false, false, 350, 6);
        Scene[] all = {oldBack, newBack, new500, newSwitch};
        for (Scene s : all) s.start();
        newSwitch.sleepTo(16000);
        int before = newSwitch.breaks();
        newSwitch.quality = true;
        newSwitch.sleepTo(24500);
        newSwitch.quality = false;
        newSwitch.sleepTo(26000);
        switchBreaks = newSwitch.breaks() - before;
        newSwitch.sleepTo(30000);
        new500.stop();
        newSwitch.stop();
        oldBack.sleepTo(49000);
        oldBack.stop();
        newBack.stop();
        for (Scene s : all) {
            System.out.println("== 断 " + s.breaks() + " 在 " + s.breakAtMs + " 读数 " + s.reported + "\n   实际 " + s.offsets(7000, s == oldBack || s == newBack ? 48000 : 29000));
        }
    }

    /** 跟上了的状态：声音晚 audioMs，画面照 75ms 的播放器耗时等。 */
    private static AvFollow following(PlayoutClock clock, long nowUs, long audioMs) {
        clock.addPong(0, 0, 0, 0);
        AvFollow f = new AvFollow(clock, new AvFollowCap(new Stats(), "测试", AvFollowCap.VO_MAX_US), 0, 60000L);
        f.waitUs(nowUs, nowUs, nowUs, false);
        clock.putAudioLatency(nowUs, audioMs * 1000L);
        return f;
    }

    /** 停顿刚恢复，先到的那几帧已经晚了：等声音算好接上来多深再说，不管停之前画面压着多少。 */
    @Test
    public void lateFrameWaitsForTheSoundToDecide() {
        for (long before : new long[]{220, 300, 380}) {
            PlayoutClock clock = new PlayoutClock();
            long t = 10_000_000L;
            AvFollow f = following(clock, t, before);
            assertEquals(20_000L, f.waitUs(t, t, t, true));
            long shown = t + (before - 75) * 1000L;
            assertEquals("到点就写", 0, f.waitUs(t, shown, t, true));
            // 下一帧憋到 400ms 后才来，声音还没算
            long p = t + 10_000L;
            long now = p + 400_000L;
            assertEquals("先等一下", 5000L, f.waitUs(p, now, now, true));
            clock.putAudioLatency(p, 580_000L);
            assertEquals("声音加深到 580，这一帧跟着等", 20_000L, f.waitUs(p, now + 5000L, now, true));
            assertEquals(0, f.waitUs(p, p + 505_000L, now, true));
        }
    }

    /** 声音一直没消息：最多等 60ms；画面一直晚着，不会帧帧都等。 */
    @Test
    public void lateFramesDoNotKeepWaiting() {
        PlayoutClock clock = new PlayoutClock();
        long t = 10_000_000L;
        AvFollow f = following(clock, t, 220);
        f.waitUs(t, t, t, true);
        long now = t + 500_000L;
        assertEquals(5000L, f.waitUs(t + 10_000L, now, now, true));
        assertEquals(0, f.waitUs(t + 10_000L, now + 60_000L, now, true));
        for (int i = 2; i < 100; i++) {
            long at = now + 60_000L + i * 16_000L;
            assertEquals("第 " + i + " 帧", 0, f.waitUs(t + i * 10_000L, at, at, true));
        }
    }

    /** 每秒量一次再追的老办法，在假视频层上错开的样子和真电视日志一样：加深时声音晚两百多，收回时声音早、之后又反过来。 */
    @Test
    public void oneSecondLoopLagsLikeTheTv() {
        assertTrue("加深 " + oldBack.worst(11000, 14000), oldBack.worst(11000, 14000) > 150);
        int seen = 0;
        for (int v : oldBack.reported) seen = Math.max(seen, v);
        assertEquals("真电视读到 255", 255, Math.max(seen, 0), 70);
        assertTrue("收回 " + oldBack.worst(33000, 44000), oldBack.worst(33000, 44000) > 50);
    }

    @Test
    public void pictureMovesWithTheSound() {
        assertEquals("只断头两次", 2, newBack.breaks());
        // 停顿刚开始、两边都快放完的那 0.1 秒会差七八十，老办法也一样
        assertTrue("停顿 " + newBack.worst(7000, 11300), newBack.worst(7000, 11300) <= 100);
        assertTrue("加深 " + newBack.worst(11300, 20000), newBack.worst(11300, 20000) <= 80);
        assertTrue("加深稳住 " + newBack.mean(20000, 34000), newBack.mean(20000, 34000) <= 15);
        assertTrue("收回和之后 " + newBack.worst(34000, 48000), newBack.worst(34000, 48000) <= 50);
        assertTrue("收完 " + newBack.mean(44000, 48000), newBack.mean(44000, 48000) <= 15);
        assertTrue("收回来了 " + newBack.stats.audioLatencyMs, newBack.stats.audioLatencyMs < 280);
    }

    @Test
    public void pictureFollowsUpToTheCap() {
        // 假输出每 85ms 整块取，盖住 500 要存 690，超过上限：每次断一小截（AudioLowLatencyStallTest#quality500BreaksShort）
        assertTrue("断 " + new500.breaks(), new500.breaks() <= 6);
        assertTrue("停顿、加深 " + new500.worst(7000, 29000), new500.worst(7000, 29000) <= 100);
        assertTrue("稳住 " + new500.mean(20000, 29000), new500.mean(20000, 29000) <= 15);
    }

    @Test
    public void switchingModesWhileDeep() {
        // 跟手存到 500 时只差一点就盖不住 350，切过去以后每次停顿还断十来毫秒，一次停顿最多一处
        assertTrue("换模式不多断 " + switchBreaks, switchBreaks <= 3);
        assertEquals("不重建", 1, newSwitch.sinks.size());
        assertTrue("切到 quality 半秒内对上 " + newSwitch.worst(16600, 24400), newSwitch.worst(16600, 24400) <= 80);
        // 切回去两秒内画面不再等加深的声音：回到比基准早六十毫秒上下
        long latency = newSwitch.audioTargetAtEndMs() - newSwitch.mean(26500, 29000);
        assertTrue("画面延迟 " + latency, latency <= 200);
    }

    private static void sleepUntil(long us) throws InterruptedException {
        long wait = us - Protocol.nowUs();
        if (wait > 0) Thread.sleep(wait / 1000, (int) (wait % 1000) * 1000);
    }

    /** 像说话：1.2 秒有声、0.9 秒空隙（低底噪，不是全零）。 */
    private static Message voice(long ptsUs, long ptsMs) {
        int amp = ptsMs % 2100 < 1200 ? 5000 : 40;
        byte[] pcm = new byte[480 * 4];
        for (int i = 0; i < 480; i++) {
            short v = (short) (amp * Math.sin(2 * Math.PI * 440 * (ptsMs / 1e3 + i / 48000.0)));
            pcm[4 * i] = pcm[4 * i + 2] = (byte) v;
            pcm[4 * i + 1] = pcm[4 * i + 3] = (byte) (v >> 8);
        }
        return new Message(Protocol.AUDIO_DATA, 0, ptsUs, pcm);
    }
}
