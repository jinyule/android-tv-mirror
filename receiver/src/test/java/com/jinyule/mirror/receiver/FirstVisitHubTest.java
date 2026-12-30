package com.jinyule.mirror.receiver;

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

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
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
        Socket tvSocket;
        Session session;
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
        for (Session s : sessions) MirrorHub.cancelAdmit(s);
        for (Session s : sessions) s.close("测试结束", false);
        for (Session s : sessions) s.awaitStopped(3000);
        for (Socket c : clients) c.close();
        server.close();
        DiscoveryScans.get().forgetTokens();
        Thread.setDefaultUncaughtExceptionHandler(oldHandler);
        assertEquals(new ArrayList<Throwable>(), crashes);
    }

    private Phone connect(String id, KeyValues extra) throws IOException {
        Phone p = hello(id, extra);
        answer(p);
        return p;
    }

    /** 连上来发 HELLO，电视读完了、还没判定。 */
    private Phone hello(String id, KeyValues extra) throws IOException {
        Phone p = new Phone();
        p.socket = new Socket("127.0.0.1", server.getLocalPort());
        clients.add(p.socket);
        p.w = new MessageWriter(p.socket.getOutputStream());
        p.w.writePreamble();
        KeyValues kv = new KeyValues().put("proto", Protocol.VERSION).put("name", "手机");
        if (id != null) kv.put("id", id);
        for (java.util.Map.Entry<String, String> e : extra.asMap().entrySet()) kv.put(e.getKey(), e.getValue());
        p.w.write(Message.kv(Protocol.HELLO, kv));
        p.tvSocket = server.accept();
        p.session = new Session(p.tvSocket);
        sessions.add(p.session);
        p.session.readHello();
        return p;
    }

    /** 判定、回 HELLO_ACK。 */
    private static void answer(Phone p) throws IOException {
        Session s = p.session;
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

    /** 说第一句话，等电视听到（不等它记）。 */
    private static void ping(Phone p) throws Exception {
        p.w.write(Message.kv(Protocol.PING, new KeyValues().put("t", 1)));
        long end = System.currentTimeMillis() + 3000;
        while (!p.tv.phoneHeard && System.currentTimeMillis() < end) Thread.sleep(5);
        assertTrue(p.tv.phoneHeard);
    }

    private static String issue(int seed) {
        String token = DiscoveryQr.newToken(new Random(seed));
        DiscoveryScans.get().issued(token, android.os.SystemClock.elapsedRealtime(), System.currentTimeMillis());
        return token;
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

    /** 按了确认、手机还没连上来，这时忘掉手机：那次同意也作废。 */
    @Test(timeout = 20000)
    public void forgettingDropsUnusedApproval() throws Exception {
        assertNull(connect(ID, fresh()).tv);
        approve();
        MirrorHub.forgetPhones();
        assertNull(connect(ID, fresh()).tv);
    }

    /** 忘掉手机以后，断线 30 秒的宽限也没有了。 */
    @Test(timeout = 20000)
    public void forgettingEndsReconnectGrace() throws Exception {
        assertNull(connect(null, new KeyValues()).tv);
        approve();
        Phone p = connect(null, new KeyValues());
        ping(p);
        hangUp(p);
        MirrorHub.forgetPhones();
        assertNull(connect(null, new KeyValues()).tv);
    }

    /** 手机说过话就是收到 HELLO_ACK 了，那次同意已经用掉：断线后不能再拿它投一次。 */
    @Test(timeout = 20000)
    public void approvalIsSpentOncePhoneHasSpoken() throws Exception {
        assertNull(connect(ID, fresh()).tv);
        approve();
        Phone p = connect(ID, fresh());
        speak(p);
        hangUp(p);
        // 只留下那次同意：记录换成空的
        MirrorHub.useTrustStore(new TrustStore(new TextStorage.Memory(), TV_ID));
        assertNull(connect(ID, fresh()).tv);
    }

    /** 正在显示配对码时不弹确认页；码收起来再问。 */
    @Test(timeout = 20000)
    public void notAskedWhilePairingCodeIsShown() throws Exception {
        QrPairHubTest.FakeEnv env = new QrPairHubTest.FakeEnv();
        QrPairHub hub = new QrPairHub(env);
        QrPairHub.install(hub);
        try {
            hub.onShow(new QrPairHubTest.FakePeer(), new com.jinyule.mirror.proto.PairQr.Show("sid0000a", "phone-a", "手机",
                    QrPairHubTest.QR, Protocol.PAIR_QR_TTL_MS), QrMatrix.encode(QrPairHubTest.QR, 10));
            assertTrue(hub.showingCode());
            Phone p = connect(ID, fresh());
            assertNull(p.tv);
            assertEquals(Protocol.REASON_BUSY, p.ack.get("reason", ""));
            assertFalse(MirrorHub.takeoverPromptVisible());
            assertTrue("码没被挤掉", hub.showingCode());
        } finally {
            QrPairHub.install(null);
        }
        assertEquals(Protocol.REASON_NEED_CONFIRM, connect(ID, fresh()).ack.get("reason", ""));
    }

    /** 不合规（带空格、太长）的 id 当成没有 id：不能靠它顶掉正在投的那台，也不记。 */
    @Test(timeout = 20000)
    public void weirdIdCountsAsNoId() throws Exception {
        for (String bad : new String[] {"my phone", new String(new char[65]).replace('\0', 'x')}) {
            MirrorHub.resetTakeoverForTest();
            assertNull(connect(bad, fresh()).tv);
            approve();
            Phone p = connect(bad, fresh());
            assertNotNull(p.tv);
            assertEquals("", p.tv.deviceId);
            ping(p);
            Phone same = connect(bad, fresh());
            assertNull("同样的 id 再来一条，不能直接顶掉", same.tv);
            assertSame(p.tv, MirrorHub.current());
            assertEquals(0, MirrorHub.rememberedPhones());
            hangUp(p);
        }
    }

    /** 同意的是一台没有 id 的设备，同一个 IP 上抄了别人 id 的不能拿去用。 */
    @Test(timeout = 20000)
    public void approvalIsNotUsedByImpostorOnSameIp() throws Exception {
        String key = firstTime();
        assertNull(connect(null, new KeyValues()).tv);
        approve();
        assertNull(connect(ID, fresh()).tv);
        assertNotNull("被同意的那台还能用", connect(null, new KeyValues()).tv);
        assertNotNull(key);
    }

    /** 读完 HELLO 到判定之间按了「忘掉」：旧码不算了。 */
    @Test(timeout = 20000)
    public void forgettingBetweenHelloAndDecisionVoidsToken() throws Exception {
        Phone p = hello(ID, fresh().put(DiscoveryQr.KEY_QR_TOKEN, issue(11)));
        MirrorHub.forgetPhones();
        answer(p);
        assertNull(p.tv);
        assertEquals(0, MirrorHub.rememberedPhones());
    }

    /** 接受以后、手机说第一句话以前按了「忘掉」：这次照投，但不记，下次重新问。扫码的、按过确认的、老手机补密钥的都一样。 */
    @Test(timeout = 30000)
    public void forgettingBeforeFirstWordIsNotUndone() throws Exception {
        for (int i = 0; i < 3; i++) {
            MirrorHub.resetTakeoverForTest();
            MirrorHub.useTrustStore(new TrustStore(disk, TV_ID));
            Phone p;
            if (i == 0) {
                p = connect(ID, fresh().put(DiscoveryQr.KEY_QR_TOKEN, issue(40)));
            } else {
                assertNull(connect(ID, new KeyValues()).tv);
                approve();
                p = connect(ID, i == 1 ? fresh() : new KeyValues());
                if (i == 2) {
                    speak(p);
                    hangUp(p);
                    assertEquals(1, MirrorHub.rememberedPhones());
                    p = connect(ID, fresh());
                }
            }
            assertNotNull("第 " + i + " 种", p.tv);
            MirrorHub.forgetPhones();
            ping(p);
            // 电视在读到第一句话、该记的都记完以后才回 PONG
            Message m;
            do m = p.r.read(); while (m != null && m.type != Protocol.PONG);
            assertNotNull(m);
            assertEquals("第 " + i + " 种", 0, MirrorHub.rememberedPhones());
            assertFalse("投屏照常", p.tv.isClosed());
            assertFalse("没记住就别说「已记住」", p.tv.firstTrusted);
            hangUp(p);
            assertNull("第 " + i + " 种：下次重新问", connect(ID, fresh()).tv);
        }
    }

    /** 忘掉以后重新同意的，照常记住。 */
    @Test(timeout = 20000)
    public void approvingAfterForgettingIsRemembered() throws Exception {
        firstTime();
        MirrorHub.forgetPhones();
        firstTime();
        assertEquals(1, MirrorHub.rememberedPhones());
    }

    /** 接受以后忘掉，手机一句话没说就断了：那次确认不还，没有 id 的也没有 30 秒宽限。 */
    @Test(timeout = 20000)
    public void forgettingBeforeFirstWordDropsApprovalAndGrace() throws Exception {
        for (String id : new String[] {ID, null}) {
            MirrorHub.resetTakeoverForTest();
            assertNull(connect(id, fresh()).tv);
            approve();
            Phone p = connect(id, fresh());
            assertNotNull(p.tv);
            MirrorHub.forgetPhones();
            hangUp(p);
            assertNull("id " + id, connect(id, fresh()).tv);
        }
    }

    /** 不合规的 id 请求时当成没有 id，撤回时也一样：提示要收起来。 */
    @Test(timeout = 20000)
    public void weirdIdCanCancelItsRequest() throws Exception {
        assertNull(connect("my phone", fresh()).tv);
        assertTrue(MirrorHub.firstVisitPrompt().visible);
        Socket c = new Socket("127.0.0.1", server.getLocalPort());
        clients.add(c);
        MessageWriter w = new MessageWriter(c.getOutputStream());
        w.writePreamble();
        w.write(Message.kv(Protocol.BYE, new KeyValues().put("reason", Protocol.BYE_USER).put("id", "my phone")));
        Session s = new Session(server.accept());
        sessions.add(s);
        s.readHello();
        assertTrue(s.isCancelRequest());
        MirrorHub.cancelRequest(s);
        assertFalse(MirrorHub.firstVisitPrompt().visible);
    }

    /** 判定时在等别的连接接管完，这几秒里按了「忘掉」：带旧码的、以前记住的都要重新问。 */
    @Test(timeout = 20000)
    public void forgettingWhileWaitingForSlotVoidsTokenAndRecord() throws Exception {
        String key = firstTime();
        for (int i = 0; i < 2; i++) {
            Phone first = hello("22222222-2222-3333-4444-555555555555", fresh().put(DiscoveryQr.KEY_QR_TOKEN, issue(20 + i)));
            assertTrue(MirrorHub.admit(first.session).accepted());
            final Phone second = i == 0 ? hello(ID, proof(key, 100))
                    : hello("33333333-2222-3333-4444-555555555555", fresh().put(DiscoveryQr.KEY_QR_TOKEN, issue(30)));
            final TakeoverPolicy.Decision[] d = new TakeoverPolicy.Decision[1];
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        d[0] = MirrorHub.admit(second.session);
                    } catch (IOException e) {
                        throw new RuntimeException(e);
                    }
                }
            });
            t.start();
            long end = System.currentTimeMillis() + 2000;
            while (t.getState() != Thread.State.TIMED_WAITING && System.currentTimeMillis() < end) Thread.sleep(2);
            MirrorHub.forgetPhones();
            MirrorHub.cancelAdmit(first.session);
            t.join(5000);
            assertNotNull(d[0]);
            assertFalse("第 " + i + " 种", d[0].accepted());
            MirrorHub.resetTakeoverForTest();
        }
    }

    /** 排队的、限频用完的，HELLO_ACK 里说清楚。 */
    @Test(timeout = 20000)
    public void ackSaysQueueOrScanOnly() throws Exception {
        Phone asked = connect(ID, fresh());
        assertNull("正在问的不带", asked.ack.get(TrustProof.KEY_FIRST_WAIT, null));
        Phone queued = connect("22222222-2222-3333-4444-555555555555", fresh());
        assertEquals(TrustProof.WAIT_QUEUE, queued.ack.get(TrustProof.KEY_FIRST_WAIT, ""));
        assertTrue(MirrorHub.denyFirstVisit(MirrorHub.firstVisitPrompt().cycle));
        Phone hurried = connect("33333333-2222-3333-4444-555555555555", fresh().put("waitLeftMs", 20000));
        assertTrue("同一 IP 还要等 60 秒，它只剩 20 秒", TrustProof.isScanOnly(hurried.ack));
    }

    private static final String OTHER = "22222222-2222-3333-4444-555555555555";

    /** 手机说了第一句话，电视该记的都记完了（之后才回 PONG）。 */
    private static void heard(Phone p) throws Exception {
        ping(p);
        Message m;
        do m = p.r.read(); while (m != null && m.type != Protocol.PONG);
        assertNotNull("投屏照常", m);
    }

    /** 忘掉一台：它要重新问，带着以前的旧码也一样；别的手机照样直接投。 */
    @Test(timeout = 20000)
    public void forgettingOneAsksItAgainAndKeepsOthers() throws Exception {
        String key = firstTime();
        String token = issue(50);
        Phone o = connect(OTHER, fresh().put(DiscoveryQr.KEY_QR_TOKEN, token));
        String otherKey = o.ack.get(TrustProof.KEY_KEY, "");
        heard(o);
        hangUp(o);
        assertEquals(2, MirrorHub.rememberedPhones());
        MirrorHub.forgetPhone(ID);
        assertEquals(1, MirrorHub.rememberedPhones());
        assertNull("旧密钥不认了", connect(ID, proof(key, 100)).tv);
        assertNull("以前拍下的码也不行", connect(ID, fresh().put(DiscoveryQr.KEY_QR_TOKEN, token)).tv);
        Phone again = connect(OTHER, TrustProof.putProof(new KeyValues(), otherKey, TV_ID, OTHER, 100));
        assertNotNull("别的手机不用问", again.tv);
        hangUp(again);
        MirrorHub.useTrustStore(new TrustStore(disk, TV_ID));
        assertEquals("重启后也一样", 1, MirrorHub.rememberedPhones());
    }

    /** 按过确认还没连上来：忘掉的那台作废，别的手机的留着。 */
    @Test(timeout = 20000)
    public void forgettingOneDropsOnlyItsApproval() throws Exception {
        for (String gone : new String[] {ID, OTHER}) {
            MirrorHub.resetTakeoverForTest();
            assertNull(connect(ID, fresh()).tv);
            approve();
            MirrorHub.forgetPhone(gone);
            assertEquals(gone, gone.equals(OTHER), connect(ID, fresh()).tv != null);
        }
    }

    /** 接受以后、手机说第一句话以前忘掉它：这次照投，不记，断了要重新问。忘的是别的手机时照常记住。 */
    @Test(timeout = 20000)
    public void forgettingOneBeforeFirstWord() throws Exception {
        for (String gone : new String[] {ID, OTHER}) {
            MirrorHub.resetTakeoverForTest();
            MirrorHub.useTrustStore(new TrustStore(disk, TV_ID));
            Phone p = connect(ID, fresh().put(DiscoveryQr.KEY_QR_TOKEN, issue(60)));
            assertNotNull(p.tv);
            MirrorHub.forgetPhone(gone);
            heard(p);
            boolean kept = gone.equals(OTHER);
            assertEquals(gone, kept ? 1 : 0, MirrorHub.rememberedPhones());
            assertEquals(gone, kept, p.tv.firstTrusted);
            hangUp(p);
            if (!kept) assertNull("下次重新问", connect(ID, fresh()).tv);
        }
    }

    /** 判定那一刻以前忘掉的：旧记录、旧码都不算。 */
    @Test(timeout = 20000)
    public void forgettingOneBetweenHelloAndDecision() throws Exception {
        String key = firstTime();
        Phone p = hello(ID, proof(key, 100).put(DiscoveryQr.KEY_QR_TOKEN, issue(70)));
        MirrorHub.forgetPhone(ID);
        answer(p);
        assertNull(p.tv);
    }

    /** 正投着的那台被忘掉，断线马上接回来：照样投，但不会又被记回去。 */
    @Test(timeout = 20000)
    public void reconnectDoesNotBringForgottenPhoneBack() throws Exception {
        for (boolean all : new boolean[] {false, true}) {
            MirrorHub.resetTakeoverForTest();
            MirrorHub.useTrustStore(new TrustStore(disk, TV_ID));
            String key = firstTime();
            Phone p = connect(ID, proof(key, 100));
            heard(p);
            if (all) MirrorHub.forgetPhones();
            else MirrorHub.forgetPhone(ID);
            Phone again = connect(ID, proof(key, 200));
            assertNotNull("同一台接着投", again.tv);
            heard(again);
            assertEquals(0, MirrorHub.rememberedPhones());
            hangUp(again);
            assertNull(connect(ID, proof(key, 300)).tv);
        }
    }

    /** 一边忘一边连，来回撞：不崩、不死锁；忘掉以后没再同意过，名单里就没有它。 */
    @Test(timeout = 60000)
    public void forgettingOneRacesWithHandshake() throws Exception {
        for (int i = 0; i < 40; i++) {
            MirrorHub.resetTakeoverForTest();
            MirrorHub.useTrustStore(new TrustStore(disk, TV_ID));
            Phone p = hello(ID, fresh().put(DiscoveryQr.KEY_QR_TOKEN, issue(100 + i)));
            final int wait = i % 8;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        Thread.sleep(wait);
                    } catch (InterruptedException ignored) {
                        return;
                    }
                    MirrorHub.forgetPhone(ID);
                }
            });
            t.start();
            answer(p);
            if (p.tv != null) heard(p);
            t.join(5000);
            assertFalse(t.isAlive());
            assertEquals("第 " + i + " 次", 0, MirrorHub.rememberedPhones());
            if (p.tv != null) hangUp(p);
        }
    }

    /** 正投着被忘掉，重新扫了电视上现在的码再接回来：算同意过，照常记住。 */
    @Test(timeout = 20000)
    public void rescanAfterForgettingIsRememberedAgain() throws Exception {
        String key = firstTime();
        Phone p = connect(ID, proof(key, 100));
        heard(p);
        MirrorHub.forgetPhone(ID);
        Phone again = connect(ID, fresh().put(DiscoveryQr.KEY_QR_TOKEN, issue(80)));
        assertNotNull(again.tv);
        heard(again);
        assertEquals(1, MirrorHub.rememberedPhones());
    }

    /** 正投着的那台被忘掉，另一台经电视同意换上来：另一台照常记住。 */
    @Test(timeout = 20000)
    public void phoneTakingOverFromForgottenOneIsRemembered() throws Exception {
        String key = firstTime();
        Phone p = connect(ID, proof(key, 100));
        heard(p);
        MirrorHub.forgetPhones();
        assertNull(connect(OTHER, fresh()).tv);
        assertTrue(MirrorHub.approveTakeover());
        Phone o = connect(OTHER, fresh());
        assertNotNull(o.tv);
        heard(o);
        long end = System.currentTimeMillis() + 2000;
        while (MirrorHub.rememberedPhones() == 0 && System.currentTimeMillis() < end) Thread.sleep(5);
        assertEquals(1, MirrorHub.rememberedPhones());
    }

    /** 用掉了确认、还没连成就被忘掉：握手失败退回来的那次确认也不算了。 */
    @Test(timeout = 20000)
    public void forgettingOneDropsTheApprovalBeingUsed() throws Exception {
        assertNull(connect(ID, fresh()).tv);
        approve();
        Phone p = hello(ID, fresh());
        assertTrue(MirrorHub.admit(p.session).accepted());
        MirrorHub.forgetPhone(ID);
        MirrorHub.cancelAdmit(p.session);
        assertNull(connect(ID, fresh()).tv);
    }

    @Test(timeout = 20000)
    public void exitBetweenLostAckAndCleanupCancelsApproval() throws Exception {
        assertNull(connect(ID, fresh()).tv);
        approve();
        Phone old = connect(ID, fresh());
        synchronized (MirrorHub.class) {
            old.tv.close(EndReason.connectionError("ACK 丢失"), false);
            MirrorHub.onTvExit(); // 清理回调还在等锁
        }
        hangUp(old);
        assertNull("退出后不能再退回先前的同意", connect(ID, fresh()).tv);
    }

    @Test(timeout = 20000)
    public void silentRetryGetsIdleDenialBeforeCleanupAndCleanupCannotRestoreIt() throws Exception {
        Handoff visit = startWithUnreadAck();
        Session old = MirrorHub.current();
        synchronized (MirrorHub.class) {
            visit.disconnect();
            MirrorHub.onTvExit();
            visit.assertDeniedOnce(ROUND_A);
        }
        visit.awaitCleanup();
        assertFalse(MirrorHub.hasExitDeniedForTest(ID, old.remoteIp()));
        assertNull(old.admission.approval);
    }

    @Test(timeout = 20000)
    public void heardPhoneDoesNotGetIdleDenialWhileCleanupWaits() throws Exception {
        Phone old = approvedPhone();
        heard(old);
        synchronized (MirrorHub.class) {
            old.tv.close(EndReason.connectionError("首包后断线"), false);
            MirrorHub.onTvExit();
        }
        hangUp(old);
        assertFalse(MirrorHub.hasExitDeniedForTest(ID, old.tv.remoteIp()));
    }

    @Test(timeout = 20000)
    public void lostAckMayRetryBeforeCleanupWithoutLeavingAnotherApproval() throws Exception {
        assertNull(connect(ID, fresh()).tv);
        approve();
        Phone old = connect(ID, fresh());
        Phone retry = hello(ID, fresh());
        synchronized (MirrorHub.class) {
            old.tv.close(EndReason.connectionError("ACK 丢失"), false);
            assertTrue("清理还没回调也该认这次同意", MirrorHub.admit(retry.session).accepted());
        }
        retry.session.acceptHello(TV, 1000000);
        MirrorHub.activate(retry.session);
        retry.tv = retry.session;
        speak(retry);
        hangUp(retry);
        MirrorHub.useTrustStore(new TrustStore(new TextStorage.Memory(), TV_ID));
        assertNull("旧清理回调不能重复退回", connect(ID, fresh()).tv);
    }

    @Test(timeout = 20000)
    public void replacementSpendsOriginalApprovalEvenIfOldEndsWhileAdmitted() throws Exception {
        assertNull(connect(ID, fresh()).tv);
        approve();
        Phone old = connect(ID, fresh());
        Phone retry = hello(ID, fresh());
        assertTrue(MirrorHub.admit(retry.session).accepted());
        hangUp(old);
        retry.session.acceptHello(TV, 1000000);
        MirrorHub.activate(retry.session);
        retry.tv = retry.session;
        speak(retry);
        hangUp(retry);
        MirrorHub.useTrustStore(new TrustStore(new TextStorage.Memory(), TV_ID));
        assertNull(connect(ID, fresh()).tv);
    }

    @Test(timeout = 20000)
    public void exitDoesNotRestoreAnonymousReconnectGraceDuringCleanup() throws Exception {
        assertNull(connect(null, fresh()).tv);
        approve();
        Phone old = connect(null, fresh());
        ping(old);
        synchronized (MirrorHub.class) {
            old.tv.close(EndReason.connectionError("离开时断线"), false);
            MirrorHub.onTvExit();
        }
        hangUp(old);
        assertNull(connect(null, fresh()).tv);
    }

    @Test(timeout = 20000)
    public void overlappingRetryCanLoseItsOwnAck() throws Exception {
        assertNull(connect(ID, fresh()).tv);
        approve();
        Phone first = connect(ID, fresh());
        Phone next = connect(ID, fresh());
        assertNotNull(first.tv);
        assertTrue(next.tv.reconnect);
        hangUp(next);
        assertNotNull("两个 ACK 都丢失也只需同意一次", connect(ID, fresh()).tv);
    }


    static final String ROUND_A = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
    static final String ROUND_B = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb";
    static final String ROUND_C = "cccccccccccccccccccccccccccccccc";

    private static KeyValues round(String tag) {
        return fresh().put(Protocol.KEY_WAIT_ID, tag);
    }

    void withdraw(String tag) throws IOException {
        Socket socket = new Socket("127.0.0.1", server.getLocalPort());
        clients.add(socket);
        MessageWriter w = new MessageWriter(socket.getOutputStream());
        w.writePreamble();
        w.write(Message.kv(Protocol.BYE, new KeyValues().put("id", ID)
                .put("reason", Protocol.BYE_USER).put(Protocol.KEY_WAIT_ID, tag)));
        Session bye = new Session(server.accept());
        sessions.add(bye);
        bye.readHello();
        assertTrue(bye.isCancelRequest());
        MirrorHub.cancelRequest(bye);
    }

    private Phone approvedPhone() throws IOException {
        assertNull(connect(ID, round(ROUND_A)).tv);
        approve();
        Phone p = connect(ID, round(ROUND_A));
        assertNotNull(p.tv);
        assertFalse(p.tv.phoneHeard);
        return p;
    }

    @Test(timeout = 15000) public void withdrawnAfterAckCannotRecoverOnSilentDisconnect() throws Exception {
        Phone p = approvedPhone();
        withdraw(ROUND_A);
        assertSame(p.tv, MirrorHub.current());
        assertFalse(p.tv.isClosed());
        hangUp(p);
        assertNull(connect(ID, round(ROUND_B)).tv);
    }

    @Test(timeout = 15000) public void withdrawnWhileCleanupBlockedCannotRecoverAtEarlyRetry() throws Exception {
        Phone p = approvedPhone();
        Phone next = hello(ID, round(ROUND_B));
        synchronized (MirrorHub.class) {
            p.tv.close(EndReason.connectionError("ACK 丢失"), false);
            withdraw(ROUND_A);
            assertEquals(Protocol.REASON_NEED_CONFIRM, MirrorHub.admit(next.session).reason);
        }
        hangUp(p);
        assertTrue(MirrorHub.firstVisitPrompt().visible);
    }

    @Test(timeout = 15000) public void withdrawalAfterSilentRestorePreventsExitDenial() throws Exception {
        Phone p = approvedPhone();
        hangUp(p);
        withdraw(ROUND_A);
        MirrorHub.onTvExit();
        assertFalse(MirrorHub.hasExitDeniedForTest(ID, p.tv.remoteIp()));
        assertNull(connect(ID, round(ROUND_B)).tv);
    }

    @Test(timeout = 15000) public void independentByeDoesNotCloseOrForgetSpeakingPhone() throws Exception {
        Phone p = approvedPhone();
        speak(p);
        withdraw(ROUND_A);
        assertSame(p.tv, MirrorHub.current());
        assertFalse(p.tv.isClosed());
        assertEquals(1, MirrorHub.rememberedPhones());
        hangUp(p);
        MirrorHub.useTrustStore(new TrustStore(new TextStorage.Memory(), TV_ID));
        assertNull("已经说过话，不能退还批准", connect(ID, round(ROUND_B)).tv);
    }

    @Test(timeout = 15000) public void delayedByeCannotUndoHandoffToNewRetry() throws Exception {
        Phone p = approvedPhone();
        Phone next = hello(ID, round(ROUND_B));
        assertTrue(MirrorHub.admit(next.session).accepted());
        hangUp(p); // 旧会话的批准交给仍在等 ACK 的新会话
        withdraw(ROUND_A);
        MirrorHub.cancelAdmit(next.session);
        assertNotNull(connect(ID, round(ROUND_B)).tv);
    }

    @Test(timeout = 15000) public void withdrawnSuccessorCannotRefundAnApprovalTransferredLater() throws Exception {
        Phone p = approvedPhone();
        Phone next = hello(ID, round(ROUND_B));
        assertTrue(MirrorHub.admit(next.session).accepted());
        withdraw(ROUND_B);
        assertSame("撤回不关已有连接", p.tv, MirrorHub.current());
        hangUp(p);
        MirrorHub.cancelAdmit(next.session);
        assertNull(connect(ID, round(ROUND_C)).tv);
    }

    private static void failAckWrite(Phone next) throws IOException {
        next.tvSocket.shutdownOutput();
        assertThrows(SocketException.class, () -> next.session.acceptHello(TV, 0));
    }

    private static void failAck(Phone next) throws IOException {
        failAckWrite(next);
        MirrorHub.cancelAdmit(next.session);
    }

    /** 先断开 A，再让 B 写 ACK 失败。只用 Hub 锁改变 A 的清理回调与 B 结算的先后。 */
    private void auditAckLoss(boolean delayCleanup, boolean withdrawEarly, boolean exit) throws Exception {
        Phone old = approvedPhone();
        Phone next = hello(ID, round(ROUND_B));
        assertTrue(MirrorHub.admit(next.session).accepted());
        if (withdrawEarly) withdraw(ROUND_B);
        if (!delayCleanup) {
            old.tv.close(EndReason.connectionError("A 断线"), false);
            hangUp(old);
        }
        synchronized (MirrorHub.class) {
            if (delayCleanup) old.tv.close(EndReason.connectionError("A 断线"), false);
            assertTrue(old.tv.isClosed());
            failAck(next);
            assertNull("等清理回调之前就应结算 A", old.tv.admission.approval);
            if (delayCleanup) assertSame(old.tv, MirrorHub.current());
        }
        if (delayCleanup) hangUp(old);
        if (!withdrawEarly) withdraw(ROUND_B);
        assertEquals(0, MirrorHub.rememberedPhones());
        if (exit) {
            MirrorHub.onTvExit();
            assertFalse(MirrorHub.hasExitDeniedForTest(ID, old.tv.remoteIp()));
        } else {
            Phone retry = connect(ID, round(ROUND_C));
            assertNull("迟到的清理不能再退一次批准", retry.tv);
            assertEquals(Protocol.REASON_NEED_CONFIRM, retry.ack.get("reason", ""));
        }
    }

    @Test(timeout = 15000) public void auditControlEarly() throws Exception {
        auditAckLoss(false, true, false);
    }

    @Test(timeout = 15000) public void auditControlLate() throws Exception {
        auditAckLoss(false, false, false);
    }

    @Test(timeout = 15000) public void auditBlockedEarly() throws Exception {
        auditAckLoss(true, true, false);
    }

    @Test(timeout = 15000) public void auditBlockedLate() throws Exception {
        auditAckLoss(true, false, false);
    }

    @Test(timeout = 15000) public void auditBlockedExit() throws Exception {
        auditAckLoss(true, true, true);
    }

    @Test(timeout = 15000) public void failedSuccessorRefundsOnceUnderItsOwnRoundBeforeCleanup() throws Exception {
        Phone old = approvedPhone();
        long deadline = old.tv.admission.approval.untilUs;
        Phone next = hello(ID, round(ROUND_B));
        assertTrue(MirrorHub.admit(next.session).accepted());
        synchronized (MirrorHub.class) {
            old.tv.close(EndReason.connectionError("A 断线"), false);
            failAck(next);
            assertNull(old.tv.admission.approval);
            assertEquals(ROUND_B, next.session.admission.approval.waitId);
            withdraw(ROUND_A); // 旧轮的撤回不能拿走已交给 B 的批准
        }
        hangUp(old);
        Phone retry = connect(ID, round(ROUND_C));
        assertNotNull(retry.tv);
        assertEquals(deadline, retry.tv.admission.approval.untilUs);
        MirrorHub.cancelAdmit(next.session); // 重复取消也不能多退一份
        withdraw(ROUND_C);
        hangUp(retry);
        assertEquals(0, MirrorHub.rememberedPhones());
        assertNull(connect(ID, round("dddddddddddddddddddddddddddddddd")).tv);
    }

    @Test(timeout = 15000) public void failedSuccessorLeavesLivePhoneAndItsApprovalAlone() throws Exception {
        Phone old = approvedPhone();
        TakeoverPolicy.Approval approval = old.tv.admission.approval;
        Phone next = hello(ID, round(ROUND_B));
        assertTrue(MirrorHub.admit(next.session).accepted());
        withdraw(ROUND_B);
        failAck(next);
        assertSame(old.tv, MirrorHub.current());
        assertFalse(old.tv.isClosed());
        assertSame(approval, old.tv.admission.approval);
        hangUp(old);
        assertNotNull(connect(ID, round(ROUND_C)).tv);
    }

    private static KeyValues waiting(String tag, int elapsedMs) {
        return round(tag).put("waitMs", elapsedMs).put("waitLeftMs", 30000 - elapsedMs);
    }

    /** 不在手机端读取批准后的 ACK，保留同一轮首次来访的重试预算。 */
    Handoff startWithUnreadAck() throws IOException {
        assertNull(connect(ID, waiting(ROUND_A, 0)).tv);
        approve();
        Phone a = hello(ID, waiting(ROUND_A, 2000));
        assertTrue(MirrorHub.admit(a.session).accepted());
        a.session.acceptHello(TV, 1000000);
        MirrorHub.activate(a.session);
        a.tv = a.session;
        assertSame(a.tv, MirrorHub.current());
        return new Handoff(a);
    }

    /** A 已启动，B 还未 activate。真页面与纯 JVM 测试共享同一套回环握手。 */
    final class Handoff {
        private final Phone a;
        private Phone b;

        Handoff() throws IOException {
            a = approvedPhone();
        }

        private Handoff(Phone started) {
            a = started;
        }

        void failSameRoundBeforeDisconnect() throws IOException {
            b = hello(ID, waiting(ROUND_A, 3000));
            assertTrue(MirrorHub.admit(b.session).accepted());
            failAck(b);
            assertFalse(a.tv.isClosed());
        }

        void dropSocket() throws IOException {
            a.socket.close();
        }

        KeyValues retry(String tag) throws IOException {
            return connect(ID, waiting(tag, 4000)).ack;
        }

        void admit() throws IOException {
            admit(ROUND_B);
        }

        void admit(String tag) throws IOException {
            b = hello(ID, round(tag));
            assertTrue(MirrorHub.admit(b.session).accepted());
        }

        void ack() throws IOException {
            b.session.acceptHello(TV, 0);
        }

        void loseAck() throws IOException {
            failAckWrite(b); // 握手线程尚未执行 cancelAdmit
        }

        void withdrawRetry() throws IOException {
            withdraw(ROUND_B);
        }

        void disconnect() {
            a.tv.close(EndReason.connectionError("A 断线"), false);
        }

        void awaitCleanup() throws Exception {
            hangUp(a);
        }

        void activate() {
            MirrorHub.activate(b.session);
            assertSame(b.session, MirrorHub.current());
            b.tv = b.session;
        }

        void endRetry(boolean admitNext) throws Exception {
            Phone old = b;
            if (admitNext) {
                admit(ROUND_C);
                ack();
            }
            hangUp(old);
        }

        void assertDeniedOnce(String tag) throws IOException {
            assertTrue(MirrorHub.hasExitDeniedForTest(ID, a.tv.remoteIp()));
            Phone retry = connect(ID, round(tag));
            assertEquals(Protocol.REASON_DENIED, retry.ack.get("reason", ""));
            assertFalse(MirrorHub.hasExitDeniedForTest(ID, a.tv.remoteIp()));
            assertFalse(MirrorHub.firstVisitPrompt().visible);
        }

        Session scanAgain() throws IOException {
            return connect(ID, round(ROUND_C).put(DiscoveryQr.KEY_QR_TOKEN, issue(93))).tv;
        }

        void assertExitStopsActivation() {
            assertTrue(b.session.isClosed());
            assertEquals(EndReason.Kind.TV_EXIT, b.session.endReason().kind);
            assertTrue(b.session.byeWritten());
            assertFalse(MirrorHub.hasExitDeniedForTest(ID, a.tv.remoteIp()));
            MirrorHub.activate(b.session);
            assertNotSame(b.session, MirrorHub.current());
        }

        void assertRetryAfterExit(boolean withdrawn) throws Exception {
            awaitCleanup();
            assertFalse(b.session.byeWritten());
            assertEquals(0, MirrorHub.rememberedPhones());
            assertEquals(!withdrawn, MirrorHub.hasExitDeniedForTest(ID, a.tv.remoteIp()));
            Phone retry = connect(ID, round(withdrawn ? ROUND_C : ROUND_B));
            assertEquals(withdrawn ? Protocol.REASON_NEED_CONFIRM : Protocol.REASON_DENIED,
                    retry.ack.get("reason", ""));
            assertEquals(withdrawn, MirrorHub.firstVisitPrompt().visible);
            assertFalse("送达一次即清除", MirrorHub.hasExitDeniedForTest(ID, a.tv.remoteIp()));
        }

        void cancel() {
            MirrorHub.cancelAdmit(b.session);
        }

        void home() {
            boolean hasSession = MirrorHub.hasSessionForExit(a.tv);
            assertEquals(LeavePolicy.Action.EXIT, LeavePolicy.onStop(false, false, false, hasSession, null));
            MirrorHub.onTvExit();
            MirrorHub.disconnectCurrent(Protocol.BYE_TV_EXIT);
        }
    }

    private void homeWithPending(boolean cleaned) throws Exception {
        Handoff h = new Handoff();
        h.admit();
        h.ack();
        if (cleaned) {
            h.awaitCleanup();
            assertFalse(MirrorHub.hasSessionForExit(null));
            assertFalse(MirrorHub.hasSessionForExit(h.b.session));
        }
        h.home();
        h.assertExitStopsActivation();
        h.awaitCleanup();
    }

    @Test(timeout = 15000) public void r2HomeEarlyCleanup() throws Exception {
        homeWithPending(true);
    }

    @Test(timeout = 15000) public void r2HomeLateCleanup() throws Exception {
        homeWithPending(false);
    }

    private void retryAfterExit(boolean delayed, boolean withdrawn) throws Exception {
        Handoff h = new Handoff();
        h.admit();
        if (!delayed) h.awaitCleanup();
        synchronized (MirrorHub.class) {
            if (delayed) h.disconnect();
            h.loseAck();
            if (withdrawn) h.withdrawRetry();
            h.home();
            h.cancel();
        }
        h.assertRetryAfterExit(withdrawn);
    }

    @Test(timeout = 15000) public void r2RetryBeforeCleanup() throws Exception {
        retryAfterExit(true, false);
    }

    @Test(timeout = 15000) public void r2RetryAfterCleanup() throws Exception {
        retryAfterExit(false, false);
    }

    @Test(timeout = 15000) public void r2WithdrawBeforeCleanup() throws Exception {
        retryAfterExit(true, true);
    }

    @Test(timeout = 15000) public void r2WithdrawAfterCleanup() throws Exception {
        retryAfterExit(false, true);
    }

    @Test(timeout = 15000) public void r2HeardBeforeExitWhileReaderWaitsForHub() throws Exception {
        Handoff h = new Handoff();
        h.admit();
        synchronized (MirrorHub.class) {
            ping(h.a); // 读线程已发布 phoneHeard，仍在等 Hub 锁写入信任
            h.disconnect();
            h.loseAck();
            h.home();
            assertNull(h.b.session.admission.approval);
            h.cancel();
        }
        h.awaitCleanup();
        assertFalse(MirrorHub.hasExitDeniedForTest(ID, h.a.tv.remoteIp()));
        long end = System.currentTimeMillis() + 3000;
        while (MirrorHub.rememberedPhones() == 0 && System.currentTimeMillis() < end) Thread.sleep(5);
        assertEquals(1, MirrorHub.rememberedPhones());
    }
}
