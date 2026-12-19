// 部分写法参照 scrcpy v5.1（Copyright (C) 2018 Genymobile，Copyright (C) 2018-2026 Romain Vimont，Apache-2.0）
// https://github.com/Genymobile/scrcpy/tree/v5.1 的 server/src/main/java/com/genymobile/scrcpy/video/NewDisplayCapture.java、wrappers/DisplayManager.java，按镜投需要重新编写、有修改；详见仓库根目录 THIRD_PARTY_NOTICES.md。
package com.local.mirror.sender.vd;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Handler;
import android.os.PowerManager;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.Surface;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * shell 进程里的可信虚拟屏（scrcpy NewDisplayCapture 的做法：用 com.android.shell 身份的 Context 构造
 * DisplayManager，再调公开的 createVirtualDisplay）。只在 VdShellService 的锁内调用。
 */
@SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi"})
final class ShellDisplay {
    private static final String TAG = "镜投.虚拟屏服务";
    static final String NAME = "镜投虚拟屏";

    interface ChangeListener {
        void onChanged(int displayId, int width, int height, int rotation, int dpi, boolean on);
    }

    private final DisplayManager dm;
    private final Context context;
    private final Handler handler;
    private final ChangeListener changeListener;
    private volatile VirtualDisplay vd;
    private volatile int displayId = -1;
    private VirtualDisplay preview;
    private PowerManager.WakeLock displayWakeLock;
    private ShellKeepAwake keepAwake;
    private int flags;
    private int lastW, lastH, lastRot, lastDpi;
    private boolean lastOn;

    private final DisplayManager.DisplayListener listener = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int displayId) {
        }

        @Override
        public void onDisplayRemoved(int displayId) {
        }

        @Override
        public void onDisplayChanged(int displayId) {
            VirtualDisplay v = vd;
            if (v != null && v.getDisplay().getDisplayId() == displayId) report(false);
        }
    };

    ShellDisplay(Context shellContext, Handler handler, ChangeListener changeListener) throws ReflectiveOperationException {
        Constructor<DisplayManager> c = DisplayManager.class.getDeclaredConstructor(Context.class);
        c.setAccessible(true);
        dm = c.newInstance(shellContext);
        context = shellContext;
        this.handler = handler;
        this.changeListener = changeListener;
    }

    int create(Surface surface, int w, int h, int dpi, int flags) throws VdError.VdException {
        release();
        VirtualDisplay v;
        try {
            v = dm.createVirtualDisplay(NAME, w, h, dpi, surface, flags);
        } catch (SecurityException e) {
            throw new VdError.VdException(VdError.SECURITY, e.getMessage(), e);
        } catch (RuntimeException e) {
            throw new VdError.VdException(VdError.CREATE_DISPLAY_FAILED, e.getMessage(), e);
        }
        if (v == null) throw new VdError.VdException(VdError.CREATE_DISPLAY_FAILED, "createVirtualDisplay 返回 null");
        vd = v;
        this.flags = flags;
        dm.registerDisplayListener(listener, handler);
        int id = v.getDisplay().getDisplayId();
        displayId = id;
        Log.i(TAG, "建立虚拟屏 id " + id + " " + w + "x" + h + "/" + dpi + " " + VdParams.flagsText(flags));
        report(true);
        keepDisplayAwake(v.getDisplay());
        return id;
    }

    @SuppressLint({"MissingPermission", "WakelockTimeout"}) // shell 有 WAKE_LOCK，释放随虚拟屏生命周期。
    @SuppressWarnings("deprecation") // AOSP 虚拟设备使用绑定 displayId 的屏幕锁。
    private void keepDisplayAwake(Display display) {
        int id = display.getDisplayId();
        if (id <= Display.DEFAULT_DISPLAY || (flags & VdParams.FLAG_OWN_DISPLAY_GROUP) == 0) {
            Log.i(TAG, "屏 " + id + " 无独立电源组，跳过虚拟屏保活");
            return;
        }
        try {
            int ownGroup = Display.class.getField("FLAG_OWN_DISPLAY_GROUP").getInt(null);
            if ((display.getFlags() & ownGroup) == 0) {
                Log.i(TAG, "系统未分配独立电源组，跳过虚拟屏 " + id + " 保活");
                return;
            }
            // OriginOS 锁屏时不认屏幕 WakeLock，靠定时报用户活动保活（见 ShellKeepAwake）。
            if (keepAwake == null) keepAwake = ShellKeepAwake.create(handler);
            if (keepAwake != null) keepAwake.start(id);
            Context shell = context.createPackageContext(ShellEnv.SHELL_PACKAGE, 0);
            PowerManager power = shell.getSystemService(PowerManager.class);
            Method createLock = PowerManager.class.getMethod("newWakeLock", int.class, String.class, int.class);
            PowerManager.WakeLock wakeLock = (PowerManager.WakeLock) createLock.invoke(power,
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK, "Mirror:VirtualDisplay:" + id, id);
            wakeLock.acquire();
            displayWakeLock = wakeLock;
            Log.i(TAG, "已取得虚拟屏 " + id + " 的 WakeLock");
        } catch (ReflectiveOperationException | PackageManager.NameNotFoundException | RuntimeException e) {
            Log.w(TAG, "虚拟屏 " + id + " 无法按显示屏保活", e);
        }
    }

    void setSurface(Surface surface, int w, int h, int dpi) throws VdError.VdException {
        VirtualDisplay v = requireVd();
        if (surface != null) v.resize(w, h, dpi);
        v.setSurface(surface);
    }

    int displayId() {
        return displayId;
    }

    VirtualDisplay requireVd() throws VdError.VdException {
        VirtualDisplay v = vd;
        if (v == null) throw new VdError.VdException(VdError.NO_DISPLAY, null);
        return v;
    }

    /** 读逻辑尺寸和旋转，变了（或 force）就通知。 */
    private void report(boolean force) {
        VirtualDisplay v = vd;
        if (v == null) return;
        Display d = v.getDisplay();
        DisplayMetrics m = new DisplayMetrics();
        d.getRealMetrics(m);
        int rot = d.getRotation();
        boolean on = d.getState() != Display.STATE_OFF;
        if (!force && m.widthPixels == lastW && m.heightPixels == lastH && rot == lastRot
                && m.densityDpi == lastDpi && lastOn == on) return;
        lastOn = on;
        lastW = m.widthPixels;
        lastH = m.heightPixels;
        lastRot = rot;
        lastDpi = m.densityDpi;
        Log.i(TAG, "虚拟屏 " + d.getDisplayId() + " 逻辑尺寸 " + lastW + "x" + lastH + " 旋转 " + rot * 90 + "°");
        changeListener.onChanged(d.getDisplayId(), lastW, lastH, rot, lastDpi, on);
    }

    /**
     * 预览：把虚拟屏镜像到另一个 Surface。用隐藏静态方法 DisplayManager.createVirtualDisplay(name, w, h,
     * displayIdToMirror, surface)（Android 14 起有，scrcpy 用同一个），shell 有 CAPTURE_VIDEO_OUTPUT。
     */
    boolean setPreview(Surface surface, int w, int h) throws VdError.VdException {
        if (preview != null) {
            preview.release();
            preview = null;
        }
        if (surface == null) return true;
        VirtualDisplay v = requireVd();
        if (!ShellEnv.atLeast(34)) return false;
        try {
            Object r = ShellEnv.invoke(null, DisplayManager.class, "createVirtualDisplay",
                    new Class<?>[] {String.class, int.class, int.class, int.class, Surface.class},
                    NAME + "-预览", w, h, v.getDisplay().getDisplayId(), surface);
            preview = (VirtualDisplay) r;
            return preview != null;
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "建预览镜像失败", e);
            return false;
        }
    }

    @SuppressLint("MissingPermission") // 只有 shell UserService 持有此 WakeLock。
    void release() {
        displayId = -1;
        try {
            if (preview != null) {
                preview.release();
                preview = null;
            }
            VirtualDisplay v = vd;
            vd = null;
            if (v != null) {
                dm.unregisterDisplayListener(listener);
                Log.i(TAG, "释放虚拟屏 " + v.getDisplay().getDisplayId());
                v.release();
            }
            lastW = lastH = lastRot = lastDpi = 0;
        } finally {
            if (keepAwake != null) keepAwake.stop();
            PowerManager.WakeLock wakeLock = displayWakeLock;
            displayWakeLock = null;
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
                Log.i(TAG, "已释放虚拟屏 WakeLock");
            }
        }
    }

    String describe() {
        VirtualDisplay v = vd;
        if (v == null) return "无虚拟屏";
        return "虚拟屏 " + v.getDisplay().getDisplayId() + " 逻辑 " + lastW + "x" + lastH + " 旋转 " + lastRot * 90 + "° "
                + lastDpi + "dpi " + VdParams.flagsText(flags) + (preview != null ? " 有预览" : "");
    }
}
