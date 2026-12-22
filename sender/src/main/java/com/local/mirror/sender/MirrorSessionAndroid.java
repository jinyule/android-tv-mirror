package com.local.mirror.sender;

import android.content.Context;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;

import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.Protocol;

/**
 * {@link MirrorSession.Env} 的 Android 实现：采集来源（{@link CaptureSources}，默认 MediaProjection）、
 * VideoPipeline、AudioPipeline、DeviceHistory。
 */
final class MirrorSessionAndroid implements MirrorSession.Env {
    private final Context context;
    private final CaptureSources sources;

    private MirrorSessionAndroid(Context context, CaptureSources sources) {
        this.context = context.getApplicationContext();
        this.sources = sources;
    }

    /** 建会话；来源被系统停掉（锁屏、在状态栏停止共享）时结束会话。 */
    static MirrorSession create(Context context, CaptureSources sources, Target target, String mode,
                                MirrorSession.Callback callback) {
        MirrorSessionAndroid env = new MirrorSessionAndroid(context, sources);
        MirrorSession s = new MirrorSession(env, target, mode, DeviceHistory.loadFit(context),
                DeviceHistory.loadResolution(context), DeviceHistory.loadAutoCrop(context), callback);
        sources.setListener(s::onProjectionStopped);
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
    public KeyValues helloBase() { return helloBase(context); }

    @Override
    public void signHello(KeyValues hello, Target t) { TvTrust.sign(context, hello, t.host, t.port); }

    @Override
    public void tvAccepted(String host, int port, KeyValues ack) { TvTrust.accepted(context, host, port, ack); }

    @Override
    public void tvRejected(Target t, Connection.RejectedException e) { TvTrust.rejected(context, t.host, t.port, e); }

    static KeyValues helloBase(Context context) {
        return new KeyValues().put("proto", Protocol.VERSION).put("name", deviceName(context)).put("model", Build.MODEL)
                .put("sdk", Build.VERSION.SDK_INT).put("id", DeviceHistory.deviceId(context));
    }

    static String deviceName(Context context) {
        String name = Settings.Global.getString(context.getContentResolver(), Settings.Global.DEVICE_NAME);
        return name == null || name.isEmpty() ? Build.MODEL : name;
    }

    @Override
    public VideoSource createVideo(int initialBitrate, VideoPipeline.ErrorListener errors) {
        return new VideoPipeline(context, sources.createFrameSource(), initialBitrate, errors);
    }

    @Override
    public AudioSlot.Capture createAudio() {
        return sources.createAudio();
    }

    @Override
    public boolean hasAudioPermission() {
        return sources.hasAudioPermission();
    }

    @Override
    public void saveFit(String fit) {
        DeviceHistory.saveFit(context, fit);
    }

    @Override
    public void saveMode(String mode) {
        DeviceHistory.saveMode(context, mode);
    }

    @Override
    public void remember(Target t, String tvId) {
        DeviceHistory.remember(context, t.nameIsAddress() ? null : t.name, t.host, t.port, tvId);
    }

    @Override
    public void learnTvId(Target t, String tvId) {
        DeviceHistory.onDiscovered(context, t.host, t.port, tvId, t.nameIsAddress() ? null : t.name);
    }

    @Override
    public void rename(Target t) {
        if (!t.nameIsAddress()) DeviceHistory.rename(context, t.host, t.port, t.name);
    }

    /** 屏幕亮着而且没锁屏（锁屏、息屏时画面黑不是 App 不让录）。 */
    @Override
    public boolean screenUsable() {
        android.app.KeyguardManager km = context.getSystemService(android.app.KeyguardManager.class);
        android.os.PowerManager pm = context.getSystemService(android.os.PowerManager.class);
        return (km == null || !km.isKeyguardLocked()) && (pm == null || pm.isInteractive());
    }

    @Override
    public boolean mediaPlaying() {
        android.media.AudioManager am = context.getSystemService(android.media.AudioManager.class);
        return am != null && am.isMusicActive();
    }

    @Override
    public boolean appInFront() {
        return com.local.mirror.sender.a11y.A11yAssist.appVisible();
    }

    @Override
    public MirrorSession.VdSource vd() {
        return sources instanceof VdCaptureSources ? (VdCaptureSources) sources : null;
    }

    @Override
    public void releaseProjection() {
        sources.release();
    }
}
