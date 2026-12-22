package com.jinyule.mirror.sender;

/**
 * 一次投屏的采集来源（为虚拟屏模式预留）：视频画面 {@link FrameSource}、声音 {@link AudioSlot.Capture}，以及来源被系统停掉的通知。
 * 默认实现 {@link ProjectionCaptureSources}：MediaProjection 镜像整屏 + AudioPlaybackCapture（拉取式 {@link PcmSource}
 * 经 {@link AudioPipeline} 切块）。推送式的来源（WP-V 的 startAudio(pkg, PcmSink)）直接实现 AudioSlot.Capture：
 * setSink 记下 sink、start 开始推、stop 停。会话结束先停视频，再由 AudioSlot 摘掉 sink 并调用
 * {@link AudioSlot.Capture#endSession()}，最后 {@link #release}。虚拟屏适配器可覆写 endSession，
 * 由 release 统一执行 StopPlan，确保虚拟屏销毁之后才撤掉音频策略。
 * {@link MirrorSessionAndroid} 只通过这个接口取来源，{@link MirrorSession} 本身不依赖它。
 */
interface CaptureSources {
    interface Listener {
        /**
         * 来源被系统停掉了（MediaProjection.Callback.onStop：锁屏、在状态栏停止共享……）。
         *
         * @param screenOff 当时屏幕已关（按锁屏处理，否则按「在状态栏停止了共享」处理，IMPL-SPEC §6.6）
         */
        void onCaptureStopped(boolean screenOff);
    }

    /** 设置来源停止的回调（建会话时设一次）。 */
    void setListener(Listener listener);

    /** 建视频来源（每次会话一次）。 */
    FrameSource createFrameSource();

    /** 建声音采集（每块 10ms、s16le 48k 立体声，pts 为 MONOTONIC 微秒）；没有权限或失败返回 null（只投画面）。 */
    AudioSlot.Capture createAudio();

    /** 现在有没有采集声音需要的权限（A28 c 判断要不要中途接上声音）。 */
    boolean hasAudioPermission();

    /** 会话结束：注销回调、停止底层采集（MediaProjection.stop）。 */
    void release();
}
