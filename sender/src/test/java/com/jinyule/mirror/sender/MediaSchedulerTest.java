package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * DAY2-review2 M1：音频低延迟、视频不饿死。用模拟时间的写线程（链路按固定速率写出）跑 {@link MediaScheduler}：
 * 链路比音频码率还慢时音频队列一直非空，修前「有音频就发音频」视频（含 codec config、关键帧）永远发不出去。
 */
public class MediaSchedulerTest {
    private static final int AUDIO_BYTES = 1936; // 10ms 48k 立体声 + 消息头
    private static final long AUDIO_QUEUE_LIMIT = 256 << 10;

    private static final class Item {
        final String name;
        final int bytes;
        final long enqueueUs;
        long sentUs = -1;

        Item(String name, int bytes, long enqueueUs) {
            this.name = name;
            this.bytes = bytes;
            this.enqueueUs = enqueueUs;
        }
    }

    /** 模拟：音频每 10ms 一块；videoAt 里的视频到点入队；链路 bytesPerSec；跑到 untilUs。 */
    private static final class Sim {
        final List<Item> videoPlan = new ArrayList<>();
        final List<Item> sent = new ArrayList<>();
        long maxAudioWaitUs;
        long audioBytesSent;
        long videoBytesSent;

        void run(MediaScheduler sch, boolean oldPolicy, long bytesPerSec, long untilUs) {
            ArrayDeque<Item> audioQ = new ArrayDeque<>();
            ArrayDeque<Item> videoQ = new ArrayDeque<>();
            long audioQueued = 0;
            long nextAudioUs = 0;
            int vi = 0;
            long t = 0;
            while (t < untilUs) {
                while (nextAudioUs <= t) {
                    if (audioQueued + AUDIO_BYTES <= AUDIO_QUEUE_LIMIT) {
                        audioQ.add(new Item("A" + nextAudioUs / 1000, AUDIO_BYTES, nextAudioUs));
                        audioQueued += AUDIO_BYTES;
                    }
                    nextAudioUs += 10_000;
                }
                while (vi < videoPlan.size() && videoPlan.get(vi).enqueueUs <= t) videoQ.add(videoPlan.get(vi++));
                if (audioQ.isEmpty() && videoQ.isEmpty()) {
                    long next = nextAudioUs;
                    if (vi < videoPlan.size()) next = Math.min(next, videoPlan.get(vi).enqueueUs);
                    t = next;
                    continue;
                }
                boolean audio = oldPolicy ? !audioQ.isEmpty() : sch.pickAudio(!audioQ.isEmpty(), !videoQ.isEmpty(), t);
                Item it;
                if (audio) {
                    it = audioQ.poll();
                    audioQueued -= it.bytes;
                    if (!oldPolicy) sch.onAudioTaken(it.bytes);
                    maxAudioWaitUs = Math.max(maxAudioWaitUs, t - it.enqueueUs);
                    audioBytesSent += it.bytes;
                } else {
                    it = videoQ.poll();
                    videoBytesSent += it.bytes;
                }
                t += it.bytes * 1_000_000L / bytesPerSec;
                it.sentUs = t;
                sent.add(it);
            }
        }

        Item video(String name) {
            for (Item i : videoPlan) if (i.name.equals(name)) return i;
            throw new AssertionError(name);
        }

        String videoOrder() {
            StringBuilder sb = new StringBuilder();
            for (Item i : sent) if (!i.name.startsWith("A")) sb.append(i.name).append(',');
            return sb.toString();
        }
    }

    private static Sim slowLinkWithVideo() {
        Sim sim = new Sim();
        // 200ms 时编码器重建：codec config、关键帧、之后每 33ms 一个 8KB 的帧
        sim.videoPlan.add(new Item("C", 100, 200_000));
        sim.videoPlan.add(new Item("K", 30 << 10, 200_000));
        for (int i = 1; i <= 10; i++) sim.videoPlan.add(new Item("P" + i, 8 << 10, 200_000 + i * 33_000L));
        return sim;
    }

    /** 链路 120KB/s（低于音频约 194KB/s）：音频一直占满队列，视频仍按时到、顺序不变。修前视频一条都发不出去。 */
    @Test
    public void videoIsNotStarvedWhenAudioKeepsTheQueueFull() {
        Sim old = slowLinkWithVideo();
        old.run(null, true, 120_000, 3_000_000);
        assertEquals("修前：视频一条都发不出去", "", old.videoOrder());

        Sim sim = slowLinkWithVideo();
        sim.run(new MediaScheduler(), false, 120_000, 3_000_000);
        Item c = sim.video("C");
        Item k = sim.video("K");
        assertTrue("codec config 入队后 150ms 内发出，实际 " + (c.sentUs - c.enqueueUs) / 1000 + "ms",
                c.sentUs >= 0 && c.sentUs - c.enqueueUs <= 150_000);
        // 关键帧 30KB 在这条链路上本身要写 256ms，前面最多再让音频连续发 100ms
        assertTrue("关键帧入队后 500ms 内写完，实际 " + (k.sentUs - k.enqueueUs) / 1000 + "ms",
                k.sentUs >= 0 && k.sentUs - k.enqueueUs <= 500_000);
        assertTrue("视频顺序不变：" + sim.videoOrder(), sim.videoOrder().startsWith("C,K,P1,P2,P3,"));
        // 音频仍占大头（每让一次视频前至少连续发 100ms）
        assertTrue("音频占写出字节的一半以上：音频 " + sim.audioBytesSent + " 视频 " + sim.videoBytesSent,
                sim.audioBytesSent > sim.videoBytesSent);
    }

    /** 快链路（2MB/s）、视频一下涌来 1MB：音频照样插队，最多等一条视频的写出时间（这里 8KB 约 4ms）再加一点。 */
    @Test
    public void audioStillJumpsQueuedVideoOnFastLink() {
        Sim sim = new Sim();
        for (int i = 0; i < 128; i++) sim.videoPlan.add(new Item("V" + i, 8 << 10, 100_000));
        sim.run(new MediaScheduler(), false, 2_000_000, 1_500_000);
        assertTrue("音频最多等 10ms，实际 " + sim.maxAudioWaitUs / 1000 + "ms", sim.maxAudioWaitUs <= 10_000);
        assertEquals("视频全部发出", 128, sim.videoOrder().split(",").length);
    }

    /** 规则本身：视频空 → 音频；音频空 → 视频；都有时音频连续 100ms 或 64KB 后让一次视频。 */
    @Test
    public void quotaRules() {
        MediaScheduler s = new MediaScheduler();
        assertTrue(s.pickAudio(true, false, 0));
        assertFalse(s.pickAudio(false, true, 0));
        long t = 1_000_000;
        assertTrue(s.pickAudio(true, true, t));
        s.onAudioTaken(AUDIO_BYTES);
        assertTrue(s.pickAudio(true, true, t + 99_000));
        s.onAudioTaken(AUDIO_BYTES);
        assertFalse("连续 100ms 后让视频", s.pickAudio(true, true, t + 100_000));
        assertTrue("让过一次后重新计", s.pickAudio(true, true, t + 101_000));
        long bytes = 0;
        while (bytes < MediaScheduler.AUDIO_BURST_BYTES) {
            s.onAudioTaken(AUDIO_BYTES);
            bytes += AUDIO_BYTES;
            if (bytes < MediaScheduler.AUDIO_BURST_BYTES) assertTrue(s.pickAudio(true, true, t + 102_000));
        }
        assertFalse("连续 64KB 后让视频", s.pickAudio(true, true, t + 103_000));
        assertTrue("视频空了不计配额", s.pickAudio(true, false, t + 104_000));
    }

    @Test public void virtualDisplayAllowsUpTo100msLead() {
        long now = 1_000_000_000L;
        long gap = 31_333_333L;
        org.junit.Assert.assertEquals(now + 100_000_000L,
                FramePacer.presentationNs(now + 100_000_000L, now, 0, gap));
        org.junit.Assert.assertEquals(now,
                FramePacer.presentationNs(now + 100_000_001L, now, 0, gap));
        org.junit.Assert.assertEquals(now - 200_000_001L,
                FramePacer.presentationNs(now - 200_000_001L, now, 0, gap));
    }

    @Test public void frameTimeProperty() {
        com.jinyule.mirror.proto.testing.Prop.forAll("frame time", 200, r -> {
            long interval = 1_000_000_000L / r.nextInt(24, 120);
            long gap = interval - Math.min(2_000_000L, interval / 12);
            long now = r.nextLong(1_000_000_000L, 5_000_000_000_000L);
            long previous = 0;
            for (int i = 0; i < 120; ++i, now += interval) {
                long capture = now - 1_000_000;
                long audioUs = AudioPipeline.blockPtsUs(true, 480, capture + 10_000_000, 0, now);
                long stamp = i == 40 ? Long.MAX_VALUE : capture;
                long pts = FramePacer.presentationNs(stamp, now, previous, gap);
                // 120fps 的容差不到 1ms，第 41 帧仍须满足最小间隔，第 42 帧完全追上。
                long expected = i == 40 ? now : i == 41 ? Math.max(capture, now - interval + gap) : capture;
                org.junit.Assert.assertEquals(expected, pts);
                org.junit.Assert.assertTrue(pts - previous >= gap);
                org.junit.Assert.assertTrue(Math.abs(pts / 1000 - audioUs) <= 1000);
                previous = pts;
            }
            org.junit.Assert.assertEquals(now + 16_000_000,
                    FramePacer.presentationNs(now + 16_000_000, now, previous, gap));
            org.junit.Assert.assertEquals(previous + gap, FramePacer.presentationNs(1, now, previous, gap));
        });
    }
}
