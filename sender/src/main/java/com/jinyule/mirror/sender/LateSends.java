package com.jinyule.mirror.sender;

/**
 * 数「声音晚发」的次数（BEHAVIOR-SPEC 第 53 节的「一停一停」），纯 Java：一条声音从入队到写完（或被丢掉）超过
 * {@link #LATE_US} 算晚；离上一条晚的不到 {@link #GAP_US} 的算同一次，所以一直堵着只算一次，由「持续吃力」管。
 * 没开声音时喂画面。只在连接的写线程上记，次数任意线程可读。
 */
final class LateSends {
    static final long LATE_US = 150_000;
    static final long GAP_US = 1_000_000;

    private long lastUs = Long.MIN_VALUE;
    private volatile long count;

    void sent(long enqueueUs, long doneUs) {
        if (doneUs - enqueueUs <= LATE_US) return;
        if (lastUs == Long.MIN_VALUE || doneUs - lastUs >= GAP_US) count++;
        lastUs = doneUs;
    }

    /** 从连上起一共几次。 */
    long count() {
        return count;
    }
}
