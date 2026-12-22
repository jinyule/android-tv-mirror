package com.jinyule.mirror.sender;

/** 视频采集 + 编码（实现是 {@link VideoPipeline}，单测用假实现）。会话只经这个接口操作编码器。 */
interface VideoSource {
    void attach(VideoPipeline.Sink sink);

    void setLimits(int maxFps, int maxLong, int maxShort);

    void setKeyFrameInterval(long us);

    void setBitrate(int bps);

    void requestKeyFrame();

    default void onContentGeometryChanged() {}

    void setFit(String fit);

    void setAutoCrop(boolean on);

    void start();

    void stop();

    float fps();

    String sizeText();

    /** 整屏投：画面连续纯黑了多久（毫秒），0 = 不黑或不检测（BEHAVIOR-SPEC 第 53 节）。 */
    default long blackForMs() { return 0; }
}
