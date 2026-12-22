package com.jinyule.mirror.sender.a11y;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.TextView;
import android.widget.Toast;

import com.jinyule.mirror.sender.R;
import com.jinyule.mirror.sender.a11y.A11yAssist.Phase;
import com.jinyule.mirror.sender.a11y.SettingsNav.Goal;
import com.jinyule.mirror.sender.adb.AdbSeamAccess;
import com.jinyule.mirror.sender.adb.WirelessDebugSwitch;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowPackageManager;
import org.robolectric.shadows.ShadowToast;
import org.robolectric.shadows.ShadowWindowManagerImpl;
import org.robolectric.shadow.api.Shadow;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 「让镜投帮你点」从看窗口到动手的接线：假服务给出荣耀 MagicOS 8 真机上见过的几种窗口（开关看不到、用户点过后整页看不到、
 * 系统的「允许在此网络上使用无线调试」框），看 {@link A11yAssist} 提示不提示、重开不重开、点不点。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class A11yAssistFlowTest {
    private static final String S = "com.android.settings";

    private Application app;
    private A11yAssist assist;
    private MirrorA11yService service;
    private String prompt;
    /** true = 系统不让加浮层。 */
    private boolean overlayRefused;
    private final List<String> clicked = new ArrayList<>();

    @Before
    public void setUp() {
        app = RuntimeEnvironment.getApplication();
        ShadowPackageManager pm = shadowOf(app.getPackageManager());
        ComponentName home = new ComponentName(S, S + ".Settings");
        ActivityInfo ai = pm.addActivityIfNotPresent(home);
        ai.applicationInfo.flags |= ApplicationInfo.FLAG_SYSTEM;
        IntentFilter f = new IntentFilter(Settings.ACTION_SETTINGS);
        f.addCategory(Intent.CATEGORY_DEFAULT);
        pm.addIntentFilterForActivity(home, f);
        prompt = app.getString(R.string.a11y_toast_user_switch);
        Settings.Global.putInt(app.getContentResolver(), Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, 1);
        wirelessOn(false);
        assist = new A11yAssist(app, new HintOverlay() {
            @Override void add(WindowManager wm, View v, WindowManager.LayoutParams p) {
                if (overlayRefused) throw new WindowManager.BadTokenException("不让加");
                super.add(wm, v, p);
            }
        });
        service = Robolectric.buildService(MirrorA11yService.class).get();
        windows();
        assist.attach(service);
    }

    @After
    public void tearDown() {
        assist.stop();
        // 帮你点会建出进程级的配对协调者（绑着这个测试的 Application）：别留给后面的测试
        AdbSeamAccess.idleAll();
        AdbSeamAccess.dropCoordinator();
        ShadowToast.reset();
    }

    // ---- 假窗口 ----

    private void wirelessOn(boolean on) {
        Settings.Global.putInt(app.getContentResolver(), WirelessDebugSwitch.ADB_WIFI_ENABLED, on ? 1 : 0);
    }

    private AccessibilityNodeInfo node(String text, boolean clickable, AccessibilityNodeInfo... kids) {
        AccessibilityNodeInfo n = AccessibilityNodeInfo.obtain();
        n.setPackageName(S);
        n.setClassName("android.widget.TextView");
        n.setText(text);
        n.setClickable(clickable);
        n.setEnabled(true);
        n.setVisibleToUser(true);
        for (AccessibilityNodeInfo k : kids) shadowOf(n).addChild(k);
        if (clickable) {
            shadowOf(n).setOnPerformActionListener((action, args) -> {
                if (action == AccessibilityNodeInfo.ACTION_CLICK) clicked.add(kids[0].getText().toString());
                return true;
            });
        }
        return n;
    }

    private AccessibilityNodeInfo row(String title) {
        return node(null, true, node(title, false));
    }

    private static AccessibilityWindowInfo window(int type, String title, boolean focused, AccessibilityNodeInfo root) {
        AccessibilityWindowInfo w = AccessibilityWindowInfo.obtain();
        shadowOf(w).setType(type);
        shadowOf(w).setTitle(title);
        shadowOf(w).setActive(true);
        shadowOf(w).setFocused(focused);
        shadowOf(w).setRoot(root);
        return w;
    }

    private void windows(AccessibilityWindowInfo... w) {
        shadowOf(service).setWindows(Arrays.asList(w));
    }

    private void page(String title, AccessibilityNodeInfo... rows) {
        AccessibilityNodeInfo[] kids = Arrays.copyOf(rows, rows.length + 1);
        kids[rows.length] = node(title, false);
        windows(window(AccessibilityWindowInfo.TYPE_APPLICATION, title, true, node(null, false, kids)));
    }

    /** 窗口在、内容系统不给看。 */
    private void hidden(String title, boolean focused) {
        windows(window(AccessibilityWindowInfo.TYPE_APPLICATION, title, focused, null));
    }

    private void systemWindow() {
        windows(window(AccessibilityWindowInfo.TYPE_SYSTEM, null, true, null));
    }

    private static void run(long ms) {
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms));
    }

    // ---- 轻提示、重开 ----

    private List<View> overlays() {
        return ((ShadowWindowManagerImpl) Shadow.extract(service.getSystemService(WindowManager.class))).getViews();
    }

    /** 屏幕上有没有「请打开开关」：浮层，或者（加不上浮层时）没撤掉的轻提示。 */
    private boolean prompting() {
        return !overlays().isEmpty() || toasting();
    }

    private boolean toasting() {
        Toast t = ShadowToast.getLatestToast();
        return t != null && prompt.equals(ShadowToast.getTextOfLatestToast()) && !shadowOf(t).isCancelled();
    }

    /** 上次问过之后又打开了哪个设置页；没打开为 null。 */
    private Intent opened() {
        Intent last = null;
        for (Intent i = shadowOf(app).getNextStartedActivity(); i != null; i = shadowOf(app).getNextStartedActivity()) last = i;
        return last;
    }

    /** 走到「请用户自己打开开关」。 */
    private void askUser(Goal goal) {
        assist.start(goal);
        page("无线调试");
        run(3_000);
        assertEquals(Phase.USER_SWITCH, assist.phase());
        assertTrue(prompting());
        opened();
    }

    // ---- 用例 ----

    /** 真机上那条完整的路：请用户打开 → 整页看不到 → 重新打开设置页 → 接着点到配对入口。 */
    @Test
    public void userTurnsItOnThenReopensAndClicksOn() {
        assist.start(Goal.PAIR);
        assertNotNull(opened());
        // 进无线调试那一行第一次没点进去，点了两次：重开后要重新算次数
        page("开发人员选项", row("无线调试"));
        run(1_250);
        assertEquals(2, clicked.size());
        page("无线调试");
        run(3_000);
        assertEquals(Phase.USER_SWITCH, assist.phase());
        assertTrue("请用户打开时算进行中", assist.active());
        assertTrue(prompting());
        assertNull("等用户的时候不重开", opened());
        // 用户点了开关：整页内容系统不给看，窗口标题还在
        wirelessOn(true);
        hidden("无线调试", true);
        run(SettingsNav.STEADY_MS + 1_000);
        assertNotNull("重新打开设置页", opened());
        assertFalse("重开前撤掉轻提示", prompting());
        clicked.clear();
        page("开发人员选项", row("无线调试"));
        run(1_500);
        assertTrue(clicked.contains("无线调试"));
        page("无线调试", row("使用配对码配对设备"));
        run(1_500);
        assertTrue(clicked.contains("使用配对码配对设备"));
    }

    /** 浮层一直在，不用反复弹轻提示（轻提示在镜投通知关着时出不来，真机确认过）。 */
    @Test
    public void overlayStaysWhileWaitingWithoutToasts() {
        askUser(Goal.PAIR);
        assertEquals(1, overlays().size());
        View first = overlays().get(0);
        int toasts = ShadowToast.shownToastCount();
        for (int i = 0; i < 100; i++) {
            run(1_000);
            assertEquals("第 " + i + " 秒", 1, overlays().size());
        }
        assertSame("同一个，不反复加", first, overlays().get(0));
        assertEquals(toasts, ShadowToast.shownToastCount());
        assertFalse(toasting());
    }

    /** 浮层不可点、不抢焦点、放在屏幕下方；TalkBack 出现时能读到。 */
    @Test
    public void overlayDoesNotGetInTheWay() {
        askUser(Goal.PAIR);
        View v = overlays().get(0);
        WindowManager.LayoutParams p = (WindowManager.LayoutParams) v.getLayoutParams();
        assertEquals(WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, p.type);
        int must = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE;
        assertEquals(must, p.flags & must);
        assertEquals(Gravity.BOTTOM, p.gravity & Gravity.VERTICAL_GRAVITY_MASK);
        assertEquals(HintOverlay.TITLE, p.getTitle().toString());
        assertEquals(prompt, String.valueOf(v.getAccessibilityPaneTitle()));
    }

    /** 小屏加最大字体：文字全部显示，也只占屏幕下半部分，盖不到最上面的开关。 */
    @Test
    @Config(qualifiers = "w320dp-h640dp-mdpi", fontScale = 2f)
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    public void overlayKeepsAwayFromTheSwitchWithHugeText() {
        askUser(Goal.PAIR);
        View v = overlays().get(0);
        WindowManager.LayoutParams p = (WindowManager.LayoutParams) v.getLayoutParams();
        v.measure(View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.AT_MOST));
        assertEquals(2f, v.getResources().getConfiguration().fontScale, 0f);
        TextView t = (TextView) ((ViewGroup) v).getChildAt(0);
        assertTrue("排成 " + t.getLineCount() + " 行", t.getLineCount() >= 3);
        assertEquals("没有省略", 0, t.getLayout().getEllipsisCount(t.getLineCount() - 1));
        assertTrue("高 " + v.getMeasuredHeight() + "，离底 " + p.y, v.getMeasuredHeight() + p.y < 320);
    }

    /** 自己的浮层也在窗口列表里、还在最上层：认前台窗口时跳过它。 */
    @Test
    public void ownOverlayIsNotMistakenForASystemWindow() {
        askUser(Goal.PAIR);
        AccessibilityWindowInfo own = window(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, HintOverlay.TITLE, true, null);
        shadowOf(own).setLayer(9);
        AccessibilityNodeInfo empty = node(null, false, node("无线调试", false));
        windows(own, window(AccessibilityWindowInfo.TYPE_APPLICATION, "无线调试", true, empty));
        run(5_000);
        assertEquals(Phase.USER_SWITCH, assist.phase());
        assertEquals(1, overlays().size());
        // 用户打开后整页看不到：照样重开设置页
        wirelessOn(true);
        windows(own, window(AccessibilityWindowInfo.TYPE_APPLICATION, "无线调试", true, null));
        run(3_000);
        assertNotNull(opened());
        assist.stop();
        wirelessOn(false);
        // 别人的浮层（标题不同）照旧当系统窗口，只等
        askUser(Goal.PAIR);
        AccessibilityWindowInfo other = window(AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY, "别的服务", true, null);
        shadowOf(other).setLayer(9);
        windows(other, window(AccessibilityWindowInfo.TYPE_APPLICATION, "无线调试", true, null));
        run(500);
        assertEquals(Phase.CONFIRM, assist.phase());
    }

    /** 用户去了别的 App、桌面，或一时拿不到窗口：下一次看到就撤，不留在别的界面上。 */
    @Test
    public void overlayDoesNotFollowTheUserElsewhere() {
        askUser(Goal.PAIR);
        AccessibilityNodeInfo other = node("别的 App", false);
        other.setPackageName("com.example.other");
        windows(window(AccessibilityWindowInfo.TYPE_APPLICATION, "别的 App", true, other));
        run(A11yAssist.TICK_MS + 50);
        assertTrue("还没算离开", assist.active());
        assertFalse(prompting());
        page("无线调试");
        run(3_000);
        assertTrue("回来后接着提示", prompting());
        windows();
        run(A11yAssist.TICK_MS + 50);
        assertFalse(prompting());
    }

    /** 加不上浮层：退回轻提示，等用户的 2 分钟里一直隔 10 秒提示一次，不是只提示 3 次。 */
    @Test
    public void promptsEveryTenSecondsWhenOverlayIsRefused() {
        overlayRefused = true;
        askUser(Goal.PAIR);
        int before = ShadowToast.shownToastCount();
        for (int i = 1; i <= 10; i++) {
            run(A11yAssist.USER_SWITCH_TOAST_MS);
            assertEquals("第 " + (i * 10) + " 秒", before + i, ShadowToast.shownToastCount());
        }
        assertTrue(overlays().isEmpty());
        assertEquals(Phase.USER_SWITCH, assist.phase());
    }

    /** 从请用户打开起再等 2 分钟，不是从开始帮你点算。 */
    @Test
    public void waitingForUserGetsItsOwnTwoMinutes() {
        assist.start(Goal.PAIR);
        run(100_000);
        page("无线调试");
        run(3_000);
        assertEquals(Phase.USER_SWITCH, assist.phase());
        run(110_000);
        assertEquals(Phase.USER_SWITCH, assist.phase());
        run(15_000);
        assertEquals(Phase.FAILED, assist.phase());
    }

    /** 快到时限才打开：顺延 30 秒把剩下的点完；关了再开不再顺延。 */
    @Test
    public void turningItOnLateExtendsTheDeadlineOnce() {
        askUser(Goal.PAIR);
        run(115_000);
        assertEquals(Phase.USER_SWITCH, assist.phase());
        wirelessOn(true);
        // 这里只看时限：用系统的框占住前台
        systemWindow();
        run(15_000);
        assertTrue("顺延后还在进行", assist.active());
        wirelessOn(false);
        run(1_000);
        wirelessOn(true);
        run(20_000);
        assertEquals("只顺延一次", Phase.FAILED, assist.phase());
    }

    /** 开始时就开着的，不是「等用户打开」：时限不顺延。 */
    @Test
    public void alreadyOnDoesNotExtendTheDeadline() {
        wirelessOn(true);
        assist.start(Goal.PAIR);
        systemWindow();
        run(A11yAssist.NAV_MS - 5_000);
        assertTrue(assist.active());
        run(10_000);
        assertEquals(Phase.FAILED, assist.phase());
    }

    /** 浮层有一次加不上：离开再回来时重新试，加上了就不再弹轻提示。 */
    @Test
    public void overlayIsTriedAgainAfterLeavingAndComingBack() {
        overlayRefused = true;
        askUser(Goal.PAIR);
        assertTrue(overlays().isEmpty());
        assertTrue(toasting());
        overlayRefused = false;
        systemWindow();
        run(1_000);
        assertFalse(prompting());
        int toasts = ShadowToast.shownToastCount();
        page("无线调试");
        run(3_000);
        assertEquals(Phase.USER_SWITCH, assist.phase());
        assertEquals(1, overlays().size());
        assertEquals(toasts, ShadowToast.shownToastCount());
    }

    @Test
    public void overlayGoesAwayWheneverWaitingEnds() {
        promptGoesAwayWheneverWaitingEnds();
    }

    @Test
    public void toastGoesAwayWheneverWaitingEnds() {
        overlayRefused = true;
        promptGoesAwayWheneverWaitingEnds();
    }

    private void promptGoesAwayWheneverWaitingEnds() {
        askUser(Goal.PAIR);
        assertEquals(overlayRefused, toasting());
        assist.stop();
        assertFalse("用户自己来", prompting());

        askUser(Goal.PAIR);
        systemWindow();
        run(500);
        assertEquals(Phase.CONFIRM, assist.phase());
        assertFalse("系统的框出来了", prompting());
        assist.stop();

        askUser(Goal.PAIR);
        wirelessOn(true);
        hidden("无线调试", true);
        run(500);
        assertFalse("刚打开、还没重开设置页", prompting());
        assist.stop();
        wirelessOn(false);

        askUser(Goal.PAIR);
        run(A11yAssist.NAV_MS);
        assertEquals(Phase.FAILED, assist.phase());
        assertFalse("超时交回手动", prompting());

        askUser(Goal.WD);
        wirelessOn(true);
        page("无线调试", row("设备名称"));
        run(500);
        assertEquals(Phase.DONE, assist.phase());
        assertFalse("做完了", prompting());
        wirelessOn(false);

        askUser(Goal.PAIR);
        assist.detach(service);
        assertEquals(Phase.FAILED, assist.phase());
        assertFalse("服务断开", prompting());
    }

    /**
     * 最坏情况：系统的「允许在此网络上使用无线调试」框不在窗口列表里，值却已经是开。设置窗口这时没有输入焦点，不能重开设置页
     * 把框盖住；用户点完、焦点回来以后再接着点。
     */
    @Test
    public void doesNotReopenOverAnInvisibleSystemDialog() {
        askUser(Goal.PAIR);
        wirelessOn(true);
        hidden("无线调试", false);
        run(60_000);
        assertNull("框还在，不重开", opened());
        assertTrue(assist.active());
        assertFalse(prompting());
        hidden("无线调试", true);
        run(1_000);
        assertNull("焦点刚回来，再看一会儿", opened());
        run(1_500);
        assertNotNull(opened());
    }

    /** 看得到系统的框时，之前看到「已开」的时间不算，框没了重新数。 */
    @Test
    public void systemDialogRestartsTheWaitBeforeReopening() {
        askUser(Goal.PAIR);
        wirelessOn(true);
        hidden("无线调试", true);
        run(1_000);
        systemWindow();
        run(30_000);
        assertNull(opened());
        hidden("无线调试", true);
        run(1_000);
        assertNull(opened());
        run(1_500);
        assertNotNull(opened());
    }

    /** 别的看不到内容的窗口（标题不是「无线调试」）和拿不到标题的窗口都会打断。 */
    @Test
    public void otherHiddenWindowsAlsoRestartTheWait() {
        askUser(Goal.PAIR);
        wirelessOn(true);
        for (String other : new String[]{"要允许在此网络上使用无线调试吗？", null}) {
            hidden("无线调试", true);
            run(1_000);
            hidden(other, true);
            run(10_000);
            hidden("无线调试", true);
            run(1_000);
            assertNull(String.valueOf(other), opened());
            systemWindow();
            run(500);
        }
    }

    /** 别的 App 闪到前台一下（还不到算用户离开）：也重新数。 */
    @Test
    public void briefOtherAppRestartsTheWait() {
        askUser(Goal.PAIR);
        wirelessOn(true);
        hidden("无线调试", true);
        run(1_000);
        AccessibilityNodeInfo other = node("别的 App", false);
        other.setPackageName("com.example.other");
        windows(window(AccessibilityWindowInfo.TYPE_APPLICATION, "别的 App", true, other));
        run(500);
        hidden("无线调试", true);
        run(1_000);
        assertTrue(assist.active());
        assertNull(opened());
        run(1_500);
        assertNotNull(opened());
    }

    /** 在允许框里点了取消，或点开又关掉：整页看不到、无线调试是关的，接着请用户打开。 */
    @Test
    public void keepsAskingAfterUserCancelsOrTurnsItOff() {
        askUser(Goal.PAIR);
        systemWindow();
        run(5_000);
        hidden("无线调试", true);
        run(3_000);
        assertEquals("点了取消", Phase.USER_SWITCH, assist.phase());
        assertTrue(prompting());
        wirelessOn(true);
        run(800);
        assertFalse(prompting());
        wirelessOn(false);
        run(3_000);
        assertEquals("点开又关掉", Phase.USER_SWITCH, assist.phase());
        assertTrue(prompting());
        assertNull(opened());
    }

    /** 用轻提示时也一样：点了取消回来，马上再提示，不等上一条的 10 秒。 */
    @Test
    public void toastComesBackRightAfterCancel() {
        overlayRefused = true;
        askUser(Goal.PAIR);
        systemWindow();
        run(1_000);
        assertFalse(prompting());
        hidden("无线调试", true);
        run(SettingsNav.STEADY_MS + 900);
        assertTrue(prompting());
    }

    /** 点了「允许」、系统还没来得及把开关写成开的那一下，不催用户。 */
    @Test
    public void doesNotAskRightAfterTheSystemDialog() {
        askUser(Goal.PAIR);
        systemWindow();
        run(5_000);
        hidden("无线调试", true);
        run(1_000);
        assertNotEquals(Phase.USER_SWITCH, assist.phase());
        assertFalse(prompting());
    }

    /** 开关看得到的手机上页面画得慢、事件又多：前 1 秒没有开关，不提示用户。 */
    @Test
    public void slowPageWithEventsDoesNotPromptTooEarly() {
        assist.start(Goal.PAIR);
        page("开发人员选项", row("无线调试"));
        run(850);
        page("无线调试");
        for (int i = 0; i < 6; i++) {
            assist.onEvent();
            run(LookTimer.QUIET_MS);
        }
        assertEquals(Phase.RUNNING, assist.phase());
        assertFalse(prompting());
    }

    /** 只帮到打开无线调试：用户打开后就算完成。 */
    @Test
    public void wirelessGoalIsDoneOnceUserTurnedItOn() {
        askUser(Goal.WD);
        wirelessOn(true);
        hidden("无线调试", true);
        run(3_000);
        assertEquals(Phase.DONE, assist.phase());
        assertFalse(prompting());
    }

    /** 首次设置：用户刚授权完，详情页整页看不到，凭窗口标题认出来接着点；标题是确认框的就一直等。 */
    @Test
    public void armedStartRecognizesHiddenDetailPage() {
        assist.detach(service);
        assist.armAfterEnable(Goal.PAIR);
        hidden("使用镜投帮你点", true);
        assist.attach(service);
        run(20_000);
        assertEquals("确认框还在", Phase.IDLE, assist.phase());
        hidden(app.getString(R.string.a11y_service_label), true);
        run(A11yAssist.TICK_MS * (A11yAssist.ARM_HIDDEN_TICKS - 2));
        assertEquals(Phase.IDLE, assist.phase());
        run(A11yAssist.TICK_MS * 3);
        assertEquals(Phase.RUNNING, assist.phase());
    }
}
