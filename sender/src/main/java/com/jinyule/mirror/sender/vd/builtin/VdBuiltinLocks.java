package com.jinyule.mirror.sender.vd.builtin;

import java.util.concurrent.locks.ReentrantLock;

/** 进程内共用的锁。 */
public final class VdBuiltinLocks {
    private VdBuiltinLocks() {
    }

    /**
     * adbd 握手锁（检视 M6）：启动助手、静默续期、调试命令、配对（配对端口也是 adbd 的 TLS）同一时间只做一次握手。
     * 公平锁，按到达顺序排队。
     */
    public static final ReentrantLock HANDSHAKE = new ReentrantLock(true);

    /** 进程内唯一的 adbd 闸门（退避、凭据）：启动、续期、诊断和配对共用（集成检视 A2）。 */
    public static final AdbdGate GATE = new AdbdGate();
}
