package com.jinyule.mirror.sender;

import static org.junit.Assert.*;

import android.content.Intent;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

import java.util.List;

/**
 * test-hermetic 的守卫：sender 的 Robolectric 单测都用 {@link HermeticTestApp}，MainActivity 搜电视走 {@link FakeLan}，
 * 不碰真网络；上一个测试搜到的结果不会漏到下一个测试。两个测试顺序无关（各自都从「什么都没搜过」开始）。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class HermeticLanTest {
    private ActivityController<MainActivity> controller;

    @After public void tearDown() {
        if (controller != null) controller.pause().stop().destroy();
    }

    private MainActivity launch() {
        controller = Robolectric.buildActivity(MainActivity.class, new Intent()).setup();
        ShadowLooper.idleMainLooper();
        return controller.get();
    }

    private static List<?> lastFound() {
        return ReflectionHelpers.getStaticField(MainActivity.class, "lastFound");
    }

    private void checkFreshAndHermetic() {
        assertTrue("robolectric.properties 指定了 HermeticTestApp",
                RuntimeEnvironment.getApplication() instanceof HermeticTestApp);
        assertSame("搜电视走假的发现源", FakeLan.get(), MainActivity.discoverer);
        assertTrue("上一个测试搜到的不会留下来", lastFound().isEmpty());
        assertFalse(ReflectionHelpers.<Boolean>getStaticField(MainActivity.class, "searchedOnce"));
        FakeLan.get().answer(new DeviceDiscovery.Found("示例电视", "10.0.0.98", 27183, "id-1", 1));
        MainActivity a = launch();
        assertEquals("回前台搜一轮（不被别的测试的节流挡住）", 1, FakeLan.get().searches());
        assertEquals("结果在下一次 idle 时送达", 1, lastFound().size());
        assertEquals(1, a.qrTvs().size());
    }

    @Test public void first() {
        checkFreshAndHermetic();
    }

    @Test public void second() {
        checkFreshAndHermetic();
    }

    @Test public void heldSearchShowsSearchingUntilReleased() {
        FakeLan.get().hold().answer(new DeviceDiscovery.Found("示例电视", "10.0.0.98", 27183, "id-1", 1));
        MainActivity a = launch();
        assertEquals(1, FakeLan.get().searches());
        assertTrue("压着时还在搜", ReflectionHelpers.<Boolean>getStaticField(MainActivity.class, "discovering"));
        assertTrue(a.qrTvs().isEmpty());
        FakeLan.get().release();
        ShadowLooper.idleMainLooper();
        assertFalse(ReflectionHelpers.<Boolean>getStaticField(MainActivity.class, "discovering"));
        assertEquals(1, a.qrTvs().size());
    }
}
