package com.jinyule.mirror.receiver;

import android.view.Surface;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;

/**
 * 视频输出管线的公共接口：
 * {@link VideoPipeline}（MediaCodec → Surface，经 SurfaceFlinger 合成，本机上限 30fps）和
 * {@link HiVoVideoPipeline}（MediaPlayer/HiMediaPlayer → 海思视频层，60Hz）。
 * 读线程只调用 {@link #onFormat}/{@link #enqueue}，两者都不能阻塞。
 */
interface VideoSink {
    void start();

    void stop();

    /** UI 线程调用；传 null 表示 Surface 被销毁，返回前要停止使用旧 Surface。 */
    void setSurface(Surface s);

    int queueSize();

    /** 已交给解码/播放器但还没显示的帧数（估计）。 */
    long inDecoder();

    void onFormat(KeyValues kv);

    void enqueue(Message m);
}
