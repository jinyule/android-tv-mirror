package com.jinyule.mirror.proto;

import static org.junit.Assert.*;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;

/** 手机让电视写说明的消息（DESIGN 第 5 节 TV_TIP）：只认代号，其余都当收起。 */
public class TvTipTest {
    @Test
    public void roundTrip() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        MessageWriter w = new MessageWriter(out);
        w.write(TvTip.message(TvTip.BLACK));
        w.write(TvTip.message(TvTip.NONE));
        MessageReader r = new MessageReader(new ByteArrayInputStream(out.toByteArray()));
        assertSame(TvTip.BLACK, TvTip.code(r.read()));
        assertSame(TvTip.NONE, TvTip.code(r.read()));
        assertEquals("TV_TIP", Protocol.typeName(Protocol.TV_TIP));
    }

    @Test
    public void anythingElseMeansNone() {
        assertSame(TvTip.NONE, TvTip.code(null));
        assertSame(TvTip.NONE, TvTip.code(Message.empty(Protocol.TV_TIP)));
        for (String s : new String[] {"", "BLACK", "black ", "blackx", "slow", "任意文字"}) {
            assertSame(s, TvTip.NONE, TvTip.code(TvTip.message(s)));
        }
        assertSame("别的键", TvTip.NONE, TvTip.code(Message.kv(Protocol.TV_TIP, new KeyValues().put("text", "black"))));
        assertSame("不是文字", TvTip.NONE, TvTip.code(new Message(Protocol.TV_TIP, 0, 0, new byte[] {-1, -2, 0, 61, -3})));
        assertSame("别的消息", TvTip.NONE,
                TvTip.code(Message.kv(Protocol.STATS, new KeyValues().put(TvTip.KEY, TvTip.BLACK))));
    }

    /** 长度按整条负载算：代号对，但拖着一大串别的，也不认。 */
    @Test
    public void lengthLimit() {
        int base = TvTip.message(TvTip.BLACK).length + "p=\n".length();
        assertSame(TvTip.BLACK, TvTip.code(padded(TvTip.MAX_BYTES - base)));
        assertSame(TvTip.NONE, TvTip.code(padded(TvTip.MAX_BYTES - base + 1)));
    }

    private static Message padded(int n) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < n; i++) b.append('x');
        return Message.kv(Protocol.TV_TIP, new KeyValues().put(TvTip.KEY, TvTip.BLACK).put("p", b.toString()));
    }

    @Test
    public void support() {
        assertTrue(TvTip.supported(TvTip.putSupport(new KeyValues())));
        assertTrue("以后的版本", TvTip.supported(new KeyValues().put(TvTip.KEY_SUPPORT, 2)));
        assertFalse("老电视", TvTip.supported(new KeyValues()));
        assertFalse(TvTip.supported(null));
        assertFalse(TvTip.supported(new KeyValues().put(TvTip.KEY_SUPPORT, 0)));
        assertFalse(TvTip.supported(new KeyValues().put(TvTip.KEY_SUPPORT, "yes")));
    }

    /** 丢一两条重说的消息，电视不该收起。 */
    @Test
    public void expiryLeavesRoomForLateRepeats() {
        assertTrue(TvTip.EXPIRE_MS >= 2 * TvTip.REPEAT_MS + 1000);
    }
}
