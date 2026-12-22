package com.jinyule.mirror.sender;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Protocol;

/**
 * 编码输出到当前连接的闸门（纯 Java，便于单测）：缓存最近的 VIDEO_FORMAT 和 SPS/PPS，接上新去向时补发。
 * <p>
 * 检视 m4：接上新去向时编码器正等着按新能力重建（例如切换到能力不同的电视），缓存的是旧参数，不补发；
 * 旧编码器退出前可能还会吐出的 SPS/PPS 和帧也挡住，直到重建后的第一份格式到来才放行。这样新电视
 * 收到的第一份 VIDEO_FORMAT 就是按它的能力生成的。所有方法线程安全，回调在锁内调用、实现不能阻塞。
 */
final class SinkGate {
    private final Object lock = new Object();
    private VideoPipeline.Sink sink;
    private KeyValues cachedFormat;
    private byte[] cachedConfig;
    /** 去向已接上，但要等下一份格式才放行。 */
    private boolean holding;

    /**
     * 接上（或断开，传 null）输出去向。
     *
     * @param stale   编码器正等着重建（缓存的格式马上作废）
     * @param bitrate 补发格式里写的当前码率（≤0 时沿用缓存里的）
     * @return 是否补发了缓存（没补发时去向要等重建后的新格式）
     */
    boolean attach(VideoPipeline.Sink s, boolean stale, int bitrate) {
        synchronized (lock) {
            sink = s;
            holding = s != null && stale;
            if (s == null || holding) return false;
            if (cachedFormat != null) {
                if (bitrate > 0) cachedFormat.put("bitrate", bitrate);
                s.onVideoFormat(cachedFormat);
            }
            if (cachedConfig != null) s.onVideoData(cachedConfig, Protocol.FLAG_CODEC_CONFIG, 0);
            return cachedFormat != null;
        }
    }

    void format(KeyValues kv) {
        synchronized (lock) {
            cachedFormat = kv;
            cachedConfig = null;
            holding = false;
            if (sink != null) sink.onVideoFormat(kv);
        }
    }

    void config(byte[] data) {
        synchronized (lock) {
            cachedConfig = data;
            if (sink != null && !holding) sink.onVideoData(data, Protocol.FLAG_CODEC_CONFIG, 0);
        }
    }

    void frame(byte[] data, int flags, long ptsUs) {
        synchronized (lock) {
            if (sink != null && !holding) sink.onVideoData(data, flags, ptsUs);
        }
    }

    /** 单测用。 */
    boolean holding() {
        synchronized (lock) {
            return holding;
        }
    }
}
