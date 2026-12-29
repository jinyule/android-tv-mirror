package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.MessageReader;
import com.jinyule.mirror.proto.MessageWriter;
import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.ProtocolFields;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * 回环上走一遍 MirrorService 的握手流程（readHello → admit → accept/reject → activate）：
 * 换手机要确认、批准后替换、替换时先等旧会话的管线停完（Q1）、旧连接收到 BYE replaced。
 */
public class MirrorHubTakeoverTest {
    private ServerSocket server;
    private final List<Socket> clients = new ArrayList<Socket>();
    private final List<Session> sessions = new ArrayList<Session>();
    /** 这个类测的是换手机：来的都是电视记住的手机（第 51 节；第一次来访在 {@link FirstVisitHubTest}）。 */
    private final TrustStore remembered = new TrustStore(new TextStorage.Memory(), "tv-test-1");

    @Before
    public void setUp() throws IOException {
        server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        MirrorHub.resetTakeoverForTest();
        MirrorHub.useTrustStore(remembered);
    }

    @After
    public void tearDown() throws IOException {
        for (Session s : sessions) s.close("测试结束", false);
        for (Session s : sessions) s.awaitStopped(3000);
        for (Socket c : clients) c.close();
        server.close();
    }

    /** 手机端：连上、发前导和 HELLO，返回读 HELLO_ACK 用的 reader（读之前要先让电视端握手）。 */
    private MessageReader phone(String id, String name) throws IOException {
        return phone(id, name, null);
    }

    /** extra：HELLO 里另带的字段（如 waitMs / waitLeftMs）。 */
    private MessageReader phone(String id, String name, KeyValues extra) throws IOException {
        remembered.remember(id, name, "", 0);
        Socket c = new Socket("127.0.0.1", server.getLocalPort());
        clients.add(c);
        MessageWriter w = new MessageWriter(c.getOutputStream());
        w.writePreamble();
        KeyValues kv = new KeyValues().put("proto", Protocol.VERSION).put("name", name);
        if (id != null) kv.put("id", id);
        if (extra != null) for (java.util.Map.Entry<String, String> e : extra.asMap().entrySet()) kv.put(e.getKey(), e.getValue());
        w.write(Message.kv(Protocol.HELLO, kv));
        return new MessageReader(c.getInputStream());
    }

    /** 电视端：和 MirrorService.handleConnection 相同的流程；被拒时返回 null。 */
    private static final TvIdentity TV = new TvIdentity("电视", "1920x1080", "avc", "tv-test-1");

    private Session tvAccept() throws IOException {
        Session s = new Session(server.accept());
        sessions.add(s);
        s.readHello();
        TakeoverPolicy.Decision d = MirrorHub.admit(s);
        if (!d.accepted()) {
            MirrorHub.reject(s, TV, 1000000, d);
            return null;
        }
        s.acceptHello(TV, 1000000);
        MirrorHub.activate(s);
        return s;
    }

    private static Message next(MessageReader r, int type) throws IOException {
        if (type == Protocol.HELLO_ACK) r.readPreamble();
        while (true) {
            Message m = r.read();
            if (m == null) return null;
            if (m.type == type) return m;
        }
    }

    @Test(timeout = 20000)
    public void otherPhoneNeedsConfirmThenReplacesAfterOldStops() throws Exception {
        MessageReader a = phone("A", "手机A");
        Session sa = tvAccept();
        assertNotNull("电视空闲时直接接受", sa);
        assertEquals(1, next(a, Protocol.HELLO_ACK).kv().getInt("accepted", -1));
        assertSame(sa, MirrorHub.current());

        // 同一台手机断线重连：直接接受（替换旧连接）
        // 另一台手机：要电视确认
        MessageReader b = phone("B", "手机B");
        assertNull(tvAccept());
        KeyValues ackB = next(b, Protocol.HELLO_ACK).kv();
        assertEquals(0, ackB.getInt("accepted", -1));
        assertEquals(Protocol.REASON_NEED_CONFIRM, ackB.get("reason", ""));
        assertTrue(MirrorHub.takeoverPromptVisible());
        assertEquals("手机B", MirrorHub.takeoverPromptName());
        assertSame("被要求确认时不动当前投屏", sa, MirrorHub.current());
        assertFalse(sa.isClosed());

        // 电视上按确认键，手机 B 重试
        assertTrue(MirrorHub.approveTakeover());
        MessageReader b2 = phone("B", "手机B");
        Session sb = tvAccept();
        assertNotNull("批准后接受", sb);
        assertEquals(1, next(b2, Protocol.HELLO_ACK).kv().getInt("accepted", -1));
        assertSame(sb, MirrorHub.current());
        assertTrue("旧会话被关闭", sa.isClosed());
        assertTrue("新会话启动前旧会话的管线已经停完（Q1）", sa.awaitStopped(0));
        Message bye = next(a, Protocol.BYE);
        assertNotNull(bye);
        assertEquals(Protocol.BYE_REPLACED, bye.kv().get("reason", ""));

        // 同一台手机（B）断线重连：直接接受
        MessageReader b3 = phone("B", "手机B");
        Session sb3 = tvAccept();
        assertNotNull(sb3);
        assertEquals(1, next(b3, Protocol.HELLO_ACK).kv().getInt("accepted", -1));
        assertTrue(sb.isClosed());
    }

    @Test(timeout = 20000)
    public void deniedPhoneGetsDenied() throws Exception {
        MessageReader a = phone("A2", "手机A");
        Session sa = tvAccept();
        assertNotNull(sa);
        next(a, Protocol.HELLO_ACK);
        MessageReader c = phone("C", "手机C");
        assertNull(tvAccept());
        assertEquals(Protocol.REASON_NEED_CONFIRM, next(c, Protocol.HELLO_ACK).kv().get("reason", ""));
        assertTrue(MirrorHub.denyTakeover());
        MessageReader c2 = phone("C", "手机C");
        assertNull(tvAccept());
        assertEquals(Protocol.REASON_DENIED, next(c2, Protocol.HELLO_ACK).kv().get("reason", ""));
        assertSame(sa, MirrorHub.current());
    }

    /** N1：admit 只占待接管槽位，current 要等 activate 里旧会话停完才换；N5：cancelAdmit 退还批准。 */
    @Test(timeout = 20000)
    public void admitDoesNotSwitchCurrentAndCancelRefundsApproval() throws Exception {
        MessageReader a = phone("A3", "手机A");
        Session sa = tvAccept();
        assertNotNull(sa);
        next(a, Protocol.HELLO_ACK);

        MessageReader d = phone("D", "手机D");
        assertNull(tvAccept());
        next(d, Protocol.HELLO_ACK);
        assertTrue(MirrorHub.approveTakeover());

        // 手机 D 重试：被接受，但 HELLO_ACK 还没发、旧会话还没停之前，current 仍是旧会话
        phone("D", "手机D");
        Session sd = new Session(server.accept());
        sessions.add(sd);
        sd.readHello();
        assertTrue(MirrorHub.admit(sd).accepted());
        assertSame("admit 不应提前把 current 换成未启动的新会话", sa, MirrorHub.current());
        // HELLO_ACK 发送失败
        MirrorHub.cancelAdmit(sd);
        assertSame(sa, MirrorHub.current());
        assertFalse(sa.isClosed());

        // 再重试：批准已退还，不用再确认
        MessageReader d3 = phone("D", "手机D");
        Session sd3 = tvAccept();
        assertNotNull("cancelAdmit 后批准应退还", sd3);
        assertEquals(1, next(d3, Protocol.HELLO_ACK).kv().getInt("accepted", -1));
        assertSame(sd3, MirrorHub.current());
        assertTrue(sa.isClosed());
    }

    // ---------------- UI 重设计第 1 轮（BEHAVIOR-SPEC A10、A13、A15、A26、P3、P6） ----------------

    /** P3 / P6：HELLO_ACK 带 pipeline 和 tvId；A33：名字原样（不加前缀）。 */
    @Test(timeout = 20000)
    public void helloAckCarriesPipelineAndTvId() throws Exception {
        MessageReader a = phone("P1", "手机P");
        assertNotNull(tvAccept());
        KeyValues ack = next(a, Protocol.HELLO_ACK).kv();
        String pipeline = ProtocolFields.pipeline(ack);
        assertTrue("pipeline 必须是 vo 或 codec，实际 " + pipeline,
                Protocol.PIPELINE_VO.equals(pipeline) || Protocol.PIPELINE_CODEC.equals(pipeline));
        assertEquals("tv-test-1", ProtocolFields.tvId(ack));
        assertEquals("电视", ack.get("name", ""));
    }

    /** A26 / P4：按返回拒绝后的 denied 带 denyScope=busy 和 60 秒窗口的剩余。 */
    @Test(timeout = 20000)
    public void deniedAckCarriesScopeAndRetryAfter() throws Exception {
        MessageReader a = phone("Q1", "手机A");
        assertNotNull(tvAccept());
        next(a, Protocol.HELLO_ACK);
        MessageReader c = phone("Q2", "手机C");
        assertNull(tvAccept());
        next(c, Protocol.HELLO_ACK);
        assertTrue(MirrorHub.denyTakeover());
        MessageReader c2 = phone("Q2", "手机C");
        assertNull(tvAccept());
        KeyValues ack = next(c2, Protocol.HELLO_ACK).kv();
        assertEquals(Protocol.REASON_DENIED, ack.get("reason", ""));
        ProtocolFields.Denial d = ProtocolFields.denial(ack);
        assertFalse("新电视一定带字段", d.legacy);
        assertEquals(Protocol.DENY_SCOPE_BUSY, d.scope);
        assertTrue("剩余应接近 60 秒，实际 " + d.retryAfterMs, d.retryAfterMs > 55000 && d.retryAfterMs <= 60000);
    }

    /**
     * A15：主页键离开时正在提示的手机记为拒绝；电视空闲后它的下一次请求收到 denied（idle，retryAfterMs=0），
     * 送达一次后清除，再请求就直接接受。
     */
    @Test(timeout = 20000)
    public void tvExitDeniesPromptedPhoneOnceWhileIdle() throws Exception {
        MessageReader a = phone("R1", "手机A");
        Session sa = tvAccept();
        assertNotNull(sa);
        next(a, Protocol.HELLO_ACK);
        MessageReader b = phone("R2", "手机B");
        assertNull(tvAccept());
        next(b, Protocol.HELLO_ACK);
        assertTrue(MirrorHub.takeoverPromptVisible());

        // 播放页 exitPlayer 的顺序：先记拒绝，再断开
        MirrorHub.onTvExit();
        MirrorHub.disconnectCurrent(Protocol.BYE_TV_EXIT);
        assertTrue(sa.awaitStopped(3000));
        waitForNoCurrent();
        assertFalse("提示随之收起", MirrorHub.takeoverPromptVisible());

        MessageReader b2 = phone("R2", "手机B");
        assertNull("电视空闲也拒绝", tvAccept());
        KeyValues ack = next(b2, Protocol.HELLO_ACK).kv();
        assertEquals(Protocol.REASON_DENIED, ack.get("reason", ""));
        ProtocolFields.Denial d = ProtocolFields.denial(ack);
        assertTrue(d.isIdle());
        assertEquals(0, d.retryAfterMs);

        MessageReader b3 = phone("R2", "手机B");
        assertNotNull("送达一次后清除，电视空闲时直接接受", tvAccept());
        assertEquals(1, next(b3, Protocol.HELLO_ACK).kv().getInt("accepted", -1));
    }

    /** A15 / 复检 n7：已批准、正在接管（pending）的会话在离开时当场关掉，不再 activate。 */
    @Test(timeout = 20000)
    public void tvExitClosesPendingTakeover() throws Exception {
        MessageReader a = phone("S1", "手机A");
        Session sa = tvAccept();
        assertNotNull(sa);
        next(a, Protocol.HELLO_ACK);
        MessageReader b = phone("S2", "手机B");
        assertNull(tvAccept());
        next(b, Protocol.HELLO_ACK);
        assertTrue(MirrorHub.approveTakeover());

        MessageReader b2 = phone("S2", "手机B");
        Session sb = new Session(server.accept());
        sessions.add(sb);
        sb.readHello();
        assertTrue(MirrorHub.admit(sb).accepted());
        sb.acceptHello(TV, 1000000);
        // 这时按了主页键
        MirrorHub.onTvExit();
        MirrorHub.disconnectCurrent(Protocol.BYE_TV_EXIT);
        assertTrue("正在接管的会话被关掉", sb.isClosed());
        assertEquals(EndReason.Kind.TV_EXIT, sb.endReason().kind);
        MirrorHub.activate(sb);
        assertTrue(sa.awaitStopped(3000));
        waitForNoCurrent();
        assertNull("不再 activate，播放页不会被拉回来", MirrorHub.current());
        assertEquals("旧会话的结束原因仍是离开", EndReason.Kind.TV_EXIT, MirrorHub.lastEnd().kind);
        next(b2, Protocol.HELLO_ACK);
        assertEquals(Protocol.BYE_TV_EXIT, next(b2, Protocol.BYE).kv().get("reason", ""));

        // m2：接管中的会话已经收到 BYE tv_exit（这一轮已终止），按已送达清掉「空闲时也拒绝」；60 秒拒绝照留
        assertFalse(MirrorHub.hasExitDeniedForTest("S2", "127.0.0.1"));
        MessageReader b3 = phone("S2", "手机B");
        assertNotNull("电视空闲时再点开始直接投上", tvAccept());
        assertEquals(1, next(b3, Protocol.HELLO_ACK).kv().getInt("accepted", -1));
    }

    /** m5-3：denied 写不出去（手机已断开）时不算送达，「空闲时也拒绝」标记保留，下一次请求仍被拒一次。 */
    @Test(timeout = 20000)
    public void deniedWriteFailureKeepsMark() throws Exception {
        MessageReader a = phone("V1", "手机A");
        Session sa = tvAccept();
        assertNotNull(sa);
        next(a, Protocol.HELLO_ACK);
        MessageReader b = phone("V2", "手机B");
        assertNull(tvAccept());
        next(b, Protocol.HELLO_ACK);
        MirrorHub.onTvExit();
        MirrorHub.disconnectCurrent(Protocol.BYE_TV_EXIT);
        assertTrue(sa.awaitStopped(3000));
        waitForNoCurrent();

        // 手机 B 重试，电视读完 HELLO 后手机立即断开（RST）
        phone("V2", "手机B");
        Socket phoneSide = clients.get(clients.size() - 1);
        Session sb = new Session(server.accept());
        sessions.add(sb);
        sb.readHello();
        phoneSide.setSoLinger(true, 0);
        phoneSide.close();
        Thread.sleep(200);
        TakeoverPolicy.Decision d = MirrorHub.admit(sb);
        assertTrue(d.denied());
        IOException failed = null;
        for (int i = 0; i < 5 && failed == null; i++) {
            try {
                MirrorHub.reject(sb, TV, 1000000, d);
                Thread.sleep(100);
            } catch (IOException e) {
                failed = e;
            }
        }
        assertNotNull("写已断开的连接应失败", failed);
        assertTrue("没送达，标记保留", MirrorHub.hasExitDeniedForTest("V2", "127.0.0.1"));

        MessageReader b3 = phone("V2", "手机B");
        assertNull(tvAccept());
        assertTrue(ProtocolFields.denial(next(b3, Protocol.HELLO_ACK).kv()).isIdle());
        assertFalse("这次送达了，清掉", MirrorHub.hasExitDeniedForTest("V2", "127.0.0.1"));
    }

    /** 观察 1：主页键离开时当前会话 2 秒没收到任何消息（链路断着），它在重连预算内连回来会被拒一次。 */
    @Test(timeout = 20000)
    public void tvExitMarksStalledCurrentPhone() throws Exception {
        MessageReader a = phone("W1", "手机A");
        Session sa = tvAccept();
        assertNotNull(sa);
        next(a, Protocol.HELLO_ACK);
        // 回环上的假手机不发 PING：等过 2 秒，当前会话就是「链路断着」
        Thread.sleep(MirrorHub.CURRENT_STALL_MARK_US / 1000 + 200);
        MirrorHub.onTvExit();
        MirrorHub.disconnectCurrent(Protocol.BYE_TV_EXIT);
        assertTrue(sa.awaitStopped(3000));
        waitForNoCurrent();
        assertTrue(MirrorHub.hasExitDeniedForTest("W1", "127.0.0.1"));

        MessageReader a2 = phone("W1", "手机A");
        assertNull("连回来被拒一次，播放页不会被拉回桌面", tvAccept());
        assertTrue(ProtocolFields.denial(next(a2, Protocol.HELLO_ACK).kv()).isIdle());
        MessageReader a3 = phone("W1", "手机A");
        assertNotNull("送达后再点开始直接投上", tvAccept());
        next(a3, Protocol.HELLO_ACK);
    }

    /** 观察 1：链路正常时（刚收到过消息）BYE tv_exit 一定送到，不记当前手机。 */
    @Test(timeout = 20000)
    public void tvExitDoesNotMarkHealthyCurrentPhone() throws Exception {
        MessageReader a = phone("W2", "手机A");
        Session sa = tvAccept();
        assertNotNull(sa);
        next(a, Protocol.HELLO_ACK);
        MirrorHub.onTvExit();
        MirrorHub.disconnectCurrent(Protocol.BYE_TV_EXIT);
        assertTrue(sa.awaitStopped(3000));
        waitForNoCurrent();
        assertFalse(MirrorHub.hasExitDeniedForTest("W2", "127.0.0.1"));
        MessageReader a2 = phone("W2", "手机A");
        assertNotNull(tvAccept());
        next(a2, Protocol.HELLO_ACK);
    }

    /** A10：同 id 新连接替换旧会话算断线重连；换手机接管不算；电视按返回结束后再连不算。 */
    @Test(timeout = 20000)
    public void reconnectFlag() throws Exception {
        MessageReader a = phone("T1", "手机A");
        Session s1 = tvAccept();
        assertNotNull(s1);
        assertFalse("第一次连接不算重连", s1.reconnect);
        next(a, Protocol.HELLO_ACK);

        MessageReader a2 = phone("T1", "手机A");
        Session s2 = tvAccept();
        assertNotNull(s2);
        assertTrue("同 id 替换旧会话 = 断线重连", s2.reconnect);
        next(a2, Protocol.HELLO_ACK);

        MirrorHub.disconnectCurrent(Protocol.BYE_USER);
        assertTrue(s2.awaitStopped(3000));
        waitForNoCurrent();
        MessageReader a3 = phone("T1", "手机A");
        Session s3 = tvAccept();
        assertNotNull(s3);
        assertFalse("上一会话是电视按返回结束的，不算重连", s3.reconnect);
        next(a3, Protocol.HELLO_ACK);
    }

    /** A6：HELLO 带的 waitMs 决定提示上的「已请求」起点。 */
    @Test(timeout = 20000)
    public void helloWaitFieldsDrivePromptStart() throws Exception {
        MessageReader a = phone("U1", "手机A");
        assertNotNull(tvAccept());
        next(a, Protocol.HELLO_ACK);
        KeyValues wait = ProtocolFields.putWait(new KeyValues(), 14000, 100000);
        MessageReader b = phone("U2", "手机B", wait);
        long before = Protocol.nowUs();
        assertNull(tvAccept());
        next(b, Protocol.HELLO_ACK);
        TakeoverPolicy.Prompt p = MirrorHub.takeoverPrompt();
        assertTrue(p.visible);
        long elapsedMs = (Protocol.nowUs() - p.startUs) / 1000;
        assertTrue("已请求应约 14 秒，实际 " + elapsedMs, elapsedMs >= 14000 && elapsedMs < 14000 + (Protocol.nowUs() - before) / 1000 + 50);
        assertTrue("有截止时刻", p.deadlineUs > 0);
    }

    private static void waitForNoCurrent() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 3000;
        while (MirrorHub.current() != null && System.currentTimeMillis() < deadline) Thread.sleep(10);
    }

    private static final String BEFORE_SLEEP = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    private static final String AFTER_WAKE = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";

    private void request(String waitId) throws IOException {
        MessageReader phone = phone("B", "手机B", new KeyValues().put("waitId", waitId));
        assertNull(tvAccept());
        assertEquals(Protocol.REASON_NEED_CONFIRM, next(phone, Protocol.HELLO_ACK).kv().get("reason", ""));
    }

    /** 让握手线程停在读完 P8 的位置。调用方控制 MirrorHub.cancelRequest 和其他连接的先后。 */
    private Session pendingCancel(String waitId) throws IOException {
        Socket c = new Socket("127.0.0.1", server.getLocalPort());
        clients.add(c);
        MessageWriter w = new MessageWriter(c.getOutputStream());
        w.writePreamble();
        KeyValues bye = new KeyValues().put("reason", Protocol.BYE_USER).put("id", "B");
        if (waitId != null) bye.put("waitId", waitId);
        w.write(Message.kv(Protocol.BYE, bye));
        Session s = new Session(server.accept());
        sessions.add(s);
        s.readHello();
        assertTrue(s.isCancelRequest());
        return s;
    }

    @Test(timeout = 10000)
    public void delayedSleepCancellationCannotEraseWakeApproval() throws Exception {
        phone("A", "手机A");
        assertNotNull(tvAccept());
        request(BEFORE_SLEEP);
        Session delayed = pendingCancel(BEFORE_SLEEP);
        request(AFTER_WAKE);
        assertTrue(MirrorHub.approveTakeover());
        MirrorHub.cancelRequest(delayed);
        MirrorHub.cancelRequest(pendingCancel(null));
        MirrorHub.cancelRequest(pendingCancel("bad"));
        phone("B", "手机B", new KeyValues().put("waitId", AFTER_WAKE));
        assertNotNull("旧撤回不得抹掉亮屏后刚给的批准", tvAccept());
    }

    @Test(timeout = 10000)
    public void currentCancellationStillWorksAfterStaleOrMalformedBye() throws Exception {
        phone("A", "手机A");
        assertNotNull(tvAccept());
        request(AFTER_WAKE);
        for (String stale : new String[]{BEFORE_SLEEP, null, "", "bad", AFTER_WAKE.toUpperCase(java.util.Locale.ROOT)}) {
            MirrorHub.cancelRequest(pendingCancel(stale));
            assertTrue(MirrorHub.takeoverPromptVisible());
        }
        MirrorHub.cancelRequest(pendingCancel(AFTER_WAKE));
        assertFalse(MirrorHub.takeoverPromptVisible());
        // 撤回后重新请求会另起一轮。
        String nextRound = "cccccccccccccccccccccccccccccccc";
        request(nextRound);
        assertTrue(MirrorHub.approveTakeover());
        MirrorHub.cancelRequest(pendingCancel(nextRound));
        request("dddddddddddddddddddddddddddddddd");
    }

    @Test(timeout = 10000)
    public void legacyHelloAndByeStillMatchEachOther() throws Exception {
        phone("A", "手机A");
        assertNotNull(tvAccept());
        phone("B", "手机B");
        assertNull(tvAccept());
        MirrorHub.cancelRequest(pendingCancel(BEFORE_SLEEP));
        MirrorHub.cancelRequest(pendingCancel("bad"));
        assertTrue(MirrorHub.takeoverPromptVisible());
        MirrorHub.cancelRequest(pendingCancel(null));
        assertFalse(MirrorHub.takeoverPromptVisible());
    }

    /** 在真实回环握手读完 HELLO 之后挂起，主线程安排其他连接和按键，再放行 admit。 */
    private String delayedHello(RunnableWithIo whilePending) throws Exception {
        MessageReader old = phone("B", "手机B", new KeyValues().put("waitId", BEFORE_SLEEP));
        Session s = new Session(server.accept());
        sessions.add(s);
        CountDownLatch read = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FutureTask<Void> retry = new FutureTask<>(() -> {
            s.readHello();
            read.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            TakeoverPolicy.Decision d = MirrorHub.admit(s);
            if (d.accepted()) {
                MirrorHub.cancelAdmit(s);
                fail("旧轮不能消费新批准");
            }
            MirrorHub.reject(s, TV, 1000000, d);
            return null;
        });
        new Thread(retry, "late-hello").start();
        try {
            assertTrue(read.await(5, TimeUnit.SECONDS));
            whilePending.run();
        } finally {
            release.countDown();
            retry.get(5, TimeUnit.SECONDS);
        }
        return next(old, Protocol.HELLO_ACK).kv().get("reason", "");
    }

    private interface RunnableWithIo {
        void run() throws IOException;
    }

    @Test(timeout = 15000)
    public void retryAfterWithdrawalCannotBreakWakeCancellationOrCauseExitDenial() throws Exception {
        phone("X", "正在投屏");
        Session playing = tvAccept();
        request(BEFORE_SLEEP);
        String reason = delayedHello(() -> {
            MirrorHub.cancelRequest(pendingCancel(BEFORE_SLEEP));
            assertFalse(MirrorHub.takeoverPromptVisible());
            request(AFTER_WAKE);
        });
        MirrorHub.cancelRequest(pendingCancel(AFTER_WAKE));
        boolean visible = MirrorHub.takeoverPromptVisible();
        assertSame(playing, MirrorHub.current());
        MirrorHub.onTvExit();
        assertFalse(MirrorHub.hasExitDeniedForTest("B", "127.0.0.1"));
        assertFalse(visible);
        assertEquals(Protocol.REASON_BUSY, reason);
    }

    @Test(timeout = 15000)
    public void retryBeforeWithdrawalCannotRelabelWakeApproval() throws Exception {
        phone("X", "正在投屏");
        assertNotNull(tvAccept());
        request(BEFORE_SLEEP);
        String reason = delayedHello(() -> request(AFTER_WAKE));
        assertTrue(MirrorHub.approveTakeover());
        MirrorHub.cancelRequest(pendingCancel(BEFORE_SLEEP));
        phone("B", "手机B", new KeyValues().put("waitId", AFTER_WAKE));
        assertNotNull(tvAccept());
        assertEquals(Protocol.REASON_BUSY, reason);
    }

    @Test(timeout = 15000)
    public void retryCannotSpendAlreadyGrantedWakeApproval() throws Exception {
        phone("X", "正在投屏");
        assertNotNull(tvAccept());
        request(BEFORE_SLEEP);
        assertEquals(Protocol.REASON_BUSY, delayedHello(() -> {
            request(AFTER_WAKE);
            assertTrue(MirrorHub.approveTakeover());
        }));
        phone("B", "手机B", new KeyValues().put("waitId", AFTER_WAKE));
        assertNotNull(tvAccept());
    }

    @Test(timeout = 15000)
    public void earlierReadFirstHelloCannotTakeBackPromptAtLaterAdmission() throws Exception {
        phone("X", "正在投屏");
        assertNotNull(tvAccept());
        String reason = delayedHello(() -> request(AFTER_WAKE));
        MirrorHub.cancelRequest(pendingCancel(AFTER_WAKE));
        assertFalse(MirrorHub.takeoverPromptVisible());
        assertEquals(Protocol.REASON_BUSY, reason);
    }

    /** 与 failHandshake 一样走真实 ACK 写失败。先读完独立 BYE，控制它和 cancelAdmit 的顺序。 */
    private void failedAck(boolean cancelBefore, boolean exit) throws Exception {
        phone("X", "正在投屏");
        Session playing = tvAccept();
        assertNotNull(playing);
        request(BEFORE_SLEEP);
        assertTrue(MirrorHub.approveTakeover());
        phone("B", "手机B", new KeyValues().put(Protocol.KEY_WAIT_ID, BEFORE_SLEEP));
        Socket socket = server.accept();
        Session retry = new Session(socket);
        sessions.add(retry);
        retry.readHello();
        assertTrue(MirrorHub.admit(retry).accepted());
        Session bye = pendingCancel(BEFORE_SLEEP);
        if (cancelBefore) MirrorHub.cancelRequest(bye);
        socket.shutdownOutput();
        try {
            retry.acceptHello(TV, 0);
            fail("关闭写端后 ACK 不应成功");
        } catch (java.net.SocketException expected) {
            MirrorHub.cancelAdmit(retry);
        }
        if (!cancelBefore) MirrorHub.cancelRequest(bye);
        assertSame(playing, MirrorHub.current());
        assertFalse(playing.isClosed());
        if (exit) {
            MirrorHub.onTvExit();
            assertFalse(MirrorHub.hasExitDeniedForTest("B", retry.remoteIp()));
        } else {
            request(AFTER_WAKE);
        }
    }

    @Test(timeout = 10000) public void withdrawalBeforeFailedAckPreventsRefund() throws Exception {
        failedAck(true, false);
    }

    @Test(timeout = 10000) public void withdrawalAfterFailedAckClearsRefund() throws Exception {
        failedAck(false, false);
    }

    @Test(timeout = 10000) public void withdrawalBeforeFailedAckDoesNotDenyOnExit() throws Exception {
        failedAck(true, true);
    }

    @Test(timeout = 10000) public void withdrawalAfterFailedAckDoesNotDenyOnExit() throws Exception {
        failedAck(false, true);
    }
}
