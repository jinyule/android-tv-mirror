package com.local.mirror.sender.vd.builtin;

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
}
