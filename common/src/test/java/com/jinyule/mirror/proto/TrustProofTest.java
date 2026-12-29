package com.jinyule.mirror.proto;

import static org.junit.Assert.*;

import java.security.SecureRandom;
import org.junit.Test;

/** 信任证明（BEHAVIOR-SPEC 第 51 节）：密钥只传一次，之后每次带递增计数和 HMAC。 */
public class TrustProofTest {
    private static final String KEY = "00112233445566778899aabbccddeeff";

    private static TrustProof.Proof roundTrip(KeyValues hello) {
        return TrustProof.read(KeyValues.decode(hello.encode()));
    }

    @Test
    public void proofVerifiesOnlyForSameKeyTvAndPhone() {
        KeyValues hello = TrustProof.putProof(new KeyValues().put("id", "phone-1"), KEY, "tv-1", "phone-1", 42);
        TrustProof.Proof p = roundTrip(hello);
        assertEquals(1, p.version);
        assertEquals(42, p.ctr);
        assertTrue(TrustProof.verify(p, KEY, "tv-1", "phone-1"));
        assertFalse("别的电视", TrustProof.verify(p, KEY, "tv-2", "phone-1"));
        assertFalse("别的手机", TrustProof.verify(p, KEY, "tv-1", "phone-2"));
        assertFalse("别的密钥", TrustProof.verify(p, "ff112233445566778899aabbccddeeff", "tv-1", "phone-1"));
        assertFalse("没有密钥", TrustProof.verify(p, "", "tv-1", "phone-1"));
        hello.put(TrustProof.KEY_CTR, 43);
        assertFalse("改了计数", TrustProof.verify(roundTrip(hello), KEY, "tv-1", "phone-1"));
        assertFalse("线上不带密钥", hello.toString().contains(KEY));
    }

    @Test
    public void knownVector() {
        // 两端各自升级时算法不能悄悄变：python3 hmac 算出来的固定值
        assertEquals(EXPECTED, TrustProof.mac(KEY, "tv-1", "phone-1", 42));
    }

    private static final String EXPECTED = "4aceaf329d2d0ec207546e1dab0f2ba80c7808771a89fedc907a506840e772a3";

    @Test
    public void oldPhoneHasNoProof() {
        TrustProof.Proof p = roundTrip(new KeyValues().put("id", "old"));
        assertEquals(0, p.version);
        assertFalse(TrustProof.verify(p, KEY, "tv-1", "old"));
    }

    @Test
    public void newPhoneWithoutKeyOnlySaysItCan() {
        KeyValues kv = TrustProof.putProof(new KeyValues(), null, null, "phone-1", 0);
        TrustProof.Proof p = roundTrip(kv);
        assertEquals(1, p.version);
        assertFalse(kv.has(TrustProof.KEY_MAC));
        assertFalse(TrustProof.verify(p, KEY, "tv-1", "phone-1"));
    }

    @Test
    public void garbageIsNotAProof() {
        for (String mac : new String[] {"", "zz", "00", new String(new char[64]).replace('\0', 'g')}) {
            TrustProof.Proof p = TrustProof.read(new KeyValues().put(TrustProof.KEY_V, "1")
                    .put(TrustProof.KEY_CTR, "7").put(TrustProof.KEY_MAC, mac));
            assertFalse(mac, TrustProof.verify(p, KEY, "tv-1", "phone-1"));
        }
        for (String v : new String[] {"", "-1", "x", "99999999999999999999"}) {
            assertEquals(v, 0, TrustProof.read(new KeyValues().put(TrustProof.KEY_V, v)).version);
        }
        // 计数必须是正数
        KeyValues zero = TrustProof.putProof(new KeyValues(), KEY, "tv-1", "phone-1", 0);
        assertFalse(TrustProof.verify(TrustProof.read(zero), KEY, "tv-1", "phone-1"));
        assertEquals(0, TrustProof.read(null).version);
    }

    @Test
    public void keysAreRandomAndValid() {
        String a = TrustProof.newKey(new SecureRandom());
        String b = TrustProof.newKey(new SecureRandom());
        assertTrue(TrustProof.isValidKey(a));
        assertNotEquals(a, b);
        assertFalse(TrustProof.isValidKey(null));
        assertFalse(TrustProof.isValidKey(""));
        assertFalse("只认小写十六进制", TrustProof.isValidKey("G0112233445566778899aabbccddeeff"));
        assertFalse(TrustProof.isValidKey(a + "0"));
        assertFalse(TrustProof.isValidKey("0011"));
    }

    @Test
    public void ackKeyAndFirstVisitFlag() {
        KeyValues ack = TrustProof.putKey(new KeyValues().put("accepted", 1), KEY);
        assertEquals(KEY, TrustProof.key(ack));
        assertTrue(TrustProof.supported(ack));
        assertNull("不合法的密钥当作没给", TrustProof.key(new KeyValues().put(TrustProof.KEY_KEY, "abc")));
        assertNull(TrustProof.key(TrustProof.putKey(new KeyValues(), null)));
        assertTrue(TrustProof.supported(TrustProof.putKey(new KeyValues(), null)));
        assertFalse("老电视", TrustProof.supported(new KeyValues().put("accepted", 1)));
        assertTrue(TrustProof.isFirstVisit(TrustProof.putFirstVisit(new KeyValues())));
        assertFalse(TrustProof.isFirstVisit(new KeyValues().put("reason", "need_confirm")));
        assertFalse("未知取值按老说法", TrustProof.isFirstVisit(new KeyValues().put(TrustProof.KEY_CONFIRM_FOR, "xyz")));
    }

    /** 排队还是只能扫码：没带、不认识的都按排队。 */
    @Test
    public void scanOnlyFlag() {
        assertTrue(TrustProof.isScanOnly(TrustProof.putFirstVisit(new KeyValues(), true, true)));
        KeyValues queue = TrustProof.putFirstVisit(new KeyValues(), true, false);
        assertTrue(TrustProof.isFirstVisit(queue));
        assertEquals("queue", queue.get("firstWait", ""));
        assertFalse(TrustProof.isScanOnly(queue));
        assertNull("不是排队就不带", TrustProof.putFirstVisit(new KeyValues(), false, false).get("firstWait", null));
        assertFalse(TrustProof.isScanOnly(TrustProof.putFirstVisit(new KeyValues())));
        assertFalse(TrustProof.isScanOnly(TrustProof.putFirstVisit(new KeyValues()).put("firstWait", "xyz")));
        assertFalse("不是第一次来访", TrustProof.isScanOnly(new KeyValues().put("firstWait", "scan")));
    }

    @Test
    public void helloAndByeLogsHideEvenMalformedWaitIdsWithoutChangingPayload() {
        for (String value : new String[]{"0123456789abcdef0123456789abcdef", "malformed-tag"}) {
            KeyValues kv = new KeyValues().put("name", "手机").put("reason", Protocol.BYE_USER)
                    .put(Protocol.KEY_WAIT_ID, value);
            String log = TrustProof.redact(kv);
            assertFalse(log.contains(value));
            assertTrue(log.contains("waitId="));
            assertTrue(log.contains("name=手机"));
            assertTrue(log.contains("reason=" + Protocol.BYE_USER));
            assertEquals(value, kv.get(Protocol.KEY_WAIT_ID, ""));
        }
    }

    @Test
    public void logsNeverCarrySecrets() {
        KeyValues kv = TrustProof.putProof(new KeyValues().put("id", "phone-1").put("name", "手机"), KEY, "tv-1", "phone-1", 42);
        DiscoveryQr.putQrToken(kv, "ABCD2345");
        TrustProof.putKey(kv, KEY);
        String mac = kv.get(TrustProof.KEY_MAC, "");
        String s = TrustProof.redact(kv);
        assertFalse(s, s.contains(KEY));
        assertFalse(s, s.contains(mac));
        assertFalse(s, s.contains("ABCD2345"));
        assertFalse("老手机只靠 id 认", s.contains("phone-1"));
        String pair = PairQr.redact(new KeyValues().put("op", "show").put("id", "phone-1"));
        assertFalse(pair, pair.contains("phone-1"));
        assertTrue("别的字段照旧", s.contains("name=手机"));
        assertTrue("看得出带没带", s.contains(DiscoveryQr.KEY_QR_TOKEN) && s.contains(TrustProof.KEY_MAC));
        assertEquals(new KeyValues().put("a", "b").toString(), TrustProof.redact(new KeyValues().put("a", "b")));
    }
}
