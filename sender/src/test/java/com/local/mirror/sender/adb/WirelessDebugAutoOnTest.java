package com.local.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.local.mirror.sender.adb.WirelessDebugAutoOn.Gate;
import com.local.mirror.sender.adb.WirelessDebugAutoOn.Outcome;
import com.local.mirror.sender.adb.WirelessDebugAutoOn.Writer;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/** 无线调试自动打开（IMPL-SPEC §12.10.13 #24；BEHAVIOR 增补稿 §5）：写入、看 3 秒、按网络记「没被允许」、限频。 */
public class WirelessDebugAutoOnTest {
    /** 可控的系统：读到的值按队列给（空了就重复最后一个），写的结果可设。 */
    private static final class FakeIo implements WirelessDebugAutoOn.Io {
        final Deque<Boolean> reads = new java.util.LinkedList<>();
        Boolean last = Boolean.FALSE;
        boolean writeResult = true;
        RuntimeException writeThrows;
        final List<Writer> writes = new ArrayList<>();

        @Override
        public Boolean read() {
            if (!reads.isEmpty()) last = reads.removeFirst();
            return last;
        }

        @Override
        public boolean write(Writer via) {
            writes.add(via);
            if (writeThrows != null) throw writeThrows;
            return writeResult;
        }
    }

    private static final class MemStore implements WirelessDebugAutoOn.Store {
        String value = "";

        @Override
        public String load() {
            return value;
        }

        @Override
        public void save(String v) {
            value = v;
        }
    }

    private long now = 1_000_000;
    private long slept;
    private final FakeIo io = new FakeIo();
    private final MemStore store = new MemStore();

    private WirelessDebugAutoOn make() {
        return new WirelessDebugAutoOn(io, () -> now, ms -> {
            slept += ms;
            now += ms;
        }, store);
    }

    @Test public void writerPriorityHelperThenAppThenGuide() {
        assertEquals(Writer.HELPER, Writer.pick(true, true));
        assertEquals(Writer.HELPER, Writer.pick(true, false));
        assertEquals(Writer.APP, Writer.pick(false, true));
        assertEquals(Writer.NONE, Writer.pick(false, false));
    }

    @Test public void decideOrder() {
        assertEquals(Gate.DECLINED, WirelessDebugAutoOn.decide(false, Writer.APP, true, false, true, false, 0, 0).gate);
        assertEquals(Gate.NO_WRITER, WirelessDebugAutoOn.decide(true, Writer.NONE, true, false, true, false, 0, 0).gate);
        assertEquals(Gate.UNSUPPORTED, WirelessDebugAutoOn.decide(true, Writer.APP, false, false, true, false, 0, 0).gate);
        assertEquals(Gate.ALREADY_ON, WirelessDebugAutoOn.decide(true, Writer.APP, true, true, true, false, 0, 0).gate);
        assertEquals(Gate.NO_WIFI, WirelessDebugAutoOn.decide(true, Writer.APP, true, false, false, false, 0, 0).gate);
        assertEquals(Gate.NOT_ALLOWED_HERE, WirelessDebugAutoOn.decide(true, Writer.APP, true, false, true, true, 0, 0).gate);
        assertEquals(Gate.GAVE_UP, WirelessDebugAutoOn.decide(true, Writer.APP, true, false, true, false, 3, 999_999).gate);
        assertEquals(Gate.ACT, WirelessDebugAutoOn.decide(true, Writer.HELPER, true, null, true, false, 0, 0).gate);
        WirelessDebugAutoOn.Decision wait = WirelessDebugAutoOn.decide(true, Writer.APP, true, false, true, false, 1, 4_000);
        assertEquals(Gate.WAIT, wait.gate);
        assertEquals(6_000, wait.waitMs);
    }

    @Test public void gapDoublesFrom10sCappedAt5min() {
        assertEquals(0, WirelessDebugAutoOn.gapAfter(0));
        assertEquals(10_000, WirelessDebugAutoOn.gapAfter(1));
        assertEquals(20_000, WirelessDebugAutoOn.gapAfter(2));
        assertEquals(40_000, WirelessDebugAutoOn.gapAfter(3));
        assertEquals(5 * 60_000, WirelessDebugAutoOn.gapAfter(6));
        assertEquals(5 * 60_000, WirelessDebugAutoOn.gapAfter(100));
    }

    @Test public void staysOnForThreeSecondsMeansOn() throws InterruptedException {
        WirelessDebugAutoOn a = make();
        io.reads.add(false); // gate 读到关着
        io.last = false;
        io.reads.add(true);
        assertEquals(Outcome.ON, a.request(true, Writer.APP, true, true, "bssid:aa"));
        assertEquals(WirelessDebugAutoOn.SETTLE_MS, slept);
        assertEquals(1, io.writes.size());
        assertEquals(Writer.APP, io.writes.get(0));
        assertFalse(a.isBlocked("bssid:aa"));
    }

    @Test public void unreadableAfterWriteCountsAsOn() throws InterruptedException {
        WirelessDebugAutoOn a = make();
        io.reads.add(false);
        io.reads.add(null);
        assertEquals(Outcome.ON, a.request(true, Writer.APP, true, true, "n"));
    }

    @Test public void revertedWithinThreeSecondsRecordsNetworkAndStops() throws InterruptedException {
        WirelessDebugAutoOn a = make();
        io.reads.add(false); // gate
        io.reads.add(true);  // 刚写完
        io.reads.add(true);  // 250 ms
        io.reads.add(false); // 500 ms 被拨回
        assertEquals(Outcome.NOT_ALLOWED, a.request(true, Writer.APP, true, true, "bssid:aa"));
        assertEquals(500, slept);
        assertTrue(a.isBlocked("bssid:aa"));
        assertEquals("bssid:aa", store.value);
        // 同一个网络不再写，过了限频也不写
        now += 10 * 60_000;
        assertEquals(Outcome.NOT_ALLOWED, a.request(true, Writer.APP, true, true, "bssid:aa"));
        assertEquals(1, io.writes.size());
        // 换了网络可以写
        a.reset();
        io.reads.add(false);
        io.reads.add(true);
        assertEquals(Outcome.ON, a.request(true, Writer.APP, true, true, "bssid:bb"));
        assertEquals(2, io.writes.size());
    }

    @Test public void immediateRevertAndRefusedWriteBothRecordNetwork() throws InterruptedException {
        WirelessDebugAutoOn a = make();
        io.reads.add(false);
        io.reads.add(false);
        assertEquals(Outcome.NOT_ALLOWED, a.request(true, Writer.APP, true, true, "x"));
        assertEquals(0, slept);
        assertTrue(a.isBlocked("x"));
        // 写入返回失败（协调者 12-19：同样按 notAllowed 记）
        io.writeResult = false;
        now += 60_000;
        assertEquals(Outcome.REFUSED, a.request(true, Writer.HELPER, true, true, "y"));
        assertTrue(a.isBlocked("y"));
        assertEquals("写入返回失败", a.refusal());
        // 抛异常
        io.writeResult = true;
        io.writeThrows = new SecurityException("no permission");
        now += 60_000;
        assertEquals(Outcome.REFUSED, a.request(true, Writer.APP, true, true, "z"));
        assertTrue(a.isBlocked("z"));
        assertEquals("no permission", a.refusal());
    }

    @Test public void rateLimitAndGiveUpAfterThreeWrites() throws InterruptedException {
        WirelessDebugAutoOn a = make();
        // 每次都「开了」，但助手没起来、又要写（系统稍后又关掉了）
        io.last = false;
        io.reads.add(false);
        io.reads.add(true);
        assertEquals(Outcome.ON, a.request(true, Writer.APP, true, true, "n"));
        io.reads.add(false);
        assertEquals(Outcome.WAIT, a.request(true, Writer.APP, true, true, "n"));
        assertEquals(1, io.writes.size());
        now += 10_000;
        io.reads.add(false);
        io.reads.add(true);
        assertEquals(Outcome.ON, a.request(true, Writer.APP, true, true, "n"));
        now += 16_000;
        io.reads.add(false);
        assertEquals(Outcome.WAIT, a.request(true, Writer.APP, true, true, "n"));
        now += 1_000;
        io.reads.add(false);
        io.reads.add(true);
        assertEquals(Outcome.ON, a.request(true, Writer.APP, true, true, "n"));
        assertEquals(3, a.writes());
        now += 10 * 60_000;
        io.reads.add(false);
        assertEquals(Outcome.SKIPPED, a.request(true, Writer.APP, true, true, "n"));
        assertEquals(Gate.GAVE_UP, a.gate(true, Writer.APP, true, true, "n").gate);
        assertEquals(3, io.writes.size());
        // 助手起来了 / 用户点了重试：从头算
        a.reset();
        assertEquals(0, a.writes());
        io.reads.add(false);
        assertEquals(Gate.ACT, a.gate(true, Writer.APP, true, true, "n").gate);
    }

    @Test public void skipsWithoutWritingWhenNotWantedOrNoWriter() throws InterruptedException {
        WirelessDebugAutoOn a = make();
        assertEquals(Outcome.SKIPPED, a.request(false, Writer.APP, true, true, "n"));
        assertEquals(Outcome.SKIPPED, a.request(true, Writer.NONE, true, true, "n"));
        assertEquals(Outcome.NO_WIFI, a.request(true, Writer.APP, true, false, "n"));
        assertEquals(Outcome.UNSUPPORTED, a.request(true, Writer.APP, false, true, "n"));
        io.last = true;
        assertEquals(Outcome.ON, a.request(true, Writer.APP, true, true, "n"));
        assertTrue(io.writes.isEmpty());
        assertEquals(Outcome.ON, a.last());
    }

    @Test public void blockedNetworksPersistAndAreBounded() throws InterruptedException {
        store.value = "bssid:old,gw:192.168.1.1/24";
        WirelessDebugAutoOn a = make();
        assertTrue(a.isBlocked("bssid:old"));
        assertTrue(a.isBlocked("gw:192.168.1.1/24"));
        assertFalse(a.isBlocked(null));
        // 用户在这个网络上亲手打开了：不再记它
        a.sawOn("bssid:old");
        assertFalse(a.isBlocked("bssid:old"));
        assertEquals("gw:192.168.1.1/24", store.value);
        for (int i = 0; i < WirelessDebugAutoOn.MAX_NETWORKS + 4; i++) {
            a.reset();
            io.reads.add(false);
            io.reads.add(false);
            assertEquals(Outcome.NOT_ALLOWED, a.request(true, Writer.APP, true, true, "n" + i));
        }
        assertEquals(WirelessDebugAutoOn.MAX_NETWORKS, a.blockedNetworks().size());
        assertFalse(a.isBlocked("gw:192.168.1.1/24"));
        assertTrue(a.isBlocked("n" + (WirelessDebugAutoOn.MAX_NETWORKS + 3)));
        // 重新读回来一样
        WirelessDebugAutoOn b = make();
        assertEquals(a.blockedNetworks(), b.blockedNetworks());
        // 解除配对全部清掉
        b.clearAll();
        assertTrue(b.blockedNetworks().isEmpty());
        assertEquals("", store.value);
        assertNull(b.last());
    }

    @Test public void nullNetworkIsNeverRecorded() throws InterruptedException {
        WirelessDebugAutoOn a = make();
        io.reads.add(false);
        io.reads.add(false);
        assertEquals(Outcome.NOT_ALLOWED, a.request(true, Writer.APP, true, true, null));
        assertTrue(a.blockedNetworks().isEmpty());
    }

    @Test public void networkKeyPrefersBssid() {
        assertEquals("bssid:aa:bb:cc:dd:ee:ff", WirelessDebugSwitch.key("AA:BB:CC:DD:EE:FF", "192.168.1.1", 24));
        assertEquals("gw:192.168.1.1/24", WirelessDebugSwitch.key(WirelessDebugSwitch.REDACTED_BSSID, "192.168.1.1", 24));
        assertEquals("gw:10.0.0.1/-1", WirelessDebugSwitch.key(null, "10.0.0.1", -1));
        assertNull(WirelessDebugSwitch.key("", null, 24));
        assertNull(WirelessDebugSwitch.key(WirelessDebugSwitch.REDACTED_BSSID, "", 24));
    }
}
