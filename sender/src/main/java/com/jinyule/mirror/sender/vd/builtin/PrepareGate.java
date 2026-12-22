package com.jinyule.mirror.sender.vd.builtin;

/**
 * 复检 F9：停止和解除配对的代次边界。准备请求排进 work 线程时领一张代次（{@link #ticket}），真正起助手（连接器 request）
 * 之前在本锁里复核：其间用户停了助手或开始解除配对（代次加一），这次准备就作废，不会把刚停下的助手起回来。停止本身也在
 * 本锁里做，所以「复核通过 → request」和「停止」不会交错：要么准备先完成、随后被停止停掉，要么停止先完成、准备复核不过。
 *
 * <p>「解除中」从 {@link #beginUnpair} 一直保持到 {@link #endUnpair}（解除做完，包括失败），期间除解除配对自己（收回授权要
 * 用助手）以外的准备请求一律拒绝。纯逻辑，任何线程。
 */
final class PrepareGate {
    private long gen;
    private int unpairing;

    /** 排队时领的代次。 */
    synchronized long ticket() {
        return gen;
    }

    /** 停止：代次加一，在锁里做 stop（和准备的复核互斥）。 */
    void stop(Runnable stop) {
        synchronized (this) {
            gen++;
            stop.run();
        }
    }

    /** 开始解除配对：代次加一并进入「解除中」，返回解除配对自己用的代次。 */
    synchronized long beginUnpair() {
        unpairing++;
        return ++gen;
    }

    synchronized void endUnpair() {
        if (unpairing > 0) unpairing--;
    }

    synchronized boolean unpairing() {
        return unpairing > 0;
    }

    /**
     * 代次还是 ticket、且不在解除中（或调用方就是解除配对本身 forUnpair）时，在锁里执行 start 并返回 null；否则不执行，
     * 返回不执行的原因（日志用）。
     */
    String startIfCurrent(long ticket, boolean forUnpair, Runnable start) {
        return startIfCurrent(ticket, forUnpair, null, start);
    }

    /**
     * 同上，另外核对这次准备绑定的那一次配对成功还算数（夜间复检 Major 3；origin 为 null 表示没绑定）。origin 在本锁里调，
     * 必须不取别的锁（{@link PairedTokens#pairedStillCurrent}）。
     */
    String startIfCurrent(long ticket, boolean forUnpair, java.util.function.BooleanSupplier origin, Runnable start) {
        synchronized (this) {
            String why = stale(ticket, forUnpair, origin);
            if (why == null) start.run();
            return why;
        }
    }

    /** 只看不做（预检之前先挡一下，省得解除中还去开无线调试）；真正起助手仍以 {@link #startIfCurrent} 为准。 */
    synchronized String stale(long ticket, boolean forUnpair) {
        return stale(ticket, forUnpair, null);
    }

    synchronized String stale(long ticket, boolean forUnpair, java.util.function.BooleanSupplier origin) {
        if (ticket != gen) return "排队期间停过助手或解除过配对";
        if (unpairing > 0 && !forUnpair) return "正在解除配对";
        if (origin != null && !origin.getAsBoolean()) return "这次配对成功已经不算数了（停止、换了会话或开始解除）";
        return null;
    }
}
