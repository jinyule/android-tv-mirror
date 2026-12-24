package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/** 第 67 节：电视的本机名称怎么清理、什么时候去读、存不存（假的钟和假的回答）。 */
public class TvOwnNameTest {
    private final TextStorage.Memory saved = new TextStorage.Memory();

    @Before
    @After
    public void clear() {
        TvOwnName.resetForTest();
    }

    private static String got() {
        return TvOwnName.get(null);
    }

    /** 电视回答 raw 时用什么名字；null = 当作没有名字。 */
    private String cleaned(String raw) {
        clear();
        saved.save("");
        answer = raw;
        names.begin(null);
        clock.advance(TvOwnName.MIN_GAP_MS);
        names.stop();
        assertEquals("存的和用的一样", got() == null ? "" : got(), saved.load());
        return got();
    }

    @Test
    public void cleaned() {
        assertEquals("示 例", cleaned(" 示\r\n \u0000例\u200f "));
        assertEquals("完整的表情留着", "示例📺", cleaned("示例📺"));
        assertEquals("半个表情去掉", "示例电视", cleaned("示例\uD83D电视\uDCFA"));
        assertNull("只有半个表情等于没起名", cleaned("\uD83D"));
        assertNull(cleaned(" \n\t"));
        String s24 = "一二三四五六七八九十一二三四五六七八九十一二三四";
        assertEquals(s24, cleaned(s24));
        assertEquals("多的截掉，不加省略号", s24, cleaned(s24 + "五六"));
        assertEquals("按字算，不把表情切成两半", 48, cleaned(repeat("📺", 30)).length());
        assertEquals("没起过名时电视也这么回答，和它的设置页一致", "客厅电视", cleaned("客厅电视"));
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

        /** 读的「线程」：hold 时先攒着，像卡住了一样。 */
        boolean hold;
        final List<Runnable> stuck = new ArrayList<>();

        @Override
        public void inThread(Runnable r) {
            if (hold) stuck.add(r);
            else r.run();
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
    }, clock, saved);

    @Test
    public void readsOnceAtStart() {
        answer = "示例电视";
        names.begin(null);
        clock.advance(10 * 60_000);
        assertEquals("示例电视", got());
        assertEquals("读到就不再问", 1, reads);
    }

    /** 开机时电视还没准备好：隔一会儿再试；一直没有就停，不一直问。 */
    @Test
    public void retriesThenGivesUp() {
        names.begin(null);
        clock.advance(2_999);
        assertEquals(1, reads);
        assertNull(got());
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
        assertEquals("示例电视", got());
    }

    @Test
    public void readyLater() {
        names.begin(null);
        clock.advance(5_000);
        answer = "示例电视";
        clock.advance(10_000);
        assertEquals("示例电视", got());
        int n = reads;
        clock.advance(10 * 60_000);
        assertEquals(n, reads);
    }

    @Test
    public void changesAreMerged() {
        answer = "示例电视";
        names.begin(null);
        clock.advance(60_000);
        answer = "新名字";
        for (int i = 0; i < 5; i++) {
            names.onChanged();
            clock.advance(50);
        }
        assertEquals("还没到时候", 1, reads);
        clock.advance(TvOwnName.MERGE_MS);
        assertEquals("新名字", got());
        assertEquals("几条只读一次", 2, reads);
    }

    /** 谁都能发这条广播：一直发，名字照样会读到，也不会一直问。 */
    @Test
    public void floodIsLimited() {
        names.begin(null);
        answer = "示例电视";
        for (int i = 0; i < 1000; i++) {
            names.onChanged();
            clock.advance(10);
        }
        assertEquals("示例电视", got());
        assertTrue("10 秒里读了 " + reads + " 次", reads <= 6);
    }

    /** 等着重试（可能要等两分钟）时改了名：马上读。 */
    @Test
    public void changeCutsRetryWait() {
        names.begin(null);
        clock.advance(3_000 + 10_000 + 30_000 + 60_000 + 1_000);
        int n = reads;
        answer = "示例电视";
        names.onChanged();
        clock.advance(TvOwnName.MIN_GAP_MS);
        assertEquals("示例电视", got());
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
        names.begin(null);
        clock.advance(TvOwnName.MIN_GAP_MS);
        assertEquals("新名字", got());
        assertEquals(2, reads);
    }

    /** 以前读到过，这次没读到：留着原来的，名字不来回跳。 */
    @Test
    public void failureKeepsLastName() {
        answer = "示例电视";
        names.begin(null);
        clock.advance(60_000);
        fail = true;
        names.onChanged();
        clock.advance(60 * 60_000);
        assertEquals("示例电视", got());
    }

    @Test
    public void nothingAfterStop() {
        answer = "示例电视";
        names.begin(null);
        names.stop();
        names.onChanged();
        clock.advance(60_000);
        assertEquals(0, reads);
        assertNull(got());
    }

    /** 停下时正在读：读到的照样留着（下次启动用得上），不再接着问。 */
    @Test
    public void answerAfterStopIsKeptButNoMoreReads() {
        answer = "示例电视";
        whileReading = names::stop;
        names.begin(null);
        names.onChanged();
        clock.advance(60_000);
        assertEquals(1, reads);
        assertEquals("示例电视", got());
        assertEquals("示例电视", saved.load());
    }

    // ---------------- 存 ----------------

    @Test
    public void savesOnlyWhenItChanges() {
        answer = "示例电视";
        names.begin(null);
        clock.advance(5_000);
        assertEquals("示例电视", saved.load());
        saved.save("没动过");
        names.onChanged();
        clock.advance(5_000);
        assertEquals("名字没变就不写盘", "没动过", saved.load());
        fail = true;
        names.onChanged();
        clock.advance(60 * 60_000);
        assertEquals("没读到不动存的", "没动过", saved.load());
        fail = false;
        answer = "";
        names.onChanged();
        clock.advance(5_000);
        assertNull("明确说没有", got());
        assertEquals("", saved.load());
    }

    // ---------------- 对方一直不回答 ----------------

    @Test
    public void oneStuckReaderWhateverAsks() {
        clock.hold = true;
        names.begin(null);
        clock.advance(100);
        for (int i = 0; i < 20; i++) {
            names.stop();
            names.begin(null);
            names.ask(0, false);
            clock.advance(60_000);
        }
        assertEquals("不是电视说改名了，卡多久都不再开", 1, clock.stuck.size());
        // 回来以后补问一次
        clock.hold = false;
        answer = "示例电视";
        clock.stuck.remove(0).run();
        clock.advance(60_000);
        assertEquals("示例电视", got());
        assertEquals(2, reads);
    }

    @Test
    public void renameWhileStuckAsksAgainAfterTenMinutes() {
        clock.hold = true;
        names.begin(null);
        clock.advance(60_000);
        names.onChanged();
        clock.advance(TvOwnName.STUCK_MS - 60_000 - 1);
        assertEquals("还没卡够久", 1, clock.stuck.size());
        clock.advance(1);
        assertEquals(2, clock.stuck.size());
        for (int i = 0; i < 20; i++) {
            names.onChanged();
            clock.advance(TvOwnName.STUCK_MS);
        }
        assertEquals("到顶不再开", 2, clock.stuck.size());
        // 旧的先回来：过时了，不用
        clock.hold = false;
        answer = "旧名字";
        Runnable old = clock.stuck.remove(0);
        old.run();
        assertNull(got());
        answer = "新名字";
        clock.stuck.remove(0).run();
        clock.advance(60_000);
        assertEquals("新名字", got());
    }

    /** 卡了一会儿自己回来了：不用等满 10 分钟，也不会到时候又多问一次。 */
    @Test
    public void answeredBeforeTenMinutes() {
        clock.hold = true;
        names.begin(null);
        clock.advance(60_000);
        names.onChanged();
        clock.advance(1_000);
        clock.hold = false;
        answer = "示例电视";
        clock.stuck.remove(0).run();
        clock.advance(TvOwnName.MIN_GAP_MS);
        assertEquals(2, reads);
        clock.advance(60 * 60_000);
        assertEquals(2, reads);
    }
}
