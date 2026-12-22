package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import android.app.ActivityManager;
import android.content.Context;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.MessageWriter;
import com.jinyule.mirror.proto.Protocol;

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
import org.robolectric.util.ReflectionHelpers;

import java.io.IOException;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 投屏中又打开一次镜投：等待页清掉旧播放页、马上开了新的，旧页的 onStop 要晚 2 秒多才到（两台电视真机 5 次全中）。
 * 这时投屏在新页上放着，旧页只能收自己的尾巴；没有别的播放页时，离开照旧断开。真的会话走回环，4.4 / 5.0 各一遍。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21}, qualifiers = "w1920dp-h1080dp-land-mdpi")
public class PlayerStaleStopTest {
    private static final TvIdentity TV = new TvIdentity("电视", "1920x1080", "avc", "tv-test-1");

    private final TrustStore remembered = new TrustStore(new TextStorage.Memory(), "tv-test-1");
    private final List<Socket> clients = new ArrayList<Socket>();
    private final List<Session> sessions = new ArrayList<Session>();
    private final List<ActivityController<PlayerActivity>> pages = new ArrayList<ActivityController<PlayerActivity>>();
    private ServerSocket server;
    private Session casting;
    /** 投屏结束的通知已经送到界面了。 */
    private boolean endTold;
    private final MirrorHub.Listener endWatcher = (MirrorHub.Listener) Proxy.newProxyInstance(
            MirrorHub.Listener.class.getClassLoader(), new Class<?>[] {MirrorHub.Listener.class}, new InvocationHandler() {
                @Override
                public Object invoke(Object proxy, Method m, Object[] args) {
                    if (m.getName().equals("equals")) return proxy == args[0];
                    if (m.getName().equals("hashCode")) return System.identityHashCode(proxy);
                    if (m.getName().equals("onSessionEnded") && args[0] == casting) endTold = true;
                    return null;
                }
            });

    @Before
    public void setUp() throws IOException {
        server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        MirrorHub.resetTakeoverForTest();
        MirrorHub.useTrustStore(remembered);
        casting = request("A", "手机甲");
        assertNotNull(casting);
        assertSame(casting, MirrorHub.current());
        MirrorHub.addListener(endWatcher);
        // 另一台手机在等电视上按确认：旧页要是走了离开那条路，它会被记成拒绝
        assertNull(request("B", "手机乙"));
        assertTrue(MirrorHub.takeoverPromptVisible());
    }

    @After
    public void tearDown() throws Exception {
        for (Session s : sessions) s.close("测试结束", false);
        for (Session s : sessions) s.awaitStopped(3000);
        // 也等到通知，免得晚到的那次落进下一条测试
        if (casting != null) awaitEndTold();
        MirrorHub.removeListener(endWatcher);
        for (ActivityController<PlayerActivity> p : pages) {
            MirrorHub.removeListener(p.get());
            if (!p.get().isDestroyed()) p.destroy();
        }
        for (Socket c : clients) c.close();
        server.close();
        MirrorHub.resetTakeoverForTest();
    }

    /** 一台记住的手机来投；电视没接受时返回 null。 */
    private Session request(String id, String name) throws IOException {
        remembered.remember(id, name, "", 0);
        Socket c = new Socket("127.0.0.1", server.getLocalPort());
        clients.add(c);
        MessageWriter w = new MessageWriter(c.getOutputStream());
        w.writePreamble();
        w.write(Message.kv(Protocol.HELLO, new KeyValues().put("proto", Protocol.VERSION).put("name", name).put("id", id)));
        Session s = new Session(server.accept());
        sessions.add(s);
        s.readHello();
        TakeoverPolicy.Decision d = MirrorHub.admit(s);
        if (!d.accepted()) {
            MirrorHub.reject(s, TV, 1000000, d);
            return null;
        }
        s.acceptHello(TV, 1000000);
        MirrorHub.activate(s);
        return s;
    }

    private ActivityController<PlayerActivity> open() {
        ActivityController<PlayerActivity> p = Robolectric.buildActivity(PlayerActivity.class).setup();
        pages.add(p);
        return p;
    }

    private static void idle(long ms) {
        ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS);
    }

    /**
     * 投屏断开以后，等界面收到结束的通知。不能只等 {@link Session#awaitStopped}：那是管线停完了，通知在那之后才从后台线程发出来，
     * 赶在中间断言会偶发失败，「没有拉起等待页」这类还会白白通过。
     */
    private void awaitEndTold() throws InterruptedException {
        assertTrue(casting.isClosed());
        long end = System.currentTimeMillis() + 5000;
        idle(0);
        while (!endTold && System.currentTimeMillis() < end) {
            Thread.sleep(5);
            idle(0);
        }
        assertTrue("界面收到投屏结束的通知", endTold);
    }

    private static void screenSaver(boolean on) {
        ActivityManager am = (ActivityManager) RuntimeEnvironment.getApplication().getSystemService(Context.ACTIVITY_SERVICE);
        ActivityManager.RunningAppProcessInfo p = new ActivityManager.RunningAppProcessInfo(
                ScreenSaverCheck.COOCAA_SCREENSAVER, 4321, new String[] {ScreenSaverCheck.COOCAA_SCREENSAVER});
        p.importance = ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND;
        Shadows.shadowOf(am).setProcesses(on ? Collections.singletonList(p)
                : Collections.<ActivityManager.RunningAppProcessInfo>emptyList());
    }

    private static List<?> listeners() {
        return ReflectionHelpers.getStaticField(MirrorHub.class, "listeners");
    }

    /** 投屏没断、等着的手机没被拒，通知还送得到新页、送不到旧页；旧页关了。 */
    private void assertOnlyOldPageGone(ActivityController<PlayerActivity> old, ActivityController<PlayerActivity> now) {
        assertFalse("投屏没断", casting.isClosed());
        assertSame(casting, MirrorHub.current());
        assertTrue("等着的手机没被记成拒绝", MirrorHub.takeoverPromptVisible());
        assertTrue("旧页关掉", old.get().isFinishing());
        assertFalse("新页留着", now.get().isFinishing());
        assertFalse("旧页不再收通知", listeners().contains(old.get()));
        assertTrue("新页照样收通知", listeners().contains(now.get()));
        assertTrue(MirrorHub.playerVisible());
    }

    /** 新页离开还是照旧断开：旧页那次没有把「离开就断开」弄丢。 */
    private void assertLeavingStillEnds(ActivityController<PlayerActivity> now) {
        now.pause().stop();
        assertTrue("真的离开了：断开", casting.isClosed());
        assertFalse(MirrorHub.takeoverPromptVisible());
        assertTrue(now.get().isFinishing());
        assertFalse(MirrorHub.playerVisible());
    }

    @Test(timeout = 60000)
    public void lateStopOfOldPageKeepsCasting() {
        ActivityController<PlayerActivity> old = open();
        old.pause();
        ActivityController<PlayerActivity> now = open();
        idle(2500);
        old.stop();
        assertOnlyOldPageGone(old, now);
        old.destroy();
        idle(LeavePolicy.WATCH_INTERVAL_MS * 2);
        assertOnlyOldPageGone(old, now);
        assertLeavingStillEnds(now);
    }

    /** 旧页停下时屏保进程正好在前台：也不留下一个会断投屏的定时检查。 */
    @Test(timeout = 60000)
    public void lateStopUnderScreenSaverLeavesNoWatcher() {
        ActivityController<PlayerActivity> old = open();
        old.pause();
        ActivityController<PlayerActivity> now = open();
        screenSaver(true);
        old.stop();
        assertOnlyOldPageGone(old, now);
        screenSaver(false);
        idle(LeavePolicy.WATCH_INTERVAL_MS * 2);
        assertOnlyOldPageGone(old, now);
        assertLeavingStillEnds(now);
    }

    /** 屏保先盖住旧页（开始定时检查），之后才开了新页：检查到点时投屏在新页上，不能断。 */
    @Test(timeout = 60000)
    public void watcherOfOldPageKeepsCastingOnNewPage() {
        ActivityController<PlayerActivity> old = open();
        screenSaver(true);
        old.pause().stop();
        assertFalse("屏保盖着不断开", casting.isClosed());
        ActivityController<PlayerActivity> now = open();
        screenSaver(false);
        idle(LeavePolicy.WATCH_INTERVAL_MS + 100);
        assertOnlyOldPageGone(old, now);
        assertLeavingStillEnds(now);
    }

    /** 旧页停在结束卡上、新页已经在放下一次投屏：旧页收掉自己的卡，不把等着的手机记成拒绝，也不去拉等待页。 */
    @Test(timeout = 60000)
    public void lateStopOnEndCardOnlyClosesItself() {
        ActivityController<PlayerActivity> old = open();
        PlayerModel model = ReflectionHelpers.getField(old.get(), "model");
        old.pause();
        ActivityController<PlayerActivity> now = open();
        model.onSessionEnded(EndReason.fromCode("peer_user"), "手机甲", Protocol.nowUs() / 1000L);
        assertTrue(model.endCard());
        old.stop();
        assertFalse(model.endCard());
        assertOnlyOldPageGone(old, now);
        idle(5000);
        assertNull("没有拉起等待页", Shadows.shadowOf(old.get()).getNextStartedActivity());
        assertOnlyOldPageGone(old, now);
        assertLeavingStillEnds(now);
    }

    // ---------------- 新页先停、旧页的 onStop 还没到（最后一轮窄复检 minor 1） ----------------

    /** 结束卡按真实时钟算 2 秒，拨主线程的时间没用。 */
    private static void pastEndCard() throws InterruptedException {
        idle(0);
        Thread.sleep(PlayerModel.END_CARD_MS + 100);
        idle(500);
    }

    private static void assertNoWaitingPage(ActivityController<PlayerActivity> p) {
        assertNull("没有拉起等待页", Shadows.shadowOf(p.get()).getNextStartedActivity());
    }

    /** 再打开镜投后两三秒里就按了主页键：当场断开，不等旧页停下；旧页也不能过一会儿把等待页拉到桌面上来。 */
    @Test(timeout = 60000)
    public void leavingBeforeOldPageStopsEndsAtOnce() throws Exception {
        ActivityController<PlayerActivity> old = open();
        old.pause();
        ActivityController<PlayerActivity> now = open();
        idle(800);
        now.pause().stop();
        assertTrue("当场断开", casting.isClosed());
        assertFalse("等着的手机当场记成拒绝", MirrorHub.takeoverPromptVisible());
        assertTrue(now.get().isFinishing());
        awaitEndTold();
        pastEndCard();
        assertNoWaitingPage(old);
        assertNoWaitingPage(now);
        assertTrue("旧页自己关掉", old.get().isFinishing());
        old.stop();
        idle(5000);
        assertNoWaitingPage(old);
        assertFalse(MirrorHub.playerVisible());
    }

    /** 同上，但盖上来的是屏保：由新页定时检查，屏保走了没回来就断开，不因为旧页还没停下就当成被换下来的。 */
    @Test(timeout = 60000)
    public void saverBeforeOldPageStopsIsWatchedByTheNewPage() {
        ActivityController<PlayerActivity> old = open();
        old.pause();
        ActivityController<PlayerActivity> now = open();
        screenSaver(true);
        now.pause().stop();
        assertFalse("屏保盖着不断开", casting.isClosed());
        assertFalse("新页留着", now.get().isFinishing());
        idle(LeavePolicy.WATCH_INTERVAL_MS + 100);
        assertFalse(casting.isClosed());
        assertFalse("定时检查也不把旧页当成新的", now.get().isFinishing());
        assertTrue(MirrorHub.takeoverPromptVisible());
        screenSaver(false);
        idle(LeavePolicy.WATCH_INTERVAL_MS);
        assertTrue("屏保走了、播放页没回来：断开", casting.isClosed());
        assertFalse(MirrorHub.takeoverPromptVisible());
    }

    /** 两页并存时手机停止投屏：结束卡和回等待页只归新页，旧页只关自己。 */
    @Test(timeout = 60000)
    public void onlyNewestPageGoesBackToWaiting() throws Exception {
        ActivityController<PlayerActivity> old = open();
        old.pause();
        ActivityController<PlayerActivity> now = open();
        MirrorHub.denyTakeover();
        casting.close(Protocol.BYE_USER, false);
        awaitEndTold();
        pastEndCard();
        assertTrue(old.get().isFinishing());
        assertTrue(now.get().isFinishing());
        // 单测里两页的启动记在同一个队列里：一共只拉起一次
        assertEquals(MainActivity.class.getName(),
                Shadows.shadowOf(now.get()).getNextStartedActivity().getComponent().getClassName());
        assertNoWaitingPage(now);
    }

    /** 同一页被屏保盖上又回来（再排一次号）以后，照样换画面控件、照样出结束卡并回等待页。 */
    @Test(timeout = 60000)
    public void samePageComingBackIsStillTheLastOne() throws Exception {
        ActivityController<PlayerActivity> p = open();
        screenSaver(true);
        p.pause().stop();
        assertFalse(casting.isClosed());
        screenSaver(false);
        p.start().resume();
        Object v = videoView(p);
        MirrorHub.recreateSurface(casting);
        idle(0);
        assertNotSame("回来以后照样换画面控件", v, videoView(p));
        MirrorHub.denyTakeover();
        casting.close(Protocol.BYE_USER, false);
        awaitEndTold();
        PlayerModel model = ReflectionHelpers.getField(p.get(), "model");
        assertTrue("回来以后照样出结束卡", model.endCard());
        pastEndCard();
        assertTrue(p.get().isFinishing());
        assertEquals(MainActivity.class.getName(),
                Shadows.shadowOf(p.get()).getNextStartedActivity().getComponent().getClassName());
    }

    /** 新页先被屏保盖住，旧页的 onStop 才到（屏保还在）：都不断；屏保走了新页回来，投屏继续，旧页关掉。 */
    @Test(timeout = 60000)
    public void oldPageStoppingUnderTheSaverDoesNotEnd() {
        ActivityController<PlayerActivity> old = open();
        old.pause();
        ActivityController<PlayerActivity> now = open();
        screenSaver(true);
        now.pause().stop();
        old.stop();
        assertFalse("旧页晚到的 onStop 不断开", casting.isClosed());
        idle(LeavePolicy.WATCH_INTERVAL_MS + 100);
        assertFalse(casting.isClosed());
        screenSaver(false);
        now.start().resume();
        idle(LeavePolicy.WATCH_INTERVAL_MS * 2);
        assertFalse("新页回来了，旧页的定时检查不能断开", casting.isClosed());
        assertFalse(now.get().isFinishing());
        assertTrue("旧页关掉", old.get().isFinishing());
        assertTrue(MirrorHub.takeoverPromptVisible());
        assertLeavingStillEnds(now);
    }

    /** 连开三页：换画面控件的只有最新页，两张旧页先后停下都不断开。 */
    @Test(timeout = 60000)
    public void threePagesOnlyTheNewestCounts() {
        ActivityController<PlayerActivity> p1 = open();
        p1.pause();
        ActivityController<PlayerActivity> p2 = open();
        p2.pause();
        ActivityController<PlayerActivity> p3 = open();
        Object v1 = videoView(p1);
        Object v2 = videoView(p2);
        Object v3 = videoView(p3);
        MirrorHub.recreateSurface(casting);
        idle(0);
        assertSame(v1, videoView(p1));
        assertSame(v2, videoView(p2));
        assertNotSame(v3, videoView(p3));
        p2.stop();
        assertOnlyOldPageGone(p2, p3);
        p1.stop();
        assertOnlyOldPageGone(p1, p3);
        assertLeavingStillEnds(p3);
    }

    private static Object videoView(ActivityController<PlayerActivity> p) {
        return ReflectionHelpers.getField(p.get(), "surfaceView");
    }

    /** 两页并存时视频退回兼容播放：换画面控件的是新页，旧页不能把这件事拿走（新页会黑屏）。 */
    @Test(timeout = 60000)
    public void onlyNewestPageRecreatesSurface() {
        ActivityController<PlayerActivity> old = open();
        old.pause();
        ActivityController<PlayerActivity> now = open();
        Object oldView = videoView(old);
        Object nowView = videoView(now);
        MirrorHub.recreateSurface(casting);
        idle(0);
        assertNotSame("新页换了", nowView, videoView(now));
        assertSame("旧页不动", oldView, videoView(old));
        assertFalse("已经办过，不再留着", MirrorHub.takeRecreatePending());
        // 旧页走了以后，新页照样收得到
        old.stop().destroy();
        nowView = videoView(now);
        MirrorHub.recreateSurface(casting);
        idle(0);
        assertNotSame(nowView, videoView(now));
    }

    // ---------------- 只有一个播放页：和原来一样 ----------------

    @Test(timeout = 60000)
    public void onlyPageRecreatesSurface() {
        ActivityController<PlayerActivity> p = open();
        Object v = videoView(p);
        MirrorHub.recreateSurface(casting);
        idle(0);
        assertNotSame("开着时当场换", v, videoView(p));
        // 屏保盖着时退回：回到前台再换
        screenSaver(true);
        p.pause().stop();
        v = videoView(p);
        MirrorHub.recreateSurface(casting);
        idle(0);
        assertSame(v, videoView(p));
        screenSaver(false);
        p.start().resume();
        assertNotSame("回来补做", v, videoView(p));
        assertFalse(casting.isClosed());
    }

    @Test(timeout = 60000)
    public void leavingTheOnlyPageEndsCasting() {
        assertLeavingStillEnds(open());
    }

    @Test(timeout = 60000)
    public void onlyPageUnderScreenSaverWaitsThenEnds() {
        ActivityController<PlayerActivity> p = open();
        screenSaver(true);
        p.pause().stop();
        idle(LeavePolicy.WATCH_INTERVAL_MS * 3);
        assertFalse("屏保还在，不断开", casting.isClosed());
        screenSaver(false);
        idle(LeavePolicy.WATCH_INTERVAL_MS + 100);
        assertTrue("屏保走了、播放页没回来：断开", casting.isClosed());
        assertTrue(p.get().isFinishing());
    }

    /** 结束卡期间离开唯一的播放页：照旧直接关，等着的手机记为拒绝。 */
    @Test(timeout = 60000)
    public void onlyPageOnEndCardClosesAndDenies() {
        ActivityController<PlayerActivity> p = open();
        PlayerModel model = ReflectionHelpers.getField(p.get(), "model");
        model.onSessionEnded(EndReason.fromCode("peer_user"), "手机甲", Protocol.nowUs() / 1000L);
        p.pause().stop();
        assertTrue(p.get().isFinishing());
        assertFalse("等着的手机记为拒绝", MirrorHub.takeoverPromptVisible());
        assertNull(Shadows.shadowOf(p.get()).getNextStartedActivity());
    }
}
