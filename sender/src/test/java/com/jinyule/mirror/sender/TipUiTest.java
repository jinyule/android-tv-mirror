package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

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
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowLooper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.util.concurrent.TimeUnit;

/**
 * 投屏提醒的通知、通知按钮和投屏页卡片（BEHAVIOR-SPEC 第 53 节）。会话和连接是真的，电视是本机假的。
 * 渲染图只在设了环境变量 {@code TIP_SHOTS_DIR} 时写出来（Robolectric 排版，不是真机截图）。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, qualifiers = "w384dp-h832dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TipUiTest {
    private TipSessionTest.Rig rig;
    private Context context;
    private NotificationManager nm;

    @Before
    public void setUp() throws Exception {
        context = RuntimeEnvironment.getApplication();
        nm = context.getSystemService(NotificationManager.class);
        rig = new TipSessionTest.Rig();
        setSession(rig.session);
    }

    @After
    public void tearDown() throws Exception {
        setSession(null);
        rig.close();
        RuntimeEnvironment.setFontScale(1f);
    }

    private static void setSession(MirrorSession s) throws Exception {
        Field f = MirrorService.class.getDeclaredField("session");
        f.setAccessible(true);
        f.set(null, s);
    }

    private Notification posted() {
        return Shadows.shadowOf(nm).getNotification(TipNotifier.ID);
    }

    private static String title(Notification n) {
        return String.valueOf(n.extras.getCharSequence(Notification.EXTRA_TITLE));
    }

    private static CastTips.Show show(CastTips.Kind k, boolean popup) {
        return new CastTips.Show(k, popup);
    }

    // ---------------- 通知 ----------------

    @Test
    public void slowNotificationHasTwoButtonsAndShowsOnLockScreen() {
        TipNotifier t = new TipNotifier(context);
        t.sync(show(CastTips.Kind.SLOW_720, true));
        Notification n = posted();
        assertEquals(CopyTips.SLOW_TITLE, title(n));
        assertEquals(2, n.actions.length);
        assertEquals("改用 720p", String.valueOf(n.actions[0].title));
        assertEquals("不用", String.valueOf(n.actions[1].title));
        Intent use = Shadows.shadowOf(n.actions[0].actionIntent).getSavedIntent();
        Intent no = Shadows.shadowOf(n.actions[1].actionIntent).getSavedIntent();
        assertTrue("按钮直接交给服务，不用先打开 App", Shadows.shadowOf(n.actions[0].actionIntent).isServiceIntent());
        assertEquals(MirrorService.ACTION_TIP_USE, use.getAction());
        assertEquals(MirrorService.ACTION_TIP_NO, no.getAction());
        assertEquals(Notification.VISIBILITY_PUBLIC, n.visibility);
        assertEquals(NotificationManager.IMPORTANCE_HIGH, nm.getNotificationChannel(TipNotifier.CHANNEL_ID).getImportance());
        assertNull("不响", nm.getNotificationChannel(TipNotifier.CHANNEL_ID).getSound());
    }

    @Test
    public void lowLatencyNotificationOffersQuality() {
        new TipNotifier(context).sync(show(CastTips.Kind.SLOW_QUALITY, true));
        Notification n = posted();
        assertEquals("网络有点慢", title(n));
        assertEquals("声音和画面可能会断。看视频的话，改用「观影」会稳一些，只是画面会比手上的操作慢一点。",
                String.valueOf(n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)));
        assertEquals("改用观影", String.valueOf(n.actions[0].title));
        assertEquals("不用", String.valueOf(n.actions[1].title));
        // 换成另一条以后，两条的按钮各说各的，不会串
        new TipNotifier(context).sync(show(CastTips.Kind.SLOW_720, true));
        Notification other = posted();
        for (int i = 0; i < 2; i++) {
            assertEquals("SLOW_QUALITY", tipOf(n, i));
            assertEquals("SLOW_720", tipOf(other, i));
        }
    }

    private static String tipOf(Notification n, int button) {
        return Shadows.shadowOf(n.actions[button].actionIntent).getSavedIntent().getStringExtra(MirrorService.EXTRA_TIP);
    }

    @Test
    public void notificationFollowsTheCard() {
        TipNotifier t = new TipNotifier(context);
        t.sync(show(CastTips.Kind.BLACK, true));
        assertEquals(CopyTips.BLACK_TITLE, title(posted()));
        assertNull(posted().actions);
        t.sync(CastTips.NOTHING);
        assertNull("画面恢复了就撤", posted());
        t.sync(show(CastTips.Kind.SLOW_720, false));
        assertNull("只要卡片的时候不发通知", posted());
    }

    /** 会话说变了，服务就要把通知发出去、撤掉：用户看不看得到通知全靠这一步。 */
    @Test
    public void serviceFollowsTheSession() throws Exception {
        waitForSlow();
        MirrorService service = Robolectric.buildService(MirrorService.class).create().get();
        assertNull(posted());
        service.onStateChanged(rig.session);
        ShadowLooper.idleMainLooper();
        assertEquals(CopyTips.SLOW_TITLE, title(posted()));
        rig.session.answerSlowTip(CastTips.Kind.SLOW_720, false);
        TipSessionTest.await("撤掉", () -> rig.session.tip().kind == CastTips.Kind.NONE);
        service.onStateChanged(rig.session);
        ShadowLooper.idleMainLooper();
        assertNull(posted());
    }

    // ---------------- 通知按钮 ----------------

    /** 换成一场跟手的投屏，等到劝观影。 */
    private void waitForSlowInLowLatency() throws Exception {
        rig.close();
        rig = new TipSessionTest.Rig(1080, Protocol.MODE_LOW_LATENCY);
        setSession(rig.session);
        rig.start();
        rig.stuck = true;
        TipSessionTest.await("劝观影", () -> rig.session.tip().kind == CastTips.Kind.SLOW_QUALITY);
    }

    private void waitForSlow() throws Exception {
        rig.start();
        rig.stuck = true;
        TipSessionTest.await("网络慢", () -> rig.session.tip().kind == CastTips.Kind.SLOW_720);
    }

    private ServiceController<MirrorService> press(String action, CastTips.Kind kind) {
        return Robolectric.buildService(MirrorService.class, new Intent(context, MirrorService.class).setAction(action)
                .putExtra(MirrorService.EXTRA_TIP, kind.name()))
                .create().startCommand(0, 1);
    }

    /** 没有任何界面打开，只点通知按钮。 */
    @Test
    public void notificationButtonSwitchesTo720WithoutTheApp() throws Exception {
        waitForSlow();
        press(MirrorService.ACTION_TIP_USE, CastTips.Kind.SLOW_720);
        assertEquals(CopyTips.DONE_720_TITLE, title(posted()));
        assertTrue("几秒后自己消失", posted().getTimeoutAfter() > 0);
        TipSessionTest.await("换成 720p", () -> rig.session.resolution() == 720);
        assertEquals("没有断开重连", 1, rig.accepted.get());
        assertEquals("不改保存的设置", 1080, DeviceHistory.loadResolution(context));
        assertEquals("画面设置里显示这一次实际用的", 720, TipsUi.resolution(context, rig.session));
        assertEquals(1080, TipsUi.resolution(context, null));
    }

    /** 只点通知按钮就换成观影，保存的模式不变。 */
    @Test
    public void notificationButtonSwitchesToQuality() throws Exception {
        waitForSlowInLowLatency();
        press(MirrorService.ACTION_TIP_USE, CastTips.Kind.SLOW_QUALITY);
        assertEquals("已改用「观影」", title(posted()));
        assertTrue(posted().getTimeoutAfter() > 0);
        TipSessionTest.await("换成观影", () -> Protocol.MODE_QUALITY.equals(rig.session.mode()));
        assertEquals("没有断开重连", 1, rig.accepted.get());
        assertNull("不改保存的模式", rig.env.savedMode);
        assertEquals(1080, rig.session.resolution());
    }

    /** 旧的那条通知上的按钮点晚了：会话已经在问另一条，不动。 */
    @Test
    public void buttonOfTheOtherTipDoesNothing() throws Exception {
        waitForSlow();
        press(MirrorService.ACTION_TIP_USE, CastTips.Kind.SLOW_QUALITY);
        assertNull(posted());
        Thread.sleep(300);
        assertEquals(CastTips.Kind.SLOW_720, rig.session.tip().kind);
        assertEquals(1080, rig.session.resolution());
    }

    @Test
    public void notificationButtonNo() throws Exception {
        waitForSlow();
        press(MirrorService.ACTION_TIP_NO, CastTips.Kind.SLOW_720);
        assertNull(posted());
        TipSessionTest.await("撤掉", () -> rig.session.tip().kind == CastTips.Kind.NONE);
        assertEquals(1080, rig.session.resolution());
    }

    /** 投屏已经结束，通知还没来得及撤就被点了。 */
    @Test
    public void lateButtonAfterCastingEnded() throws Exception {
        setSession(null);
        ServiceController<MirrorService> c = press(MirrorService.ACTION_TIP_USE, CastTips.Kind.SLOW_720);
        assertNull(posted());
        assertTrue(Shadows.shadowOf(c.get()).isStoppedBySelf());
    }

    // ---------------- 投屏页 ----------------

    private static TextView find(View v, String text) {
        if (v.getVisibility() != View.VISIBLE) return null;
        if (v instanceof TextView && text.contentEquals(((TextView) v).getText())) return (TextView) v;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                TextView t = find(g.getChildAt(i), text);
                if (t != null) return t;
            }
        }
        return null;
    }

    private ActivityController<MainActivity> open() {
        ActivityController<MainActivity> c = Robolectric.buildActivity(MainActivity.class, new Intent()).setup();
        ShadowLooper.idleMainLooper(1200, TimeUnit.MILLISECONDS);
        return c;
    }

    private static View clickable(View v) {
        while (!v.hasOnClickListeners()) v = (View) v.getParent();
        return v;
    }

    @Test
    public void slowCardOnCastingPage() throws Exception {
        waitForSlow();
        ActivityController<MainActivity> c = open();
        View root = c.get().getWindow().getDecorView();
        assertNotNull(find(root, CopyTips.SLOW_TITLE));
        assertNull(find(root, CopyTips.BLACK_TITLE));
        clickable(find(root, CopyTips.SLOW_720_USE)).performClick();
        TipSessionTest.await("换成 720p", () -> rig.session.resolution() == 720);
        ShadowLooper.idleMainLooper(1200, TimeUnit.MILLISECONDS);
        assertNull(find(root, CopyTips.SLOW_TITLE));
        assertNotNull("说一句可以换回来", find(root, CopyTips.SNACK_DONE_720));
        assertEquals(1, rig.accepted.get());
        c.pause().stop().destroy();
    }

    @Test
    public void slowCardInLowLatencySwitchesToQuality() throws Exception {
        waitForSlowInLowLatency();
        ActivityController<MainActivity> c = open();
        View root = c.get().getWindow().getDecorView();
        assertNotNull(find(root, CopyTips.SLOW_TITLE));
        assertNotNull(find(root, CopyTips.SLOW_QUALITY_BODY));
        assertNull(find(root, CopyTips.SLOW_720_USE));
        clickable(find(root, CopyTips.SLOW_QUALITY_USE)).performClick();
        TipSessionTest.await("换成观影", () -> Protocol.MODE_QUALITY.equals(rig.session.mode()));
        ShadowLooper.idleMainLooper(1200, TimeUnit.MILLISECONDS);
        assertNull(find(root, CopyTips.SLOW_TITLE));
        assertNotNull(find(root, "已改用「观影」，可以在「模式」里换回来"));
        assertEquals(1, rig.accepted.get());
        c.pause().stop().destroy();
    }

    /** 遥控器先换了模式：卡片自己变成劝 720p 的那张，不留没用的建议。 */
    @Test
    public void cardChangesWhenRemoteSwitchesMode() throws Exception {
        waitForSlowInLowLatency();
        ActivityController<MainActivity> c = open();
        View root = c.get().getWindow().getDecorView();
        assertNotNull(find(root, CopyTips.SLOW_QUALITY_USE));
        rig.remoteMode(Protocol.MODE_QUALITY);
        TipSessionTest.await("劝 720p", () -> rig.session.tip().kind == CastTips.Kind.SLOW_720);
        ShadowLooper.idleMainLooper(1200, TimeUnit.MILLISECONDS);
        assertNull(find(root, CopyTips.SLOW_QUALITY_USE));
        assertNotNull(find(root, CopyTips.SLOW_720_USE));
        c.pause().stop().destroy();
    }

    @Test
    public void blackCardOnCastingPage() throws Exception {
        rig.env.playing = true;
        rig.start();
        rig.goBlack();
        TipSessionTest.await("黑屏", () -> rig.session.tip().kind == CastTips.Kind.BLACK);
        ActivityController<MainActivity> c = open();
        View root = c.get().getWindow().getDecorView();
        assertNotNull(find(root, CopyTips.BLACK_TITLE));
        assertNotNull(find(root, CopyTips.BLACK_BODY));
        assertFalse(rig.session.stats().slow);
        c.pause().stop().destroy();
    }

    // ---------------- 一屏最多一张提示卡 ----------------

    private void turnOffNotifications() {
        Shadows.shadowOf(nm).setNotificationsEnabled(false);
    }

    @Test
    public void slowCardHidesTheNotificationHintUntilAnswered() throws Exception {
        turnOffNotifications();
        waitForSlow();
        ActivityController<MainActivity> c = open();
        View root = c.get().getWindow().getDecorView();
        assertNotNull(find(root, CopyTips.SLOW_TITLE));
        assertNull("一屏只有一张", find(root, Copy.P_NOTIF_OFF_TITLE));
        clickable(find(root, CopyTips.SLOW_NO)).performClick();
        TipSessionTest.await("撤掉", () -> rig.session.tip().kind == CastTips.Kind.NONE);
        ShadowLooper.idleMainLooper(1200, TimeUnit.MILLISECONDS);
        assertNull(find(root, CopyTips.SLOW_TITLE));
        assertNotNull("轮到通知没开的那张", find(root, Copy.P_NOTIF_OFF_TITLE));
        c.pause().stop().destroy();
    }

    /** 只投一个 App 时 App 退出了，网络又正慢：只摆退出那张；App 回来以后轮到网络那张。 */
    @Test
    public void singleAppErrorHidesTheSlowCard() throws Exception {
        turnOffNotifications();
        waitForSlow();
        com.jinyule.mirror.sender.vd.VirtualDisplaySource none = (com.jinyule.mirror.sender.vd.VirtualDisplaySource)
                java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                        new Class<?>[] {com.jinyule.mirror.sender.vd.VirtualDisplaySource.class}, (p, m, a) -> {
                            Class<?> r = m.getReturnType();
                            return r == boolean.class ? (Object) false : r == int.class ? (Object) 0 : null;
                        });
        VdCaptureSources vd = new VdCaptureSources(context, "com.example.app", "示例", false, h -> none);
        org.robolectric.util.ReflectionHelpers.setField(vd, "location",
                com.jinyule.mirror.sender.vd.VdAppState.Location.EXITED);
        rig.env.vdSource = vd;
        String exited = Copy.f(Copy.VD_EXITED_TITLE, "示例");
        ActivityController<MainActivity> c = open();
        View root = c.get().getWindow().getDecorView();
        assertEquals("前提：网络那条还没回答", CastTips.Kind.SLOW_720, rig.session.tip().kind);
        assertNotNull(find(root, exited));
        assertNull("一屏只有一张", find(root, CopyTips.SLOW_TITLE));
        assertNull(find(root, Copy.P_NOTIF_OFF_TITLE));
        org.robolectric.util.ReflectionHelpers.setField(vd, "location",
                com.jinyule.mirror.sender.vd.VdAppState.Location.DISPLAY);
        ShadowLooper.idleMainLooper(1200, TimeUnit.MILLISECONDS);
        assertNull(find(root, exited));
        assertNotNull("轮到网络那张", find(root, CopyTips.SLOW_TITLE));
        assertNull(find(root, Copy.P_NOTIF_OFF_TITLE));
        c.pause().stop().destroy();
    }

    @Test
    public void firstCardWinsInOrder() {
        SessionUi.Card error = SessionUi.vdAppCard(new VdUi.Live(new VdUi.App("com.example.app", "示例"), null,
                com.jinyule.mirror.sender.vd.VdAppState.Location.EXITED, null, false, false, false, false, 36));
        SessionUi.Card black = TipsUi.card(CastTips.Kind.BLACK);
        SessionUi.Card off = SessionUi.notificationsOffCard();
        assertNotNull(error);
        assertEquals(error, SessionUi.first(error, black, off));
        assertEquals(black, SessionUi.first(null, black, off));
        assertEquals(off, SessionUi.first(null, null, off));
        assertNull(SessionUi.first(null, null, null));
    }

    // ---------------- 渲染图 ----------------

    @Test
    public void shots() throws Exception {
        String dir = System.getenv("TIP_SHOTS_DIR");
        assumeTrue("没设 TIP_SHOTS_DIR，跳过渲染图", dir != null && !dir.isEmpty());
        File out = new File(dir);
        if (!out.isDirectory() && !out.mkdirs()) throw new IOException("建不了目录 " + out);
        waitForSlowInLowLatency();
        shootAll(out, "slow-quality");
        rig.session.answerSlowTip(CastTips.Kind.SLOW_QUALITY, true);
        TipSessionTest.await("轻提示", () -> rig.session.notice() != null);
        shoot(new File(out, "after-quality-day.png"));
        TipSessionTest.await("还是慢", () -> rig.session.tip().kind == CastTips.Kind.SLOW_720);
        shootAll(out, "slow-720");
        rig.session.answerSlowTip(CastTips.Kind.SLOW_720, true);
        TipSessionTest.await("轻提示", () -> rig.session.notice() != null && rig.session.resolution() == 720);
        shoot(new File(out, "after-720-day.png"));
        rig.stuck = false;
        rig.env.playing = true;
        rig.goBlack();
        TipSessionTest.await("黑屏", () -> rig.session.tip().kind == CastTips.Kind.BLACK);
        shootAll(out, "black");
    }

    private void shootAll(File out, String name) throws IOException {
        for (String size : new String[] {"w384dp-h832dp", "w320dp-h640dp"}) {
            for (float font : new float[] {1f, 1.5f}) {
                for (String mode : new String[] {"notnight", "night"}) {
                    RuntimeEnvironment.setQualifiers("+" + size + "-" + mode);
                    RuntimeEnvironment.setFontScale(font);
                    shoot(new File(out, name + (size.startsWith("w320") ? "-w320" : "") + (font > 1 ? "-x1.5" : "")
                            + ("night".equals(mode) ? "-night" : "-day") + ".png"));
                }
            }
        }
        RuntimeEnvironment.setFontScale(1f);
        RuntimeEnvironment.setQualifiers("+w384dp-h832dp-notnight");
    }

    private void shoot(File file) throws IOException {
        ActivityController<MainActivity> c = open();
        Activity a = c.get();
        View decor = a.getWindow().getDecorView();
        int w = a.getResources().getDisplayMetrics().widthPixels;
        int h = a.getResources().getDisplayMetrics().heightPixels;
        for (int i = 0; i < 2; i++) {
            decor.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
            decor.layout(0, 0, w, h);
            ShadowLooper.idleMainLooper();
        }
        Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        canvas.drawColor(PhoneColors.of(a).bg);
        decor.draw(canvas);
        try (OutputStream os = new FileOutputStream(file)) {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, os);
        }
        c.pause().stop().destroy();
    }
}
