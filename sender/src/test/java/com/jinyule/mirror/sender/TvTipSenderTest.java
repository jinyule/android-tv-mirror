package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

import com.jinyule.mirror.proto.TvTip;

import org.junit.Test;

/** 什么时候给电视发黑屏说明（BEHAVIOR-SPEC 第 60 节）。 */
public class TvTipSenderTest {
    private final TvTipSender s = new TvTipSender();
    private final Object x = new Object();
    private final Object y = new Object();

    @Test
    public void repeatsWhileOnThenSaysNoneOnce() {
        assertNull(s.next(0, x, true, false));
        assertEquals(TvTip.BLACK, s.next(1_000, x, true, true));
        assertNull(s.next(1_250, x, true, true));
        assertNull(s.next(2_999, x, true, true));
        assertEquals(TvTip.BLACK, s.next(3_000, x, true, true));
        assertEquals("不等 2 秒", TvTip.NONE, s.next(3_250, x, true, false));
        assertNull(s.next(4_250, x, true, false));
        assertEquals("再黑马上发", TvTip.BLACK, s.next(4_500, x, true, true));
    }

    @Test
    public void newConnectionStartsOver() {
        assertEquals(TvTip.BLACK, s.next(0, x, true, true));
        assertEquals("换了连接，不等 2 秒", TvTip.BLACK, s.next(100, y, true, true));
        assertNull("断线", s.next(200, null, false, false));
        assertFalse(s.on());
        assertNull("新连接上没写过，不用说收起", s.next(300, x, true, false));
    }

    @Test
    public void oldTvGetsNothing() {
        assertNull(s.next(0, x, false, true));
        assertNull(s.next(5_000, x, false, false));
        assertFalse(s.on());
    }
}
