package com.jinyule.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.jinyule.mirror.sender.adb.AdbPairingCoordinator.Fallback;
import com.jinyule.mirror.sender.adb.AdbPairingException.Reason;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 配对时候选端口的排序和回退（AdbPairingCoordinator.Fallback）。 */
public class AdbPairingFallbackTest {
    /** 按端口给答复：表里没有的端口一律连不上；null 表示配对成功。 */
    private static final class FakePairer implements Fallback.Pairer {
        final Map<Integer, Reason> answers = new HashMap<>();
        final List<Integer> calls = new ArrayList<>();

        FakePairer ok(int port) {
            answers.put(port, null);
            return this;
        }

        FakePairer answer(int port, Reason r) {
            answers.put(port, r);
            return this;
        }

        @Override
        public Reason pair(int port) {
            calls.add(port);
            return answers.containsKey(port) ? answers.get(port) : Reason.CONNECT_FAILED;
        }
    }

    private static final class FakeFinder implements Fallback.Finder {
        final List<Integer> ports;
        final List<Long> calls = new ArrayList<>();

        FakeFinder(Integer... ports) {
            this.ports = Arrays.asList(ports);
        }

        @Override
        public List<Integer> find(long timeoutMs) {
            calls.add(timeoutMs);
            return ports;
        }
    }

    @Test
    public void candidatesPutEnteredPortFirstThenFoundAndDedup() {
        assertEquals(Arrays.asList(5000, 6000, 7000), Fallback.candidates(5000, Arrays.asList(6000, 5000, 7000, 6000)));
        assertEquals(Arrays.asList(6000, 7000), Fallback.candidates(null, Arrays.asList(6000, 7000)));
        assertEquals(Collections.singletonList(5000), Fallback.candidates(5000, null));
        assertEquals(Collections.emptyList(), Fallback.candidates(null, Collections.emptyList()));
    }

    @Test
    public void candidatesDropInvalidPorts() {
        assertEquals(Collections.singletonList(6000), Fallback.candidates(0, Arrays.asList(-1, 6000, 70000, null)));
        assertEquals(Collections.singletonList(65535), Fallback.candidates(65536, Collections.singletonList(65535)));
    }

    @Test
    public void firstCandidateSucceeds() throws Exception {
        FakePairer p = new FakePairer().ok(5000);
        FakeFinder f = new FakeFinder(9000);
        Fallback.Result r = Fallback.run(Arrays.asList(5000, 6000), p, f, 5_000L);
        assertEquals(Fallback.Kind.SUCCESS, r.kind);
        assertEquals(Integer.valueOf(5000), r.port);
        assertEquals(Collections.singletonList(5000), p.calls);
        assertTrue(f.calls.isEmpty());
        assertFalse(r.searchedAgain);
    }

    /** 码错：立即停，不再试别的端口、不再找，结果带上应答的端口（通知保留输入框）。 */
    @Test
    public void wrongCodeStopsImmediatelyAndKeepsPort() throws Exception {
        FakePairer p = new FakePairer().answer(5000, Reason.WRONG_CODE).ok(6000);
        FakeFinder f = new FakeFinder(6000);
        Fallback.Result r = Fallback.run(Arrays.asList(5000, 6000), p, f, 5_000L);
        assertEquals(Fallback.Kind.WRONG_CODE, r.kind);
        assertEquals(Integer.valueOf(5000), r.port);
        assertEquals(Collections.singletonList(5000), p.calls);
        assertTrue(f.calls.isEmpty());
    }

    /** 连不上就换下一个候选端口。 */
    @Test
    public void connectFailureMovesToNextPort() throws Exception {
        FakePairer p = new FakePairer().ok(7000);
        FakeFinder f = new FakeFinder();
        Fallback.Result r = Fallback.run(Arrays.asList(5000, 6000, 7000), p, f, 5_000L);
        assertEquals(Fallback.Kind.SUCCESS, r.kind);
        assertEquals(Integer.valueOf(7000), r.port);
        assertEquals(Arrays.asList(5000, 6000, 7000), p.calls);
        assertEquals(Arrays.asList(5000, 6000, 7000), r.tried);
        assertTrue(f.calls.isEmpty());
    }

    /** 候选都连不上：再找 5 秒，试新找到的（试过的不重试）。 */
    @Test
    public void allFailThenSearchAgainAndRetryNewPorts() throws Exception {
        FakePairer p = new FakePairer().ok(8000);
        FakeFinder f = new FakeFinder(5000, 8000);
        Fallback.Result r = Fallback.run(Arrays.asList(5000, 6000), p, f, 5_000L);
        assertEquals(Fallback.Kind.SUCCESS, r.kind);
        assertEquals(Integer.valueOf(8000), r.port);
        assertEquals(Arrays.asList(5000, 6000, 8000), p.calls);
        assertEquals(Collections.singletonList(5_000L), f.calls);
        assertTrue(r.searchedAgain);
    }

    /** 填码时还没找到端口（候选为空）：直接再找。 */
    @Test
    public void noCandidatesSearchesRightAway() throws Exception {
        FakePairer p = new FakePairer().ok(8000);
        FakeFinder f = new FakeFinder(8000);
        Fallback.Result r = Fallback.run(Collections.emptyList(), p, f, 5_000L);
        assertEquals(Fallback.Kind.SUCCESS, r.kind);
        assertEquals(Collections.singletonList(8000), p.calls);
        assertEquals(1, f.calls.size());
    }

    /** 再找也只找到试过的或什么都没找到：没找到配对窗口。 */
    @Test
    public void notFoundAfterSecondSearch() throws Exception {
        FakePairer p = new FakePairer();
        Fallback.Result r = Fallback.run(Arrays.asList(5000, 6000), p, new FakeFinder(6000, 5000), 5_000L);
        assertEquals(Fallback.Kind.NOT_FOUND, r.kind);
        assertNull(r.port);
        assertEquals(Arrays.asList(5000, 6000), p.calls);
        assertTrue(r.searchedAgain);

        FakePairer p2 = new FakePairer();
        Fallback.Result r2 = Fallback.run(Collections.singletonList(5000), p2, new FakeFinder(), 5_000L);
        assertEquals(Fallback.Kind.NOT_FOUND, r2.kind);
        assertEquals(Collections.singletonList(5000), p2.calls);
    }

    /** 候选里重复的端口只试一次。 */
    @Test
    public void duplicatesAreTriedOnce() throws Exception {
        FakePairer p = new FakePairer();
        Fallback.run(Arrays.asList(5000, 5000, 6000, 5000), p, new FakeFinder(6000, 6000, 7000, 7000), 5_000L);
        assertEquals(Arrays.asList(5000, 6000, 7000), p.calls);
    }

    /** 码错发生在再找到的端口上也立即停。 */
    @Test
    public void wrongCodeOnRefoundPortStops() throws Exception {
        FakePairer p = new FakePairer().answer(8000, Reason.WRONG_CODE).ok(9000);
        Fallback.Result r = Fallback.run(Collections.singletonList(5000), p, new FakeFinder(8000, 9000), 5_000L);
        assertEquals(Fallback.Kind.WRONG_CODE, r.kind);
        assertEquals(Integer.valueOf(8000), r.port);
        assertEquals(Arrays.asList(5000, 8000), p.calls);
    }

    /** 握手失败这类不是「连不上」的也停（不去试别的端口），带上原因。 */
    @Test
    public void otherFailureStops() throws Exception {
        FakePairer p = new FakePairer().answer(5000, Reason.TLS_FAILED).ok(6000);
        FakeFinder f = new FakeFinder(6000);
        Fallback.Result r = Fallback.run(Arrays.asList(5000, 6000), p, f, 5_000L);
        assertEquals(Fallback.Kind.FAILED, r.kind);
        assertEquals(Reason.TLS_FAILED, r.reason);
        assertEquals(Integer.valueOf(5000), r.port);
        assertEquals(Collections.singletonList(5000), p.calls);
        assertTrue(f.calls.isEmpty());
    }

    /** 被停止（线程中断）就不再试。 */
    @Test
    public void interruptStops() {
        FakePairer p = new FakePairer();
        Thread.currentThread().interrupt();
        try {
            Fallback.run(Arrays.asList(5000, 6000), p, new FakeFinder(), 5_000L);
            fail("应当抛 InterruptedException");
        } catch (InterruptedException expected) {
            assertTrue(p.calls.isEmpty());
        } finally {
            Thread.interrupted();
        }
    }
}
