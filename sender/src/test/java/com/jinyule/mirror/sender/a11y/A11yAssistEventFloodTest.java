package com.jinyule.mirror.sender.a11y;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Looper;
import android.provider.Settings;

import com.jinyule.mirror.sender.a11y.MirrorA11yService.Front;
import com.jinyule.mirror.sender.a11y.MirrorA11yService.FrontKind;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowPackageManager;

import java.time.Duration;

/** 荣耀 MagicOS 8 上卡住的两处：设置页不停报内容变化；详情页内容系统不给看。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class A11yAssistEventFloodTest {
    /** 每 100 ms 一个事件，看窗口的那一步照样要跑：这里窗口一直拿不到，应该按时超时，而不是永远停在「正在点」。 */
    @Test
    public void endlessContentChangesDoNotStarveTheTick() throws Exception {
        Application app = RuntimeEnvironment.getApplication();
        ShadowPackageManager pm = Shadows.shadowOf(app.getPackageManager());
        ComponentName home = new ComponentName("com.android.settings", "com.android.settings.Settings");
        android.content.pm.ActivityInfo ai = pm.addActivityIfNotPresent(home);
        ai.applicationInfo.flags |= android.content.pm.ApplicationInfo.FLAG_SYSTEM;
        IntentFilter f = new IntentFilter(Settings.ACTION_SETTINGS);
        f.addCategory(Intent.CATEGORY_DEFAULT);
        pm.addIntentFilterForActivity(home, f);

        A11yAssist a = new A11yAssist(app);
        MirrorA11yService s = Robolectric.buildService(MirrorA11yService.class).get();
        assertEquals("com.android.settings", s.settingsPackage());
        a.attach(s);
        a.start(SettingsNav.Goal.WD);
        assertEquals(A11yAssist.Phase.RUNNING, a.phase());
        for (long t = 0; t < A11yAssist.NAV_MS + 5_000; t += 100) {
            a.onEvent();
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100));
        }
        assertEquals(A11yAssist.Phase.FAILED, a.phase());
    }

    @Test
    public void hiddenDetailPageIsRecognizedByWindowTitleOnly() {
        String label = "镜投帮你点";
        assertTrue(A11yAssist.hiddenOwnPage(new Front(FrontKind.UNKNOWN, null, label, true), label));
        // 确认框、别的藏起来的窗口、普通的「拿不到窗口」都不算
        assertFalse(A11yAssist.hiddenOwnPage(new Front(FrontKind.UNKNOWN, null, "使用镜投帮你点", true), label));
        assertFalse(A11yAssist.hiddenOwnPage(new Front(FrontKind.UNKNOWN, null), label));
        assertFalse(A11yAssist.hiddenOwnPage(new Front(FrontKind.SYSTEM, null, label, true), label));
        assertFalse(A11yAssist.hiddenOwnPage(null, label));
    }
}
