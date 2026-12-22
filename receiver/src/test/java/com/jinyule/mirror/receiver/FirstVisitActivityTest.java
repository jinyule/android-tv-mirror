package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import android.content.Intent;
import android.os.SystemClock;
import android.view.KeyEvent;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.MessageWriter;
import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.TrustProof;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.TimeUnit;

/** 第一次来访确认页的按键和进出（BEHAVIOR-SPEC 第 51 节），4.4 和 5.0 各跑一遍。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21}, qualifiers = "w1920dp-h1080dp-land-mdpi")
public class FirstVisitActivityTest {
    private static final TvIdentity TV = new TvIdentity("电视", "1920x1080", "avc", "tv-test-1");
    private static final String ID = "11111111-2222-3333-4444-555555555555";
    private ServerSocket server;
    private Session last;
    private ActivityController<FirstVisitActivity> page;

    @Before
    public void setUp() throws IOException {
        server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        MirrorHub.resetTakeoverForTest();
        // 上一个用例留下的
        while (Shadows.shadowOf(RuntimeEnvironment.getApplication()).getNextStartedActivity() != null) { }
    }

    @After
    public void tearDown() throws IOException {
        if (page != null && !page.get().isDestroyed()) page.pause().stop().destroy();
        server.close();
    }

    /** 手机请求一次；返回电视的判定。 */
    private TakeoverPolicy.Decision request(String id) throws IOException {
        try (Socket c = new Socket("127.0.0.1", server.getLocalPort())) {
            MessageWriter w = new MessageWriter(c.getOutputStream());
            w.writePreamble();
            w.write(Message.kv(Protocol.HELLO, new KeyValues().put("proto", Protocol.VERSION).put("name", "小明的手机")
                    .put("id", id).put(TrustProof.KEY_V, 1)));
            Session s = new Session(server.accept());
            s.readHello();
            last = s;
            TakeoverPolicy.Decision d = MirrorHub.admit(s);
            if (d.accepted()) MirrorHub.cancelAdmit(s);
            else MirrorHub.reject(s, TV, 1000000, d);
            s.close("测试", false);
            return d;
        }
    }

    private void open() {
        page = Robolectric.buildActivity(FirstVisitActivity.class).setup();
        page.windowFocusChanged(true);
        idle(0);
    }

    private static void idle(long ms) {
        ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS);
    }

    private void press(int key) {
        long t = SystemClock.uptimeMillis();
        page.get().dispatchKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, key, 0));
        page.get().dispatchKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_UP, key, 0));
    }

    private Intent launched() {
        return Shadows.shadowOf(RuntimeEnvironment.getApplication()).getNextStartedActivity();
    }

    @Test
    public void confirmAllows() throws IOException {
        assertFalse(request(ID).accepted());
        open();
        idle(FirstVisitActivity.ARM_MS + 50);
        press(KeyEvent.KEYCODE_DPAD_CENTER);
        assertFalse("同意后等它连上来，先不关", page.get().isFinishing());
        assertTrue(request(ID).accepted());
    }

    @Test
    public void backDenies() throws IOException {
        request(ID);
        open();
        idle(FirstVisitActivity.ARM_MS + 50);
        press(KeyEvent.KEYCODE_BACK);
        assertTrue(page.get().isFinishing());
        assertTrue(request(ID).denied());
    }

    private static final int OK = KeyEvent.KEYCODE_DPAD_CENTER;

    private boolean okLit() {
        return page.get().okLitForTest();
    }

    /** 还在问：没同意，也没记成拒绝。 */
    private void assertStillAsking(String why) throws IOException {
        TakeoverPolicy.Decision d = request(ID);
        assertFalse(why, d.accepted());
        assertFalse(why, d.denied());
        assertFalse(why, page.get().isFinishing());
    }

    /** 弹出来的一瞬间手正好在按遥控器：「确认」不算、置灰；「返回」随时算。 */
    @Test
    public void confirmRightAfterPageAppearsDoesNotCount() throws IOException {
        request(ID);
        open();
        assertFalse(okLit());
        idle(FirstVisitActivity.ARM_MS - 1);
        assertFalse(okLit());
        press(OK);
        assertStillAsking("差一点到时间");
        press(KeyEvent.KEYCODE_BACK);
        assertTrue(page.get().isFinishing());
        assertTrue(request(ID).denied());
    }

    /** 每 0.3 秒按一下，按多久都不算；停手 0.6 秒才亮，亮了那一下才算。 */
    @Test
    public void pressingRepeatedlyNeverCounts() throws IOException {
        request(ID);
        open();
        for (int i = 0; i < 40; i++) {
            idle(300);
            press(OK);
            assertStillAsking("第 " + (i + 1) + " 下");
            assertFalse(okLit());
        }
        idle(FirstVisitActivity.EARLY_GAP_MS - 1);
        assertFalse(okLit());
        idle(1);
        assertTrue("停手 0.6 秒后亮起来", okLit());
        press(OK);
        assertTrue(request(ID).accepted());
    }

    /** 真机上量到的那串：启动后 1.67 秒按早一下，2.92 秒那下就该算（以前要到 5.60 秒）。拿到焦点约在启动后 0.5 秒。 */
    @Test
    public void oneEarlyPressDoesNotCostTheNextOne() throws IOException {
        request(ID);
        open();
        idle(1670 - 500);
        press(OK);
        assertStillAsking("1.67 秒：早了");
        idle(FirstVisitActivity.EARLY_GAP_MS - 1);
        assertFalse(okLit());
        idle(1);
        assertTrue("离按早那一下 0.6 秒就亮", okLit());
        idle(2920 - 1670 - FirstVisitActivity.EARLY_GAP_MS);
        press(OK);
        assertTrue("2.92 秒：算", request(ID).accepted());
        idle(3730 - 2920);
        press(OK);
        assertFalse("3.73 秒：已经同意了，多按没有影响", page.get().isFinishing());
    }

    /** 没看提示、也不等，看到页面就每隔 0.9 秒按一下的人：启动后 1.0、1.9 秒早了，2.8 秒那下（原定亮起后的第一下）就算。 */
    @Test
    public void ignoringTheHintStillWorksSoon() throws IOException {
        request(ID);
        open();
        idle(1000 - 500);
        press(OK);
        assertStillAsking("1.0 秒");
        idle(900);
        press(OK);
        assertStillAsking("1.9 秒");
        idle(900);
        press(OK);
        assertTrue("2.8 秒", request(ID).accepted());
    }

    /** 早早按过一下：原定的 1.5 秒不提前也不推后。 */
    @Test
    public void earlyPressKeepsTheOriginalTime() throws IOException {
        request(ID);
        open();
        idle(200);
        press(OK);
        idle(FirstVisitActivity.ARM_MS - 200 - 1);
        assertFalse("不能提前", okLit());
        idle(1);
        assertTrue("不推后", okLit());
    }

    /** 间隔 0.6～1.5 秒一直按：原定亮起时刻以后的第一下就算；那之前提示行至少已经亮了 0.6 秒，而且「确认」已经亮起。 */
    @Test
    public void slowMashingIsAlwaysWarnedFirst() throws IOException {
        for (int gap = 600; gap <= 1500; gap += 150) {
            for (int first = 50; first < gap; first += 250) {
                String why = "间隔 " + gap + "，第一下 " + first;
                MirrorHub.resetTakeoverForTest();
                request(ID);
                open();
                int warned = 0;
                for (int t = 10, next = first; t < 4000; t += 10) {
                    idle(10);
                    if (earlyHint()) warned += 10;
                    if (t < next) continue;
                    next += gap;
                    boolean lit = okLit();
                    press(OK);
                    assertEquals(why + "，第 " + t + " 毫秒那下", t >= FirstVisitActivity.ARM_MS, lit);
                    if (!lit) {
                        assertStillAsking(why);
                        assertTrue(why, earlyHint());
                    } else {
                        assertTrue(why + "，提示只出了 " + warned, warned >= FirstVisitActivity.EARLY_GAP_MS - 10);
                        assertTrue(why, request(ID).accepted());
                        break;
                    }
                }
                page.pause().stop().destroy();
            }
        }
    }

    /** 屏保盖着（没有焦点）时时间不走；屏保退了从头算。 */
    @Test
    public void timeStandsStillUnderScreensaver() throws IOException {
        request(ID);
        page = Robolectric.buildActivity(FirstVisitActivity.class).setup();
        page.windowFocusChanged(false);
        idle(20_000);
        request(ID);
        idle(FirstVisitActivity.ARM_MS * 2);
        assertFalse(okLit());
        press(OK);
        assertStillAsking("没有焦点");
        page.windowFocusChanged(true);
        press(OK);
        assertStillAsking("唤醒后紧接着的第二下");
        idle(FirstVisitActivity.ARM_MS);
        press(OK);
        assertTrue(request(ID).accepted());
    }

    /** 已经能按了，又被盖住、或离开前台再回来：重新计时。 */
    @Test
    public void comingBackStartsOver() throws IOException {
        request(ID);
        open();
        idle(FirstVisitActivity.ARM_MS);
        assertTrue(okLit());
        page.windowFocusChanged(false);
        assertFalse(okLit());
        page.windowFocusChanged(true);
        press(OK);
        assertStillAsking("焦点刚回来");
        idle(FirstVisitActivity.ARM_MS);
        assertTrue(okLit());
        page.pause();
        page.resume();
        press(OK);
        assertStillAsking("刚回到前台");
        page.pause();
        page.resume();
        idle(FirstVisitActivity.ARM_MS);
        assertTrue("回来以后不用先按一下，到时间自己亮", okLit());
        press(OK);
        assertTrue(request(ID).accepted());
    }

    /** 画面换成另一台手机：重新计时，正要按的那一下不能落到它头上。 */
    @Test
    public void anotherPhoneStartsOver() throws IOException {
        request(ID);
        open();
        idle(FirstVisitActivity.ARM_MS);
        MirrorHub.cancelRequest(last);
        request("22222222-2222-3333-4444-555555555555");
        idle(300);
        assertFalse(okLit());
        press(OK);
        assertFalse(request("22222222-2222-3333-4444-555555555555").accepted());
        idle(FirstVisitActivity.ARM_MS);
        press(OK);
        assertTrue(request("22222222-2222-3333-4444-555555555555").accepted());
    }

    /** 换成另一台手机以后要等满 1.5 秒，不是按早了的 0.6 秒：正要给上一台按的那一下，隔 0.6 秒也不能落到新来的头上。 */
    @Test
    public void anotherPhoneWaitsTheFullTime() throws IOException {
        request(ID);
        open();
        idle(FirstVisitActivity.ARM_MS + 50);
        assertTrue(okLit());
        MirrorHub.cancelRequest(last);
        request("22222222-2222-3333-4444-555555555555");
        idle(0);
        assertFalse(okLit());
        idle(FirstVisitActivity.ARM_MS - 1);
        assertFalse("还差一点", okLit());
        idle(1);
        assertTrue("满 1.5 秒才亮", okLit());
    }

    /** 主线程卡住时，到点之前按的那一下晚到：按它按下的时刻算，不算数。 */
    @Test
    public void keyPressedBeforeButDeliveredLateDoesNotCount() throws IOException {
        request(ID);
        open();
        long early = SystemClock.uptimeMillis() + 500;
        idle(FirstVisitActivity.ARM_MS + 50);
        assertTrue(okLit());
        page.get().dispatchKeyEvent(new KeyEvent(early, early, KeyEvent.ACTION_DOWN, OK, 0));
        assertStillAsking("按得早、到得晚");
    }

    private void down(long eventTime) {
        page.get().dispatchKeyEvent(new KeyEvent(eventTime, eventTime, KeyEvent.ACTION_DOWN, OK, 0));
    }

    /** 有的电视给的按键时间不能用（0、晚于现在、早得离谱）：按收到的时刻算，不然永远按不成。 */
    @Test
    public void unusableKeyTimeFallsBackToArrival() throws IOException {
        assertAcceptedWithKeyTime("0", 0);
        assertAcceptedWithKeyTime("晚于现在", SystemClock.uptimeMillis() + 60_000);
        idle(20_000);
        // 亮起来才 50 毫秒，10 秒前是还没亮的时候
        assertAcceptedWithKeyTime("早 10 秒", SystemClock.uptimeMillis() + FirstVisitActivity.ARM_MS + 50 - 10_000);
        assertAcceptedWithKeyTime("开机头一下", 1);
    }

    private void assertAcceptedWithKeyTime(String why, long eventTime) throws IOException {
        MirrorHub.resetTakeoverForTest();
        request(ID);
        open();
        idle(FirstVisitActivity.ARM_MS + 50);
        assertTrue(okLit());
        down(eventTime);
        assertTrue(why, request(ID).accepted());
        page.pause().stop().destroy();
    }

    /** 时间不能用的按键同样要等到点，没到时间照样不算、照样往后推。 */
    @Test
    public void unusableKeyTimeStillWaitsForArming() throws IOException {
        request(ID);
        open();
        idle(FirstVisitActivity.ARM_MS - 1);
        for (long t : new long[] {0, SystemClock.uptimeMillis() + 60_000}) {
            down(t);
            assertStillAsking("时间 " + t);
            idle(FirstVisitActivity.EARLY_GAP_MS - 1);
            assertFalse(okLit());
        }
    }

    /** 早了不到 10 秒的是正常的按键晚到，仍按按下的时刻算。 */
    @Test
    public void keyLateByLessThanTenSecondsKeepsItsOwnTime() throws IOException {
        request(ID);
        open();
        long early = SystemClock.uptimeMillis() + 500;
        idle(500 + 9_999);
        assertTrue(okLit());
        down(early);
        assertStillAsking("9.999 秒前按的");
    }

    private static android.view.View find(android.view.View v, String text) {
        if (v instanceof android.widget.TextView && text.contentEquals(((android.widget.TextView) v).getText())) return v;
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                android.view.View f = find(g.getChildAt(i), text);
                if (f != null) return f;
            }
        }
        return null;
    }

    private boolean earlyHint() {
        android.view.View v = find(page.get().getWindow().getDecorView(), "稍等，等「确认」亮了再按");
        return v != null && v.isShown();
    }

    /** 没到时间就按「确认」：说一句为什么没反应；亮了、换了手机、被盖住再回来就收起。 */
    @Test
    public void pressingTooEarlySaysWhy() throws IOException {
        request(ID);
        open();
        assertFalse("没按就不说", earlyHint());
        press(OK);
        assertTrue(earlyHint());
        idle(FirstVisitActivity.ARM_MS - 100);
        press(OK);
        idle(200);
        assertTrue("接着按就一直在", earlyHint());
        idle(FirstVisitActivity.ARM_MS);
        assertTrue(okLit());
        assertFalse("亮了就收起", earlyHint());

        page.windowFocusChanged(false);
        page.windowFocusChanged(true);
        assertFalse(earlyHint());
        press(OK);
        assertTrue(earlyHint());
        MirrorHub.cancelRequest(last);
        request("22222222-2222-3333-4444-555555555555");
        idle(300);
        assertFalse("换了一台手机", earlyHint());
        idle(FirstVisitActivity.ARM_MS);
        press(OK);
        assertFalse("同意了", earlyHint());
    }

    /** 按住不放（长按重复）不算。 */
    @Test
    public void heldKeyDoesNotCount() throws IOException {
        request(ID);
        open();
        idle(FirstVisitActivity.ARM_MS + 50);
        long t = SystemClock.uptimeMillis();
        page.get().dispatchKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 3));
        assertStillAsking("一直按着");
        assertFalse(okLit());
    }

    /** 弹页前就按住不放：系统 500 ms 后开始重复，之后每 50 ms 一下。整个过程都不亮、不算；松手 0.6 秒才亮。 */
    @Test
    public void holdingFromBeforeNeverLights() throws IOException {
        request(ID);
        open();
        idle(1200);
        long down = SystemClock.uptimeMillis();
        page.get().dispatchKeyEvent(new KeyEvent(down, down, KeyEvent.ACTION_DOWN, OK, 0));
        idle(500);
        for (int i = 1; i <= 60; i++) {
            assertFalse("第 " + i + " 下重复", okLit());
            page.get().dispatchKeyEvent(new KeyEvent(down, SystemClock.uptimeMillis(), KeyEvent.ACTION_DOWN, OK, i));
            idle(50);
        }
        assertStillAsking("按住");
        idle(FirstVisitActivity.EARLY_GAP_MS - 51);
        assertFalse(okLit());
        idle(1);
        assertTrue(okLit());
        assertEquals("按住不放只记一行", 1, keyLogs().size());
    }

    /** 没有焦点时按早了，不能因此开始走时间；拿到焦点后照样从头等 1.5 秒。 */
    @Test
    public void earlyPressWithoutFocusDoesNotStartTheClock() throws IOException {
        request(ID);
        open();
        page.windowFocusChanged(false);
        press(OK);
        idle(5000);
        assertFalse(okLit());
        page.windowFocusChanged(true);
        press(OK);
        idle(FirstVisitActivity.ARM_MS - 1);
        assertFalse(okLit());
        idle(1);
        assertTrue(okLit());
    }

    private boolean wrongKeyHint() {
        android.view.View v = find(page.get().getWindow().getDecorView(), "这里只能按「确认」或「返回」");
        return v != null && v.isShown();
    }

    /** 方向键、菜单键：说清该按哪个键，不影响计时。 */
    @Test
    public void uselessKeySaysWhichKeysWork() throws IOException {
        for (int key : new int[] {KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO}) {
            MirrorHub.resetTakeoverForTest();
            request(ID);
            open();
            idle(FirstVisitActivity.ARM_MS - 100);
            assertFalse(wrongKeyHint());
            press(key);
            assertTrue(wrongKeyHint());
            idle(100);
            assertTrue("不推迟", okLit());
            assertTrue("亮了也还留着", wrongKeyHint());
            press(key);
            assertTrue(okLit());
            assertStillAsking("按键 " + key);
            page.windowFocusChanged(false);
            assertFalse(wrongKeyHint());
            page.windowFocusChanged(true);
            press(OK);
            press(key);
            assertTrue("按早了的那句先留着", earlyHint());
            assertFalse(wrongKeyHint());
            idle(FirstVisitActivity.ARM_MS);
            press(key);
            press(OK);
            assertFalse("同意了", wrongKeyHint());
            assertTrue(request(ID).accepted());
            page.pause().stop().destroy();
        }
    }

    private static java.util.List<String> logs(String start) {
        java.util.List<String> l = new java.util.ArrayList<>();
        for (org.robolectric.shadows.ShadowLog.LogItem i : org.robolectric.shadows.ShadowLog.getLogsForTag("FirstVisit")) {
            // 测试的时钟偶尔自己多走 1 毫秒
            if (i.msg.startsWith(start)) l.add(i.msg.replaceAll("65\\d ms", "650 ms"));
        }
        return l;
    }

    private static java.util.List<String> keyLogs() {
        return logs("按键 ");
    }

    /** 下次再有人说「按了没反应」，日志里要查得到按了什么、算不算、差多少。 */
    @Test
    public void logsLightingAndEveryKey() throws IOException {
        request(ID);
        open();
        idle(1170);
        press(OK);
        press(KeyEvent.KEYCODE_DPAD_UP);
        press(KeyEvent.KEYCODE_VOLUME_UP);
        idle(1250);
        press(OK);
        press(OK);
        press(KeyEvent.KEYCODE_BACK);
        assertEquals(java.util.Collections.singletonList("「确认」亮起，计时开始后 1770 ms"), logs("「确认」亮起"));
        assertEquals(java.util.Arrays.asList(
                "按键 " + KeyEvent.keyCodeToString(KeyEvent.KEYCODE_DPAD_CENTER) + "：不算（按早了），离亮起 -330 ms",
                "按键 " + KeyEvent.keyCodeToString(KeyEvent.KEYCODE_DPAD_UP) + "：不算（这一页用不到），离亮起 -600 ms",
                "按键 " + KeyEvent.keyCodeToString(KeyEvent.KEYCODE_VOLUME_UP) + "：交给系统，离亮起 -600 ms",
                "按键 " + KeyEvent.keyCodeToString(KeyEvent.KEYCODE_DPAD_CENTER) + "：算，同意了，离亮起 650 ms",
                "按键 " + KeyEvent.keyCodeToString(KeyEvent.KEYCODE_DPAD_CENTER) + "：不算（已经同意了），离亮起 650 ms",
                "按键 " + KeyEvent.keyCodeToString(KeyEvent.KEYCODE_BACK) + "：关掉页面，离亮起 650 ms"), keyLogs());
        MirrorHub.resetTakeoverForTest();
        request(ID);
        open();
        press(KeyEvent.KEYCODE_BACK);
        assertEquals("按键 " + KeyEvent.keyCodeToString(KeyEvent.KEYCODE_BACK) + "：算，不允许，离亮起 -1500 ms", keyLogs().get(6));
        for (org.robolectric.shadows.ShadowLog.LogItem i : org.robolectric.shadows.ShadowLog.getLogsForTag("FirstVisit")) {
            assertFalse(i.msg, i.msg.contains("小明") || i.msg.contains(ID));
        }
    }

    /** 主页键：离开确认页当作不允许。 */
    @Test
    public void leavingThePageDenies() throws IOException {
        request(ID);
        open();
        page.pause().stop();
        assertTrue(request(ID).denied());
        assertTrue(page.get().isFinishing());
    }

    /** 手机不等了：页面自己关，不记成拒绝。 */
    @Test
    public void closesWhenPhoneGivesUp() throws IOException {
        request(ID);
        open();
        MirrorHub.cancelRequest(last);
        idle(300);
        assertFalse("留一小会儿", page.get().isFinishing());
        idle(FirstVisitActivity.GONE_GRACE_MS + 300);
        assertTrue(page.get().isFinishing());
        page.pause().stop();
        assertFalse(request(ID).denied());
    }

    /** 同意了，手机却没再来。 */
    @Test
    public void closesWhenAllowedPhoneNeverComes() throws IOException {
        request(ID);
        open();
        idle(FirstVisitActivity.ARM_MS + 50);
        press(KeyEvent.KEYCODE_DPAD_CENTER);
        idle(FirstVisitActivity.ALLOWED_WAIT_MS + 500);
        assertTrue(page.get().isFinishing());
    }

    @Test
    public void volumeKeyIsLeftToTheSystem() throws IOException {
        request(ID);
        open();
        assertFalse(page.get().onKeyDown(KeyEvent.KEYCODE_VOLUME_UP,
                new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP)));
    }

    @Test
    public void serviceOpensPageOnlyForFirstVisit() throws IOException {
        FirstVisitActivity.showIfNeeded(RuntimeEnvironment.getApplication());
        assertNull("没人来", launched());
        request(ID);
        Object oldPlayer = new Object();
        Object newPlayer = new Object();
        MirrorHub.onPlayerStarted(oldPlayer);
        MirrorHub.onPlayerStarted(newPlayer);
        MirrorHub.onPlayerStopped(oldPlayer); // 背靠背两个会话：旧页的 onStop 晚到，新页还在
        FirstVisitActivity.showIfNeeded(RuntimeEnvironment.getApplication());
        assertNull("播放页（结束卡）还在，等它走完", launched());
        MirrorHub.onPlayerStopped(newPlayer);
        FirstVisitActivity.showIfNeeded(RuntimeEnvironment.getApplication());
        Intent i = launched();
        assertNotNull(i);
        assertEquals(FirstVisitActivity.class.getName(), i.getComponent().getClassName());
        assertTrue((i.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK) != 0);
        assertNull("内容不经 Intent 传", i.getExtras());
        FirstVisitActivity.showIfNeeded(RuntimeEnvironment.getApplication());
        assertNull("刚拉过，不连着拉", launched());
    }
}
