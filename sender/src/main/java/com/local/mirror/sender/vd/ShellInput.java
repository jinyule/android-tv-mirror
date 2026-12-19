// 部分写法参照 scrcpy v5.1（Copyright (C) 2018 Genymobile，Copyright (C) 2018-2026 Romain Vimont，Apache-2.0）
// https://github.com/Genymobile/scrcpy/tree/v5.1 的 server/src/main/java/com/genymobile/scrcpy/wrappers/InputManager.java，按镜投需要重新编写、有修改；详见仓库根目录 THIRD_PARTY_NOTICES.md。
package com.local.mirror.sender.vd;

import android.annotation.SuppressLint;
import android.content.Context;
import android.hardware.input.InputManager;
import android.util.Log;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.lang.reflect.Method;

/** shell 进程里把触控 / 按键注入到虚拟屏（INJECT_EVENTS，shell 有；scrcpy wrappers/InputManager 的做法）。 */
@SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi"})
final class ShellInput {
    private static final String TAG = "镜投.虚拟屏服务";
    /** InputManager.INJECT_INPUT_EVENT_MODE_ASYNC */
    private static final int MODE_ASYNC = 0;

    private final InputManager im;
    private final Method inject;
    private final Method setDisplayId;
    private long lastErrorLogMs;

    ShellInput(Context shellContext) throws ReflectiveOperationException {
        im = shellContext.getSystemService(InputManager.class);
        inject = InputManager.class.getMethod("injectInputEvent", InputEvent.class, int.class);
        setDisplayId = InputEvent.class.getMethod("setDisplayId", int.class);
    }

    boolean injectMotion(MotionEvent e, int displayId) {
        if (e.getSource() == 0 || e.getSource() == InputDevice.SOURCE_UNKNOWN) e.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        return inject(e, displayId);
    }

    boolean injectKey(KeyEvent e, int displayId) {
        KeyEvent k = e;
        if (e.getSource() == 0 || e.getSource() == InputDevice.SOURCE_UNKNOWN) {
            k = new KeyEvent(e.getDownTime(), e.getEventTime(), e.getAction(), e.getKeyCode(), e.getRepeatCount(),
                    e.getMetaState(), KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
        }
        return inject(k, displayId);
    }

    private boolean inject(InputEvent e, int displayId) {
        try {
            setDisplayId.invoke(e, displayId);
            return (boolean) inject.invoke(im, e, MODE_ASYNC);
        } catch (ReflectiveOperationException | RuntimeException ex) {
            long now = System.currentTimeMillis();
            if (now - lastErrorLogMs > 3000) {
                lastErrorLogMs = now;
                Log.w(TAG, "注入失败", ex);
            }
            return false;
        }
    }
}
