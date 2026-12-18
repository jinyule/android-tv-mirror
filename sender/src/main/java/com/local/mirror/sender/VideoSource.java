package com.local.mirror.sender;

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
}
