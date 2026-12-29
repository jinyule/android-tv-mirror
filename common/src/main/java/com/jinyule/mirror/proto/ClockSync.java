package com.jinyule.mirror.proto;

/**
 * NTP 式时钟同步。由发起 PING 的一方使用：
 * t1 = 本方发出 PING，t2 = 对方收到，t3 = 对方发出 PONG，t4 = 本方收到 PONG。
 * offset = 对方时钟 - 本方时钟 ≈ ((t2 - t1) + (t3 - t4)) / 2，rtt = (t4 - t1) - (t3 - t2)。
 * 取最近 WINDOW 个样本中 RTT 最小的那个，过滤掉排队造成的偏差。非线程安全，调用方自行同步。
 */
public final class ClockSync {
    public static final int WINDOW = 16;
    /** RTT 超过 max(3×窗口最小 RTT, 窗口最小 RTT + 10ms) 的样本视为排队污染，丢弃。 */
    public static final long OUTLIER_MARGIN_US = 10_000L;
    /**
     * 连续丢弃这么多个样本后，强制收下下一个。
     * 这样路径 RTT 真的变大时（如漫游），窗口最终会被新样本替换；持续拥塞期间约每 9 个才收 1 个，好样本能在窗口里保留 2 分钟以上（按每秒 1 次 PING）。
     */
    public static final int MAX_CONSECUTIVE_REJECTS = 8;

    private final long[] offsets = new long[WINDOW];
    private final long[] rtts = new long[WINDOW];
    private int count;
    private int next;
    private int rejects;

    /**
     * 加入一个样本，返回该样本的 RTT（微秒）。
     * 同钟时间倒退、四个时间差中有任一个超出 long 或 RTT 为负时返回 -1，不改变窗口或连续丢弃计数。
     * 排队污染也返回 -1，但计入连续丢弃次数。
     * 拥塞时 PONG 会排在积压的媒体数据后面，RTT 和偏移都会严重失真，所以要过滤。
     */
    public long addSample(long t1, long t2, long t3, long t4) {
        long elapsed = t4 - t1;
        long processing = t3 - t2;
        if (t4 < t1 || t3 < t2 || elapsed < 0 || processing < 0 || processing > elapsed) return -1;
        long rtt = elapsed - processing;
        long a = t2 - t1;
        long b = t3 - t4;
        if (subOverflow(t2, t1, a) || subOverflow(t3, t4, b)) return -1;
        long best = bestRttUs();
        if (best >= 0) {
            long limit3 = best > Long.MAX_VALUE / 3 ? Long.MAX_VALUE : 3 * best;
            long limitMargin = best > Long.MAX_VALUE - OUTLIER_MARGIN_US
                    ? Long.MAX_VALUE : best + OUTLIER_MARGIN_US;
            if (rtt > Math.max(limit3, limitMargin) && rejects < MAX_CONSECUTIVE_REJECTS) {
                rejects++;
                return -1;
            }
        }
        rejects = 0;
        long offset = safeMidpoint(a, b);
        offsets[next] = offset;
        rtts[next] = rtt;
        next = (next + 1) % WINDOW;
        if (count < WINDOW) count++;
        return rtt;
    }

    // API 19 没有 Math.subtractExact。异号相减且结果与被减数异号即溢出。
    private static boolean subOverflow(long x, long y, long diff) {
        return ((x ^ y) & (x ^ diff)) < 0;
    }

    /** 精确计算 (a + b) / 2（向零截断），避免先相加溢出。 */
    static long safeMidpoint(long a, long b) {
        long q = (a / 2) + (b / 2);
        long r = (a % 2) + (b % 2);
        if (q > 0 && r == -1) return q - 1;
        if (q < 0 && r == 1) return q + 1;
        return q + (r / 2);
    }

    public boolean hasEstimate() {
        return count > 0;
    }

    /** 对方时钟 - 本方时钟（微秒）。没有样本时返回 0。 */
    public long offsetUs() {
        int best = bestIndex();
        return best < 0 ? 0 : offsets[best];
    }

    /** 最优样本的 RTT（微秒），没有样本时返回 -1。 */
    public long bestRttUs() {
        int best = bestIndex();
        return best < 0 ? -1 : rtts[best];
    }

    /** 把对方时钟的时间换算成本方时钟，越界时饱和到 long 端点。 */
    public long remoteToLocal(long remoteUs) {
        long offset = offsetUs();
        long local = remoteUs - offset;
        if (!subOverflow(remoteUs, offset, local)) return local;
        return remoteUs < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
    }

    /** 把本方时钟的时间换算成对方时钟，越界时饱和到 long 端点。 */
    public long localToRemote(long localUs) {
        long offset = offsetUs();
        long remote = localUs + offset;
        if (((localUs ^ remote) & (offset ^ remote)) >= 0) return remote;
        return localUs < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
    }

    public void reset() {
        count = 0;
        next = 0;
        rejects = 0;
    }

    private int bestIndex() {
        int best = -1;
        for (int i = 0; i < count; i++) {
            if (best < 0 || rtts[i] < rtts[best]) best = i;
        }
        return best;
    }

    /** 构造 PONG：ptsUs 回填 t1，负载为 t2、t3（大端 i64）。 */
    public static Message makePong(long t1, long t2, long t3) {
        byte[] p = new byte[16];
        putLong(p, 0, t2);
        putLong(p, 8, t3);
        return new Message(Protocol.PONG, 0, t1, p);
    }

    /** 解析 PONG 负载，返回 {t2, t3}。 */
    public static long[] parsePong(Message pong) throws MessageReader.ProtocolException {
        if (pong.type != Protocol.PONG || pong.length < 16) {
            throw new MessageReader.ProtocolException("PONG 格式错误");
        }
        return new long[] {getLong(pong.payload, pong.offset), getLong(pong.payload, pong.offset + 8)};
    }

    static void putLong(byte[] b, int off, long v) {
        for (int i = 0; i < 8; i++) b[off + i] = (byte) (v >>> (56 - 8 * i));
    }

    static long getLong(byte[] b, int off) {
        long v = 0;
        for (int i = 0; i < 8; i++) v = (v << 8) | (b[off + i] & 0xFFL);
        return v;
    }
}
