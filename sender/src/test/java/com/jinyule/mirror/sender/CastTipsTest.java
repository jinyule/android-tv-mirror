package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** 投屏中两种提示的时机（BEHAVIOR-SPEC 第 53 节）。每步 1 秒。 */
public class CastTipsTest {
    private final CastTips tips = new CastTips();
    private long now = 100_000;
    private long blackSince = -1;
    private boolean sound = true;
    private boolean steady = true;
    private boolean whole = true;
    private boolean usable = true;
    private boolean selfFront;
    private boolean above720 = true;
    private boolean lowLatency;
    private boolean slowNet;
    private int popups;

    private void run(int seconds) {
        for (int i = 0; i < seconds; i++) {
            now += 1000;
            CastTips.In in = new CastTips.In();
            in.steady = steady;
            in.wholeScreen = whole;
            in.screenUsable = usable;
            in.blackForMs = blackSince < 0 ? 0 : now - blackSince;
            in.sound = sound;
            in.selfFront = selfFront;
            in.above720 = above720;
            in.lowLatency = lowLatency;
            in.net = slowNet ? SlowNetJudgeTest.BAD : SlowNetJudgeTest.GOOD;
            if (tips.tick(now, in) && tips.show().popup) popups++;
        }
    }

    private void black(int seconds) {
        blackSince = now;
        run(seconds);
    }

    private void picture(int seconds) {
        blackSince = -1;
        run(seconds);
    }

    private boolean no() {
        return tips.answerSlow(CastTips.Kind.SLOW_720, false);
    }

    /** 换成观影（谁换的都一样）：会话每次换模式都会让网络重新算。 */
    private void toQuality() {
        lowLatency = false;
        tips.netChanged(now, SlowNetJudge.MODE_WARMUP_MS);
    }

    private void showing(CastTips.Kind k) {
        assertEquals(k, tips.show().kind);
    }

    // ---------------- 电视上也写（第 60 节） ----------------

    private boolean onTv() {
        return tips.blackOnTv(now);
    }

    /** 从头开始黑，第几秒写上；limit 秒内没写返回 -1。 */
    private int blackUntilOnTv(int limit) {
        blackSince = now;
        for (int i = 1; i <= limit; i++) {
            run(1);
            if (onTv()) return i;
        }
        return -1;
    }

    @Test
    public void tvWritesTwoSecondsAfterThePopupAndStopsAtOnce() {
        picture(5);
        assertEquals("5 秒弹通知，再等 2 秒横幅", 7, blackUntilOnTv(20));
        showing(CastTips.Kind.BLACK);
        run(60);
        assertTrue(onTv());
        sound = false;
        run(30);
        assertTrue("写上以后没声音了也留着", onTv());
        picture(1);
        assertFalse("亮了就收，不等 8 秒", onTv());
        showing(CastTips.Kind.BLACK);
        sound = true;
        assertEquals("又黑了：重新数 5 秒，不弹通知就不用等横幅", 5, blackUntilOnTv(20));
        assertEquals(1, popups);
    }

    /** 横幅自己被投出去的那几秒：电视上的字还没出来，不会先出来再被顶掉。 */
    @Test
    public void bannerDoesNotMakeTvBlink() {
        picture(5);
        black(5);
        showing(CastTips.Kind.BLACK);
        assertFalse(onTv());
        run(1);
        assertFalse(onTv());
        for (int i = 0; i < 5; i++) {
            picture(1);
            assertFalse(onTv());
        }
        assertEquals("横幅走了以后写上", 5, blackUntilOnTv(20));
    }

    /** 手机上不重复说的那些时候，电视照写：离开二十来秒又回去、第 4 个不让录屏的 App。 */
    @Test
    public void tvIsNotLimitedByThePhone() {
        black(20);
        picture(21);
        showing(CastTips.Kind.NONE);
        assertEquals(5, blackUntilOnTv(20));
        showing(CastTips.Kind.NONE);
        assertEquals("手机没再说", 1, popups);
        for (int i = 0; i < 5; i++) {
            picture(40);
            assertTrue(blackUntilOnTv(20) > 0);
        }
        assertEquals(BlackTipJudge.MAX_PER_SESSION, popups);
    }

    /** 写过一次、手机上的提示还没撤，别的 App 里的黑场照样要黑满 5 秒而且有声音。 */
    @Test
    public void tvIgnoresShortOrSilentBlackAfterwards() {
        assertTrue(blackUntilOnTv(20) > 0);
        for (int i = 0; i < 10; i++) {
            picture(4);
            showing(CastTips.Kind.BLACK);
            sound = true;
            assertEquals("有声音的 2～4 秒黑场", -1, blackUntilOnTv(2 + i % 3));
            picture(4);
            sound = false;
            assertEquals("没有声音的黑场", -1, blackUntilOnTv(i == 9 ? 60 : 8));
            showing(CastTips.Kind.BLACK);
        }
        sound = true;
        run(2);
        assertFalse("只响了两下", onTv());
        run(1);
        assertTrue(onTv());
    }

    /** 点了叉：这一段不再写；镜投自己的页面不算亮；画面亮满 8 秒以后再黑才写。 */
    @Test
    public void closingTheCardStopsTvUntilThePictureWasBack() {
        black(10);
        assertTrue(onTv());
        assertTrue(tips.dismissBlack());
        assertFalse("点了叉", onTv());
        run(30);
        assertFalse(onTv());
        selfFront = true;
        picture(60);
        selfFront = false;
        assertEquals("从镜投回去", -1, blackUntilOnTv(30));
        picture(8);
        assertEquals("没亮满 8 秒", -1, blackUntilOnTv(30));
        picture(5);
        steady = false;
        run(1);
        steady = true;
        run(5);
        assertEquals("中间断过，重新数", -1, blackUntilOnTv(30));
        picture(9);
        assertEquals(5, blackUntilOnTv(30));
        assertEquals("手机还是只说了一次", 1, popups);
    }

    @Test
    public void tvClearsWhenLockedOrReconnecting() {
        black(10);
        assertTrue(onTv());
        usable = false;
        run(1);
        assertFalse("锁屏、息屏", onTv());
        usable = true;
        run(4);
        assertFalse(onTv());
        run(1);
        assertTrue("重新数 5 秒", onTv());
        steady = false;
        run(1);
        assertFalse("重连中、换电视", onTv());
    }

    /** 手机的通知被「网络有点慢」挡着、晚几秒才弹：电视上已经写着的不收。 */
    @Test
    public void latePopupDoesNotTakeTvBack() {
        slowNet = true;
        while (popups == 0) run(1);
        showing(CastTips.Kind.SLOW_720);
        assertEquals(5, blackUntilOnTv(20));
        assertEquals(1, popups);
        while (popups == 1) {
            run(1);
            assertTrue(onTv());
        }
        showing(CastTips.Kind.BLACK);
        for (int i = 0; i < 5; i++) {
            run(1);
            assertTrue(onTv());
        }
    }

    @Test
    public void tvIsNotToldAboutSlowNetwork() {
        slowNet = true;
        run(60);
        showing(CastTips.Kind.SLOW_720);
        assertFalse(onTv());
    }

    // ---------------- 电视上是黑的？ ----------------

    @Test
    public void blackWithSoundIsSaidAfterFiveSeconds() {
        picture(5);
        black(4);
        showing(CastTips.Kind.NONE);
        run(1);
        showing(CastTips.Kind.BLACK);
        assertTrue(tips.show().popup);
        run(120);
        assertEquals("一段黑只说一次", 1, popups);
        showing(CastTips.Kind.BLACK);
    }

    @Test
    public void noFalseAlarms() {
        for (int i = 0; i < 5; i++) {
            black(4);
            picture(3);
        }
        assertEquals("片头、转场的黑场", 0, popups);
        sound = false;
        black(30);
        assertEquals("没有声音", 0, popups);
        picture(1);
        sound = true;
        usable = false;
        black(60);
        assertEquals("锁屏、息屏", 0, popups);
        usable = true;
        run(4);
        assertEquals("解锁以后重新数 5 秒", 0, popups);
        picture(1);
        whole = false;
        black(60);
        assertEquals("只投一个 App 有自己的说明", 0, popups);
    }

    /** 黑着的时候只响了一两下（比如提示音），不算有声音。 */
    @Test
    public void briefSoundIsNotEnough() {
        sound = false;
        black(6);
        sound = true;
        run(2);
        sound = false;
        run(20);
        assertEquals(0, popups);
    }

    @Test
    public void cardGoesAwayWhenPictureComesBack() {
        black(6);
        picture(12);
        showing(CastTips.Kind.BLACK); // 刚弹出的 12 秒里，通知横幅自己会让画面不全黑
        run(8);
        showing(CastTips.Kind.NONE);
    }

    /** 用户回镜投看说明时，投出去的是镜投自己的画面：卡片要留着。 */
    @Test
    public void cardStaysWhileUserReadsItInTheApp() {
        black(30);
        selfFront = true;
        picture(300);
        showing(CastTips.Kind.BLACK);
        selfFront = false;
        black(20);
        assertEquals("回去接着看还是同一段", 1, popups);
        assertTrue(tips.dismissBlack());
        showing(CastTips.Kind.NONE);
        assertFalse(tips.dismissBlack());
        run(60);
        showing(CastTips.Kind.NONE);
    }

    /** 点一下屏幕出控制条，过几秒又黑：同一段。换了别的看了半分钟以上再黑：新的一段。最多三次。 */
    @Test
    public void sameSegmentIsNotRepeated() {
        black(30);
        for (int i = 0; i < 5; i++) {
            picture(5);
            black(20);
        }
        assertEquals(1, popups);
        for (int i = 0; i < 6; i++) {
            picture(40);
            black(20);
        }
        assertEquals(BlackTipJudge.MAX_PER_SESSION, popups);
    }

    // ---------------- 网络有点慢 ----------------

    @Test
    public void slowIsSaidOncePerSession() {
        slowNet = true;
        run(12);
        showing(CastTips.Kind.SLOW_720);
        assertTrue(tips.show().popup);
        assertTrue(no());
        showing(CastTips.Kind.NONE);
        assertFalse("通知按钮点晚了", no());
        run(300);
        assertEquals(1, popups);
        assertTrue("网络评价照样跟着实际走", tips.netSlow());
    }

    @Test
    public void slowIsNotSaidAt720() {
        above720 = false;
        slowNet = true;
        run(100);
        assertEquals(0, popups);
    }

    @Test
    public void slowCardGoesAwayWhenUserPicks720Himself() {
        slowNet = true;
        run(12);
        above720 = false;
        run(1);
        showing(CastTips.Kind.NONE);
        assertFalse(no());
    }

    @Test
    public void warmupAfterNewConnection() {
        slowNet = true;
        tips.netChanged(now, SlowNetJudge.WARMUP_MS);
        run(12);
        assertEquals(0, popups);
        run(1);
        assertEquals("8 秒不算，再数 6 秒", 1, popups);
    }

    /** 跟手：不管清晰度多少都先劝观影。 */
    @Test
    public void lowLatencyIsAskedToUseQuality() {
        for (boolean above : new boolean[] {true, false}) {
            CastTipsTest t = new CastTipsTest();
            t.above720 = above;
            t.lowLatency = true;
            t.slowNet = true;
            t.run(12);
            t.showing(CastTips.Kind.SLOW_QUALITY);
            assertEquals(1, t.popups);
        }
    }

    /** 换成观影还是慢，才劝 720p；再换就没有可劝的。每条最多一次。 */
    @Test
    public void then720IfStillSlowInQuality() {
        lowLatency = true;
        slowNet = true;
        run(12);
        assertFalse("答的不是这一条", tips.answerSlow(CastTips.Kind.SLOW_720, true));
        assertTrue(tips.answerSlow(CastTips.Kind.SLOW_QUALITY, true));
        toQuality();
        run(19);
        showing(CastTips.Kind.NONE);
        assertEquals("换模式后 15 秒不算", 1, popups);
        run(1);
        showing(CastTips.Kind.SLOW_720);
        assertEquals(2, popups);
        assertFalse(tips.answerSlow(CastTips.Kind.SLOW_QUALITY, true));
        assertTrue(tips.answerSlow(CastTips.Kind.SLOW_720, true));
        above720 = false;
        run(100);
        // 用户自己又换回来：都问过了
        lowLatency = true;
        run(100);
        lowLatency = false;
        above720 = true;
        run(100);
        showing(CastTips.Kind.NONE);
        assertEquals(2, popups);
    }

    /** 换成观影就好了：不再说。 */
    @Test
    public void nothingMoreWhenQualityHelps() {
        lowLatency = true;
        slowNet = true;
        run(12);
        assertTrue(tips.answerSlow(CastTips.Kind.SLOW_QUALITY, true));
        toQuality();
        slowNet = false;
        run(300);
        assertEquals(1, popups);
    }

    /** 点了「不用」：两条都不再问，自己换成观影以后也不问。 */
    @Test
    public void noMeansNeitherIsAskedAgain() {
        lowLatency = true;
        slowNet = true;
        run(12);
        assertTrue(tips.answerSlow(CastTips.Kind.SLOW_QUALITY, false));
        run(100);
        toQuality();
        run(100);
        showing(CastTips.Kind.NONE);
        assertEquals(1, popups);
        assertTrue(tips.netSlow());
    }

    /** 卡片还在，用户或遥控器自己换成了观影：那张收起；还是慢再劝 720p。已经是 720p 就不再说。 */
    @Test
    public void cardFollowsWhenModeIsChangedElsewhere() {
        for (boolean above : new boolean[] {true, false}) {
            CastTipsTest t = new CastTipsTest();
            t.above720 = above;
            t.lowLatency = true;
            t.slowNet = true;
            t.run(12);
            t.toQuality();
            t.run(1);
            t.showing(CastTips.Kind.NONE);
            assertFalse("通知按钮点晚了", t.tips.answerSlow(CastTips.Kind.SLOW_QUALITY, true));
            t.run(40);
            t.showing(above ? CastTips.Kind.SLOW_720 : CastTips.Kind.NONE);
            assertEquals(above ? 2 : 1, t.popups);
        }
    }

    /** 劝 720p 的卡片还在，换回了跟手：那张收起，改劝观影。 */
    @Test
    public void cardChangesWhenSwitchedBackToLowLatency() {
        slowNet = true;
        run(12);
        showing(CastTips.Kind.SLOW_720);
        lowLatency = true;
        tips.netChanged(now, SlowNetJudge.MODE_WARMUP_MS);
        run(1);
        showing(CastTips.Kind.NONE);
        run(30);
        showing(CastTips.Kind.SLOW_QUALITY);
        assertEquals(2, popups);
    }

    /** 劝观影的那条被黑屏提示顶掉过，用户又自己换成了观影：欠的那次通知作废，不拿去补 720p 的第二次。 */
    @Test
    public void owedPopupIsNotGivenToTheOtherTip() {
        lowLatency = true;
        slowNet = true;
        run(12);
        black(20);
        showing(CastTips.Kind.BLACK);
        toQuality();
        picture(60);
        showing(CastTips.Kind.SLOW_720);
        assertEquals(3, popups);
        run(300);
        assertEquals("720p 只弹这一次", 3, popups);
    }

    // ---------------- 没人答，网络好了自己收起 ----------------

    /** 慢到弹出提示，再好起来直到收起；返回好了几秒收起的。 */
    private int slowThenFine() {
        slowNet = true;
        int before = popups;
        while (popups == before) run(1);
        slowNet = false;
        for (int i = 1; i <= 100; i++) {
            run(1);
            if (tips.show().kind == CastTips.Kind.NONE) return i;
        }
        return -1;
    }

    @Test
    public void unansweredTipGoesAwayWhenTheNetworkIsFineAgain() {
        int s = slowThenFine();
        assertTrue("好了 " + s + " 秒收起", s >= 30 && s <= 30 + SlowNetJudge.WINDOW);
        assertFalse("收起以后点旧通知没有反应", tips.answerSlow(CastTips.Kind.SLOW_720, true));
        assertEquals(1, popups);
    }

    /** 收起算问过一次：离收起满 60 秒才再问，再收起就不问了。 */
    @Test
    public void askedAtMostOnceMoreAfterGoingAway() {
        slowThenFine();
        slowNet = true;
        run(59);
        showing(CastTips.Kind.NONE);
        run(1);
        showing(CastTips.Kind.SLOW_720);
        assertEquals(2, popups);
        slowNet = false;
        run(60);
        showing(CastTips.Kind.NONE);
        slowNet = true;
        run(300);
        showing(CastTips.Kind.NONE);
        assertEquals(2, popups);
    }

    /** 再问的那次点了「不用」，或者问过一次被点了「改用」：都不再问。 */
    @Test
    public void answeredTipsDoNotComeBack() {
        slowThenFine();
        slowNet = true;
        run(70);
        assertTrue(no());
        lowLatency = true;
        run(200);
        assertEquals(2, popups);
    }

    /** 自己收起不等于「不用」：换成观影以后还是慢，720p 照样劝。 */
    @Test
    public void goingAwayIsNotDeclining() {
        lowLatency = true;
        slowThenFine();
        toQuality();
        slowNet = true;
        run(30);
        showing(CastTips.Kind.SLOW_720);
        assertEquals(2, popups);
    }

    /** 时好时坏，没有连着好 30 秒：一直留着。重连后头 8 秒没在看，不能当成「不慢」。 */
    @Test
    public void staysWhileTheNetworkKeepsGettingSlow() {
        slowNet = true;
        run(12);
        for (int i = 0; i < 10; i++) {
            slowNet = false;
            run(25);
            slowNet = true;
            run(12);
            showing(CastTips.Kind.SLOW_720);
        }
        slowNet = false;
        run(20);
        steady = false;
        run(5);
        steady = true;
        run(37);
        showing(CastTips.Kind.SLOW_720);
        run(2);
        showing(CastTips.Kind.NONE);
    }

    /** 被黑屏提示盖着时网络好了：黑屏那条撤掉以后不再放回来。 */
    @Test
    public void goesAwayWhileHiddenByBlack() {
        slowNet = true;
        run(12);
        black(20);
        showing(CastTips.Kind.BLACK);
        slowNet = false;
        run(45);
        showing(CastTips.Kind.BLACK);
        picture(30);
        showing(CastTips.Kind.NONE);
        assertEquals(2, popups);
    }

    /** 换电视时没在看，攒下的停顿不算；取消以后重新等 8 秒。 */
    @Test
    public void stallsWhileSwitchingAreNotCounted() {
        long[] late = {0};
        CastTips t = new CastTips();
        for (int i = 0; i < 90; i++) {
            CastTips.In in = new CastTips.In();
            in.steady = i < 20 || i >= 60;
            in.above720 = true;
            if (i >= 20 && i < 60 && i % 5 == 0) late[0]++;
            if (in.steady) {
                in.net = new SlowNetJudge.Sample("quality", 18_000_000, 18_000_000, 19_000_000, true, 5, 5, false, 0, late[0]);
            }
            t.tick(1000L * i, in);
            assertFalse("第 " + i + " 秒", t.netSlow());
        }
    }

    // ---------------- 一起来、状态不对 ----------------

    @Test
    public void neverBothAtOnce() {
        slowNet = true;
        run(12);
        showing(CastTips.Kind.SLOW_720);
        black(8);
        showing(CastTips.Kind.SLOW_720);
        assertEquals("刚弹过一条，隔 15 秒", 1, popups);
        run(12);
        showing(CastTips.Kind.BLACK);
        assertEquals(2, popups);
        picture(30);
        showing(CastTips.Kind.SLOW_720);
        assertEquals("还没回答、网络还慢：补一次通知", 3, popups);
        picture(40);
        black(20);
        showing(CastTips.Kind.BLACK);
        assertEquals(4, popups);
        picture(40);
        showing(CastTips.Kind.SLOW_720);
        assertEquals("整次投屏最多补一次，之后只有卡片", 4, popups);
    }

    /** 黑屏提示撤掉时网络已经好了、或者用户答过了：不补。 */
    @Test
    public void slowIsNotRepeatedWhenRecoveredOrAnswered() {
        slowNet = true;
        run(12);
        black(20);
        assertEquals(2, popups);
        slowNet = false;
        run(5);
        picture(20);
        showing(CastTips.Kind.SLOW_720);
        assertEquals("网络好了", 2, popups);
        assertTrue(no());
        slowNet = true;
        run(60);
        assertEquals("答过了", 2, popups);
    }

    /** 关掉黑屏卡片、画面还黑着：等不黑了再补。 */
    @Test
    public void repeatWaitsUntilThePictureIsBack() {
        slowNet = true;
        run(12);
        black(20);
        assertTrue(tips.dismissBlack());
        run(30);
        assertEquals(2, popups);
        picture(2);
        assertEquals(3, popups);
    }

    @Test
    public void slowWaitsUntilBlackIsOver() {
        black(6);
        slowNet = true;
        run(60);
        showing(CastTips.Kind.BLACK);
        assertEquals(1, popups);
        picture(20);
        showing(CastTips.Kind.SLOW_720);
        assertEquals(2, popups);
    }

    @Test
    public void nothingWhileReconnectingOrSwitching() {
        steady = false;
        slowNet = true;
        black(100);
        assertEquals(0, popups);
        steady = true;
        run(2);
        assertEquals("恢复后重新数", 0, popups);
        run(10);
        assertEquals(1, popups);
        steady = false;
        run(1);
        showing(CastTips.Kind.NONE);
        steady = true;
        run(1);
        assertFalse("接上以后只把卡片放回来", tips.show().popup);
        assertEquals(1, popups);
    }
}
