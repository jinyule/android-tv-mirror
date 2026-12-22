package com.jinyule.mirror.sender;

import android.view.Surface;

/**
 * 视频画面来源：把要投的内容画进编码管线给的 Surface，并报告内容尺寸（为虚拟屏模式预留的接口）。
 * <p>
 * 默认实现 {@link ProjectionFrameSource}：镜像整个屏幕（MediaProjection.createVirtualDisplay，按默认显示的尺寸和旋转）。
 * 虚拟屏模式可以换成自建的 VirtualDisplay，编码、拥塞控制、协议都不用动。
 * <p>
 * 线程：{@link #start}、{@link #refresh}、{@link #stop} 在主线程；{@link #bind}、{@link #release} 在编码线程；
 * 尺寸读取任意线程。形状和 WP-V 的 VirtualDisplaySource 对齐（WP-V-design §9）：编码器重建时 Surface 不变、不用重新绑定；
 * 源尺寸变了用同一个 Surface 和新尺寸再 bind 一次。
 */
interface FrameSource {
    /** 源尺寸可能变了（主线程回调）；编码管线收到后调 {@link #refresh} 确认，再决定是否重建编码器。 */
    interface Listener {
        void onSourceChanged(String why);
    }

    /** 读一次源尺寸，开始监听变化。 */
    void start(Listener listener);

    /** 重新读一次源尺寸；变了返回 true。 */
    boolean refresh();

    /** 当前源宽度（像素，已按旋转换算）。 */
    int width();

    /** 当前源高度（像素，已按旋转换算）。 */
    int height();

    /** 当前旋转角度（0 / 90 / 180 / 270，写进 VIDEO_FORMAT）。 */
    int rotationDeg();

    /**
     * 把内容画到 surface，输出 width×height 像素、densityDpi：第一次调用时建显示，之后只改尺寸
     * （Android 14+ 同一个 MediaProjection 只能 createVirtualDisplay 一次）。
     *
     * @return 显示的 displayId，不知道时返回 -1
     */
    int bind(Surface surface, int width, int height, int densityDpi);

    /** 独立屏的 Surface 大小由来源固定，电视的能力变化只改变编码输出。 */
    default boolean fixedSurfaceSize() { return false; }

    default void onBlackSample(boolean black, long nowNs) {}

    default float[] constrainCrop(float[] detected) { return detected; }

    /** 停止监听（编码管线停止时）。 */
    void stop();

    /**
     * 编码线程退出前调用：之后不再往 surface 输出（surface 随即被释放）。默认实现释放 VirtualDisplay；
     * 虚拟屏模式的实现可以只是暂停输出（bindSurface(null)），虚拟屏本身由 {@link CaptureSources#release} 销毁。
     */
    void release();
}
