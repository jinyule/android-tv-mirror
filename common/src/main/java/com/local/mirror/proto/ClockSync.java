package com.local.mirror.proto;

/**
 * NTP 式时钟同步。由发起 PING 的一方使用：
 * t1 = 本方发出 PING，t2 = 对方收到，t3 = 对方发出 PONG，t4 = 本方收到 PONG。
 * offset = 对方时钟 - 本方时钟 ≈ ((t2 - t1) + (t3 - t4)) / 2，rtt = (t4 - t1) - (t3 - t2)。
 * 取最近 WINDOW 个样本中 RTT 最小的那个，过滤掉排队造成的偏差。非线程安全，调用方自行同步。
 */
public final class ClockSync {
    public static final int WINDOW = 16;

    private final long[] offsets = new long[WINDOW];
    private final long[] rtts = new long[WINDOW];
    private int count;
    private int next;

    /** 加入一个样本，返回该样本的 RTT（微秒）；样本无效（rtt < 0）时返回 -1 且不加入。 */
    public long addSample(long t1, long t2, long t3, long t4) {
        long rtt = (t4 - t1) - (t3 - t2);
        if (rtt < 0) return -1;
        long offset = ((t2 - t1) + (t3 - t4)) / 2;
        offsets[next] = offset;
        rtts[next] = rtt;
        next = (next + 1) % WINDOW;
        if (count < WINDOW) count++;
        return rtt;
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

    /** 把对方时钟的时间换算成本方时钟。 */
    public long remoteToLocal(long remoteUs) {
        return remoteUs - offsetUs();
    }

    /** 把本方时钟的时间换算成对方时钟。 */
    public long localToRemote(long localUs) {
        return localUs + offsetUs();
    }

    public void reset() {
        count = 0;
        next = 0;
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
