package com.local.mirror.receiver;

import static org.junit.Assert.*;

import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

/** 等待页「遥控器怎么用」面板里的「忘掉记住的手机」：要按两次，一台都没有时不出现。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21}, qualifiers = "w1920dp-h1080dp-land-mdpi")
public class ForgetPhonesTest {
    private ActivityController<MainActivity> page;

    @Before
    public void setUp() {
        MirrorHub.resetTakeoverForTest();
    }

    @After
    public void tearDown() {
        page.pause().stop().destroy();
        MirrorHub.resetTakeoverForTest();
    }

    private void open(int phones) {
        TrustStore t = new TrustStore(new TextStorage.Memory(), "tv-test-1");
        for (int i = 0; i < phones; i++) t.remember("phone-" + i, "手机", "", 0);
        page = Robolectric.buildActivity(MainActivity.class).setup();
        MirrorHub.useTrustStore(t);
        press(KeyEvent.KEYCODE_DPAD_CENTER);
        assertTrue(shows("遥控器怎么用"));
    }

    private void press(int key) {
        page.get().dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, key));
        page.get().dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, key));
        ShadowLooper.idleMainLooper();
    }

    private boolean shows(String text) {
        return shows(page.get().getWindow().getDecorView(), text);
    }

    private static boolean shows(View v, String text) {
        if (v.getVisibility() != View.VISIBLE) return false;
        if (v instanceof TextView && ((TextView) v).getText().toString().contains(text)) return true;
        if (!(v instanceof ViewGroup)) return false;
        for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) {
            if (shows(((ViewGroup) v).getChildAt(i), text)) return true;
        }
        return false;
    }

    @Test
    public void downThenConfirmForgets() {
        open(3);
        assertTrue(shows("忘掉记住的手机（3 台）"));
        press(KeyEvent.KEYCODE_DPAD_DOWN);
        assertTrue(shows("忘掉记住的 3 台手机？"));
        assertEquals("问的时候还没动", 3, MirrorHub.rememberedPhones());
        press(KeyEvent.KEYCODE_DPAD_CENTER);
        assertEquals(0, MirrorHub.rememberedPhones());
        assertTrue(shows("已经忘掉了"));
        assertTrue("面板还开着", shows("遥控器怎么用"));
        press(KeyEvent.KEYCODE_BACK);
        assertFalse(shows("已经忘掉了"));
        assertFalse(page.get().isFinishing());
    }

    @Test
    public void backKeepsPhones() {
        open(1);
        press(KeyEvent.KEYCODE_DPAD_DOWN);
        press(KeyEvent.KEYCODE_BACK);
        assertEquals(1, MirrorHub.rememberedPhones());
        assertTrue("回到面板", shows("忘掉记住的手机（1 台）"));
        press(KeyEvent.KEYCODE_DPAD_CENTER);
        assertEquals("这时确认是关面板", 1, MirrorHub.rememberedPhones());
        assertFalse(shows("忘掉记住的手机"));
    }

    @Test
    public void otherKeysWhileAskedDoNothing() {
        open(1);
        press(KeyEvent.KEYCODE_DPAD_DOWN);
        press(KeyEvent.KEYCODE_DPAD_DOWN);
        press(KeyEvent.KEYCODE_DPAD_LEFT);
        assertTrue(shows("忘掉记住的 1 台手机？"));
        assertEquals(1, MirrorHub.rememberedPhones());
    }

    @Test
    public void nothingToForget() {
        open(0);
        assertFalse(shows("忘掉"));
        press(KeyEvent.KEYCODE_DPAD_DOWN);
        assertFalse(shows("忘掉"));
        assertTrue(shows("遥控器怎么用"));
    }
}
