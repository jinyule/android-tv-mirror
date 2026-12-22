package com.jinyule.mirror.sender.vd.builtin;

import android.os.SystemClock;

import java.util.concurrent.atomic.AtomicLong;

/**
 * 复检 F8：每次助手投屏绑定领一个序号，服务端按它判断登记顺序（迟到的旧绑定不能清掉新投屏）。用开机以来的纳秒打底，
 * 主进程重启后也不会比上一个进程领过的小（助手进程跨主进程常驻，开机后才重新从头记）；同一进程内严格递增。
 */
final class BindingOrder {
    private static final AtomicLong LAST = new AtomicLong(Long.MIN_VALUE);

    private BindingOrder() {
    }

    static long next() {
        return next(LAST, SystemClock.elapsedRealtimeNanos());
    }

    /** 取 max(上一个 + 1, now)。 */
    static long next(AtomicLong last, long nowNanos) {
        return last.updateAndGet(prev -> prev == Long.MIN_VALUE || nowNanos > prev ? nowNanos : prev + 1);
    }
}
