package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/** 第 66 节：先用哪个名字、哪些算没起过名、怎么清理；什么时候去读电视的本机名称（假的钟和假的回答）。 */
public class TvOwnNameTest {
    private static String pick(String own, String deviceName) {
        return DeviceInfo.displayName(own, deviceName, "Skyworth", "8H00");
    }

    @Before
    @After
    public void clear() {
        TvOwnName.setForTest(null);
    }

    @Test
    public void ownNameThenDeviceNameThenModel() {
        assertEquals("示例电视", pick("示例电视", "另一个名字"));
        assertEquals("另一个名字", pick(null, "另一个名字"));
        assertEquals("另一个名字", pick(" ", "另一个名字"));
        assertEquals("Skyworth 8H00", pick(null, null));
        assertEquals("没起过名时电视也这么回答，和它的设置页一致", "客厅电视", pick("客厅电视", "另一个名字"));
    }

    @Test
    public void defaultsDoNotCount() {
        for (String d : new String[] {"", " \n\t", "Living Room 1_", "Living Room 1_7", "Living Room 1_0000", "未命名",
                "Untitled", "untitled", "8H00", "Skyworth 8H00", "skyworth 8h00", " 8H00 "}) {
            assertEquals("[" + d + "]", "Skyworth 8H00", pick(null, d));
            assertEquals("[" + d + "]", "示例电视", pick(d, "示例电视"));
        }
        // 只是长得像，是用户自己起的
        for (String n : new String[] {"Living Room", "Living Room 1", "Living Room 1_00000", "Living Room 1_a", "8H00 书房"}) {
            assertEquals(n, pick(n, null));
        }
    }

    @Test
    public void cleaned() {
        assertEquals("示 例", pick(" 示\r\n \u0000例\u200f ", null));
        assertEquals("完整的表情留着", "示例📺", pick("示例📺", null));
        assertEquals("半个表情去掉", "示例电视", pick("示例\uD83D电视\uDCFA", null));
        assertEquals("只有半个表情等于没起名", "Skyworth 8H00", pick("\uD83D", null));
        String s24 = "一二三四五六七八九十一二三四五六七八九十一二三四";
        assertEquals(s24, pick(s24, null));
        assertEquals("多的截掉，不加省略号", s24, pick(s24 + "五六", null));
        assertEquals("按字算，不把表情切成两半", 48, pick(repeat("📺", 30), null).length());
        // 手机名那边照旧
        assertEquals(repeat("手", 30) + "…", TakeoverPolicy.sanitizeName(repeat("手", 31), ""));
    }

    private static String repeat(String s, int n) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(s);
        return sb.toString();
    }

    // ---------------- 什么时候读 ----------------

    private static final class FakeScheduler implements TvOwnName.Scheduler {
        long now = 1_000_000;
        private final List<Runnable> tasks = new ArrayList<>();
        private final List<Long> at = new ArrayList<>();

        @Override
        public void postDelayed(Runnable r, long ms) {
            tasks.add(r);
            at.add(now + Math.max(0, ms));
        }

        @Override
        public void cancel(Runnable r) {
            for (int i = tasks.size() - 1; i >= 0; i--) {
                if (tasks.get(i) == r) {
                    tasks.remove(i);
                    at.remove(i);
                }
            }
        }

        @Override
        public long nowMs() {
            return now;
        }

        void advance(long ms) {
            long end = now + ms;
            while (true) {
                int next = -1;
                for (int i = 0; i < at.size(); i++) if (at.get(i) <= end && (next < 0 || at.get(i) < at.get(next))) next = i;
                if (next < 0) break;
                now = Math.max(now, at.remove(next));
                tasks.remove(next).run();
            }
            now = end;
        }
    }

    private final FakeScheduler clock = new FakeScheduler();
    private String answer;
    private boolean fail;
    private int reads;
    private Runnable whileReading;

    private final TvOwnName names = new TvOwnName(() -> {
        reads++;
        String a = answer;
        if (whileReading != null) whileReading.run();
        if (fail) throw new SecurityException("示例");
        return a;
    }, clock);

    @Test
    public void readsOnceAtStart() {
        answer = "示例电视";
        names.request(0, false);
        clock.advance(10 * 60_000);
        assertEquals("示例电视", TvOwnName.get());
        assertEquals("读到就不再问", 1, reads);
    }

    /** 开机时电视还没准备好：隔一会儿再试；一直没有就停，不一直问。 */
    @Test
    public void retriesThenGivesUp() {
        names.request(0, false);
        clock.advance(2_999);
        assertEquals(1, reads);
        assertNull(TvOwnName.get());
        clock.advance(1);
        assertEquals(2, reads);
        fail = true;
        clock.advance(60 * 60_000);
        assertEquals("出错和没读到一样", 1 + TvOwnName.RETRY_MS.length, reads);
        // 停了以后电视说改名了，照样再读
        fail = false;
        answer = "示例电视";
        names.onChanged();
        clock.advance(TvOwnName.MERGE_MS);
        assertEquals("示例电视", TvOwnName.get());
    }

    @Test
    public void readyLater() {
        names.request(0, false);
        clock.advance(5_000);
        answer = "示例电视";
        clock.advance(10_000);
        assertEquals("示例电视", TvOwnName.get());
        int n = reads;
        clock.advance(10 * 60_000);
        assertEquals(n, reads);
    }

    @Test
    public void changesAreMerged() {
        answer = "示例电视";
        names.request(0, false);
        clock.advance(60_000);
        answer = "新名字";
        for (int i = 0; i < 5; i++) {
            names.onChanged();
            clock.advance(50);
        }
        assertEquals("还没到时候", 1, reads);
        clock.advance(TvOwnName.MERGE_MS);
        assertEquals("新名字", TvOwnName.get());
        assertEquals("几条只读一次", 2, reads);
    }

    /** 谁都能发这条广播：一直发，名字照样会读到，也不会一直问。 */
    @Test
    public void floodIsLimited() {
        names.request(0, false);
        answer = "示例电视";
        for (int i = 0; i < 1000; i++) {
            names.onChanged();
            clock.advance(10);
        }
        assertEquals("示例电视", TvOwnName.get());
        assertTrue("10 秒里读了 " + reads + " 次", reads <= 6);
    }

    /** 等着重试（可能要等两分钟）时改了名：马上读。 */
    @Test
    public void changeCutsRetryWait() {
        names.request(0, false);
        clock.advance(3_000 + 10_000 + 30_000 + 60_000 + 1_000);
        int n = reads;
        answer = "示例电视";
        names.onChanged();
        clock.advance(TvOwnName.MIN_GAP_MS);
        assertEquals("示例电视", TvOwnName.get());
        assertEquals(n + 1, reads);
    }

    @Test
    public void changeDuringReadIsNotLost() {
        answer = "示例电视";
        whileReading = () -> {
            whileReading = null;
            answer = "新名字";
            names.onChanged();
        };
        names.request(0, false);
        clock.advance(TvOwnName.MIN_GAP_MS);
        assertEquals("新名字", TvOwnName.get());
        assertEquals(2, reads);
    }

    /** 以前读到过，这次没读到：留着原来的，名字不来回跳。 */
    @Test
    public void failureKeepsLastName() {
        answer = "示例电视";
        names.request(0, false);
        clock.advance(60_000);
        fail = true;
        names.onChanged();
        clock.advance(60 * 60_000);
        assertEquals("示例电视", TvOwnName.get());
    }

    @Test
    public void nothingAfterStop() {
        answer = "示例电视";
        names.request(0, false);
        names.stop();
        names.onChanged();
        clock.advance(60_000);
        assertEquals(0, reads);
        assertNull(TvOwnName.get());
    }

    @Test
    public void lateAnswerAfterStopIsDropped() {
        answer = "示例电视";
        whileReading = names::stop;
        names.request(0, false);
        clock.advance(60_000);
        assertEquals(1, reads);
        assertNull(TvOwnName.get());
    }
}
