package com.jinyule.mirror.sender;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.DiscoveryQr;
import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.ProtocolFields;
import com.jinyule.mirror.proto.TrustProof;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

/** 手机这边记的「哪些电视认得我」（BEHAVIOR-SPEC 第 51 节）：什么时候带令牌、什么时候带证明、地址变了怎么办。 */
public class TvTrustTest {
    private static final String TV = "tv-aaaa";
    private static final String TV2 = "tv-bbbb";
    private static final String ID = "phone-1";
    private static final String KEY = "00112233445566778899aabbccddeeff";
    private static final String KEY2 = "ffeeddccbbaa99887766554433221100";
    private static final long NOW = 1_790_000_000_000L;
    private static final int P = 27183;

    private TvTrust t = new TvTrust("");

    private KeyValues hello(String host, String tvId, long now) {
        KeyValues kv = new KeyValues().put("id", ID);
        t.sign(kv, host, P, tvId, now);
        // 每次都过一遍存盘，等于每次都关掉镜投再打开
        t = new TvTrust(t.save());
        return kv;
    }

    private static KeyValues ack(String tvId, String key) {
        return TrustProof.putKey(ProtocolFields.putTvId(new KeyValues().put("accepted", 1), tvId), key);
    }

    private static boolean proves(KeyValues hello, String key, String tvId) {
        return TrustProof.verify(TrustProof.read(hello), key, tvId, ID);
    }

    private void scan(String host, String token, long now) {
        t.scanned(Collections.singletonList(host), P, null, token, now);
    }

    @Test public void unknownTvGetsOnlyTheVersion() {
        KeyValues kv = hello("10.0.0.96", null, NOW);
        assertEquals(1, TrustProof.read(kv).version);
        assertFalse(kv.has(TrustProof.KEY_MAC));
        assertNull(DiscoveryQr.qrToken(kv));
    }

    @Test public void tokenIsKeptForADayAcrossRestarts() {
        scan("10.0.0.96", "ABCD2345", NOW);
        assertEquals("ABCD2345", DiscoveryQr.qrToken(hello("10.0.0.96", null, NOW + 1000)));
        assertEquals("ABCD2345", DiscoveryQr.qrToken(hello("10.0.0.96", null, NOW + TvTrust.TOKEN_KEEP_MS)));
        assertNull("过期不带", DiscoveryQr.qrToken(hello("10.0.0.96", null, NOW + TvTrust.TOKEN_KEEP_MS + 1)));
        assertNull("别的电视不带", DiscoveryQr.qrToken(hello("10.0.0.97", null, NOW)));
        assertNull("手机时钟往回跳了", DiscoveryQr.qrToken(hello("10.0.0.96", null, NOW - 1)));
    }

    @Test public void everyAddressInTheCodeIsThatTv() {
        t.scanned(Arrays.asList("10.0.0.96", "10.0.1.11"), P, null, "ABCD2345", NOW);
        assertEquals("ABCD2345", DiscoveryQr.qrToken(hello("10.0.1.11", null, NOW)));
        assertEquals("ABCD2345", DiscoveryQr.qrToken(hello("10.0.0.96", null, NOW)));
    }

    @Test public void afterKeyArrivesTokenIsNoLongerSent() {
        scan("10.0.0.96", "ABCD2345", NOW);
        t.accepted("10.0.0.96", P, ack(TV, KEY));
        KeyValues kv = hello("10.0.0.96", null, NOW + 1000);
        assertTrue(proves(kv, KEY, TV));
        assertNull("令牌是明文，能不发就不发", DiscoveryQr.qrToken(kv));
    }

    @Test public void counterOnlyGoesUp() {
        t.accepted("10.0.0.96", P, ack(TV, KEY));
        long a = TrustProof.read(hello("10.0.0.96", null, NOW)).ctr;
        long b = TrustProof.read(hello("10.0.0.96", null, NOW)).ctr;
        long c = TrustProof.read(hello("10.0.0.96", null, NOW - 3600_000)).ctr;
        assertTrue(a + " " + b + " " + c, a < b && b < c);
    }

    @Test public void sameTvAtNewAddressIsStillProvenById() {
        t.accepted("10.0.0.96", P, ack(TV, KEY));
        assertTrue("最近使用里已经换成新地址", proves(hello("10.0.0.120", TV, NOW), KEY, TV));
        assertFalse("还不知道是谁", hello("10.0.0.121", null, NOW).has(TrustProof.KEY_MAC));
        t.rejected("10.0.0.121", P, TV, true);
        assertTrue("它回绝时说了自己是谁，下一次就带对", proves(hello("10.0.0.121", null, NOW), KEY, TV));
    }

    @Test public void anotherTvTookTheAddress() {
        t.accepted("10.0.0.96", P, ack(TV, KEY));
        t.accepted("10.0.0.96", P, ack(TV2, KEY2));
        assertTrue(proves(hello("10.0.0.96", null, NOW), KEY2, TV2));
        assertTrue("原来那台换了地址还认得", proves(hello("10.0.0.99", TV, NOW), KEY, TV));
    }

    /** 在新电视的地址上扫了码，那个地址以前是另一台的。 */
    @Test public void scannedTokenFollowsTheAddress() {
        t.accepted("10.0.0.96", P, ack(TV, KEY));
        scan("10.0.0.96", "ABCD2345", NOW);
        t.rejected("10.0.0.96", P, TV2, true);
        KeyValues kv = hello("10.0.0.96", null, NOW);
        assertEquals("ABCD2345", DiscoveryQr.qrToken(kv));
        assertFalse("没有这台的密钥", kv.has(TrustProof.KEY_MAC));
        assertTrue(proves(hello("10.0.0.99", TV, NOW), KEY, TV));
    }

    /** 电视说不认识：令牌重新带上，但密钥不丢（可能是冒充的电视在说）。 */
    @Test public void forgottenByTvFallsBackToToken() {
        scan("10.0.0.96", "ABCD2345", NOW);
        t.accepted("10.0.0.96", P, ack(TV, KEY));
        t.rejected("10.0.0.96", P, TV, true);
        KeyValues kv = hello("10.0.0.96", null, NOW);
        assertEquals("ABCD2345", DiscoveryQr.qrToken(kv));
        assertTrue(proves(kv, KEY, TV));
        t.accepted("10.0.0.96", P, ack(TV, KEY2));
        assertTrue("换成新密钥", proves(hello("10.0.0.96", null, NOW), KEY2, TV));
    }

    @Test public void takeoverRejectionChangesNothing() {
        scan("10.0.0.96", "ABCD2345", NOW);
        t.accepted("10.0.0.96", P, ack(TV, KEY));
        t.rejected("10.0.0.96", P, TV, false);
        assertNull(DiscoveryQr.qrToken(hello("10.0.0.96", null, NOW)));
    }

    /** 老电视（0.1.4 及更早）不带 tvId 或不认识这些字段：什么都不丢，令牌照带。 */
    @Test public void oldTvKeepsTheToken() {
        scan("10.0.0.96", "ABCD2345", NOW);
        t.accepted("10.0.0.96", P, new KeyValues().put("accepted", 1));
        t.accepted("10.0.0.96", P, ProtocolFields.putTvId(new KeyValues().put("accepted", 1), TV));
        assertEquals("ABCD2345", DiscoveryQr.qrToken(hello("10.0.0.96", null, NOW)));
    }

    @Test public void onlyRecentTvsAreKept() {
        for (int i = 0; i < TvTrust.MAX + 3; i++) t.accepted("10.0.0." + i, P, ack("tv-" + i, KEY));
        assertFalse(hello("10.0.0.0", null, NOW).has(TrustProof.KEY_MAC));
        assertTrue(proves(hello("10.0.0." + (TvTrust.MAX + 2), null, NOW), KEY, "tv-" + (TvTrust.MAX + 2)));
    }

    @Test public void brokenStorageIsIgnored() {
        t = new TvTrust("x\ty\n\t\t\t\t\t\t\ntv\t10.0.0.96:27183\t!!\tabc\t1\tzz\t5\n" + TV + "\t10.0.0.96:27183\t\t0\t0\t" + KEY + "\t7\n");
        assertTrue(proves(hello("10.0.0.96", null, NOW), KEY, TV));
        t.scanned(Collections.singletonList("bad host\n,x"), P, null, "ABCD2345", NOW);
        assertNull(DiscoveryQr.qrToken(hello("bad host\n,x", null, NOW)));
    }
}
