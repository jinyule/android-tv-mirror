package com.jinyule.mirror.sender.vd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;

import android.hardware.input.InputManager;
import android.os.Handler;
import android.os.Looper;
import android.view.InputEvent;
import android.view.KeyEvent;

import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowInputManager;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayList;
import java.util.List;

/**
 * 第 57 节、检视 M7：目标 App 没有媒体会话时，助手服务不能把「播放」类的键注入到虚拟屏（系统会转给别的 App）；
 * 暂停照旧注入。走的是助手服务真正的入口 injectKey。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, shadows = VdShellServiceKeyTest.RecordingInput.class)
public class VdShellServiceKeyTest {
    /** 记下注入到虚拟屏的键。 */
    @Implements(InputManager.class)
    public static class RecordingInput extends ShadowInputManager {
        static final List<Integer> INJECTED = new ArrayList<>();

        @Implementation
        protected boolean injectInputEvent(InputEvent e, int mode) {
            INJECTED.add(((KeyEvent) e).getKeyCode());
            return true;
        }
    }

    private VdShellService service;

    @Before
    public void setUp() throws Exception {
        RecordingInput.INJECTED.clear();
        service = new VdShellService(RuntimeEnvironment.getApplication());
        ShellDisplay display = new ShellDisplay(RuntimeEnvironment.getApplication(),
                new Handler(Looper.getMainLooper()), (id, w, h, rot, dpi, on) -> { });
        ReflectionHelpers.setField(display, "displayId", 7);
        ReflectionHelpers.setField(service, "display", display);
        ReflectionHelpers.setField(service, "activePackage", "com.example.video");
    }

    private boolean press(int key) {
        return service.injectKey(new KeyEvent(KeyEvent.ACTION_DOWN, key));
    }

    @Test
    public void playKeysAreNotInjectedWithoutSession() {
        assertFalse(press(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE));
        assertFalse(press(KeyEvent.KEYCODE_MEDIA_PLAY));
        assertEquals(List.of(), RecordingInput.INJECTED);
    }

    @Test
    public void pauseAndOtherKeysAreStillInjected() {
        press(KeyEvent.KEYCODE_MEDIA_PAUSE);
        press(KeyEvent.KEYCODE_BACK);
        assertEquals(List.of(KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_BACK), RecordingInput.INJECTED);
    }
}
