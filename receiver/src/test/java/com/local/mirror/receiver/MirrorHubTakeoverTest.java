package com.local.mirror.receiver;

import static org.junit.Assert.*;

import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.Message;
import com.local.mirror.proto.MessageReader;
import com.local.mirror.proto.MessageWriter;
import com.local.mirror.proto.Protocol;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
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
    }

    /** 手机端：连上、发前导和 HELLO，返回读 HELLO_ACK 用的 reader（读之前要先让电视端握手）。 */
    private MessageReader phone(String id, String name) throws IOException {
        Socket c = new Socket("127.0.0.1", server.getLocalPort());
        clients.add(c);
        MessageWriter w = new MessageWriter(c.getOutputStream());
        w.writePreamble();
        KeyValues kv = new KeyValues().put("proto", Protocol.VERSION).put("name", name);
        if (id != null) kv.put("id", id);
        w.write(Message.kv(Protocol.HELLO, kv));
        return new MessageReader(c.getInputStream());
    }

    /** 电视端：和 MirrorService.handleConnection 相同的流程；被拒时返回 null。 */
    private Session tvAccept() throws IOException {
        Session s = new Session(server.accept());
        sessions.add(s);
        s.readHello();
        String refuse = MirrorHub.admit(s);
        if (refuse != null) {
            s.rejectHello("电视", "1920x1080", "avc", 1000000, refuse);
            return null;
        }
        s.acceptHello("电视", "1920x1080", "avc", 1000000);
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
        assertNull(MirrorHub.admit(sd));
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
}
