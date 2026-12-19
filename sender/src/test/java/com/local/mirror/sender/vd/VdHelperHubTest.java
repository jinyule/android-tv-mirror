package com.local.mirror.sender.vd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.os.Binder;
import android.os.Bundle;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/** 交接核对：顺序、pid 核对（m7）、跨进程调用在锁外（m6）、口令只能用一次、forget 后拒绝（M3）。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class VdHelperHubTest {
    private static final int SHELL = 2000;
    private static final int PID = 4321;
    private static final String APK = "/data/app/x/base.apk";

    private static final class MemStore implements VdHelperNonces.Store {
        VdHelperNonces.Slots slots = new VdHelperNonces.Slots(null, null, 0);

        @Override
        public VdHelperNonces.Slots load() {
            return slots;
        }

        @Override
        public void save(VdHelperNonces.Slots s) {
            slots = s;
        }
    }

    private final AtomicLong now = new AtomicLong(1_000_000);
    private final AtomicInteger seq = new AtomicInteger();
    private final VdHelperNonces nonces = new VdHelperNonces(new MemStore(), now::get, () -> "n" + seq.incrementAndGet());
    private final List<Integer> handed = new ArrayList<>();
    private final List<Boolean> kinds = new ArrayList<>();
    private volatile boolean wanted = true;
    private int[] identity = {VdShellService.VERSION, SHELL, PID};
    private int probes;
    private Runnable duringProbe;
    private VdHelperHub hub;

    private VdHelperHub hub() {
        if (hub == null) {
            hub = new VdHelperHub(nonces, s -> {
                probes++;
                // 锁外：这时别的线程能拿到 hub 的锁
                assertFalse(Thread.holdsLock(hub));
                if (duringProbe != null) duringProbe.run();
                return identity;
            }, (service, pid, uid, resumed) -> {
                handed.add(pid);
                kinds.add(resumed);
                return wanted;
            }, APK);
        }
        return hub;
    }

    private static Bundle offer(String nonce, int uid, int pid, String apk, boolean binder) {
        Bundle b = new Bundle();
        b.putString(VdHelperHandoff.KEY_NONCE, nonce);
        b.putInt(VdHelperHandoff.KEY_UID, uid);
        b.putInt(VdHelperHandoff.KEY_PID, pid);
        b.putString(VdHelperHandoff.KEY_APK, apk);
        if (binder) b.putBinder(VdHelperHandoff.KEY_BINDER, new Binder());
        return b;
    }

    private static String reason(Bundle r) {
        assertFalse(r.getBoolean(VdHelperHandoff.KEY_ACCEPTED, true));
        return r.getString(VdHelperHandoff.KEY_REASON);
    }

    @Test
    public void acceptsGoodHandoffAndIssuesResumeNonce() {
        String n = hub().issueLaunchNonce();
        Bundle r = hub().offer(offer(n, SHELL, PID, APK, true), SHELL, PID);
        assertTrue(r.getBoolean(VdHelperHandoff.KEY_ACCEPTED));
        String next = r.getString(VdHelperHandoff.KEY_NEXT);
        assertNotNull(next);
        assertNotNull(r.getBinder(VdHelperHandoff.KEY_TOKEN));
        assertEquals(1, handed.size());
        assertTrue(hub().mayResume());
        // 同一枚启动口令不能用第二次；resume 口令可以（镜投重启后的重新交接）
        assertEquals("BAD_NONCE", reason(hub().offer(offer(n, SHELL, PID, APK, true), SHELL, PID)));
        assertTrue(hub().offer(offer(next, SHELL, PID, APK, true), SHELL, PID).getBoolean(VdHelperHandoff.KEY_ACCEPTED));
        assertEquals(2, handed.size());
    }

    @Test
    public void cheapChecksComeBeforeTouchingTheBinder() {
        String n = hub().issueLaunchNonce();
        assertEquals("NOT_SHELL", reason(hub().offer(offer(n, 10123, PID, APK, true), 10123, PID)));
        assertEquals("ID_MISMATCH", reason(hub().offer(offer(n, SHELL, PID + 1, APK, true), SHELL, PID)));
        assertEquals("STALE_APK", reason(hub().offer(offer(n, SHELL, PID, "/data/app/old/base.apk", true), SHELL, PID)));
        assertEquals("NO_BINDER", reason(hub().offer(offer(n, SHELL, PID, APK, false), SHELL, PID)));
        assertEquals("BAD_NONCE", reason(hub().offer(offer("bogus", SHELL, PID, APK, true), SHELL, PID)));
        assertEquals("ID_MISMATCH", reason(hub().offer(null, SHELL, PID)));
        assertEquals(0, probes);
        assertTrue(handed.isEmpty());
        // 口令没被这些失败的交接用掉
        assertTrue(hub().offer(offer(n, SHELL, PID, APK, true), SHELL, PID).getBoolean(VdHelperHandoff.KEY_ACCEPTED));
    }

    @Test
    public void binderInAnotherProcessIsRejected() {
        String n = hub().issueLaunchNonce();
        identity = new int[] {VdShellService.VERSION, SHELL, PID + 7};
        assertEquals("BINDER_ELSEWHERE", reason(hub().offer(offer(n, SHELL, PID, APK, true), SHELL, PID)));
        identity = new int[] {VdShellService.VERSION, 10123, PID};
        assertEquals("BINDER_ELSEWHERE", reason(hub().offer(offer(n, SHELL, PID, APK, true), SHELL, PID)));
        identity = new int[] {VdShellService.VERSION - 1, SHELL, PID};
        assertEquals("WRONG_VERSION", reason(hub().offer(offer(n, SHELL, PID, APK, true), SHELL, PID)));
        identity = null;
        assertEquals("BINDER_ELSEWHERE", reason(hub().offer(offer(n, SHELL, PID, APK, true), SHELL, PID)));
        assertTrue(handed.isEmpty());
    }

    @Test
    public void forgetDuringProbeRejects() {
        String n = hub().issueLaunchNonce();
        duringProbe = () -> hub().forget();
        assertEquals("BAD_NONCE", reason(hub().offer(offer(n, SHELL, PID, APK, true), SHELL, PID)));
        assertTrue(handed.isEmpty());
        assertFalse(hub().mayResume());
    }

    @Test
    public void concurrentSecondUseDuringProbeRejected() {
        String n = hub().issueLaunchNonce();
        final Bundle[] inner = new Bundle[1];
        duringProbe = () -> {
            duringProbe = null;
            inner[0] = hub().offer(offer(n, SHELL, PID, APK, true), SHELL, PID);
        };
        Bundle outer = hub().offer(offer(n, SHELL, PID, APK, true), SHELL, PID);
        assertTrue(inner[0].getBoolean(VdHelperHandoff.KEY_ACCEPTED));
        assertEquals("BAD_NONCE", reason(outer));
        assertEquals(1, handed.size());
    }

    @Test
    public void forgetRevokesResume() {
        String n = hub().issueLaunchNonce();
        String next = hub().offer(offer(n, SHELL, PID, APK, true), SHELL, PID).getString(VdHelperHandoff.KEY_NEXT);
        hub().forget();
        assertFalse(hub().mayResume());
        assertEquals("BAD_NONCE", reason(hub().offer(offer(next, SHELL, PID, APK, true), SHELL, PID)));
    }

    // ---- 集成检视 A4、A6：口令种类、连接器不收 ----

    @Test
    public void tellsSinkWhetherHandoffIsResumed() {
        String n = hub().issueLaunchNonce();
        String next = hub().offer(offer(n, SHELL, PID, APK, true), SHELL, PID).getString(VdHelperHandoff.KEY_NEXT);
        hub().offer(offer(next, SHELL, PID, APK, true), SHELL, PID);
        assertEquals(2, kinds.size());
        assertFalse(kinds.get(0));
        assertTrue(kinds.get(1));
    }

    @Test
    public void sinkRefusalRejectsAndRevokesTheRotatedNonce() {
        String n = hub().issueLaunchNonce();
        wanted = false;
        assertEquals("NOT_WANTED", reason(hub().offer(offer(n, SHELL, PID, APK, true), SHELL, PID)));
        // 换发的 resume 口令没送到，作废：不会让下次白等宽限
        assertFalse(hub().mayResume());
        // 启动口令已用掉
        wanted = true;
        assertEquals("BAD_NONCE", reason(hub().offer(offer(n, SHELL, PID, APK, true), SHELL, PID)));
    }

    // ---- 集成检视 A1：对端确认 ----

    @Test
    public void challengeOnlyAcceptsShellOnceAndIsReadOnce() {
        String t = hub().issueChallenge();
        assertTrue(t.matches("[0-9a-f]{32}"));
        assertFalse(hub().challengeAnswered(t));
        // 复检 F3：非 shell 调用不算，也不消耗口令（先核 uid、再动状态）
        assertFalse(hub().verify(t, 10123).getBoolean(VdHelperHandoff.KEY_ACCEPTED));
        assertTrue(hub().verify(t, SHELL).getBoolean(VdHelperHandoff.KEY_ACCEPTED));
        assertTrue(hub().challengeAnswered(t));
        String u = hub().issueChallenge();
        assertFalse(hub().verify("bogus", SHELL).getBoolean(VdHelperHandoff.KEY_ACCEPTED));
        assertTrue(hub().verify(u, SHELL).getBoolean(VdHelperHandoff.KEY_ACCEPTED));
        assertTrue(hub().challengeAnswered(u));
        assertFalse(hub().challengeAnswered(u));
        assertFalse(hub().verify(u, SHELL).getBoolean(VdHelperHandoff.KEY_ACCEPTED));
    }

    /** 复检 F3：待答和已答用同一个截止时间；答上之后过了截止也取不走；取消把两种记录都清掉。 */
    @Test
    public void answeredChallengeExpiresWithTheSameDeadlineAndCancelCleansUp() {
        hub().setClock(now::get);
        String t = hub().issueChallenge();
        now.addAndGet(VdHelperHub.CHALLENGE_TTL_MS - 10);
        assertTrue(hub().verify(t, SHELL).getBoolean(VdHelperHandoff.KEY_ACCEPTED));
        now.addAndGet(20);
        // 调用方晚了：已经过了原来的截止时间
        assertFalse(hub().challengeAnswered(t));
        // 过期的到点就清掉
        hub().issueChallenge();
        assertEquals(1, hub().challengeRecords());

        String u = hub().issueChallenge();
        assertTrue(hub().verify(u, SHELL).getBoolean(VdHelperHandoff.KEY_ACCEPTED));
        hub().cancelChallenge(u);
        assertFalse(hub().challengeAnswered(u));
        String w = hub().issueChallenge();
        hub().cancelChallenge(w);
        assertFalse(hub().verify(w, SHELL).getBoolean(VdHelperHandoff.KEY_ACCEPTED));
        assertEquals(1, hub().challengeRecords());
    }

    /** 复检 F3：过了截止才来的 shell 回调不算。 */
    @Test
    public void lateShellAnswerIsRejected() {
        hub().setClock(now::get);
        String t = hub().issueChallenge();
        now.addAndGet(VdHelperHub.CHALLENGE_TTL_MS);
        assertFalse(hub().verify(t, SHELL).getBoolean(VdHelperHandoff.KEY_ACCEPTED));
        assertFalse(hub().challengeAnswered(t));
    }

    @Test
    public void verifyCommandOnlyTakesHexTokens() {
        assertEquals("content call --user 0 --uri content://com.x.vdhelper --method verify --arg 0123456789abcdef",
                VdHelperHandoff.verifyCommand("com.x", 0, "0123456789abcdef"));
        try {
            VdHelperHandoff.verifyCommand("com.x", 0, "abc; rm -rf /");
            throw new AssertionError("不该放行");
        } catch (IllegalArgumentException expected) {
        }
    }
}
