package com.jinyule.mirror.tools.testsender;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.PairQr;
import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.testing.FakeQrTv;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** testsender pairqr 对着假电视（common 的测试夹具 FakeQrTv）跑一遍；同时也是 FakeQrTv 本身的用法示例。 */
public class PairQrCommandTest {
    FakeQrTv tv;
    ByteArrayOutputStream buf;
    PrintStream out;

    @Before
    public void setUp() throws Exception {
        tv = FakeQrTv.start();
        buf = new ByteArrayOutputStream();
        out = new PrintStream(buf, true, "UTF-8");
    }

    @After
    public void tearDown() {
        tv.close();
    }

    String output() {
        return new String(buf.toByteArray(), StandardCharsets.UTF_8);
    }

    int run(String... args) {
        return PairQrCommand.main(args, out);
    }

    @Test(timeout = 20000)
    public void showThenHoldThenHidePaired() throws Exception {
        int rc = run("show", "--host", tv.host(), "--port", "" + tv.port(), "--name", "Mac", "--id", "mac-1",
                "--hold", "0.5", "--end-why", "paired");
        assertEquals(output(), 0, rc);
        assertEquals(2, tv.received().size());
        PairQr.Show s = tv.lastShow();
        assertEquals("Mac", s.name);
        assertEquals("mac-1", s.id);
        assertEquals(300_000L, s.ttlMs);
        assertTrue("随机生成的内容是镜投的格式", s.qr.startsWith("WIFI:T:ADB;S:studio-"));
        assertEquals("和镜投一样 42 字节（版本 3-M）", 42, s.qr.length());
        assertEquals(Protocol.PAIR_QR_WHY_PAIRED, tv.lastHide().why);
        String o = output();
        assertTrue(o, o.contains("shown"));
        assertTrue(o, o.contains("why=phone"));
        assertFalse("不打印二维码内容", o.contains(s.qr));
    }

    @Test(timeout = 20000)
    public void tvSideHideEndsShow() throws Exception {
        Thread t = new Thread(() -> {
            try {
                tv.awaitReceived(1, 5000);
                Thread.sleep(300);
            } catch (InterruptedException ignored) {
            }
            tv.hideFromTv(Protocol.PAIR_QR_WHY_USER);
        });
        t.start();
        int rc = run("show", "--host", tv.host(), "--port", "" + tv.port());
        assertEquals(0, rc);
        assertTrue(output(), output().contains("why=user"));
    }

    @Test(timeout = 20000)
    public void refusedBusy() {
        tv.refuse(Protocol.PAIR_QR_WHY_BUSY);
        assertEquals(3, run("show", "--host", tv.host(), "--port", "" + tv.port()));
        assertTrue(output(), output().contains("why=busy"));
    }

    @Test(timeout = 20000)
    public void oldTvClosesWithoutReply() {
        tv.mode(FakeQrTv.Mode.OLD_TV);
        assertEquals(4, run("show", "--host", tv.host(), "--port", "" + tv.port()));
        assertTrue(output(), output().contains("老电视"));
    }

    @Test(timeout = 20000)
    public void hideOnNewConnection() throws Exception {
        assertEquals(0, run("hide", "--host", tv.host(), "--port", "" + tv.port(), "--sid", "abcdefgh12", "--id", "x"));
        assertTrue("对不上当前码：gone", output().contains("why=gone"));
    }

    @Test
    public void badArgs() {
        assertEquals(2, run());
        assertEquals(2, run("blink", "--host", "h"));
        assertEquals(2, run("show"));
        assertEquals(2, run("show", "--host", "h", "--qr", "nope"));
        assertEquals(2, run("hide", "--host", "h", "--sid", "BAD", "--id", "x"));
        assertEquals(2, run("show", "--host", "h", "--end-why", "nah"));
        assertTrue(PairQr.isValidQr(PairQrCommand.randomQr()));
    }
}
