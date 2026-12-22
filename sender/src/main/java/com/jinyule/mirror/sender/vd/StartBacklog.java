package com.jinyule.mirror.sender.vd;

/**
 * AudioRecord 刚开始录时可能先一口气交出一段积压（读得比实时快），那段声音是过去的，送到电视只会先堆再被整段丢掉、
 * 听起来是破音（DAY2 问题 D）。开头 {@link #WINDOW_NS} 内按墙钟核对：留下的声音比墙钟多出 {@link #SLACK_US} 以上的
 * 块直接丢掉。纯逻辑，便于单测；只在采音线程里用。
 */
final class StartBacklog {
    /** 只看开头这么久。 */
    static final long WINDOW_NS = 1_000_000_000L;
    /** 允许领先墙钟多少（startRecording 本身要几十毫秒、HAL 一次交一个周期，这些不算积压）。 */
    static final long SLACK_US = 100_000L;

    private final long startNs;
    private final int rate;
    private long keptFrames;
    private long readFrames;
    private long maxAheadUs;
    private int dropped;
    private boolean done;

    /** @param startNs startRecording 返回时的 System.nanoTime() */
    StartBacklog(long startNs, int rate) {
        this.startNs = startNs;
        this.rate = rate;
    }

    /** 每读完一块调用；返回 true 表示这块是开头的积压，不要发。 */
    boolean drop(long nowNs, int blockFrames) {
        if (done) return false;
        long elapsedUs = (nowNs - startNs) / 1000;
        if (elapsedUs > WINDOW_NS / 1000) {
            done = true;
            return false;
        }
        readFrames += blockFrames;
        long readAheadUs = readFrames * 1_000_000L / rate - elapsedUs;
        if (readAheadUs > maxAheadUs) maxAheadUs = readAheadUs;
        long aheadUs = (keptFrames + blockFrames) * 1_000_000L / rate - elapsedUs;
        if (aheadUs > SLACK_US) {
            dropped++;
            return true;
        }
        keptFrames += blockFrames;
        return false;
    }

    /** 开头的窗口过完了（之后 {@link #drop} 恒为假）。 */
    boolean done() {
        return done;
    }

    int dropped() {
        return dropped;
    }

    /** 开头读到的声音最多领先墙钟多少（毫秒），即积压大小。 */
    long maxAheadMs() {
        return maxAheadUs / 1000;
    }

    /** 开头窗口里一共读到多少毫秒的声音。 */
    long readMs() {
        return readFrames * 1000L / rate;
    }
}
