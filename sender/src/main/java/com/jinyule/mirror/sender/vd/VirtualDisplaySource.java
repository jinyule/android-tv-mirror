package com.jinyule.mirror.sender.vd;

import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

/**
 * 「虚拟屏源」：给会话（下一轮接入 MirrorSession）提供视频 Surface 绑定、PCM 回调和输入注入。
 * 期望的接口形状和线程约定见 WP-V-design.md 第 9 节。实现是 {@link ShizukuDisplaySource}。
 *
 * <p>线程：除 {@link #start} 外的方法都会做同步 binder 调用（毫秒级，startApp 最长约 1 秒），
 * 可以在任意非主线程调用，内部串行化；{@link Listener} 在构造时给的 Handler 线程上回调；
 * {@link PcmSink} 在「镜投-虚拟屏音频」线程上回调。
 */
public interface VirtualDisplaySource {
    interface Listener {
        /** 状态变化；进入 FAILED 时 error 非空。 */
        void onStateChanged(VdStateMachine.State state, VdError error);

        /** 虚拟屏逻辑尺寸或旋转变了（建屏后也会来一次）。Surface 尺寸不变，竖屏内容在 Surface 里左右补黑边。 */
        void onDisplayChanged(int displayId, int logicalW, int logicalH, int rotation, int dpi);

        default void onDisplayPowerChanged(boolean on) {}

        default void onAppChanged(String packageName, VdAppState.Location location, VdAppState.Playback playback) {}

        /** 音频采集停了（出错或被系统撤销）；视频继续。 */
        void onAudioStopped(VdError error, String detail);
    }

    /** PCM：s16le、48k、立体声，一般每块 10ms（1920 字节）；ptsUs 是 CLOCK_MONOTONIC 微秒（与视频同一时钟域）。 */
    interface PcmSink {
        void onPcm(byte[] pcm, long ptsUs);
    }

    /** 连接 Shizuku 并拉起 shell 侧服务（异步，到 READY 或 FAILED 时回调）。 */
    void start(Listener listener);

    VdStateMachine.State state();

    /**
     * 让虚拟屏渲染到 surface（第一次调用时建屏，之后只换 Surface / 改尺寸）。编码器重建时用新 Surface 再调一次；
     * 传 null 暂停输出。返回 displayId。
     */
    int bindSurface(Surface surface, int width, int height, int dpi) throws VdError.VdException;

    /** 手机上的小预览（虚拟屏的镜像），null 关闭。不支持时返回 false。 */
    boolean setPreviewSurface(Surface surface, int width, int height);

    /** 在虚拟屏上启动应用，返回启动的组件名。 */
    default String launchApp(String packageName) throws VdError.VdException {
        return launchApp(packageName, false);
    }

    /** @param reuseExisting 已有任务移到虚拟屏后就不再重新启动（再投、UserService 重绑后恢复用，真机走查 §6.3 第 7 条；用户 12-20 反馈） */
    String launchApp(String packageName, boolean reuseExisting) throws VdError.VdException;

    void parkApp(String packageName) throws VdError.VdException;

    void moveToDisplay(String packageName) throws VdError.VdException;

    /** 解绑失败的 UserService，允许下一次 start()。 */
    void resetService();

    /**
     * 刚断开的服务是乐观恢复中暂用、还没确认过的镜投助手（确认前又死了）：调用方把这次断开当成同一次重绑的回滚，
     * 不另算一次重绑（见 {@link VdServiceBinding#unconfirmedLoss()}）。在 {@link #resetService()} 之前问。
     */
    default boolean unconfirmedLoss() {
        return false;
    }

    /** 只采集该应用的声音（手机不外放）。 */
    void startAudio(String packageName, PcmSink sink) throws VdError.VdException;

    void stopAudio();

    /** 注入触控：坐标是 Surface 坐标（建屏时的宽高），内部按 {@link TouchMapper} 换成逻辑坐标；落在黑边里返回 false。 */
    boolean injectTouch(MotionEvent surfaceEvent);

    /** 注入按键（遥控器方向键、返回、媒体键等）。 */
    boolean injectKey(KeyEvent event);

    /** 助手连着、虚拟屏也在：这时按键没发出去，才是 App 自己不收。 */
    default boolean canReceiveKeys() {
        return true;
    }

    /** 当前的触控换算（随 onDisplayChanged 更新），没有虚拟屏时为 null。 */
    TouchMapper touchMapper();

    /**
     * 结束（按 {@link StopPlan}）：moveToPhone=true 把应用移回手机继续，否则先暂停、再把任务退到手机后台（不销毁，下次再投接着用）、最后释放虚拟屏。之后回到 READY，
     * 可以再建屏；服务进程保留，直到 {@link #close}。
     */
    void stop(boolean moveToPhone);

    /** 彻底关闭：stop(false) 后解绑，Shizuku 结束服务进程。 */
    void close();

    /** 调试用状态。 */
    String describe();
}
