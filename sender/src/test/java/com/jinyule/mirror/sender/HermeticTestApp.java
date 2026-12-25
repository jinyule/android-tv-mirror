package com.jinyule.mirror.sender;

import android.app.Application;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import org.robolectric.TestLifecycleApplication;
import org.robolectric.util.ReflectionHelpers;

/**
 * sender 所有 Robolectric 单测的 Application（src/test/resources/robolectric.properties 指定；产品清单没有自定义 Application，行为不变）。
 * <p>
 * 原因（test-hermetic）：MainActivity 回前台会真的在局域网广播搜电视，搜到的结果放在进程级的静态字段里。
 * Robolectric 同一个沙盒里的测试共用这些静态字段，而 SystemClock 每个测试都从头开始，于是
 * <ul>
 *   <li>结果随家里网络上有什么电视而变（.98 装了支持 pairQr 的接收端后，第 3 步变成二维码版，VdSetupPagesTest 三条失败）；</li>
 *   <li>哪个测试先启动 MainActivity 就由它去搜，之后 10 秒节流挡住别的测试，旧结果却一直算「30 秒内的新鲜应答」——和测试顺序有关。</li>
 * </ul>
 * 所以每个测试开始前：换上新的 {@link FakeLan}（默认谁都搜不到），把这些静态字段恢复成进程刚启动时的样子，清掉扫码添加的电视。
 */
public class HermeticTestApp extends Application implements TestLifecycleApplication {
    @Override
    public void beforeTest(Method method) {
        FakeLan.install();
        resetDiscoveryState();
        ScanAdded.clear();
        TvNames.clear();
        TvDelete.clear();
        ReflectionHelpers.setStaticField(MirrorService.class, "starting", null);
        // day4-shortcut：图标同步直接在主线程做完，时序确定；上一个测试留下的提示不带过来
        CastShortcuts.worker = Runnable::run;
        HomeShortcut.clear();
        ReflectionHelpers.setStaticField(HomeShortcut.class, "wentToSettings", false);
        HomeShortcut.takeSingle();
        // 图标入口的第一次提醒默认跳过，测提醒的自己换回来
        CastShortcutActivity.beforeWholeScreen = (activity, go, toSingle, quit) -> go.run();
    }

    @Override
    public void prepareTest(Object test) {
    }

    @Override
    public void afterTest(Method method) {
    }

    /** MainActivity 进程级的搜索状态回到初始值（字段初值见 MainActivity）。代次加一：上一个测试晚到的结果丢掉。 */
    static void resetDiscoveryState() {
        Class<MainActivity> c = MainActivity.class;
        ReflectionHelpers.setStaticField(c, "lastFound", new ArrayList<DeviceDiscovery.Found>());
        ReflectionHelpers.setStaticField(c, "lastFoundAtMs", Long.MIN_VALUE / 2);
        List<Runnable> after = ReflectionHelpers.getStaticField(c, "afterDiscover");
        after.clear();
        ReflectionHelpers.setStaticField(c, "searchedOnce", false);
        ReflectionHelpers.setStaticField(c, "manualItem", null);
        ReflectionHelpers.setStaticField(c, "discovering", false);
        int gen = ReflectionHelpers.getStaticField(c, "discoveryGen");
        ReflectionHelpers.setStaticField(c, "discoveryGen", gen + 1);
        long throttle = ReflectionHelpers.getStaticField(c, "AUTO_DISCOVER_THROTTLE_MS");
        ReflectionHelpers.setStaticField(c, "lastDiscoverStartMs", -throttle);
        ReflectionHelpers.setStaticField(c, "noNetwork", false);
        ReflectionHelpers.setStaticField(c, "searchedSinceMs", Long.MIN_VALUE / 2);
        ReflectionHelpers.setStaticField(c, "castSeen", null);
        ReflectionHelpers.setStaticField(c, "castNamed", null);
        ReflectionHelpers.setStaticField(c, "looking", false);
        ReflectionHelpers.setStaticField(c, "lastLookMs", Long.MIN_VALUE / 2);
        ReflectionHelpers.setStaticField(c, "lastAskMs", Long.MIN_VALUE / 2);
        TvAbsence absence = ReflectionHelpers.getStaticField(c, "absence");
        absence.newNetwork();
        ReflectionHelpers.setStaticField(c, "lookNet", null);
        ReflectionHelpers.setStaticField(c, "wifiLost", false);
        ReflectionHelpers.setStaticField(c, "lookFoundAtMs", Long.MIN_VALUE / 2);
        ReflectionHelpers.setStaticField(c, "checkAfterCast", false);
    }
}
