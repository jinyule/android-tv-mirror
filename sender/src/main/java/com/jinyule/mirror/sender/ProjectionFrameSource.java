package com.jinyule.mirror.sender;

import android.content.Context;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.projection.MediaProjection;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Surface;

/**
 * {@link FrameSource} 的默认实现：镜像整个屏幕。源尺寸 = 默认显示的尺寸（按旋转换算，见 {@link DisplayGeometry}），
 * 显示变化、采集内容尺寸变化（Android 14+ 的 MediaProjection 回调）时通知编码管线；画面由
 * MediaProjection.createVirtualDisplay 画到编码管线给的 Surface（只建一次，之后 resize）。
 */
final class ProjectionFrameSource implements FrameSource {
    private static final String TAG = "镜投.视频";

    private final MediaProjection projection;
    private final DisplayManager displayManager;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final DisplayGeometry geometry = new DisplayGeometry();
    private volatile Listener listener;
    private volatile boolean stopped;
    private VirtualDisplay vd;

    private final DisplayManager.DisplayListener displayListener = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int displayId) {
        }

        @Override
        public void onDisplayRemoved(int displayId) {
        }

        @Override
        public void onDisplayChanged(int displayId) {
            if (displayId == Display.DEFAULT_DISPLAY) notifyChanged("显示变化");
        }
    };

    private final Runnable staleRecheck = () -> notifyChanged("复查显示尺寸");

    ProjectionFrameSource(Context context, MediaProjection projection) {
        this.projection = projection;
        this.displayManager = context.getApplicationContext().getSystemService(DisplayManager.class);
    }

    @Override
    public void start(Listener l) {
        listener = l;
        refresh();
        displayManager.registerDisplayListener(displayListener, mainHandler);
    }

    /** MediaProjection 回调告知被采集内容尺寸变化（Android 14+，任意线程）。 */
    void onCapturedContentResize(int w, int h) {
        mainHandler.post(() -> notifyChanged("采集内容尺寸 " + w + "x" + h));
    }

    private void notifyChanged(String why) {
        Listener l = listener;
        if (!stopped && l != null) l.onSourceChanged(why);
    }

    @Override
    public boolean refresh() {
        Display d = displayManager.getDisplay(Display.DEFAULT_DISPLAY);
        DisplayMetrics m = new DisplayMetrics();
        d.getRealMetrics(m);
        boolean changed = geometry.update(m.widthPixels, m.heightPixels, d.getRotation() * 90, SystemClock.elapsedRealtime());
        if (geometry.needsRecheck()) {
            mainHandler.removeCallbacks(staleRecheck);
            mainHandler.postDelayed(staleRecheck, DisplayGeometry.STALE_RECHECK_MS);
        }
        return changed;
    }

    @Override
    public int width() {
        return geometry.width();
    }

    @Override
    public int height() {
        return geometry.height();
    }

    @Override
    public int rotationDeg() {
        return geometry.rotationDeg();
    }

    @Override
    public int bind(Surface surface, int width, int height, int densityDpi) {
        if (vd == null) {
            vd = projection.createVirtualDisplay("镜投", width, height, densityDpi,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, null);
            if (vd == null) throw new IllegalStateException("createVirtualDisplay 返回 null");
        } else {
            vd.resize(width, height, densityDpi);
        }
        Display d = vd.getDisplay();
        return d == null ? -1 : d.getDisplayId();
    }

    @Override
    public void stop() {
        stopped = true;
        displayManager.unregisterDisplayListener(displayListener);
        mainHandler.removeCallbacks(staleRecheck);
    }

    @Override
    public void release() {
        if (vd != null) {
            vd.release();
            vd = null;
        }
        Log.i(TAG, "VirtualDisplay 已释放");
    }
}
