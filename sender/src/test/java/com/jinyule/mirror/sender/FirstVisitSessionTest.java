package com.jinyule.mirror.sender;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.DiscoveryQr;
import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.MessageReader;
import com.jinyule.mirror.proto.MessageWriter;
import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.ProtocolFields;
import com.jinyule.mirror.proto.TrustProof;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

/**
 * 第一次来访在一次真的会话里走完（回环上的假电视，手机这边是真的 {@link MirrorSession} + {@link TvTrust}）：
 * 等确认 → 接受 → 密钥在说第一句话之前就存好 → 下次带证明；全程日志里没有令牌、密钥、证明和手机 id。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class FirstVisitSessionTest {
    private static final String KEY = "00112233445566778899aabbccddeeff";
    private static final String TV = "tv-aaaa";
    private static final String ID = "00000000-0000-0000-0000-000000000001";
    private static final String TOKEN = "ABCD2345";

    private ServerSocket server;
    private final List<KeyValues> hellos = new CopyOnWriteArrayList<>();
    /** 电视还要回绝几次。 */
    private volatile int refuse;
    private volatile String refuseReason = Protocol.REASON_NEED_CONFIRM;
    private volatile KeyValues lastRefusal;
    /** 电视收到手机第一句话时，手机里存的内容。 */
    private volatile String savedAtFirstWord;
    private MirrorSession session;
    private Env env;
    private final SwitchLoopbackTest.Recorder cb = new SwitchLoopbackTest.Recorder();

    /** 信任部分用真的，其余用假的。 */
    private static final class Env extends SwitchLoopbackTest.FakeEnv {
        @Override public void signHello(KeyValues hello, Target t) {
            TvTrust.sign(RuntimeEnvironment.getApplication(), hello, t.host, t.port);
        }

        @Override public Connection.Acceptance tvAccepted(String host, int port, KeyValues ack) {
            return TvTrust.accepted(RuntimeEnvironment.getApplication(), host, port, ack, TvDelete.seq());
        }

        @Override public void tvRejected(Target t, Connection.RejectedException e) {
            TvTrust.rejected(RuntimeEnvironment.getApplication(), t.host, t.port, e, TvDelete.seq());
        }
    }

    @Before public void setUp() throws IOException {
        ShadowLog.clear();
        server = new ServerSocket(0, 8, InetAddress.getLoopbackAddress());
        Thread t = new Thread(this::tv, "假电视");
        t.setDaemon(true);
        t.start();
    }

    @After public void tearDown() throws IOException {
        if (session != null) session.stopByUser("测试结束");
        server.close();
        if (env != null) env.video.stop();
    }

    private static String saved() {
        return RuntimeEnvironment.getApplication().getSharedPreferences("tv_trust", 0).getString("tvs", "");
    }

    /** busy 时电视说的：null = 没带这个字段（老电视）。 */
    private volatile Boolean scanOnly;

    private void tv() {
        while (true) {
            try {
                Socket s = server.accept();
                MessageReader r = new MessageReader(s.getInputStream());
                MessageWriter w = new MessageWriter(s.getOutputStream());
                r.readPreamble();
                Message m = r.read();
                if (m == null || m.type != Protocol.HELLO) {
                    s.close();
                    continue;
                }
                hellos.add(m.kv());
                w.writePreamble();
                KeyValues ack = ProtocolFields.putTvId(new KeyValues().put("proto", Protocol.VERSION).put("name", "客厅电视"), TV);
                if (refuse > 0) {
                    refuse--;
                    ack.put("accepted", 0).put("reason", refuseReason);
                    if (Protocol.REASON_DENIED.equals(refuseReason)) ProtocolFields.putDeny(ack, Protocol.DENY_SCOPE_BUSY, 40_000);
                    w.write(Message.kv(Protocol.HELLO_ACK,
                            TrustProof.putFirstVisit(ack, scanOnly != null, Boolean.TRUE.equals(scanOnly))));
                    s.close();
                    continue;
                }
                boolean known = TrustProof.verify(TrustProof.read(m.kv()), KEY, TV, ID);
                w.write(Message.kv(Protocol.HELLO_ACK, TrustProof.putKey(ack.put("accepted", 1), known ? null : KEY)));
                Thread t = new Thread(() -> {
                    try {
                        if (r.read() != null && savedAtFirstWord == null) savedAtFirstWord = saved();
                        while (r.read() != null) { }
                    } catch (IOException ignored) {
                    }
                }, "假电视-读");
                t.setDaemon(true);
                t.start();
            } catch (IOException e) {
                return;
            }
        }
    }

    private void start() {
        env = new Env();
        session = new MirrorSession(env, Target.of("客厅电视", "127.0.0.1", server.getLocalPort()),
                Protocol.MODE_LOW_LATENCY, Protocol.FIT_CONTAIN, 1080, true, cb);
        session.start();
    }

    private static void await(String what, BooleanSupplier ok) throws InterruptedException {
        long end = System.currentTimeMillis() + 8000;
        while (!ok.getAsBoolean()) {
            if (System.currentTimeMillis() > end) throw new AssertionError("等不到：" + what);
            Thread.sleep(10);
        }
    }

    private void assertNothingLeaked() {
        StringBuilder all = new StringBuilder();
        for (ShadowLog.LogItem i : ShadowLog.getLogs()) {
            all.append(i.msg).append('\n');
            if (i.throwable != null) all.append(android.util.Log.getStackTraceString(i.throwable)).append('\n');
        }
        String s = all.toString();
        assertTrue("日志里该有握手", s.contains("HELLO_ACK"));
        for (String secret : new String[] {KEY, TOKEN, ID}) assertFalse(secret, s.contains(secret));
        for (KeyValues h : hellos) if (h.has(TrustProof.KEY_MAC)) assertFalse(s.contains(h.get(TrustProof.KEY_MAC, "")));
    }

    @Test public void askedThenAcceptedThenProven() throws Exception {
        TvTrust.scanned(RuntimeEnvironment.getApplication(), DiscoveryQr.parse(
                DiscoveryQr.build(java.util.Collections.singletonList("192.168.9.9"), 27183, "ZZZZ2345")));
        refuse = 1;
        start();
        await("等确认", () -> session.status().failure == ConnectFailure.FIRST_VISIT);
        assertEquals(SessionStatus.Phase.WAIT_CONFIRM, session.status().phase);
        await("接受", () -> session.status().phase == SessionStatus.Phase.CONNECTED);
        await("第一句话", () -> savedAtFirstWord != null);
        assertTrue("说第一句话之前密钥已经存好", savedAtFirstWord.contains(KEY));
        assertNull("别的电视的令牌不带", DiscoveryQr.qrToken(hellos.get(0)));
        session.stopByUser("测试");

        int n = hellos.size();
        start();
        await("再投一次", () -> hellos.size() > n && session.status().phase == SessionStatus.Phase.CONNECTED);
        assertTrue("带证明", TrustProof.verify(TrustProof.read(hellos.get(n)), KEY, TV, ID));
        assertNothingLeaked();
    }

    @Test public void tokenGoesOutUntilKeyArrives() throws Exception {
        // 码里的地址换成假电视的：二维码不收本机地址，直接调规则
        TvTrust t = new TvTrust("");
        t.scanned(java.util.Collections.singletonList("127.0.0.1"), server.getLocalPort(), null, TOKEN, System.currentTimeMillis());
        RuntimeEnvironment.getApplication().getSharedPreferences("tv_trust", 0).edit().putString("tvs", t.save()).commit();
        start();
        await("接受", () -> session.status().phase == SessionStatus.Phase.CONNECTED);
        assertEquals(TOKEN, DiscoveryQr.qrToken(hellos.get(0)));
        session.stopByUser("测试");
        start();
        await("再投一次", () -> hellos.size() == 2);
        assertNull(DiscoveryQr.qrToken(hellos.get(1)));
        assertNothingLeaked();
    }

    @Test public void deniedOnTvEndsWithItsOwnWords() throws Exception {
        refuse = 1;
        refuseReason = Protocol.REASON_DENIED;
        start();
        await("结束", () -> cb.ended != null);
        assertEquals(EndReason.Kind.DENIED, cb.ended.kind);
        assertEquals(EndReason.CODE_FIRST_VISIT, cb.ended.code);
        assertEquals(CopyTrust.TR_DENIED_T, SessionUi.resultCard(cb.ended, 1080, cb.ended.atMs, 36).title);
    }

    @Test public void tvMaySayScanOnly() throws Exception {
        scanOnly = true;
        refuse = 1;
        refuseReason = Protocol.REASON_BUSY;
        start();
        await("只能扫码", () -> session.status().failure == ConnectFailure.FIRST_SCAN);
        await("扫了码（或电视又肯问了）照样接上", () -> session.status().phase == SessionStatus.Phase.CONNECTED);
    }

    @Test public void busyForFirstVisitWaitsItsTurn() throws Exception {
        refuse = 1;
        refuseReason = Protocol.REASON_BUSY;
        start();
        await("排队", () -> session.status().failure == ConnectFailure.FIRST_BUSY);
        assertEquals(SessionStatus.Phase.BUSY, session.status().phase);
        await("一秒后又来", () -> session.status().phase == SessionStatus.Phase.CONNECTED);
    }
}
