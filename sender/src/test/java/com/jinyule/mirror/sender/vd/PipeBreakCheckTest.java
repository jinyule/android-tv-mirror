package com.jinyule.mirror.sender.vd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** 复检 r1：采音管道断开时判断主进程死没死的时序。 */
public class PipeBreakCheckTest {
    private final List<String> events = new ArrayList<>();
    private final List<Runnable> pending = new ArrayList<>();
    private final List<Long> delays = new ArrayList<>();

    private void run(Boolean... probes) {
        ArrayDeque<Boolean> answers = new ArrayDeque<>(Arrays.asList(probes));
        PipeBreakCheck.onPipeBroken(() -> {
            boolean alive = answers.removeFirst();
            events.add("probe:" + alive);
            return alive;
        }, (r, ms) -> {
            delays.add(ms);
            pending.add(r);
        }, () -> events.add("clientDead"), () -> events.add("audioFailed"));
    }

    private void fireDelayed() {
        List<Runnable> now = new ArrayList<>(pending);
        pending.clear();
        for (Runnable r : now) r.run();
    }

    /** 死亡通知晚到：EPIPE 时还探得通，300 ms 后探不通 → 按主进程已死处理，绝不先撤策略。 */
    @Test
    public void deathNoticedLateKeepsPolicy() {
        run(true, false);
        assertEquals("EPIPE 当下不撤策略", Arrays.asList("probe:true"), events);
        assertEquals(Arrays.asList(PipeBreakCheck.RECHECK_MS), delays);
        fireDelayed();
        assertEquals(Arrays.asList("probe:true", "probe:false", "clientDead"), events);
    }

    /** EPIPE 时主进程已经探不通：马上按已死处理，不再等。 */
    @Test
    public void deadClientHandledImmediately() {
        run(false);
        assertEquals(Arrays.asList("probe:false", "clientDead"), events);
        assertTrue(pending.isEmpty());
    }

    /** 主进程两次都活着：普通音频故障，延迟 300 ms 后才撤策略。 */
    @Test
    public void aliveClientIsAudioFailureAfterRecheck() {
        run(true, true);
        assertEquals(Arrays.asList("probe:true"), events);
        fireDelayed();
        assertEquals(Arrays.asList("probe:true", "probe:true", "audioFailed"), events);
    }
}
