package com.local.mirror.sender;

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

    private void showing(CastTips.Kind k) {
        assertEquals(k, tips.show().kind);
    }

    // ---------------- 电视上也写（第 60 节） ----------------

    private boolean onTv() {
        return tips.blackOnTv(now);
    }

    @Test
    public void tvFollowsTwoSecondsLaterAndStopsAtOnce() {
        picture(5);
        black(5);
        showing(CastTips.Kind.BLACK);
        assertFalse("先等横幅", onTv());
        run(1);
        assertFalse(onTv());
        run(1);
        assertTrue(onTv());
        run(60);
        assertTrue(onTv());
        picture(1);
        assertFalse("亮了就收，不等 8 秒", onTv());
        showing(CastTips.Kind.BLACK);
        black(1);
        assertFalse(onTv());
        run(1);
        assertTrue("还是同一段，手机上还说着：接着写", onTv());
    }

    /** 横幅自己被投出去的那几秒：电视上的字还没出来，不会先出来再被顶掉。 */
    @Test
    public void bannerDoesNotMakeTvBlink() {
        picture(5);
        black(5);
        showing(CastTips.Kind.BLACK);
        run(1);
        assertFalse(onTv());
        for (int i = 0; i < 5; i++) {
            picture(1);
            assertFalse(onTv());
        }
        black(2);
        assertTrue("横幅走了以后写上", onTv());
    }

    @Test
    public void tvClearsWithThePhone() {
        picture(5);
        black(10);
        assertTrue(onTv());
        assertTrue(tips.dismissBlack());
        assertFalse("点了叉", onTv());
        run(30);
        assertFalse(onTv());

        picture(40);
        black(10);
        assertTrue(onTv());
        usable = false;
        run(1);
        assertFalse("锁屏、息屏", onTv());
        usable = true;
        run(1);
        assertFalse(onTv());
        run(2);
        assertTrue(onTv());
        steady = false;
        run(1);
        assertFalse("重连中、换电视", onTv());
    }

    @Test
    public void tvIsNotToldAboutSlowNetwork() {
        slowNet = true;
        run(60);
        showing(CastTips.Kind.SLOW);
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
        showing(CastTips.Kind.SLOW);
        assertTrue(tips.show().popup);
        assertTrue(tips.answerSlow());
        showing(CastTips.Kind.NONE);
        assertFalse("通知按钮点晚了", tips.answerSlow());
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
        assertFalse(tips.answerSlow());
    }

    @Test
    public void warmupAfterNewConnection() {
        slowNet = true;
        tips.netChanged(now);
        run(20);
        assertEquals(0, popups);
        run(10);
        assertEquals(1, popups);
    }

    // ---------------- 一起来、状态不对 ----------------

    @Test
    public void neverBothAtOnce() {
        slowNet = true;
        run(12);
        showing(CastTips.Kind.SLOW);
        black(8);
        showing(CastTips.Kind.SLOW);
        assertEquals("刚弹过一条，隔 15 秒", 1, popups);
        run(12);
        showing(CastTips.Kind.BLACK);
        assertEquals(2, popups);
        picture(30);
        showing(CastTips.Kind.SLOW);
        assertEquals("还没回答、网络还慢：补一次通知", 3, popups);
        picture(40);
        black(20);
        showing(CastTips.Kind.BLACK);
        assertEquals(4, popups);
        picture(40);
        showing(CastTips.Kind.SLOW);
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
        run(30);
        picture(30);
        showing(CastTips.Kind.SLOW);
        assertEquals("网络好了", 2, popups);
        assertTrue(tips.answerSlow());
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
        showing(CastTips.Kind.SLOW);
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
