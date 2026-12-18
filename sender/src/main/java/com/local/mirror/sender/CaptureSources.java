package com.local.mirror.sender;

/**
 * 一次投屏的采集来源（为虚拟屏模式预留）：视频画面 {@link FrameSource}、声音 {@link PcmSource}，以及来源被系统停掉的通知。
 * 默认实现 {@link ProjectionCaptureSources}：MediaProjection 镜像整屏 + AudioPlaybackCapture。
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

    /** 建声音来源；没有权限或失败返回 null（只投画面）。 */
    PcmSource createPcmSource();

    /** 现在有没有采集声音需要的权限（A28 c 判断要不要中途接上声音）。 */
    boolean hasAudioPermission();

    /** 会话结束：注销回调、停止底层采集（MediaProjection.stop）。 */
    void release();
}
