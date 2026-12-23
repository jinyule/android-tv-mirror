package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.BeforeClass;
import org.junit.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 「网络慢」的门槛用每秒数据回放（BEHAVIOR-SPEC 第 53、64 节）。数据在 resources/slownet.tsv，苹果版读同一份；
 * 真机那几段在第 16、22 秒开始变慢，其余的在第 16 秒。
 */
public class SlowNetReplayTest {
    private static final class Segment {
        long warmupMs;
        int expected;
        final List<SlowNetJudge.Sample> samples = new ArrayList<>();
    }

    private static final Map<String, Segment> ALL = new LinkedHashMap<>();

    @BeforeClass
    public static void load() throws IOException {
        ALL.clear();
        Segment seg = null;
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                SlowNetReplayTest.class.getResourceAsStream("/slownet.tsv"), StandardCharsets.UTF_8))) {
            for (String line; (line = in.readLine()) != null; ) {
                String[] f = line.split("\t");
                if (f[0].equals("seg")) {
                    ALL.put(f[1], seg = new Segment());
                    seg.warmupMs = Long.parseLong(f[2]);
                    seg.expected = f[3].equals("-") ? -1 : Integer.parseInt(f[3]);
                } else if (f[0].equals("s")) {
                    seg.samples.add(new SlowNetJudge.Sample(f[1], Integer.parseInt(f[2]), Integer.parseInt(f[3]),
                            Long.parseLong(f[4]), f[5].equals("1"), Long.parseLong(f[6]), Long.parseLong(f[7]),
                            f[8].equals("1"), Long.parseLong(f[9]), Long.parseLong(f[10])));
                }
            }
        }
    }

    /** 第几秒起算慢（从 1 数），没有返回 -1。 */
    private static int firstSlow(String name) {
        Segment seg = ALL.get(name);
        SlowNetJudge j = new SlowNetJudge();
        if (seg.warmupMs > 0) j.reset(0, seg.warmupMs);
        for (int i = 0; i < seg.samples.size(); i++) {
            j.tick(i * 1000L, seg.samples.get(i));
            if (j.slow()) return i + 1;
        }
        return -1;
    }

    @Test
    public void sameAnswerAsRecorded() {
        assertTrue(ALL.size() > 25);
        for (Map.Entry<String, Segment> e : ALL.entrySet()) {
            assertEquals(e.getKey(), e.getValue().expected, firstSlow(e.getKey()));
        }
    }

    /** 真慢的两段（以前第 27、32 秒才说）：变慢后第 6 秒说。 */
    @Test
    public void realSlowPeriodsAreReportedWithinEightSeconds() {
        assertTrue(firstSlow("真机-真慢一") <= 16 + 7);
        assertTrue(firstSlow("真机-真慢二") <= 22 + 7);
        for (String mode : new String[] {"跟手", "观影"}) {
            for (String net : new String[] {"r4", "r2"}) {
                int at = firstSlow(mode + "-" + net);
                assertTrue(mode + net + " 第 " + at + " 秒", at >= 16 && at <= 16 + 7);
            }
        }
    }

    /** 普通抖动 2～9 秒就恢复，正常网络 5 分钟：一次都不说。 */
    @Test
    public void shortDipsAndGoodNetworkAreNot() {
        for (String name : new String[] {"真机-抖一下", "真机-抖一下-当作一直用满", "真机-降到六成", "真机-刚连上降一下-当作一直用满",
                "跟手-正常五分钟", "观影-正常五分钟", "跟手-jit", "观影-jit", "跟手-one500", "观影-one500", "跟手-mute-ok",
                "观影-mute-ok"}) {
            assertEquals(name, -1, firstSlow(name));
        }
    }

    /** 每 3 秒停一下：停 350 毫秒以上两种模式都说，没开声音也说。以前观影从头到尾不说。 */
    @Test
    public void repeatedStallsAreReported() {
        for (String mode : new String[] {"跟手", "观影"}) {
            for (String net : new String[] {"s350", "s500", "s800", "mute-s500"}) {
                int at = firstSlow(mode + "-" + net);
                assertTrue(mode + net + " 第 " + at + " 秒", at > 16 && at <= 16 + 9);
            }
        }
    }
}
