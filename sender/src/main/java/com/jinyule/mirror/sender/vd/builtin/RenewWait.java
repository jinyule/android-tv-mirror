package com.jinyule.mirror.sender.vd.builtin;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * 复检 F12：「正在准备助手，等这一轮结算再判断续期」的登记。先登记、再看是否在准备；结算回调看到登记就排一次重判。
 * 两边都用同一个原子标志认领，所以结算落在「查准备」和「登记」之间也不会漏掉，也不会重判两次。任何线程。
 */
final class RenewWait {
    private final AtomicBoolean waiting = new AtomicBoolean();

    /**
     * 续期判断开头调。返回 true = 这次不做（正在准备，已登记等结算；或结算已经抢先排了重判）；false = 不在准备，接着做。
     */
    boolean deferIfPreparing(BooleanSupplier preparing) {
        waiting.set(true);
        if (preparing.getAsBoolean()) return true;
        // 不在准备：撤掉登记；撤不掉说明结算已经认领并排了重判，交给那一次
        return !waiting.compareAndSet(true, false);
    }

    /** 连接器状态变化时调：不在准备且有登记时认领，返回 true（调用方排一次重判）。 */
    boolean settled(boolean preparing) {
        return !preparing && waiting.compareAndSet(true, false);
    }

    boolean waiting() {
        return waiting.get();
    }

    /**
     * 复检 m3：touchAdbd 因为正在起助手而没连（PREPARING）之后调。返回 true = 那一轮已经在「没连」和这次登记之间结算了，
     * 而结算时还没有登记可认领：调用方要马上重新判断一次（不能只记 DEFERRED 等下次触发）。返回 false = 已登记等结算，
     * 或结算已经认领并排了重判。
     */
    boolean recheckAfterPreparingSkip(BooleanSupplier preparing) {
        return !deferIfPreparing(preparing);
    }
}
