package com.jinyule.mirror.receiver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

/**
 * 用差网络里录下的到达时刻回放声音存货的规则（不走真线程，瞬间跑完）。每行一档：每 10ms 一块声音，数字是它比采集晚多少毫秒
 * 送到电视。录法：投屏发送端 → 本机限速 / 定时停顿的转发 → 接收端，第 8～28 秒网络差，其余正常。
 *
 * <p>输出端按 5.0 电视算：HAL 85ms，每 85ms 整块取一次，平均要提前约 128ms 拿到声音。
 */
public class AudioCushionReplayTest {
    private static final long MS = 1000L;
    private static final long BASE = 200 * MS;
    private static final long QBASE = 220 * MS;
    private static final long OUT_WORST = 170 * MS;
    private static final double OUT_MS = 128;
    private static final long HAL_US = 85 * MS;

    /** 一场的结果：每次断声的时刻（秒）、经过的最大目标、结束时的延迟。 */
    private static final class Result {
        final List<Double> breaks = new ArrayList<>();
        double breakMs;
        long maxTarget = BASE;
        double latency = 200;
        boolean deepAtEnd;
        double releasedAt = -1;
        int lates;
        int cuts;

        int after(double sec) {
            int n = 0;
            for (double b : breaks) if (b > sec) n++;
            return n;
        }

        @Override public String toString() {
            return "晚到 " + lates + "，切 " + cuts + "，断 " + breaks.size() + " 次 / " + Math.round(breakMs) + "ms，时刻 " + breaks + "，最深 " + maxTarget / 1000
                    + "，结束延迟 " + Math.round(latency) + "，收完 " + releasedAt;
        }
    }

    private static int[] trace(String name) throws Exception {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                AudioCushionReplayTest.class.getResourceAsStream("/audio-late-traces.txt"), StandardCharsets.UTF_8))) {
            for (String l; (l = r.readLine()) != null; ) {
                if (!l.startsWith(name + ":")) continue;
                String[] p = l.substring(name.length() + 1).trim().split(" ");
                int[] v = new int[p.length];
                for (int i = 0; i < p.length; i++) v[i] = Integer.parseInt(p[i]);
                return v;
            }
        }
        throw new AssertionError("没有 " + name);
    }

    /** 末尾补 quietSec 秒正常网络。cushion 为 null 时是不加深的老做法：断过就跳回 200。 */
    private static Result play(String name, AudioCushion c, int quietSec) throws Exception {
        return play(name, c, quietSec, BASE);
    }

    /** baseUs 是 {@link #QBASE} 时按 quality 算：只晚到一次不跳，多出来的慢慢追回。 */
    private static Result play(String name, AudioCushion c, int quietSec, long baseUs) throws Exception {
        boolean q = baseUs == QBASE;
        int[] late = trace(name);
        int n = late.length;
        late = Arrays.copyOf(late, n + quietSec * 100);
        Arrays.fill(late, n, late.length, 12);
        Result r = new Result();
        r.maxTarget = baseUs;
        r.latency = baseUs / 1000.0;
        double prevArrive = Double.NaN;
        double skipMs = 0;
        int measureAt = 0;
        double worst = 0;
        double worstAt = -1e9;
        for (int i = 0; i < late.length; i++) {
            double arrive = i * 10 + late[i];
            long now = (long) (arrive * 1000) + 1000000L;
            boolean wasDeep = c != null && c.deepened();
            boolean gap = AudioPipeline.isLate((long) ((arrive - prevArrive) * 1000), 0);
            // 量准了才判断赶不赶得上：起播 3 秒后、断过 1.1 秒后
            boolean missed = i > 300 && i > measureAt && AudioPipeline.isMissed(late[i] * MS, (long) (r.latency * 1000) - HAL_US, 0);
            // 同一次迟到里又更晚了，接着报
            boolean worse = arrive - worstAt < 1000 && late[i] > worst + 10;
            if (gap || missed || worse) {
                worst = arrive - worstAt < 1000 ? Math.max(worst, late[i]) : late[i];
                worstAt = arrive;
            }
            if (c != null && (gap || missed || worse)) {
                r.lates++;
                c.late(now, late[i] * MS, OUT_WORST, baseUs, (long) (r.latency * 1000));
            }
            prevArrive = arrive;
            long target = baseUs + (c == null ? 0 : c.extraUs());
            r.maxTarget = Math.max(r.maxTarget, target);
            if (skipMs >= 10) { // 开头跳过的块不播
                skipMs -= 10;
                continue;
            }
            double resume = late[i] + OUT_MS;
            if (resume > r.latency) {
                r.breakMs += resume - r.latency;
                measureAt = i + (gap ? 80 : 110);
                double at = i / 100.0;
                if (r.breaks.isEmpty() || at - r.breaks.get(r.breaks.size() - 1) > 1) r.breaks.add(at);
                // 一口气送来的才在接上的地方跳；一块比一块晚的先变深，量稳了再说
                double skip = !gap || q && (c == null || !c.deepened()) ? 0 : c == null ? Math.max(0, resume - 200) : c.skipOnResume((long) (resume * 1000), target) / 1000.0;
                // 加深了还差的，在断口上补足（最多 120ms）
                double pad = c != null && c.phase() == AudioCushion.HOLDING
                        ? Math.max(0, Math.min(120, target / 1000.0 - resume)) : 0;
                r.breakMs += pad;
                r.latency = resume - skip + pad;
                skipMs = skip;
            }
            double err = r.latency - target / 1000.0;
            double before = r.latency;
            if (c != null) {
                // 变速：加深、收回每 10ms 最多 0.2ms，平时 0.1ms
                if (c.phase() == AudioCushion.HOLDING && err < 0) r.latency += Math.min(0.2, -err);
                else if (c.phase() == AudioCushion.RELEASING && err > 0) r.latency -= Math.min(0.2, err);
            }
            if (q && (c == null || c.phase() == AudioCushion.STEADY) && err > 0) {
                r.latency -= Math.min(0.2, err); // 追回期
            } else if (i > measureAt && (c == null || c.phase() == AudioCushion.STEADY) && err > 60) {
                r.latency = target / 1000.0; // 切一刀
                r.cuts++;
            } else if (c == null || c.phase() == AudioCushion.STEADY) r.latency -= Math.max(-0.1, Math.min(0.1, err));
            if (c != null) {
                c.tick(now, err * 1000, Math.round((before - r.latency) * 1000));
                if (wasDeep && !c.deepened()) r.releasedAt = i / 100.0;
            }
        }
        r.deepAtEnd = c != null && c.deepened();
        return r;
    }

    private static Result[] both(String name) throws Exception {
        Result[] r = {play(name, null, 0), play(name, new AudioCushion(), 45)};
        System.out.println(name + "\n  不加深：" + r[0] + "\n  加深：" + r[1]);
        return r;
    }

    @Test
    public void goodNetworkIsExactlyAsBefore() throws Exception {
        AudioCushion c = new AudioCushion();
        Result r = play("ok", c, 45);
        assertEquals(0, r.breaks.size());
        assertEquals("一毫秒都不多", BASE, r.maxTarget);
        assertEquals(200, r.latency, 0.01);
    }

    /** 5 分钟正常网络，安卓、苹果发送端各一段：一次都不算晚到。 */
    @Test
    public void fiveGoodMinutesNeverTrigger() throws Exception {
        for (String name : new String[] {"five-android", "five-ios"}) {
            assertTrue(trace(name).length >= 30000);
            Result r = play(name, new AudioCushion(), 0);
            assertEquals(name + " " + r, 0, r.lates);
            assertEquals(name, BASE, r.maxTarget);
            assertEquals(name, 200, r.latency, 0.01);
        }
    }

    @Test
    public void stall200() throws Exception {
        Result[] r = both("s200");
        assertTrue("老做法每次都断", r[0].breaks.size() >= 6);
        assertTrue("只断头两次：" + r[1], r[1].breaks.size() <= 2);
        released(r[1]);
    }

    @Test
    public void stall350() throws Exception {
        Result[] r = both("s350");
        assertTrue("老做法每次都断", r[0].breaks.size() >= 6);
        assertTrue("只断头两次：" + r[1], r[1].breaks.size() <= 2);
        released(r[1]);
    }

    /** 停 500 超过封顶 500 能盖的：每次还断，但总时长少四成多；封顶 700 才只断头两次。 */
    @Test
    public void stall500() throws Exception {
        Result[] r = both("s500");
        assertTrue(r[1] + "", r[1].breakMs < r[0].breakMs * 0.6);
        assertTrue(r[1].maxTarget <= 500 * MS);
        Result wide = play("s500", new AudioCushion(700 * MS), 45);
        System.out.println("  封顶 700：" + wide + "\n  封顶 600：" + play("s500", new AudioCushion(600 * MS), 45));
        assertTrue(wide + "", wide.breaks.size() <= 2);
        released(r[1]);
    }

    @Test
    public void slowLink() throws Exception {
        Result[] r = both("r4");
        assertTrue(r[1] + "", r[1].breaks.size() <= r[0].breaks.size());
        released(r[1]);
    }

    @Test
    public void slowLinkWithJitter() throws Exception {
        Result[] r = both("j4");
        assertTrue(r[1] + "", r[1].breaks.size() <= r[0].breaks.size());
        assertTrue("零碎的小抖动照旧归平时那条慢规则：" + r[1], r[1].maxTarget <= 300 * MS);
        assertFalse(r[1].deepAtEnd);
    }

    private static Result[] quality(String name) throws Exception {
        Result[] r = {play(name, null, 0, QBASE), play(name, new AudioCushion(AudioCushion.QUALITY_CAP_US), 70, QBASE)};
        System.out.println("观影 " + name + "\n  只追回：" + r[0] + "\n  加深：" + r[1]
                + "\n  封顶 700：" + play(name, new AudioCushion(700 * MS), 70, QBASE));
        assertTrue(r[1].maxTarget <= 620 * MS);
        assertFalse("网络好了 70 秒以后收干净：" + r[1], r[1].deepAtEnd);
        if (name.startsWith("s")) assertEquals(220, r[1].latency, 4); // 限速那几段慢规则会多留几十毫秒
        return r;
    }

    @Test
    public void qualityStalls() throws Exception {
        for (String name : new String[] {"s200", "s350", "s500"}) {
            Result[] r = quality(name);
            assertTrue("只追回时每次都断 " + r[0], r[0].breaks.size() >= 5);
            assertTrue("加深后断得少 " + r[1], r[1].breakMs < r[0].breakMs * 0.8);
            if (!name.equals("s500")) assertTrue("只断头两次 " + r[1], r[1].breaks.size() <= 2);
        }
        for (String name : new String[] {"j4", "j4q-android", "j4q-ios"}) quality(name);
    }

    /** 观影时录的 5 分钟正常网络，安卓、苹果发送端各一段：一次都不算晚到，一毫秒不多。 */
    @Test
    public void qualityGoodMinutesNeverTrigger() throws Exception {
        for (String name : new String[] {"fiveq-android", "fiveq-ios"}) {
            assertTrue(trace(name).length >= 30000);
            Result r = play(name, new AudioCushion(AudioCushion.QUALITY_CAP_US), 0, QBASE);
            assertEquals(name + " " + r, 0, r.lates);
            assertEquals(name, QBASE, r.maxTarget);
            assertEquals(name, 220, r.latency, 0.01);
        }
    }

    private static void released(Result r) {
        assertFalse("网络好了 45 秒以后收干净：" + r, r.deepAtEnd);
        assertEquals(200, r.latency, 4);
    }
}
