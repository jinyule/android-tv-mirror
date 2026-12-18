package com.local.mirror.sender;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjection;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;

import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.Protocol;

/** {@link MirrorSession.Env} 的 Android 实现：MediaProjection、VideoPipeline、AudioPipeline、DeviceHistory。 */
final class MirrorSessionAndroid implements MirrorSession.Env {
    private final Context context;
    private final MediaProjection projection;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile MirrorSession session;
    private volatile VideoPipeline video;

    private final MediaProjection.Callback projectionCallback = new MediaProjection.Callback() {
        @Override
        public void onStop() {
            MirrorSession s = session;
            if (s != null) s.onProjectionStopped();
        }

        @Override
        public void onCapturedContentResize(int width, int height) {
            VideoPipeline v = video;
            if (v != null) v.onCapturedContentResize(width, height);
        }
    };

    private MirrorSessionAndroid(Context context, MediaProjection projection) {
        this.context = context.getApplicationContext();
        this.projection = projection;
    }

    /** 建会话并注册 MediaProjection 回调（Android 14+ 要求 createVirtualDisplay 之前先注册）。 */
    static MirrorSession create(Context context, MediaProjection projection, Target target, String mode,
                                MirrorSession.Callback callback) {
        MirrorSessionAndroid env = new MirrorSessionAndroid(context, projection);
        MirrorSession s = new MirrorSession(env, target, mode, DeviceHistory.loadFit(context),
                DeviceHistory.loadResolution(context), DeviceHistory.loadAutoCrop(context), callback);
        env.session = s;
        projection.registerCallback(env.projectionCallback, env.main);
        return s;
    }

    @Override
    public long nowMs() {
        return SystemClock.elapsedRealtime();
    }

    @Override
    public long wallMs() {
        return System.currentTimeMillis();
    }

    @Override
    public KeyValues helloBase() {
        String name = Settings.Global.getString(context.getContentResolver(), Settings.Global.DEVICE_NAME);
        if (name == null || name.isEmpty()) name = Build.MODEL;
        return new KeyValues().put("proto", Protocol.VERSION).put("name", name).put("model", Build.MODEL)
                .put("sdk", Build.VERSION.SDK_INT).put("id", DeviceHistory.deviceId(context));
    }

    @Override
    public VideoSource createVideo(int initialBitrate, VideoPipeline.ErrorListener errors) {
        VideoPipeline v = new VideoPipeline(context, projection, initialBitrate, errors);
        video = v;
        return v;
    }

    @Override
    public AudioSlot.Capture createAudio() {
        return AudioPipeline.create(context, projection);
    }

    @Override
    public boolean hasAudioPermission() {
        return context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    public void saveFit(String fit) {
        DeviceHistory.saveFit(context, fit);
    }

    @Override
    public void remember(Target t, String tvId) {
        DeviceHistory.remember(context, t.nameIsAddress() ? null : t.name, t.host, t.port, tvId);
    }

    @Override
    public void learnTvId(Target t, String tvId) {
        DeviceHistory.onDiscovered(context, t.host, tvId, t.nameIsAddress() ? null : t.name);
    }

    @Override
    public void rename(Target t) {
        if (!t.nameIsAddress()) DeviceHistory.rename(context, t.host, t.port, t.name);
    }

    @Override
    public void releaseProjection() {
        try {
            projection.unregisterCallback(projectionCallback);
            projection.stop();
        } catch (Exception ignored) {
        }
    }
}
