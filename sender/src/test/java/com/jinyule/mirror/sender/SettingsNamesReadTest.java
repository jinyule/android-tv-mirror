package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import com.jinyule.mirror.sender.a11y.MirrorA11yService;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** 叫法从哪个包里读：和「让镜投帮你点」的服务认同一个系统设置，不写死包名。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class SettingsNamesReadTest {
    @Test public void readsFromTheResolvedSettingsPackage() {
        FakeSettings.install("com.vendor.settings");
        assertEquals("com.vendor.settings", MirrorA11yService.resolveSettings(RuntimeEnvironment.getApplication()));
        assertEquals("设置 › 系统和更新 › 开发人员选项 › 无线调试",
                SettingsNames.read(RuntimeEnvironment.getApplication()).wirelessPath());
    }

    @Test public void defaultsWhenNoSettingsApp() {
        assertSame(SettingsNames.DEFAULT, SettingsNames.read(RuntimeEnvironment.getApplication()));
    }
}
