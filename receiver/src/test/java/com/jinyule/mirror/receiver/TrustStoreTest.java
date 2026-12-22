package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.TrustProof;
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
        int savesNow;
        @Override public String load() { return text; }
        @Override public void save(String t) { text = t; saves++; }
        @Override public void saveNow(String t) { text = t; savesNow++; }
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
        assertEquals(1, store.count());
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
        assertEquals(TrustStore.MAX, store.count());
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

    /** 系统时间往前跳了一下（哪怕好几次握手都赶上）：只在当时不认，调回来照旧。 */
    @Test
    public void clockJumpDoesNotEraseRecords() {
        store.remember("A", "手机A", K1, NOW);
        for (int i = 1; i <= 5; i++) {
            assertEquals(TrustStore.Verdict.UNKNOWN, store.check("A", proof(K1, "A", i), NOW + 400 * DAY));
        }
        assertEquals("过期了也不能让抄 id 的混成新手机", TrustStore.Verdict.DISPUTED, store.check("A", OLD, NOW + 400 * DAY));
        restart();
        assertEquals(TrustStore.Verdict.KNOWN, store.check("A", proof(K1, "A", 6), NOW + DAY));
    }

    /** 真的过期了：连着 3 次以上、前后跨过一天都判过期才删；中间有一次没过期就重新数。 */
    @Test
    public void erasedOnlyAfterStaleForADay() {
        long late = NOW + 100 * DAY;
        store.remember("A", "手机A", "", NOW);
        store.check("X", OLD, late, 0);
        store.check("X", OLD, late, 1000);
        store.check("X", OLD, late, DAY - 1);
        assertEquals("次数够了，时间不够", 1, store.count());
        store.check("X", OLD, NOW, DAY);
        store.check("X", OLD, late, DAY + 1);
        store.check("X", OLD, late, 3 * DAY);
        assertEquals("重新数，时间够了次数不够", 1, store.count());
        store.check("X", OLD, late, 3 * DAY + 1);
        assertEquals(0, store.count());
        restart();
        assertEquals("盘上也删了", TrustStore.Verdict.UNKNOWN, store.check("A", OLD, NOW));
    }

    /** 过期的那台重新同意后照旧认，之前数的不算。 */
    @Test
    public void rememberingAgainRestartsTheCount() {
        long late = NOW + 100 * DAY;
        store.remember("A", "手机A", "", NOW);
        for (int i = 0; i < 3; i++) store.check("A", OLD, late, i);
        store.remember("A", "手机A", K1, late);
        assertEquals(TrustStore.Verdict.KNOWN, store.check("A", proof(K1, "A", 1), late, 5 * DAY));
        assertEquals(1, store.count());
    }

    /** 计数写进闪存才放行：断电重启后，录下来的那一份不能再用。 */
    @Test
    public void counterIsWrittenBeforeAnswering() {
        store.remember("A", "手机A", K1, NOW);
        store.check("A", proof(K1, "A", 5), NOW);
        assertEquals(1, mem.savesNow);
        store.check("A", proof(K2, "A", 6), NOW);
        assertEquals("证明不对的不写盘", 1, mem.savesNow);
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
        assertEquals(2, store.count());
        store.clear();
        restart();
        assertEquals(0, store.count());
        assertEquals(TrustStore.Verdict.UNKNOWN, store.check("A", proof(K1, "A", 9), NOW));
    }

    @Test
    public void weirdIdsAreNeverRemembered() {
        String longId = new String(new char[65]).replace('\0', 'x');
        for (String id : new String[] {null, "", "a\tb", longId}) {
            store.remember(id, "名字", K1, NOW);
            assertEquals(0, store.count());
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
        assertEquals(1, store.count());
        assertEquals(TrustStore.Verdict.KNOWN, store.check("GOOD", OLD, NOW));
        assertEquals("密钥坏了不能退回只认 id", TrustStore.Verdict.UNKNOWN, store.check("BAD", OLD, NOW));
    }

    /** 忘掉一台：别的记录（密钥、计数、先后）原样，存盘的也是。 */
    @Test
    public void forgetsOnePhone() {
        TextStorage.Memory disk = new TextStorage.Memory();
        TrustStore t = new TrustStore(disk, "tv-test-1");
        long wall = WaitingPage.MIN_TRUSTED_WALL_MS + 1000;
        t.remember("a", "同名", "", wall);
        t.remember("b", "同名", "", wall + 1);
        t.remember("c", "丙", "", 0);
        t.touch("a", "同名", wall + 2);
        String before = disk.load();
        t.forget("没有这台");
        assertEquals(before, disk.load());
        t.forget("b");
        for (TrustStore s : new TrustStore[] {t, new TrustStore(disk, "tv-test-1")}) {
            assertFalse(s.has("b"));
            assertEquals(2, s.list().size());
            assertEquals("最近用过的在前", "a", s.list().get(0).id);
            assertEquals(wall + 2, s.list().get(0).lastWallMs);
            assertEquals("同名", s.list().get(0).name);
            assertEquals("c", s.list().get(1).id);
            assertEquals(0, s.list().get(1).lastWallMs);
        }
    }
}
