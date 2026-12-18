package com.local.mirror.sender.vd;

import android.annotation.SuppressLint;
import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.os.Handler;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Display;
import android.view.Surface;

import java.lang.reflect.Constructor;

/**
 * shell 进程里的可信虚拟屏（scrcpy NewDisplayCapture 的做法：用 com.android.shell 身份的 Context 构造
 * DisplayManager，再调公开的 createVirtualDisplay）。只在 VdShellService 的锁内调用。
 */
@SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi"})
final class ShellDisplay {
    private static final String TAG = "镜投.虚拟屏服务";
    static final String NAME = "镜投虚拟屏";

    interface ChangeListener {
        void onChanged(int displayId, int width, int height, int rotation, int dpi);
    }

    private final DisplayManager dm;
    private final Handler handler;
    private final ChangeListener changeListener;
    private VirtualDisplay vd;
    private VirtualDisplay preview;
    private int flags;
    private int lastW, lastH, lastRot, lastDpi;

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
        Log.i(TAG, "建立虚拟屏 id " + id + " " + w + "x" + h + "/" + dpi + " " + VdParams.flagsText(flags));
        report(true);
        return id;
    }

    void setSurface(Surface surface, int w, int h, int dpi) throws VdError.VdException {
        VirtualDisplay v = requireVd();
        if (surface != null) v.resize(w, h, dpi);
        v.setSurface(surface);
    }

    int displayId() {
        VirtualDisplay v = vd;
        return v != null ? v.getDisplay().getDisplayId() : -1;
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
        if (!force && m.widthPixels == lastW && m.heightPixels == lastH && rot == lastRot && m.densityDpi == lastDpi) return;
        lastW = m.widthPixels;
        lastH = m.heightPixels;
        lastRot = rot;
        lastDpi = m.densityDpi;
        Log.i(TAG, "虚拟屏 " + d.getDisplayId() + " 逻辑尺寸 " + lastW + "x" + lastH + " 旋转 " + rot * 90 + "°");
        changeListener.onChanged(d.getDisplayId(), lastW, lastH, rot, lastDpi);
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

    void release() {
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
    }

    String describe() {
        VirtualDisplay v = vd;
        if (v == null) return "无虚拟屏";
        return "虚拟屏 " + v.getDisplay().getDisplayId() + " 逻辑 " + lastW + "x" + lastH + " 旋转 " + lastRot * 90 + "° "
                + lastDpi + "dpi " + VdParams.flagsText(flags) + (preview != null ? " 有预览" : "");
    }
}
