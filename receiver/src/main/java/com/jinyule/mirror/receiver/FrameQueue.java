package com.jinyule.mirror.receiver;

import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.Protocol;

/**
 * 网络读线程 → 解码/播放线程之间的有界队列（环形数组，不在每帧分配节点）。
 * 元素可以是 {@link Message}，也可以是控制标记（格式变化等），标记与帧保持先后顺序。
 * put 永不阻塞：满了返回 false，由调用方决定丢弃策略，保证读线程不被解码器拖住。
 */
final class FrameQueue {
    private final Object[] items;
    private int head;
    private int size;
    private int wakeGeneration;

    FrameQueue(int capacity) {
        items = new Object[capacity];
    }

    synchronized boolean put(Object o) {
        if (size == items.length) return false;
        items[(head + size) % items.length] = o;
        size++;
        notifyAll();
        return true;
    }

    /** 取一个元素，最多等 timeoutMs 毫秒，超时或被 wakeAll 唤醒且仍为空时返回 null。 */
    synchronized Object poll(long timeoutMs) throws InterruptedException {
        if (size == 0 && timeoutMs > 0) {
            long deadline = System.nanoTime() / 1000000L + timeoutMs;
            int generation = wakeGeneration;
            while (size == 0 && generation == wakeGeneration) {
                long left = deadline - System.nanoTime() / 1000000L;
                if (left <= 0) break;
                wait(left);
            }
        }
        if (size == 0) return null;
        Object o = items[head];
        items[head] = null;
        head = (head + 1) % items.length;
        size--;
        return o;
    }

    synchronized int size() {
        return size;
    }

    /** 唤醒正在 poll 的线程（用于停止）。 */
    synchronized void wakeAll() {
        wakeGeneration++; // 区分显式唤醒和虚假唤醒，不影响下一次 poll
        notifyAll();
    }

    synchronized void clear() {
        for (int i = 0; i < size; i++) items[(head + i) % items.length] = null;
        head = 0;
        size = 0;
    }

    /** 队列中第一个和最后一个视频帧的 pts 跨度（微秒），不足两帧返回 0。 */
    synchronized long videoSpanUs() {
        long first = Long.MIN_VALUE;
        long last = Long.MIN_VALUE;
        for (int i = 0; i < size; i++) {
            Object o = items[(head + i) % items.length];
            if (o instanceof Message && isFrame((Message) o)) {
                long pts = ((Message) o).ptsUs;
                if (first == Long.MIN_VALUE) first = pts;
                last = pts;
            }
        }
        return first == Long.MIN_VALUE ? 0 : last - first;
    }

    /**
     * 丢弃最后一个关键帧之前的所有普通视频帧（保留标记和 CODEC_CONFIG，保持顺序）。
     * 返回丢掉的帧数；队列里没有关键帧时不丢，返回 0。
     */
    synchronized int dropBeforeLastKeyFrame() {
        int lastKey = -1;
        for (int i = size - 1; i >= 0; i--) {
            Object o = items[(head + i) % items.length];
            if (o instanceof Message && isFrame((Message) o)
                    && ((Message) o).hasFlag(Protocol.FLAG_KEY_FRAME)) {
                lastKey = i;
                break;
            }
        }
        if (lastKey <= 0) return 0;
        return compact(lastKey);
    }

    /** 丢弃所有普通视频帧（保留标记和 CODEC_CONFIG），返回丢掉的帧数。 */
    synchronized int dropAllFrames() {
        return compact(size);
    }

    /** 把下标 [0, end) 里的普通帧删掉，其余元素按原顺序保留。 */
    private int compact(int end) {
        int w = 0;
        int dropped = 0;
        for (int i = 0; i < size; i++) {
            Object o = items[(head + i) % items.length];
            boolean drop = i < end && o instanceof Message && isFrame((Message) o);
            if (drop) {
                dropped++;
            } else {
                items[(head + w) % items.length] = o;
                w++;
            }
        }
        for (int i = w; i < size; i++) items[(head + i) % items.length] = null;
        size = w;
        return dropped;
    }

    /** 是否为普通帧（视频的非 CODEC_CONFIG 帧，或音频块）。 */
    private static boolean isFrame(Message m) {
        if (m.type == Protocol.VIDEO_DATA) return !m.hasFlag(Protocol.FLAG_CODEC_CONFIG);
        return m.type == Protocol.AUDIO_DATA;
    }
}
