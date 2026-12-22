package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.MessageWriter;
import com.jinyule.mirror.proto.PairQr;
import com.jinyule.mirror.proto.Protocol;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * 第 34 轮（DAY2-review4 m5）：真实的 {@link QrPairEnv#castingPhoneId} 接线。回环上走一遍 MirrorService 的握手
 * （readHello → admit → acceptHello → activate），{@link MirrorHub#current()} 是真的 {@link Session}，id 从 HELLO 来；
 * 再用真实的 QrPairEnv 建 {@link QrPairHub}，看收到 show 时选哪一版：同一个 id → 整页版，别的 id / 投屏方没带 id → 卡片版。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 21)
public class QrPairEnvCastingIdTest {
    private static final TvIdentity TV = new TvIdentity("电视", "1920x1080", "avc", "tv-test-1");
    private ServerSocket server;
    private final List<Socket> clients = new ArrayList<Socket>();
    private final List<Session> sessions = new ArrayList<Session>();

    @Before
    public void setUp() throws IOException {
        server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        MirrorHub.resetTakeoverForTest();
    }

    @After
    public void tearDown() throws IOException {
        for (Session s : sessions) s.close("测试结束", false);
        for (Session s : sessions) s.awaitStopped(3000);
        for (Socket c : clients) c.close();
        server.close();
        QrPairHub.install(null);
    }

    /** 手机连上发 HELLO（id 为 null 时不带 id），第一次来在电视上按了确认，电视接受并开始投屏。 */
    private Session cast(String id) throws IOException {
        assertFalse("第一次来要先问", MirrorHub.admit(connect(id)).accepted());
        assertTrue(MirrorHub.approveFirstVisit(MirrorHub.firstVisitPrompt().cycle));
        Session s = connect(id);
        TakeoverPolicy.Decision d = MirrorHub.admit(s);
        assertTrue(d.accepted());
        s.acceptHello(TV, 1000000);
        MirrorHub.activate(s);
        assertSame(s, MirrorHub.current());
        return s;
    }

    private Session connect(String id) throws IOException {
        Socket c = new Socket("127.0.0.1", server.getLocalPort());
        clients.add(c);
        MessageWriter w = new MessageWriter(c.getOutputStream());
        w.writePreamble();
        KeyValues kv = new KeyValues().put("proto", Protocol.VERSION).put("name", "手机");
        if (id != null) kv.put("id", id);
        w.write(Message.kv(Protocol.HELLO, kv));
        Session s = new Session(server.accept());
        sessions.add(s);
        s.readHello();
        return s;
    }

    private static boolean castLayoutOnShow(QrPairEnv env, String sid, String showId) {
        QrPairHub hub = new QrPairHub(env);
        hub.onShow(new QrPairHubTest.FakePeer(), new PairQr.Show(sid, showId, "iQOO 12", QrPairHubTest.QR,
                Protocol.PAIR_QR_TTL_MS), QrMatrix.encode(QrPairHubTest.QR, 10));
        assertSame(QrPairHub.View.Phase.QR, hub.view().phase);
        return hub.view().casting;
    }

    @Test(timeout = 20000)
    public void castingPhoneIdComesFromHelloOfCurrentSession() throws Exception {
        QrPairEnv env = new QrPairEnv(RuntimeEnvironment.getApplication());
        Session s = cast("phone-a");
        assertTrue(env.casting());
        assertEquals("HELLO 的 id", "phone-a", env.castingPhoneId());
        assertFalse("同一台手机：整页版", castLayoutOnShow(env, "sid0000a", "phone-a"));
        assertTrue("别的手机：卡片版", castLayoutOnShow(env, "sid0000b", "phone-b"));

        s.close("测试", false);
        s.awaitStopped(3000);
        assertNull("会话结束：没有投屏的手机", env.castingPhoneId());
        assertFalse("没在投屏：整页版", castLayoutOnShow(env, "sid0000c", "phone-b"));
    }

    @Test(timeout = 20000)
    public void castingPhoneWithoutIdIsEmptyAndGetsCard() throws Exception {
        QrPairEnv env = new QrPairEnv(RuntimeEnvironment.getApplication());
        cast(null);
        assertEquals("手机没带 id：空串", "", env.castingPhoneId());
        assertTrue("判断不了是不是同一台：卡片版", castLayoutOnShow(env, "sid0000a", "phone-a"));
    }
}
