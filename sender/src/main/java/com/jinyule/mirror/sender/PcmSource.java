package com.jinyule.mirror.sender;

/**
 * 声音 PCM 来源：48 kHz、s16le、立体声（{@link AudioPipeline#RATE} / {@link AudioPipeline#CHANNELS}），
 * 为虚拟屏模式预留的接口。默认实现 {@link PlaybackCapturePcmSource}：AudioPlaybackCapture 采集系统播放的声音。
 * <p>
 * 线程：{@link #start}、{@link #release} 在调用方线程；{@link #read}、{@link #timestamp} 在「镜投-音频采集」线程。
 */
interface PcmSource {
    void start();

    /** 阻塞读；返回读到的字节数，负数表示出错（采集线程随即结束）。 */
    int read(byte[] buf, int off, int len);

    /**
     * 采集时刻映射（和视频同一个单调时钟）：成功时 out[0] = 帧位置，out[1] = 该帧的采集时刻（纳秒），返回 true；
     * 拿不到时返回 false（按「刚读到的这一块在 10ms 前开始采集」推算）。
     */
    boolean timestamp(long[] out);

    /** 停止并释放；没 start 过也可以调。 */
    void release();
}
