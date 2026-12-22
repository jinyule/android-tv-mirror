package com.local.mirror.receiver;

import static org.junit.Assert.*;

import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.TrustProof;
import org.junit.Test;

/** 电视记住的手机（BEHAVIOR-SPEC 第 51 节）。 */
public class TrustStoreTest {
    private static final String K1 = "00112233445566778899aabbccddeeff";
    private static final String K2 = "ffeeddccbbaa99887766554433221100";
    private static final long NOW = 1_800_000_000_000L;
    private static final long DAY = 86_400_000L;

    private static final class Mem implements TextStorage {
        String text;
        int saves;
        @Override public String load() { return text; }
        @Override public void save(String t) { text = t; saves++; }
    }

    private final Mem mem = new Mem();
    private TrustStore store = new TrustStore(mem, "tv-1");

    private static TrustProof.Proof proof(String key, String id, long ctr) {
        return TrustProof.read(TrustProof.putProof(new KeyValues(), key, "tv-1", id, ctr));
    }

    private static final TrustProof.Proof OLD = TrustProof.read(new KeyValues());

    private void restart() {
        store = new TrustStore(mem, "tv-1");
    }

    @Test
    public void unknownUntilRemembered() {
        assertEquals(TrustStore.Verdict.UNKNOWN, store.check("A", OLD, NOW));
        store.remember("A", "手机A", K1, NOW);
        assertEquals(TrustStore.Verdict.KNOWN, store.check("A", proof(K1, "A", 5), NOW));
        restart();
        assertEquals("接收端重启后还认得", TrustStore.Verdict.KNOWN, store.check("A", proof(K1, "A", 6), NOW));
        assertEquals(1, store.count(NOW));
    }

    @Test
    public void copiedIdIsNotEnough() {
        store.remember("A", "手机A", K1, NOW);
        assertEquals("装成老手机", TrustStore.Verdict.DISPUTED, store.check("A", OLD, NOW));
        assertEquals("新手机但没有密钥", TrustStore.Verdict.DISPUTED, store.check("A", proof(null, "A", 0), NOW));
        assertEquals("密钥不对", TrustStore.Verdict.DISPUTED, store.check("A", proof(K2, "A", 9), NOW));
    }

    @Test
    public void recordedProofCannotBeReplayed() {
        store.remember("A", "手机A", K1, NOW);
        assertEquals(TrustStore.Verdict.KNOWN, store.check("A", proof(K1, "A", 5), NOW));
        assertEquals(TrustStore.Verdict.DISPUTED, store.check("A", proof(K1, "A", 5), NOW));
        assertEquals(TrustStore.Verdict.DISPUTED, store.check("A", proof(K1, "A", 4), NOW));
        restart();
        assertEquals("重启后也不行", TrustStore.Verdict.DISPUTED, store.check("A", proof(K1, "A", 5), NOW));
        assertEquals(TrustStore.Verdict.KNOWN, store.check("A", proof(K1, "A", 6), NOW));
    }

    @Test
    public void wrongProofDoesNotBurnTheCounter() {
        store.remember("A", "手机A", K1, NOW);
        store.check("A", proof(K2, "A", Long.MAX_VALUE), NOW);
        assertEquals(TrustStore.Verdict.KNOWN, store.check("A", proof(K1, "A", 1), NOW));
    }

    @Test
    public void oldPhoneIsKnownByIdAndGetsKeyAfterUpgrade() {
        store.remember("A", "手机A", "", NOW);
        assertEquals(TrustStore.Verdict.KNOWN, store.check("A", OLD, NOW));
        assertFalse(store.needsKey("A", OLD));
        TrustProof.Proof upgraded = proof(null, "A", 0);
        assertEquals("升级后不用再问", TrustStore.Verdict.KNOWN, store.check("A", upgraded, NOW));
        assertTrue(store.needsKey("A", upgraded));
        store.remember("A", "手机A", K1, NOW);
        assertFalse(store.needsKey("A", proof(K1, "A", 3)));
        assertEquals(TrustStore.Verdict.DISPUTED, store.check("A", OLD, NOW));
    }

    @Test
    public void keepsTwentyMostRecentlyUsed() {
        for (int i = 0; i < TrustStore.MAX; i++) store.remember("P" + i, "手机" + i, "", NOW + i);
        store.touch("P0", "手机0", NOW + 100);
        store.remember("NEW", "新手机", "", NOW + 101);
        assertEquals(TrustStore.MAX, store.count(NOW + 101));
        assertEquals(TrustStore.Verdict.KNOWN, store.check("P0", OLD, NOW + 101));
        assertEquals("最久没用的让位", TrustStore.Verdict.UNKNOWN, store.check("P1", OLD, NOW + 101));
    }

    @Test
    public void forgetsAfterNinetyDaysUnused() {
        store.remember("A", "手机A", "", NOW);
        store.remember("B", "手机B", "", NOW);
        store.touch("B", "手机B", NOW + 60 * DAY);
        assertEquals(TrustStore.Verdict.KNOWN, store.check("A", OLD, NOW + 90 * DAY));
        assertEquals(TrustStore.Verdict.UNKNOWN, store.check("A", OLD, NOW + 91 * DAY));
        assertEquals(TrustStore.Verdict.KNOWN, store.check("B", OLD, NOW + 91 * DAY));
    }

    @Test
    public void wrongTvClockDoesNotForget() {
        store.remember("A", "手机A", "", 1000); // 记的时候电视还没校时
        assertEquals(TrustStore.Verdict.KNOWN, store.check("A", OLD, NOW));
        store.remember("B", "手机B", "", NOW);
        assertEquals("开机还没校时", TrustStore.Verdict.KNOWN, store.check("B", OLD, 1000));
    }

    @Test
    public void clearForgetsEveryone() {
        store.remember("A", "手机A", K1, NOW);
        store.remember("B", "手机B", "", NOW);
        assertEquals(2, store.count(NOW));
        store.clear();
        restart();
        assertEquals(0, store.count(NOW));
        assertEquals(TrustStore.Verdict.UNKNOWN, store.check("A", proof(K1, "A", 9), NOW));
    }

    @Test
    public void weirdIdsAreNeverRemembered() {
        String longId = new String(new char[65]).replace('\0', 'x');
        for (String id : new String[] {null, "", "a\tb", longId}) {
            store.remember(id, "名字", K1, NOW);
            assertEquals(0, store.count(NOW));
            assertEquals(TrustStore.Verdict.UNKNOWN, store.check(id, OLD, NOW));
        }
        store.remember("A", "带\t制表符\n的名字", "", NOW);
        restart();
        assertEquals(TrustStore.Verdict.KNOWN, store.check("A", OLD, NOW));
    }

    @Test
    public void damagedStorageIsIgnored() {
        mem.text = "垃圾\nA\t\t\n\tx\t1\t2\t3\nGOOD\t\t0\t" + NOW + "\t名字\nBAD\tzz\t0\t0\t名字";
        restart();
        assertEquals(1, store.count(NOW));
        assertEquals(TrustStore.Verdict.KNOWN, store.check("GOOD", OLD, NOW));
        assertEquals("密钥坏了不能退回只认 id", TrustStore.Verdict.UNKNOWN, store.check("BAD", OLD, NOW));
    }
}
