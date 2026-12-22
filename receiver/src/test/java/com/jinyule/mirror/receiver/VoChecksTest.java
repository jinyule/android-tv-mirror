package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import org.junit.Test;

/** 视频层管线纯逻辑：R5 追帧次数、R8 PTS 回绕、M2 卡住判定、R7 本地 HTTP。 */
public class VoChecksTest {
    private static final long WRAP_TICKS = 1L << 33;

    private static long ticksToUs(long ticks) {
        return ticks * 1000L / 90L;
    }

    // ---------------- R8 ----------------

    @Test
    public void pipeLatencyNormal() {
        long base = 5000000L;
        // 写出到 1000ms，正在显示 900ms
        assertEquals(100000L, VoChecks.pipeLatencyUs(base + 1000000L, base, 900), 1000L);
    }

    @Test
    public void pipeLatencySurvivesPtsWrap() {
        long base = 123456789L;
        // 会话已经跑了 2^33 个 90kHz 节拍（约 26.5 小时）再多 100ms；TS 里的 PTS 回绕，/proc/msp 显示的是回绕后的 50ms
        long written = base + ticksToUs(WRAP_TICKS + 9000);
        long dispMs = 4500 / 90;
        assertEquals(50000L, VoChecks.pipeLatencyUs(written, base, dispMs), 1500L);
    }

    @Test
    public void pipeLatencyJustBeforeDisplayWraps() {
        long base = 0;
        // 写出的已经回绕（100ms 后），显示的还在回绕前 10ms
        long written = ticksToUs(WRAP_TICKS + 9000);
        long dispMs = (WRAP_TICKS - 900) / 90;
        assertEquals(110000L, VoChecks.pipeLatencyUs(written, base, dispMs), 1500L);
    }

    /**
     * O6：发送端卡顿后追帧那一秒，/proc/msp 间歇读到 SrcPTS = 0xffffffff（.97、.98 实测）。
     * 它不是显示时刻：当真值算，管线延迟约等于开播以来的时长（这里 380 秒），要当作这一拍没有显示 PTS。
     */
    @Test
    public void invalidSrcPtsIsNotADisplayTime() {
        long base = 7000000L;
        long written = base + 380000000L; // 开播 380 秒
        long raw = 0xffffffffL;
        long naive = VoChecks.pipeLatencyUs(written, base, raw);
        assertTrue("按真值算是几百秒：" + naive, naive > 300000000L);
        assertEquals(-1, VoChecks.validDispPtsMs(raw));
        assertEquals(-1, VoChecks.validDispPtsMs(-1));
    }

    @Test
    public void validSrcPtsPassesThrough() {
        assertEquals(0, VoChecks.validDispPtsMs(0));
        assertEquals(376945, VoChecks.validDispPtsMs(376945));
        // 回绕前最后的毫秒值仍然合法
        long last = (WRAP_TICKS - 1) / 90;
        assertEquals(last, VoChecks.validDispPtsMs(last));
    }

    // ---------------- R5 ----------------

    @Test
    public void thirdCatchupWithin20sFallsBack() {
        VoChecks.CatchupCounter c = new VoChecks.CatchupCounter();
        assertFalse(c.record(1000000L));
        assertFalse(c.record(6000000L));
        assertTrue("DESIGN：20 秒内第 3 次追帧退回", c.record(11000000L));
    }

    @Test
    public void catchupsSpreadOutDoNotFallBack() {
        VoChecks.CatchupCounter c = new VoChecks.CatchupCounter();
        assertFalse(c.record(1000000L));
        assertFalse(c.record(12000000L));
        assertFalse("第 1 次和第 3 次相隔 21 秒", c.record(22000000L));
        assertTrue("第 2、3、4 次在 20 秒内", c.record(25000000L));
    }

    @Test
    public void catchupAtTimeZeroCounts() {
        VoChecks.CatchupCounter c = new VoChecks.CatchupCounter();
        assertFalse(c.record(0));
        assertFalse(c.record(1));
        assertTrue(c.record(2));
    }

    // ---------------- M2 ----------------

    @Test
    public void writeBlockedOverThresholdIsStall() {
        assertFalse("没在写", VoChecks.writeStalled(10000000L, 0));
        assertFalse("写了 2 秒", VoChecks.writeStalled(10000000L, 8000000L));
        assertTrue("写了 2.6 秒还没返回", VoChecks.writeStalled(10000000L, 7400000L));
    }

    @Test
    public void prepareTimeoutJudgedOutsidePlayerThread() {
        assertFalse("没有在创建的播放器", VoChecks.prepareTimedOut(10000000L, 0, false));
        assertFalse("创建 4 秒", VoChecks.prepareTimedOut(10000000L, 6000000L, false));
        assertTrue("创建 5.1 秒还没就绪", VoChecks.prepareTimedOut(10000000L, 4900000L, false));
        assertFalse("已就绪", VoChecks.prepareTimedOut(10000000L, 1000000L, true));
    }

    @Test
    public void playerThreadHeartbeat() {
        assertFalse(VoChecks.playerThreadStuck(10000000L, 0));
        assertFalse(VoChecks.playerThreadStuck(10000000L, 9000000L));
        assertTrue(VoChecks.playerThreadStuck(10000000L, 6900000L));
    }

    // ---------------- R7 ----------------

    @Test
    public void onlyExactRandomPathIsServed() {
        String path = "/live-0123456789abcdef.ts";
        assertTrue(VoChecks.isStreamRequest("GET " + path + " HTTP/1.1", path));
        assertTrue(VoChecks.isStreamRequest("HEAD " + path + " HTTP/1.0", path));
        assertFalse("旧的固定路径", VoChecks.isStreamRequest("GET /live.ts HTTP/1.1", path));
        assertFalse(VoChecks.isStreamRequest("GET /x" + path + " HTTP/1.1", path));
        assertFalse(VoChecks.isStreamRequest("GET " + path + "?a=1 HTTP/1.1", path));
        assertFalse(VoChecks.isStreamRequest("POST " + path + " HTTP/1.1", path));
        assertFalse(VoChecks.isStreamRequest(null, path));
    }

    @Test
    public void requestHeadParsed() throws IOException {
        String req = "GET /live-x.ts HTTP/1.1\r\nHost: 127.0.0.1\r\nUser-Agent: HiPlayer\r\n\r\n";
        assertEquals("GET /live-x.ts HTTP/1.1",
                VoChecks.readRequestHead(new ByteArrayInputStream(req.getBytes("ISO-8859-1")), 8192));
        assertNull(VoChecks.readRequestHead(new ByteArrayInputStream(new byte[0]), 8192));
    }

    @Test
    public void requestHeadOver8KbRejected() throws IOException {
        StringBuilder sb = new StringBuilder("GET /live-x.ts HTTP/1.1\r\n");
        for (int i = 0; i < 200; i++) sb.append("X-Pad-").append(i).append(": ").append("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa\r\n");
        sb.append("\r\n");
        try {
            VoChecks.readRequestHead(new ByteArrayInputStream(sb.toString().getBytes("ISO-8859-1")), 8192);
            fail("请求头超过 8KB 应断开");
        } catch (IOException expected) {
            // 预期
        }
        // 一行很长、没有换行
        byte[] longLine = new byte[100000];
        java.util.Arrays.fill(longLine, (byte) 'a');
        try {
            VoChecks.readRequestHead(new ByteArrayInputStream(longLine), 8192);
            fail("没有换行的超长请求行应断开");
        } catch (IOException expected) {
            // 预期
        }
    }

    // ---------------- 联调 O1：断流恢复后的追帧 ----------------

    @Test
    public void catchupsAfterStallRecoveryAreExcused() {
        VoChecks.CatchupCounter c = new VoChecks.CatchupCounter();
        long t = 100000000L;
        assertFalse(c.record(t));
        c.onStallRecovered(t + 1000000L);
        // 现场：恢复后 2、4、6 秒连追三次（发送端补发积压），不该退回
        assertFalse(c.record(t + 3000000L));
        assertFalse(c.record(t + 5000000L));
        assertFalse(c.record(t + 7000000L));
        // 豁免期（20 秒）过了还要连追三次：照常退回
        long after = t + 1000000L + VoChecks.STALL_EXCUSE_US;
        assertFalse(c.record(after));
        assertFalse(c.record(after + 2000000L));
        assertTrue(c.record(after + 4000000L));
    }

    @Test
    public void stallRecoveryClearsEarlierCatchups() {
        VoChecks.CatchupCounter c = new VoChecks.CatchupCounter();
        assertFalse(c.record(0));
        assertFalse(c.record(1000000L));
        c.onStallRecovered(2000000L);
        long after = 2000000L + VoChecks.STALL_EXCUSE_US;
        assertFalse("断流前的两次不再算", c.record(after));
        assertFalse(c.record(after + 1000000L));
        assertTrue(c.record(after + 2000000L));
    }

    @Test
    public void stallGapDetection() {
        assertFalse("第一条数据", VoChecks.resumedAfterStall(0, 5000000L));
        assertFalse(VoChecks.resumedAfterStall(5000000L, 5000000L + VoChecks.STALL_GAP_US - 1));
        assertTrue(VoChecks.resumedAfterStall(5000000L, 5000000L + VoChecks.STALL_GAP_US));
    }
}
