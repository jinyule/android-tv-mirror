package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.concurrent.atomic.AtomicLong;

/** 复检 F8：绑定序号严格递增，时钟不动或回退时也不重复。 */
public class BindingOrderTest {
    @Test
    public void strictlyIncreasing() {
        AtomicLong last = new AtomicLong(Long.MIN_VALUE);
        assertEquals(1000, BindingOrder.next(last, 1000));
        assertEquals(1001, BindingOrder.next(last, 1000));
        assertEquals(1002, BindingOrder.next(last, 900));
        assertEquals(5000, BindingOrder.next(last, 5000));
    }
}
