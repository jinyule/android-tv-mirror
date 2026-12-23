package com.jinyule.mirror.receiver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 声音存货的规则：什么时候加深、加多少、什么时候收、什么时候清干净。 */
public class AudioCushionTest {
    private static final long MS = 1000L;
    private static final long S = 1000000L;
    private static final long BASE = 200 * MS;
    /** 5.0 电视的输出端：HAL 85ms + 一个周期 85ms。 */
    private static final long OUT = 170 * MS;

    private final AudioCushion c = new AudioCushion();

    private String late(long at, long lateMs) {
        return c.late(at, lateMs * MS, OUT, BASE, BASE + c.extraUs());
    }

    /** 从 from 起每 10ms 一块地走到 to，误差一直是 errUs；返回这期间的日志。 */
    private String run(long from, long to, double errUs) {
        String log = null;
        for (long t = from; t < to; t += 10 * MS) {
            String s = c.tick(t, errUs, 0);
            if (s != null) log = s;
        }
        return log;
    }

    /** 收不动停下来的时候，总目标也不超过上限：上限管的是总目标，不是多留的量。 */
    @Test
    public void stuckReleaseStaysUnderTheCap() {
        late(10 * S, 400);
        late(13 * S, 400);
        assertEquals(300 * MS, c.extraUs());
        run(13 * S, 38 * S + 10 * MS, 0);
        assertEquals(AudioCushion.RELEASING, c.phase());
        String log = null;
        for (long t = 38 * S + 10 * MS; t < 43 * S && log == null; t += 10 * MS) log = c.tick(t, 450 * MS, 200);
        assertTrue("收不动 " + log, log != null && log.contains("收不下去"));
        assertEquals(AudioCushion.CAP_US, BASE + c.extraUs());
    }

    @Test
    public void onceIsNotEnough() {
        assertNull(late(10 * S, 220));
        assertFalse(c.deepened());
        assertEquals(0, c.extraUs());
        assertNull("隔了 25 秒多才第二次，不算", late(35 * S + 100 * MS, 220));
        assertFalse(c.deepened());
    }

    @Test
    public void twiceWithinTenSecondsCoversTheLatest() {
        late(10 * S, 260);
        assertNotNull(late(13 * S, 180));
        assertTrue(c.deepened());
        assertEquals("盖住两次里最晚的 260：260 + 170 + 20 − 200", 250 * MS, c.extraUs());
        assertNull("更小的一次不用再加", late(16 * S, 200));
        assertNotNull("更晚的一次再加", late(19 * S, 290));
        assertEquals(280 * MS, c.extraUs());
    }

    @Test
    public void capped() {
        late(10 * S, 520);
        late(13 * S, 520);
        assertEquals(300 * MS, c.extraUs());
        AudioCushion wide = new AudioCushion(600 * MS);
        wide.late(10 * S, 520 * MS, OUT, BASE, BASE);
        wide.late(13 * S, 520 * MS, OUT, BASE, BASE);
        assertEquals(400 * MS, wide.extraUs());
    }

    /** 一次停顿的声音分几批到，只算一次。 */
    @Test
    public void oneStallInPiecesIsOnce() {
        late(10 * S, 400);
        assertNull(late(10 * S + 300 * MS, 350));
        assertNull(late(10 * S + 1200 * MS, 300));
        assertNull("连着 3 秒一直迟到也是一次", late(10 * S + 2100 * MS, 300));
        assertNull(late(10 * S + 2900 * MS, 300));
        assertFalse(c.deepened());
        assertNotNull(late(15 * S, 200));
        assertEquals("按那次最晚的 400 算，封顶", 300 * MS, c.extraUs());
    }

    @Test
    public void resumeSkipsOnlyWhatIsTooMuch() {
        assertEquals("偶尔一次：跳回目标", 150 * MS, c.skipOnResume(350 * MS, 200 * MS));
        late(10 * S, 350);
        late(13 * S, 350);
        assertEquals("加深着：不超过总上限就一点不跳", 0, c.skipOnResume(480 * MS, 500 * MS));
        assertEquals(60 * MS, c.skipOnResume(560 * MS, 500 * MS));
    }

    @Test
    public void releasesAfterTwentyFiveQuietSeconds() {
        late(10 * S, 250);
        late(13 * S, 250);
        assertNull(run(13 * S, 37 * S, 150 * MS));
        assertEquals(AudioCushion.HOLDING, c.phase());
        late(37 * S, 200);
        run(37 * S, 61 * S, 150 * MS);
        assertEquals("中间又晚到一次，从那次重新数 25 秒", AudioCushion.HOLDING, c.phase());
        run(61 * S, 62 * S + 20 * MS, 150 * MS);
        assertEquals(AudioCushion.RELEASING, c.phase());
        assertEquals("目标回到基准，多出来的由变速慢慢收", 0, c.extraUs());
        String log = null;
        for (int i = 0; i < 700 && log == null; i++) log = c.tick(62 * S + (3 + i) * 10 * MS, 150 * MS - i * 200, 200);
        assertNull("还多着，没收完", log);
        assertTrue(c.deepened());
        assertNotNull(run(70 * S, 70 * S + 20 * MS, 2 * MS));
        assertFalse(c.deepened());
    }

    @Test
    public void lateWhileReleasingStopsAtCurrentDepth() {
        late(10 * S, 330);
        late(13 * S, 330);
        run(13 * S, 38 * S + 20 * MS, 150 * MS);
        assertEquals(AudioCushion.RELEASING, c.phase());
        assertNotNull("一次就停", c.late(45 * S, 160 * MS, OUT, BASE, 420 * MS));
        assertEquals(AudioCushion.HOLDING, c.phase());
        assertEquals("停在当时的 420", 220 * MS, c.extraUs());
    }

    @Test
    public void lateWhileReleasingGoesDeeperIfNeeded() {
        late(10 * S, 330);
        late(13 * S, 330);
        run(13 * S, 38 * S + 20 * MS, 150 * MS);
        c.late(45 * S, 300 * MS, OUT, BASE, 260 * MS);
        assertEquals("当时的 260 盖不住 300", 290 * MS, c.extraUs());
    }

    @Test
    public void resetForgetsEverything() {
        late(10 * S, 250);
        assertFalse(c.reset());
        assertNull("清掉以后重新数两次", late(12 * S, 250));
        late(14 * S, 250);
        assertTrue(c.reset());
        assertEquals(0, c.extraUs());
        assertFalse(c.deepened());
        assertNull(late(16 * S, 250));
    }

    /** 加深之前慢规则加到了 60：收回到 60 为止，不是基准；清掉加深也只退回 60。 */
    @Test
    public void releaseKeepsWhatTheSlowRuleLearned() {
        for (int w = 0; w < 4; w++) c.tick(S + w * 20 * S, 0, 30 * MS);
        assertEquals(60 * MS, c.extraUs());
        late(70 * S, 250);
        late(73 * S, 250);
        run(73 * S, 98 * S + 20 * MS, 50 * MS);
        assertEquals(AudioCushion.RELEASING, c.phase());
        assertEquals(60 * MS, c.extraUs());
        assertNotNull(run(98 * S + 20 * MS, 98 * S + 40 * MS, 0));
        assertEquals(AudioCushion.STEADY, c.phase());
        assertEquals(60 * MS, c.extraUs());
        late(110 * S, 250);
        late(113 * S, 250);
        assertTrue(c.reset());
        assertEquals(60 * MS, c.extraUs());
    }

    /** 这台手机平时就要比基准多 55：收到 55 为止，慢规则以后也不退到 55 以下。 */
    @Test
    public void releaseStopsAtWhatThePhoneNeeds() {
        c.needAtLeast(55 * MS);
        late(10 * S, 250);
        late(13 * S, 250);
        run(13 * S, 38 * S + 40 * MS, 0);
        assertEquals(AudioCushion.STEADY, c.phase());
        assertEquals(55 * MS, c.extraUs());
        run(39 * S, 400 * S, 0);
        assertEquals(55 * MS, c.extraUs());
    }

    /** 边删边欠载，延迟降不下去：两秒就停在当时的深度，回到平时，慢规则接着管。 */
    @Test
    public void stuckReleaseGivesUp() {
        late(10 * S, 250);
        late(13 * S, 250);
        run(13 * S, 38 * S + 20 * MS, 50 * MS);
        assertEquals(AudioCushion.RELEASING, c.phase());
        String log = null;
        long t = 38 * S + 20 * MS;
        for (; log == null && t < 50 * S; t += 10 * MS) log = c.tick(t, 55 * MS, 200);
        assertTrue("两秒多就停：" + t, t <= 41 * S);
        assertEquals(AudioCushion.STEADY, c.phase());
        assertEquals("55 加 20 余量", 75 * MS, c.extraUs());
        run(t, t + 70 * S, 0);
        assertEquals("慢规则接着管", 65 * MS, c.extraUs());
    }

    /** 声音一直就晚 275：收到盖得住它的地方，还算加深着，过一阵好了再收。 */
    @Test
    public void constantlyLateStaysDeep() {
        c.needAtLeast(245 * MS);
        late(10 * S, 300);
        late(13 * S, 300);
        run(13 * S, 39 * S, 0);
        assertEquals(AudioCushion.HOLDING, c.phase());
        assertEquals(245 * MS, c.extraUs());
        c.needAtLeast(-20 * MS);
        run(39 * S, 65 * S, 0);
        assertEquals(AudioCushion.STEADY, c.phase());
        assertEquals(0, c.extraUs());
    }

    /** 一直晚着：开头三秒算一次，还没好就算第二次。 */
    @Test
    public void lateForeverCountsAgain() {
        AudioCushion c = new AudioCushion();
        long s = 1_000_000L;
        for (long t = s; t < 4 * s; t += s / 5) assertEquals(null, c.late(t, 250_000L, 170_000L, 200_000L, 200_000L));
        assertTrue(c.late(4 * s, 250_000L, 170_000L, 200_000L, 200_000L) != null);
        assertEquals(240_000L, c.extraUs());
    }

    /** 换模式：存货总量不变；去跟手只降到上限，去观影把原来被上限压住的补上。 */
    @Test
    public void switchModeKeepsTheDepth() {
        AudioCushion c = new AudioCushion();
        long s = 1_000_000L, out = 170_000L;
        c.late(s, 500_000L, out, 200_000L, 200_000L);
        c.late(4 * s, 500_000L, out, 200_000L, 200_000L);
        assertEquals(300_000L, c.extraUs());
        assertEquals("去观影：500 → 620", -120_000L, c.switchMode(200_000L, 220_000L, AudioCushion.QUALITY_CAP_US, out));
        assertEquals(400_000L, c.extraUs());
        assertEquals(AudioCushion.HOLDING, c.phase());
        assertEquals("回跟手：620 → 500", 120_000L, c.switchMode(220_000L, 200_000L, AudioCushion.CAP_US, out));
        assertEquals(300_000L, c.extraUs());

        c = new AudioCushion();
        c.late(s, 200_000L, out, 200_000L, 200_000L);
        c.late(4 * s, 210_000L, out, 200_000L, 200_000L);
        assertEquals(200_000L, c.extraUs());
        assertEquals("盖得住就一毫秒不动", 0, c.switchMode(200_000L, 220_000L, AudioCushion.QUALITY_CAP_US, out));
        assertEquals(180_000L, c.extraUs());
    }

    /** 平时的慢规则照旧：20 秒净删超过 25ms 加 20ms，最多 100ms；三个平稳窗口退 10ms。 */
    @Test
    public void slowRuleAsBefore() {
        long t = S;
        for (int w = 0; w < 7; w++) {
            c.tick(t, 0, 30 * MS);
            t += 20 * S;
        }
        c.tick(t, 0, 30 * MS);
        assertEquals(100 * MS, c.extraUs());
        assertFalse(c.deepened());
        for (int w = 0; w < 3; w++) {
            t += 20 * S;
            c.tick(t, 0, 0);
        }
        assertEquals(90 * MS, c.extraUs());
    }

    /** 加深以后只有一套规则：变速补上去的量不触发慢规则，两边的加量不相加。 */
    @Test
    public void rulesDoNotStack() {
        c.tick(S, 0, 30 * MS);
        c.tick(21 * S, 0, 30 * MS);
        assertEquals(20 * MS, c.extraUs());
        late(25 * S, 250);
        late(28 * S, 250);
        assertEquals("250 + 170 + 20 − 200，不再加那 20", 240 * MS, c.extraUs());
        for (long t = 28 * S; t < 52 * S; t += 10 * MS) c.tick(t, 0, -200);
        assertEquals(240 * MS, c.extraUs());
    }
}
