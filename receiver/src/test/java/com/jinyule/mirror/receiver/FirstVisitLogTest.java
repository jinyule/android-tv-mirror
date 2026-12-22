package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.DiscoveryQr;
import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.MessageWriter;
import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.TrustProof;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLog;

import java.io.File;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 第 51 节：密钥、证明、扫码令牌、手机 id 不进电视的日志。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 21)
public class FirstVisitLogTest {
    private static final TvIdentity TV = new TvIdentity("电视", "1920x1080", "avc", "tv-test-1");
    private static final String ID = "11111111-2222-3333-4444-555555555555";

    @Before
    public void setUp() {
        MirrorHub.resetTakeoverForTest();
        ShadowLog.clear();
    }

    private static Session connect(Message first) throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
                Socket c = new Socket("127.0.0.1", server.getLocalPort())) {
            MessageWriter w = new MessageWriter(c.getOutputStream());
            w.writePreamble();
            w.write(first);
            Session s = new Session(server.accept());
            s.readHello();
            if (first.type != Protocol.HELLO) {
                MirrorHub.cancelRequest(s);
                s.close("测试", false);
                return s;
            }
            TakeoverPolicy.Decision d = MirrorHub.admit(s);
            if (d.accepted()) {
                s.acceptHello(TV, 1000000);
                MirrorHub.activate(s);
                w.write(Message.kv(Protocol.PING, new KeyValues()));
                long end = System.currentTimeMillis() + 3000;
                while (MirrorHub.rememberedPhones() == 0 && System.currentTimeMillis() < end) Thread.sleep(5);
                s.close("测试", false);
                s.awaitStopped(3000);
            } else {
                MirrorHub.reject(s, TV, 1000000, d);
                s.close("测试", false);
            }
            return s;
        }
    }

    @Test(timeout = 20000)
    public void nothingSecretInLogs() throws Exception {
        String token = DiscoveryQr.newToken(new Random(3));
        KeyValues hello = new KeyValues().put("proto", Protocol.VERSION).put("name", "小明的手机").put("id", ID);
        TrustProof.putProof(hello, TrustProof.newKey(new Random(4)), "tv-test-1", ID, 5);
        connect(Message.kv(Protocol.HELLO, hello));
        connect(Message.kv(Protocol.BYE, new KeyValues().put("reason", Protocol.BYE_USER).put("id", ID)));
        DiscoveryScans.get().issued(token, android.os.SystemClock.elapsedRealtime(), System.currentTimeMillis());
        Session ok = connect(Message.kv(Protocol.HELLO, DiscoveryQr.putQrToken(hello, token)));
        assertNotNull(ok.trustKey);
        MirrorHub.forgetPhones();
        // 离开播放页时记拒绝：正等着的那台
        connect(Message.kv(Protocol.HELLO, new KeyValues().put("proto", Protocol.VERSION).put("name", "小明的手机").put("id", ID)));
        MirrorHub.onTvExit();

        StringBuilder all = new StringBuilder();
        for (ShadowLog.LogItem i : ShadowLog.getLogs()) {
            all.append(i.msg).append('\n');
            if (i.throwable != null) all.append(i.throwable).append('\n');
        }
        String s = all.toString();
        assertTrue(s, s.contains("HELLO") && s.contains("记住这台手机") && s.contains("取消请求") && s.contains("记为拒绝"));
        for (String secret : new String[] {ID, token, ok.trustKey, hello.get(TrustProof.KEY_MAC, "")}) {
            assertFalse(secret, s.contains(secret));
        }
    }

    /** 回环测试走不到的日志（MirrorService 里的）：源码里没有一处 Log 或异常直接拼这些字段。 */
    @Test
    public void noLogStatementTouchesThem() throws Exception {
        Pattern call = Pattern.compile("(?:Log\\.[a-z]+|new [A-Za-z.]*Exception)\\((.*?)\\);", Pattern.DOTALL);
        Pattern bad = Pattern.compile("deviceId|trustKey|trustProof\\.|qrToken|\\btoken\\b|promptId|\\br\\.id\\b");
        int seen = 0;
        for (File f : new File("src/main/java/com/jinyule/mirror/receiver").listFiles()) {
            Matcher m = call.matcher(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
            while (m.find()) {
                seen++;
                // 引号里的字不算
                String args = m.group(1).replaceAll("\"[^\"]*\"", "").replaceAll("trustKey == null", "");
                assertFalse(f.getName() + ": " + m.group(), bad.matcher(args).find());
            }
        }
        assertTrue("没扫到源码", seen > 50);
    }
}
