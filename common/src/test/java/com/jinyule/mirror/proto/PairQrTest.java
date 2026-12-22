package com.jinyule.mirror.proto;

import static org.junit.Assert.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Random;
import org.junit.Test;

/** DESIGN-qr-pairing §7.3、§7.6：PAIR_QR / PAIR_QR_STATE 的往返、校验、钳范围、打码。 */
public class PairQrTest {
    static final String SID = "a1b2c3d4e5f6";
    static final String ID = "3f1c2a7e-0d4b-4c3e-9a51-0b6a7f2e9c11";
    static final String PASSWORD = "Xy7Qp2Lm9Rt4";
    static final String QR = "WIFI:T:ADB;S:studio-k3j9x2m7qa;P:" + PASSWORD + ";;";

    private static Message wire(Message m) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        new MessageWriter(bos).write(m);
        return new MessageReader(new ByteArrayInputStream(bos.toByteArray())).read(Protocol.MAX_HANDSHAKE_PAYLOAD);
    }

    private static KeyValues kv(String text) {
        return KeyValues.decode(text.getBytes(Protocol.UTF8));
    }

    private static String showText(String extra) {
        return "v=1\nop=show\nsid=" + SID + "\nid=" + ID + "\nname=iQOO 12\nqr=" + QR + "\nttlMs=300000\n" + extra;
    }

    @Test
    public void showRoundTrip() throws Exception {
        Message m = wire(PairQr.show(SID, ID, "iQOO 12", QR, Protocol.PAIR_QR_TTL_MS));
        assertEquals(Protocol.PAIR_QR, m.type);
        KeyValues kv = m.kv();
        assertSame(Protocol.PAIR_QR_OP_SHOW, PairQr.op(kv));
        PairQr.Show s = PairQr.parseShow(kv);
        assertNotNull(s);
        assertEquals(SID, s.sid);
        assertEquals(ID, s.id);
        assertEquals("iQOO 12", s.name);
        assertEquals(QR, s.qr);
        assertEquals(300_000L, s.ttlMs);
        assertNull(PairQr.parseHide(kv));
        // 首条消息：负载远小于握手上限
        assertTrue(m.length < Protocol.MAX_HANDSHAKE_PAYLOAD);
    }

    @Test
    public void showClampsTtlAndNullName() {
        PairQr.Show s = PairQr.parseShow(PairQr.show(SID, ID, null, QR, 1).kv());
        assertEquals("", s.name);
        assertEquals(Protocol.PAIR_QR_TTL_MIN_MS, s.ttlMs);
        s = PairQr.parseShow(PairQr.show(SID, ID, "x", QR, Long.MAX_VALUE).kv());
        assertEquals(Protocol.PAIR_QR_TTL_MAX_MS, s.ttlMs);
        // 电视端收到的原始值同样钳住
        assertEquals(Protocol.PAIR_QR_TTL_MAX_MS, PairQr.parseShow(kv(showText("").replace("ttlMs=300000", "ttlMs=999999999"))).ttlMs);
        assertEquals(Protocol.PAIR_QR_TTL_MIN_MS, PairQr.parseShow(kv(showText("").replace("ttlMs=300000", "ttlMs=-5"))).ttlMs);
        assertEquals(180_000L, PairQr.parseShow(kv(showText("").replace("ttlMs=300000", "ttlMs= 180000 "))).ttlMs);
        assertEquals(30_000L, PairQr.clampTtl(0));
        assertEquals(300_000L, PairQr.clampTtl(300_001));
        assertEquals(300_000L, PairQr.clampTtl(Protocol.PAIR_QR_TTL_MS));
    }

    @Test
    public void showNameIsTrimmedNewlineSafe() {
        PairQr.Show s = PairQr.parseShow(PairQr.show(SID, ID, "  我的\n手机 ", QR, 300_000).kv());
        assertEquals("我的 手机", s.name);
        // 缺 name：当空串（电视用 _noname 文案）
        assertEquals("", PairQr.parseShow(kv(showText("").replace("name=iQOO 12\n", ""))).name);
    }

    @Test
    public void showRejectsBadFields() {
        assertNotNull(PairQr.parseShow(kv(showText(""))));
        assertNotNull(PairQr.parseShow(kv(showText("future=1\n")))); // 未知 key 忽略
        assertNull(PairQr.parseShow(null));
        assertNull(PairQr.parseShow(kv(showText("").replace("v=1", "v=2"))));
        assertNull(PairQr.parseShow(kv(showText("").replace("v=1\n", ""))));
        assertNull(PairQr.parseShow(kv(showText("").replace("op=show", "op=SHOW"))));
        assertNull(PairQr.parseShow(kv(showText("").replace("op=show", "op=hide"))));
        assertNull(PairQr.parseShow(kv(showText("").replace("sid=" + SID, "sid=short"))));
        assertNull(PairQr.parseShow(kv(showText("").replace("sid=" + SID, "sid=ABCDEFGH12"))));
        assertNull(PairQr.parseShow(kv(showText("").replace("sid=" + SID, "sid=0123456789abcdefg"))));
        assertNull(PairQr.parseShow(kv(showText("").replace("id=" + ID + "\n", ""))));
        assertNull(PairQr.parseShow(kv(showText("").replace("id=" + ID, "id=a b"))));
        assertNull(PairQr.parseShow(kv(showText("").replace("qr=" + QR + "\n", ""))));
        assertNull(PairQr.parseShow(kv(showText("").replace("qr=" + QR, "qr=hello"))));
        assertNull(PairQr.parseShow(kv(showText("").replace("ttlMs=300000\n", ""))));
        assertNull(PairQr.parseShow(kv(showText("").replace("ttlMs=300000", "ttlMs=5min"))));
    }

    @Test
    public void builderRejectsProgrammerErrors() {
        assertThrows(IllegalArgumentException.class, () -> PairQr.show("bad", ID, "x", QR, 1));
        assertThrows(IllegalArgumentException.class, () -> PairQr.show(SID, "", "x", QR, 1));
        assertThrows(IllegalArgumentException.class, () -> PairQr.show(SID, ID, "x", "WIFI:T:ADB;S:x;;", 1));
        assertThrows(IllegalArgumentException.class, () -> PairQr.hide(SID, ID, "whatever"));
        assertThrows(IllegalArgumentException.class, () -> PairQr.hide(SID, ID, null));
        assertThrows(IllegalArgumentException.class, () -> PairQr.state(SID, "gone", null, 0));
        // 异常信息不含密码
        try {
            PairQr.show(SID, ID, "x", QR + "\u00e9", 1);
            fail();
        } catch (IllegalArgumentException e) {
            assertFalse(e.getMessage().contains(PASSWORD));
        }
    }

    @Test
    public void qrValidation() {
        assertTrue(PairQr.isValidQr(QR));
        assertTrue(PairQr.isValidQr("WIFI:T:ADB;S:a;P:b;;"));
        // 转义过的特殊字符（AOSP 的反斜杠转义）也是可打印 ASCII
        assertTrue(PairQr.isValidQr("WIFI:T:ADB;S:a\\;b;P:c\\:d;;"));
        assertFalse(PairQr.isValidQr((String) null));
        assertFalse(PairQr.isValidQr(""));
        assertFalse(PairQr.isValidQr("WIFI:T:ADB;S:;;"));
        assertFalse(PairQr.isValidQr("WIFI:T:ADB;S:a;P:b;")); // 没有 ;; 结尾
        assertFalse(PairQr.isValidQr("WIFI:T:WPA;S:a;P:b;;")); // 不是 ADB
        assertFalse(PairQr.isValidQr("WIFI:T:ADB;S:;P:b;;")); // 服务名为空
        assertFalse(PairQr.isValidQr("WIFI:T:ADB;S:abc;;")); // 没有密码
        assertFalse(PairQr.isValidQr("WIFI:T:ADB;S:a;P:b\t;;"));
        assertFalse(PairQr.isValidQr("WIFI:T:ADB;S:电视;P:b;;"));
        StringBuilder sb = new StringBuilder("WIFI:T:ADB;S:a;P:");
        while (sb.length() < Protocol.PAIR_QR_MAX_BYTES - 2) sb.append('x');
        sb.append(";;");
        assertEquals(Protocol.PAIR_QR_MAX_BYTES, sb.length());
        assertTrue(PairQr.isValidQr(sb.toString()));
        sb.insert(sb.length() - 2, 'x');
        assertFalse(PairQr.isValidQr(sb.toString()));
    }

    @Test
    public void hideRoundTripAndWhyNormalization() throws Exception {
        String[] known = {Protocol.PAIR_QR_WHY_PAIRED, Protocol.PAIR_QR_WHY_CANCEL, Protocol.PAIR_QR_WHY_FALLBACK,
                Protocol.PAIR_QR_WHY_TIMEOUT, Protocol.PAIR_QR_WHY_FAILED};
        for (String why : known) {
            Message m = wire(PairQr.hide(SID, ID, new String(why))); // 非 intern 的同值字符串也行
            assertEquals(Protocol.PAIR_QR, m.type);
            assertSame(Protocol.PAIR_QR_OP_HIDE, PairQr.op(m.kv()));
            PairQr.Hide h = PairQr.parseHide(m.kv());
            assertEquals(SID, h.sid);
            assertEquals(ID, h.id);
            assertSame(why, h.why);
            assertNull(PairQr.parseShow(m.kv()));
            assertFalse(m.kv().has(PairQr.KEY_QR));
        }
        String base = "v=1\nop=hide\nsid=" + SID + "\nid=" + ID + "\n";
        assertSame(Protocol.PAIR_QR_WHY_CANCEL, PairQr.parseHide(kv(base + "why=later\n")).why);
        assertSame(Protocol.PAIR_QR_WHY_CANCEL, PairQr.parseHide(kv(base)).why);
        assertSame(Protocol.PAIR_QR_WHY_PAIRED, PairQr.parseHide(kv(base + "why= paired \n")).why);
        assertNull(PairQr.parseHide(kv(base.replace("sid=" + SID, "sid=x"))));
        assertNull(PairQr.parseHide(kv(base.replace("id=" + ID + "\n", ""))));
        assertNull(PairQr.parseHide(kv(base.replace("v=1", "v=0"))));
    }

    @Test
    public void stateRoundTrip() throws Exception {
        Message m = wire(PairQr.state(SID, Protocol.PAIR_QR_SHOWN, null, 250_000));
        assertEquals(Protocol.PAIR_QR_STATE, m.type);
        PairQr.State st = PairQr.parseState(m.kv());
        assertTrue(st.isShown());
        assertSame(Protocol.PAIR_QR_SHOWN, st.state);
        assertNull(st.why);
        assertEquals(250_000L, st.ttlMs);
        assertFalse(m.kv().has(PairQr.KEY_WHY));

        st = PairQr.parseState(wire(PairQr.state(SID, Protocol.PAIR_QR_SHOWN, null, 1)).kv());
        assertEquals(Protocol.PAIR_QR_TTL_MIN_MS, st.ttlMs);

        String[] hidden = {Protocol.PAIR_QR_WHY_PHONE, Protocol.PAIR_QR_WHY_USER, Protocol.PAIR_QR_WHY_LEFT,
                Protocol.PAIR_QR_WHY_BUSY, Protocol.PAIR_QR_WHY_TTL, Protocol.PAIR_QR_WHY_REPLACED,
                Protocol.PAIR_QR_WHY_GONE, Protocol.PAIR_QR_WHY_ERROR};
        for (String why : hidden) {
            st = PairQr.parseState(wire(PairQr.state(SID, Protocol.PAIR_QR_HIDDEN, why, 0)).kv());
            assertTrue(st.isHidden());
            assertSame(why, st.why);
            assertEquals(0L, st.ttlMs);
        }
        String[] refused = {Protocol.PAIR_QR_WHY_BUSY, Protocol.PAIR_QR_WHY_PROMPT, Protocol.PAIR_QR_WHY_RATE,
                Protocol.PAIR_QR_WHY_BAD, Protocol.PAIR_QR_WHY_VERSION, Protocol.PAIR_QR_WHY_ERROR};
        for (String why : refused) {
            st = PairQr.parseState(wire(PairQr.state(SID, Protocol.PAIR_QR_REFUSED, why, 0)).kv());
            assertTrue(st.isRefused());
            assertSame(why, st.why);
        }
        // why 为空按 error
        assertSame(Protocol.PAIR_QR_WHY_ERROR,
                PairQr.parseState(PairQr.state(SID, Protocol.PAIR_QR_HIDDEN, null, 0).kv()).why);
    }

    @Test
    public void stateToleratesUnknownAndBadSid() {
        // 手机收到未知 why 按 error；refused 的取值表里没有 user、hidden 的表里没有 rate
        assertSame(Protocol.PAIR_QR_WHY_ERROR, PairQr.parseState(kv("v=1\nsid=" + SID + "\nstate=hidden\nwhy=nuked\n")).why);
        assertSame(Protocol.PAIR_QR_WHY_ERROR, PairQr.parseState(kv("v=1\nsid=" + SID + "\nstate=refused\nwhy=user\n")).why);
        assertSame(Protocol.PAIR_QR_WHY_ERROR, PairQr.parseState(kv("v=1\nsid=" + SID + "\nstate=hidden\nwhy=rate\n")).why);
        assertSame(Protocol.PAIR_QR_WHY_ERROR, PairQr.parseState(kv("v=1\nsid=" + SID + "\nstate=hidden\n")).why);
        // 坏请求的 refused bad 回的是空 sid
        PairQr.State st = PairQr.parseState(PairQr.state("NOT A SID", Protocol.PAIR_QR_REFUSED, Protocol.PAIR_QR_WHY_BAD, 0).kv());
        assertEquals("", st.sid);
        assertSame(Protocol.PAIR_QR_WHY_BAD, st.why);
        // 不合法的
        assertNull(PairQr.parseState(null));
        assertNull(PairQr.parseState(kv("v=1\nsid=" + SID + "\nstate=maybe\n")));
        assertNull(PairQr.parseState(kv("v=1\nsid=" + SID + "\n")));
        assertNull(PairQr.parseState(kv("v=2\nsid=" + SID + "\nstate=hidden\n")));
        assertNull(PairQr.parseState(kv("v=1\nsid=BAD\nstate=hidden\n")));
        assertNull(PairQr.parseState(kv("v=1\nsid=" + SID + "\nstate=shown\n")));
        assertNull(PairQr.parseState(kv("v=1\nsid=" + SID + "\nstate=shown\nttlMs=x\n")));
    }

    @Test
    public void versionAndOpHelpers() {
        assertEquals(0, PairQr.version(null));
        assertEquals(0, PairQr.version(kv("op=show\n")));
        assertEquals(0, PairQr.version(kv("v=abc\n")));
        assertEquals(0, PairQr.version(kv("v=-1\n")));
        assertEquals(1, PairQr.version(kv("v=1\n")));
        assertEquals(7, PairQr.version(kv("v=7\n")));
        assertTrue(PairQr.isSupportedVersion(kv("v=1\n")));
        assertFalse(PairQr.isSupportedVersion(kv("v=2\n")));
        assertNull(PairQr.op(null));
        assertNull(PairQr.op(kv("op=blink\n")));
        assertSame(Protocol.PAIR_QR_OP_HIDE, PairQr.op(kv("op=hide\n")));
    }

    /** O39：char[] 版拼出的负载和 String 版逐字节相同；不改动调用方的数组（调用方自己清零）。 */
    @Test
    public void showFromCharsMatchesStringVersion() throws Exception {
        char[] qr = QR.toCharArray();
        Message m = PairQr.show(SID, ID, "我的 iQOO\n12", qr, 300_000);
        assertArrayEquals(PairQr.show(SID, ID, "我的 iQOO\n12", QR, 300_000).payloadCopy(), m.payloadCopy());
        assertArrayEquals("调用方的数组原样", QR.toCharArray(), qr);
        PairQr.Show s = PairQr.parseShow(wire(m).kv());
        assertNotNull(s);
        assertEquals(QR, s.qr);
        assertEquals("我的 iQOO 12", s.name);
        assertEquals(300_000L, s.ttlMs);
        // name 为 null、ttl 钳范围同 String 版
        assertArrayEquals(PairQr.show(SID, ID, null, QR, 1).payloadCopy(), PairQr.show(SID, ID, null, qr, 1).payloadCopy());
    }

    /** O39：char[] 版同样校验；拒绝时不把内容写进异常信息。 */
    @Test
    public void showFromCharsValidates() {
        assertThrows(IllegalArgumentException.class, () -> PairQr.show("bad", ID, "x", QR.toCharArray(), 1));
        assertThrows(IllegalArgumentException.class, () -> PairQr.show(SID, "", "x", QR.toCharArray(), 1));
        assertThrows(IllegalArgumentException.class, () -> PairQr.show(SID, ID, "x", (char[]) null, 1));
        assertThrows(IllegalArgumentException.class, () -> PairQr.show(SID, ID, "x", "WIFI:T:ADB;S:x;;".toCharArray(), 1));
        assertThrows(IllegalArgumentException.class, () -> PairQr.show(SID, ID, "x", (QR + "\u00e9").toCharArray(), 1));
        assertThrows(IllegalArgumentException.class, () -> PairQr.show(SID, ID, "x", QR.replace("P:", "P:\n").toCharArray(), 1));
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> PairQr.show(SID, ID, "x", (QR + "\u00e9").toCharArray(), 1));
        assertFalse(String.valueOf(e.getMessage()).contains(PASSWORD));
        assertTrue(PairQr.isValidQr(QR.toCharArray()));
        assertFalse(PairQr.isValidQr((char[]) null));
        assertFalse(PairQr.isValidQr("WIFI:T:ADB;S:;P:x;;".toCharArray()));
        // 两个版本判定一致（包括「服务名为空、后面又有一个 ;P:」这类边角）
        String[] samples = {QR, "WIFI:T:ADB;S:;P:x;P:y;;", "WIFI:T:ADB;S:a;P:;;", "WIFI:T:ADB;S:a;P;;", "WIFI:T:ADB;S:;;",
                "WIFI:T:ADB;S:a;P:b;", "WIFI:T:ADB;S:a;P:b;;x", "wifi:T:ADB;S:a;P:b;;", "WIFI:T:ADB;S:a;P:b;P:c;;", ""};
        for (String q : samples) assertEquals(q, PairQr.isValidQr(q), PairQr.isValidQr(q.toCharArray()));
    }

    @Test
    public void redactNeverLeaksPassword() {
        KeyValues kv = PairQr.show(SID, ID, "iQOO 12", QR, 300_000).kv();
        String r = PairQr.redact(kv);
        assertFalse(r.contains(PASSWORD));
        assertFalse(r.contains("WIFI:"));
        assertTrue(r.contains("（已隐去，长度 " + QR.length() + "）"));
        assertTrue(r.contains("sid=" + SID));
        assertTrue(r.contains("name=iQOO 12"));
        assertEquals("null", PairQr.redact(null));
        assertEquals("{op=hide}", PairQr.redact(kv("op=hide\n")));
        // 解析结果的 toString 同样不含密码
        String s = PairQr.parseShow(kv).toString();
        assertFalse(s.contains(PASSWORD));
        assertTrue(s.contains(SID));
        // 消息本身的 toString 只有类型和长度
        assertFalse(PairQr.show(SID, ID, "x", QR, 1).toString().contains(PASSWORD));
    }

    @Test
    public void sidAndIdValidation() {
        assertTrue(PairQr.isValidSid("abcdefgh"));
        assertTrue(PairQr.isValidSid("0123456789abcdef"));
        assertFalse(PairQr.isValidSid("abcdefg"));
        assertFalse(PairQr.isValidSid("0123456789abcdefa"));
        assertFalse(PairQr.isValidSid("abcdefgH"));
        assertFalse(PairQr.isValidSid("abcd-efgh"));
        assertFalse(PairQr.isValidSid(null));
        assertTrue(PairQr.isValidId(ID));
        assertTrue(PairQr.isValidId("u"));
        assertFalse(PairQr.isValidId(""));
        assertFalse(PairQr.isValidId(null));
        assertFalse(PairQr.isValidId("a\tb"));
        StringBuilder sb = new StringBuilder();
        while (sb.length() < PairQr.MAX_ID_LENGTH) sb.append('a');
        assertTrue(PairQr.isValidId(sb.toString()));
        assertFalse(PairQr.isValidId(sb.append('a').toString()));
    }

    @Test
    public void newSidIsValidAndVaries() {
        Random r = new Random(42);
        String a = PairQr.newSid(r);
        String b = PairQr.newSid(r);
        assertTrue(PairQr.isValidSid(a));
        assertEquals(PairQr.SID_LENGTH, a.length());
        assertNotEquals(a, b);
    }
}
