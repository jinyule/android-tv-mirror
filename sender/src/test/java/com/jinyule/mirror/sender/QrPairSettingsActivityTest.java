package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.content.ComponentName;
import android.content.Intent;
import android.content.IntentFilter;
import android.provider.Settings;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.util.concurrent.TimeUnit;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class QrPairSettingsActivityTest {
    private final VdBuiltinUi.Fake engine = new VdBuiltinUi.Fake(
            new VdBuiltinUi.Builder().pair(VdBuiltinUi.Pair.QR_WAITING).build());
    private ActivityController<QrPairSettingsActivity> controller;

    @Before public void setUp() {
        QrPairSettingsActivity.testEngine = engine;
        var app = RuntimeEnvironment.getApplication();
        shadowOf(app).checkActivities(true);
        var pm = shadowOf(app.getPackageManager());
        ComponentName developer = new ComponentName("com.android.settings",
                "com.android.settings.Settings$DevelopmentSettingsActivity");
        pm.addActivityIfNotPresent(developer);
        IntentFilter filter = new IntentFilter(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
        filter.addCategory(Intent.CATEGORY_DEFAULT);
        pm.addIntentFilterForActivity(developer, filter);
    }

    @After public void tearDown() {
        if (controller != null) controller.destroy();
        QrPairSettingsActivity.testEngine = null;
    }

    private QrPairSettingsActivity open() {
        controller = Robolectric.buildActivity(QrPairSettingsActivity.class).setup();
        var activity = controller.pause().stop().get();
        Intent settings = shadowOf(activity).getNextStartedActivity();
        assertEquals(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, settings.getAction());
        assertEquals("com.android.settings", settings.getPackage());
        assertEquals("toggle_adb_wireless", settings.getStringExtra(":settings:fragment_args_key"));
        assertEquals(0, settings.getFlags());
        return activity;
    }

    @Test public void lateQrPairingFinishesSettingsTaskWithoutStartingAnActivity() {
        var activity = open();
        ShadowLooper.idleMainLooper(30, TimeUnit.SECONDS);
        engine.set(new VdBuiltinUi.Builder().pair(VdBuiltinUi.Pair.QR_WORKING).build());
        assertFalse(activity.isFinishing());
        engine.set(new VdBuiltinUi.Builder().justPaired(true).build());
        assertTrue(activity.isFinishing());
        assertNull(shadowOf(activity).getNextStartedActivity());
    }

    @Test public void switchingToCodeLeavesSettingsOpen() {
        var activity = open();
        engine.set(new VdBuiltinUi.Builder().pair(VdBuiltinUi.Pair.WAITING).build());
        engine.set(new VdBuiltinUi.Builder().paired(true).build());
        assertFalse(activity.isFinishing());
    }

    @Test public void backFromSettingsReturnsToMirrorWithQrStillWaiting() {
        var activity = open();
        activity.onWindowFocusChanged(true);
        assertTrue(activity.isFinishing());
        assertEquals(0, engine.cancels);
    }
}
