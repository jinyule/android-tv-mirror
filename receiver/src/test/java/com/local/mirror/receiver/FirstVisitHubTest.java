package com.local.mirror.receiver;

import static org.junit.Assert.*;

import com.local.mirror.proto.DiscoveryQr;
import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.Message;
import com.local.mirror.proto.MessageReader;
import com.local.mirror.proto.MessageWriter;
import com.local.mirror.proto.Protocol;
import com.local.mirror.proto.ProtocolFields;
import com.local.mirror.proto.TrustProof;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/** 第一次来访（BEHAVIOR-SPEC 第 51 节）在回环上走完整握手：谁要问、密钥怎么发、冒名和重放、断线、清空。 */
public class FirstVisitHubTest {
    private static final String TV_ID = "tv-test-1";
    private static final TvIdentity TV = new TvIdentity("电视", "1920x1080", "avc", TV_ID);
    private static final String ID = "11111111-2222-3333-4444-555555555555";

    private ServerSocket server;
    private final List<Socket> clients = new ArrayList<Socket>();
    private final List<Session> sessions = new ArrayList<Session>();
    private final TextStorage.Memory disk = new TextStorage.Memory();
    /** 后台线程崩了（真机上就是整个接收端退出）。 */
    private final List<Throwable> crashes = java.util.Collections.synchronizedList(new ArrayList<Throwable>());
    private Thread.UncaughtExceptionHandler oldHandler;

    /** 手机这一头的一条连接。 */
    private static final class Phone {
        MessageWriter w;
        MessageReader r;
        Socket socket;
        KeyValues ack;
        /** 电视接受了的会话；没接受为 null。 */
        Session tv;
    }

    @Before
    public void setUp() throws IOException {
        oldHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread t, Throwable e) {
                crashes.add(e);
            }
        });
        // Android 上 socket 关掉以后 getInetAddress() 是 null（电脑的 JVM 照样给地址）：真机上会话结束时因此崩过
        server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")) {
            @Override
            public Socket accept() throws IOException {
                Socket s = new Socket() {
                    @Override
                    public InetAddress getInetAddress() {
                        return isClosed() ? null : super.getInetAddress();
                    }
                };
                implAccept(s);
                return s;
            }
        };
        MirrorHub.resetTakeoverForTest();
        MirrorHub.useTrustStore(new TrustStore(disk, TV_ID));
        DiscoveryScans.get().forgetTokens();
    }

    @After
    public void tearDown() throws IOException {
        for (Session s : sessions) s.close("测试结束", false);
        for (Session s : sessions) s.awaitStopped(3000);
        for (Socket c : clients) c.close();
        server.close();
        DiscoveryScans.get().forgetTokens();
        Thread.setDefaultUncaughtExceptionHandler(oldHandler);
        assertEquals(new ArrayList<Throwable>(), crashes);
    }

    private Phone connect(String id, KeyValues extra) throws IOException {
        Phone p = new Phone();
        p.socket = new Socket("127.0.0.1", server.getLocalPort());
        clients.add(p.socket);
        p.w = new MessageWriter(p.socket.getOutputStream());
        p.w.writePreamble();
        KeyValues kv = new KeyValues().put("proto", Protocol.VERSION).put("name", "手机");
        if (id != null) kv.put("id", id);
        for (java.util.Map.Entry<String, String> e : extra.asMap().entrySet()) kv.put(e.getKey(), e.getValue());
        p.w.write(Message.kv(Protocol.HELLO, kv));
        Session s = new Session(server.accept());
        sessions.add(s);
        s.readHello();
        TakeoverPolicy.Decision d = MirrorHub.admit(s);
        if (d.accepted()) {
            s.acceptHello(TV, 1000000);
            MirrorHub.activate(s);
            p.tv = s;
        } else {
            MirrorHub.reject(s, TV, 1000000, d);
        }
        p.r = new MessageReader(p.socket.getInputStream());
        p.r.readPreamble();
        p.ack = p.r.read().kv();
        return p;
    }

    private static KeyValues fresh() {
        return new KeyValues().put(TrustProof.KEY_V, 1);
    }

    private static KeyValues proof(String key, long ctr) {
        return TrustProof.putProof(new KeyValues(), key, TV_ID, ID, ctr);
    }

    private static void approve() {
        TakeoverPolicy.Prompt p = MirrorHub.firstVisitPrompt();
        assertTrue("应该正在问", p.visible);
        assertTrue(MirrorHub.approveFirstVisit(p.cycle));
    }

    /** 手机读到 ACK 以后说第一句话，电视这时才记住它。 */
    private static void speak(Phone p) throws Exception {
        p.w.write(Message.kv(Protocol.PING, new KeyValues().put("t", 1)));
        long end = System.currentTimeMillis() + 3000;
        while (!p.tv.phoneHeard && System.currentTimeMillis() < end) Thread.sleep(5);
        // phoneHeard 先置位再写记录，等记录写完
        while (MirrorHub.rememberedPhones() == 0 && System.currentTimeMillis() < end) Thread.sleep(5);
    }

    private static void hangUp(Phone p) throws Exception {
        p.socket.close();
        long end = System.currentTimeMillis() + 5000;
        while (MirrorHub.current() != null && System.currentTimeMillis() < end) Thread.sleep(5);
        assertNull(MirrorHub.current());
        assertTrue(p.tv.awaitStopped(3000));
    }

    /** 走完第一次来访，返回密钥。 */
    private String firstTime() throws Exception {
        assertNull(connect(ID, fresh()).tv);
        approve();
        Phone p = connect(ID, fresh());
        assertNotNull(p.tv);
        String key = TrustProof.key(p.ack);
        assertNotNull(key);
        speak(p);
        hangUp(p);
        // 断线 30 秒内同一台回来本来就放行的宽限只给没有 id 的，这里不受影响
        return key;
    }

    @Test(timeout = 20000)
    public void strangerIsAskedThenRememberedWithKey() throws Exception {
        Phone first = connect(ID, fresh());
        assertNull(first.tv);
        assertEquals(Protocol.REASON_NEED_CONFIRM, first.ack.get("reason", ""));
        assertTrue(TrustProof.isFirstVisit(first.ack));
        assertNull("没同意不能给密钥", TrustProof.key(first.ack));
        assertFalse("播放页的换手机提示不显示它", MirrorHub.takeoverPrompt().visible);
        assertTrue(MirrorHub.takeoverPromptVisible());

        approve();
        Phone p = connect(ID, fresh());
        assertNotNull(p.tv);
        assertTrue(p.tv.firstTrusted);
        assertTrue(TrustProof.supported(p.ack));
        String key = TrustProof.key(p.ack);
        assertNotNull(key);
        assertEquals("手机还没说话，不知道它收没收到，先不记", 0, MirrorHub.rememberedPhones());
        speak(p);
        assertEquals(1, MirrorHub.rememberedPhones());
        hangUp(p);

        Phone again = connect(ID, proof(key, 100));
        assertNotNull("下次不再问", again.tv);
        assertFalse(again.tv.firstTrusted);
        assertNull("密钥只发一次", TrustProof.key(again.ack));
        assertTrue(TrustProof.supported(again.ack));
    }

    @Test(timeout = 20000)
    public void rememberedSurvivesServiceRestart() throws Exception {
        String key = firstTime();
        MirrorHub.useTrustStore(new TrustStore(disk, TV_ID));
        assertNotNull(connect(ID, proof(key, 100)).tv);
    }

    @Test(timeout = 20000)
    public void copiedIdIsNotEnough() throws Exception {
        String key = firstTime();
        Phone noProof = connect(ID, fresh());
        assertNull("只抄了 id", noProof.tv);
        assertTrue(TrustProof.isFirstVisit(noProof.ack));
        MirrorHub.denyFirstVisit(MirrorHub.firstVisitPrompt().cycle);
        assertNull("装成老版本", connect(ID, new KeyValues()).tv);
        assertNull("猜的密钥", connect(ID, proof(TrustProof.newKey(new Random(1)), 100)).tv);
        assertNotNull("真手机不受连累", connect(ID, proof(key, 100)).tv);
    }

    @Test(timeout = 20000)
    public void replayedProofIsRejected() throws Exception {
        String key = firstTime();
        Phone p = connect(ID, proof(key, 100));
        assertNotNull(p.tv);
        speak(p);
        // 正在投时重放：不能顶掉真手机
        Phone replay = connect(ID, proof(key, 100));
        assertNull(replay.tv);
        assertSame(p.tv, MirrorHub.current());
        assertFalse(p.tv.isClosed());
        hangUp(p);
        assertNull("空闲时重放也不行", connect(ID, proof(key, 100)).tv);
        assertNotNull(connect(ID, proof(key, 101)).tv);
    }

    /** 按了确认，HELLO_ACK 却没到手机：批准还在、没记成有密钥，手机再来直接投上并拿到新密钥。 */
    @Test(timeout = 20000)
    public void lostAckDoesNotLockThePhoneOut() throws Exception {
        assertNull(connect(ID, fresh()).tv);
        approve();
        Phone lost = connect(ID, fresh());
        assertNotNull(lost.tv);
        hangUp(lost);
        assertEquals(0, MirrorHub.rememberedPhones());
        Phone p = connect(ID, fresh());
        assertNotNull("不用再按一次", p.tv);
        String key = TrustProof.key(p.ack);
        assertNotNull(key);
        speak(p);
        hangUp(p);
        assertNotNull(connect(ID, proof(key, 5)).tv);
    }

    @Test(timeout = 20000)
    public void scannedPhoneIsNotAskedAndIsRemembered() throws Exception {
        String token = DiscoveryQr.newToken(new Random(7));
        DiscoveryScans.get().issued(token, android.os.SystemClock.elapsedRealtime(), System.currentTimeMillis());
        Phone p = connect(ID, fresh().put(DiscoveryQr.KEY_QR_TOKEN, token));
        assertNotNull(p.tv);
        assertFalse(MirrorHub.takeoverPromptVisible());
        String key = TrustProof.key(p.ack);
        assertNotNull(key);
        speak(p);
        hangUp(p);
        assertNotNull("记住了，不再靠码", connect(ID, proof(key, 9)).tv);
    }

    @Test(timeout = 20000)
    public void madeUpTokenIsAsked() throws Exception {
        assertNull(connect(ID, fresh().put(DiscoveryQr.KEY_QR_TOKEN, DiscoveryQr.newToken(new Random(8)))).tv);
        assertTrue(MirrorHub.firstVisitPrompt().visible);
    }

    /** 等同意的时候去扫了确认页上的码。 */
    @Test(timeout = 20000)
    public void scanningWhileAskedClosesThePrompt() throws Exception {
        assertNull(connect(ID, fresh()).tv);
        assertTrue(MirrorHub.firstVisitPrompt().visible);
        String token = DiscoveryQr.newToken(new Random(9));
        DiscoveryScans.get().issued(token, android.os.SystemClock.elapsedRealtime(), System.currentTimeMillis());
        assertNotNull(connect(ID, fresh().put(DiscoveryQr.KEY_QR_TOKEN, token)).tv);
        assertFalse(MirrorHub.firstVisitPrompt().visible);
    }

    /** 0.1.4 及更早的手机：同意一次后按 id 记住；升级后补发密钥，之后只认密钥。 */
    @Test(timeout = 20000)
    public void oldPhoneThenUpgraded() throws Exception {
        assertNull(connect(ID, new KeyValues()).tv);
        approve();
        Phone old = connect(ID, new KeyValues());
        assertNotNull(old.tv);
        assertNull("老手机不认识，不发密钥", TrustProof.key(old.ack));
        speak(old);
        hangUp(old);
        Phone again = connect(ID, new KeyValues());
        assertNotNull(again.tv);
        speak(again);
        hangUp(again);

        Phone upgraded = connect(ID, fresh());
        assertNotNull("升级后不用再同意", upgraded.tv);
        assertFalse(upgraded.tv.firstTrusted);
        assertNotNull(TrustProof.key(upgraded.ack));
        speak(upgraded);
        long end = System.currentTimeMillis() + 3000;
        while (!disk.load().contains(TrustProof.key(upgraded.ack)) && System.currentTimeMillis() < end) Thread.sleep(5);
        hangUp(upgraded);
        assertNull(connect(ID, new KeyValues()).tv);
    }

    @Test(timeout = 20000)
    public void strangerDuringCastingAskedOnPlayerPageAndThenRemembered() throws Exception {
        String key = firstTime();
        Phone a = connect(ID, proof(key, 50));
        speak(a);
        String other = "99999999-2222-3333-4444-555555555555";
        Phone b = connect(other, fresh());
        assertNull(b.tv);
        assertFalse("换手机用老说法", TrustProof.isFirstVisit(b.ack));
        assertTrue(MirrorHub.takeoverPrompt().visible);
        assertTrue(MirrorHub.takeoverPrompt().willRemember);
        assertFalse(MirrorHub.firstVisitPrompt().visible);
        assertTrue(MirrorHub.approveTakeover());
        Phone b2 = connect(other, fresh());
        assertNotNull(b2.tv);
        assertNotNull("换过来也就记住了", TrustProof.key(b2.ack));
    }

    /** 没有 id 的设备（testsender）记不住，但断线 30 秒内接回来不再问；别的结束方式照问。 */
    @Test(timeout = 20000)
    public void phoneWithoutIdMayReconnectButIsAskedNextTime() throws Exception {
        assertNull(connect(null, new KeyValues()).tv);
        approve();
        Phone p = connect(null, new KeyValues());
        assertNotNull(p.tv);
        p.w.write(Message.kv(Protocol.PING, new KeyValues().put("t", 1)));
        long end = System.currentTimeMillis() + 3000;
        while (!p.tv.phoneHeard && System.currentTimeMillis() < end) Thread.sleep(5);
        hangUp(p);
        Phone back = connect(null, new KeyValues());
        assertNotNull(back.tv);
        assertEquals(0, MirrorHub.rememberedPhones());
        MirrorHub.disconnectCurrent(Protocol.BYE_USER);
        assertTrue(back.tv.awaitStopped(3000));
        end = System.currentTimeMillis() + 3000;
        while (MirrorHub.current() != null && System.currentTimeMillis() < end) Thread.sleep(5);
        assertNull("正常结束后再来要重新问", connect(null, new KeyValues()).tv);
    }

    @Test(timeout = 20000)
    public void forgetPhonesClearsEverything() throws Exception {
        String key = firstTime();
        String token = DiscoveryQr.newToken(new Random(10));
        DiscoveryScans.get().issued(token, android.os.SystemClock.elapsedRealtime(), System.currentTimeMillis());
        assertEquals(1, MirrorHub.rememberedPhones());
        MirrorHub.forgetPhones();
        assertEquals(0, MirrorHub.rememberedPhones());
        assertNull(connect(ID, proof(key, 100)).tv);
        assertNull("以前拍下的码也作废",
                connect("99999999-2222-3333-4444-555555555555", fresh().put(DiscoveryQr.KEY_QR_TOKEN, token)).tv);
        MirrorHub.useTrustStore(new TrustStore(disk, TV_ID));
        assertEquals("重启后也没有", 0, MirrorHub.rememberedPhones());
    }

    @Test(timeout = 20000)
    public void deniedStrangerWaitsAMinute() throws Exception {
        assertNull(connect(ID, fresh()).tv);
        assertTrue(MirrorHub.denyFirstVisit(MirrorHub.firstVisitPrompt().cycle));
        Phone p = connect(ID, fresh());
        assertEquals(Protocol.REASON_DENIED, p.ack.get("reason", ""));
        assertTrue(TrustProof.isFirstVisit(p.ack));
        assertTrue(ProtocolFields.denial(p.ack).retryAfterMs > 50000);
        assertFalse(MirrorHub.firstVisitPrompt().visible);
    }
}
