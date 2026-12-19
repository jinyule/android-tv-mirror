// 部分写法参照 scrcpy v5.1（Copyright (C) 2018 Genymobile，Copyright (C) 2018-2026 Romain Vimont，Apache-2.0）
// https://github.com/Genymobile/scrcpy/tree/v5.1 的 server/src/main/java/com/genymobile/scrcpy/wrappers/PowerManager.java（--keep-active），按镜投需要重新编写、有修改；详见仓库根目录 THIRD_PARTY_NOTICES.md。
package com.local.mirror.sender.vd;

import android.annotation.SuppressLint;
import android.os.Handler;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;

import java.lang.reflect.Method;

/**
 * 虚拟屏保活（照 scrcpy --keep-active，Apache-2.0）：投屏期间每 4 秒对虚拟屏所在电源组报一次用户活动。
 *
 * <p>原因：OriginOS 的 PowerManagerService 在锁屏界面显示时不认屏幕 WakeLock（isBeingKeptAwakeLocked），
 * 只认用户活动；锁屏后 WindowManager 把用户活动超时压到约 7 秒，虚拟屏的电源组随后转 DOZING，
 * 屏上的应用被停止、视频暂停。IPowerManager.userActivity(displayId, …) 只作用于该屏所在的电源组，
 * 主屏照常熄灭。只在虚拟屏有独立电源组时启用（否则会顶住主屏）。电源组已不可交互时，
 * 用 wakeUpWithDisplayId 只唤醒该组；系统不支持时降级为只报用户活动并记日志。
 *
 * <p>只在 {@link VdShellService} 的 shell 进程里用；进程退出后自然停止。
 */
@SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi"})
final class ShellKeepAwake {
    private static final String TAG = "镜投.虚拟屏服务";
    static final long INTERVAL_MS = 4000;
    /** PowerManager.USER_ACTIVITY_EVENT_OTHER */
    private static final int EVENT_OTHER = 0;
    /** PowerManager.WAKE_REASON_UNKNOWN（不用 APPLICATION，避免 OriginOS 的防误触拦截）。 */
    private static final int WAKE_REASON_UNKNOWN = 0;

    private final Handler handler;
    private final Object power;
    private final Method userActivity;
    private final Method isInteractive;
    private final Method wakeUp;
    private volatile int displayId = -1;
    private boolean lastInteractive = true;
    private long lastErrorLogMs;
    private final Runnable tick = this::tick;

    private ShellKeepAwake(Handler handler, Object power, Method userActivity, Method isInteractive, Method wakeUp) {
        this.handler = handler;
        this.power = power;
        this.userActivity = userActivity;
        this.isInteractive = isInteractive;
        this.wakeUp = wakeUp;
    }

    /** 系统不支持按屏报用户活动时返回 null（调用方降级为不保活）。 */
    static ShellKeepAwake create(Handler handler) {
        if (!ShellEnv.atLeast(31)) {
            Log.i(TAG, "Android 12 以下没有按屏的 userActivity，不做虚拟屏保活");
            return null;
        }
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            IBinder b = (IBinder) sm.getMethod("getService", String.class).invoke(null, "power");
            Class<?> stub = Class.forName("android.os.IPowerManager$Stub");
            Object power = stub.getMethod("asInterface", IBinder.class).invoke(null, b);
            Class<?> cls = power.getClass();
            Method ua = cls.getMethod("userActivity", int.class, long.class, int.class, int.class);
            Method inter = null;
            Method wake = null;
            try {
                inter = cls.getMethod("isDisplayInteractive", int.class);
                wake = cls.getMethod("wakeUpWithDisplayId", long.class, int.class, String.class, String.class, int.class);
            } catch (NoSuchMethodException e) {
                Log.i(TAG, "系统没有按屏唤醒接口，虚拟屏保活只报用户活动: " + e.getMessage());
            }
            return new ShellKeepAwake(handler, power, ua, inter, wake);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "取 IPowerManager 失败，不做虚拟屏保活", e);
            return null;
        }
    }

    /** 开始保活；调用方已确认 id 是有独立电源组的虚拟屏。 */
    void start(int id) {
        handler.removeCallbacks(tick);
        displayId = id;
        lastInteractive = true;
        Log.i(TAG, "虚拟屏 " + id + " 开始保活（每 " + INTERVAL_MS + "ms 报用户活动）");
        handler.post(tick);
    }

    void stop() {
        int id = displayId;
        displayId = -1;
        handler.removeCallbacks(tick);
        if (id >= 0) Log.i(TAG, "虚拟屏 " + id + " 停止保活");
    }

    private void tick() {
        int id = displayId;
        if (id < 0) return;
        long now = SystemClock.uptimeMillis();
        try {
            if (isInteractive != null && wakeUp != null) {
                boolean interactive = (boolean) isInteractive.invoke(power, id);
                if (!interactive) {
                    if (lastInteractive) Log.w(TAG, "虚拟屏 " + id + " 的电源组已不可交互，按屏唤醒");
                    // 再确认一次仍是当前虚拟屏（已释放的屏系统会找不到电源组，不会落到主屏）。
                    if (displayId == id) wakeUp.invoke(power, now, WAKE_REASON_UNKNOWN, "镜投虚拟屏保活", ShellEnv.SHELL_PACKAGE, id);
                } else if (!lastInteractive) {
                    Log.i(TAG, "虚拟屏 " + id + " 的电源组已恢复可交互");
                }
                lastInteractive = interactive;
            }
            if (displayId == id) userActivity.invoke(power, id, now, EVENT_OTHER, 0);
        } catch (ReflectiveOperationException | RuntimeException e) {
            if (now - lastErrorLogMs > 60_000) {
                lastErrorLogMs = now;
                Log.w(TAG, "虚拟屏 " + id + " 保活失败", e);
            }
        }
        if (displayId == id) handler.postDelayed(tick, INTERVAL_MS);
    }
}
