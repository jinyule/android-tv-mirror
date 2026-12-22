package com.jinyule.mirror.sender.vd.builtin;

/**
 * 夜间复检 Major 3（和 night-eng-b 定的拉取接口）：配对侧那一次成功的凭据。引擎在配对成功的回报里（协调器线程同步调）当场取
 * {@link #pairedToken()}，排给 work 线程的准备真正 request 之前在 PrepareGate 的锁里核对 {@link #pairedStillCurrent}：
 * 停止、开新会话、换模式、二维码过期、开始解除之后不算数，这次准备就不起，也不清「用户停了」。
 *
 * <p>两个方法都不能取配对侧的锁（引擎在 PrepareGate 锁里调，而配对侧已有「持协调器锁 → 取 PrepareGate 锁」的顺序）。
 * token 为 0 表示没绑到哪一次成功（旧路径、开机恢复），按原来的行为走。
 */
interface PairedTokens {
    long pairedToken();

    boolean pairedStillCurrent(long token);

    /** 配对侧还没提供时：不绑定（token 恒为 0）。 */
    PairedTokens NONE = new PairedTokens() {
        @Override public long pairedToken() { return 0; }
        @Override public boolean pairedStillCurrent(long token) { return true; }
    };
}
