package com.jinyule.mirror.sender.vd;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class TouchMapperTest {
    private static final float EPS = 0.01f;

    @Test
    public void landscapeIsIdentity() {
        TouchMapper m = new TouchMapper(1920, 1080, 1920, 1080);
        assertEquals(0, m.left);
        assertEquals(0, m.top);
        assertArrayEquals(new float[] {960, 540}, m.map(960, 540), EPS);
        assertArrayEquals(new float[] {0, 0}, m.map(0, 0), EPS);
        // 右下角边界夹到 size-1
        assertArrayEquals(new float[] {1919, 1079}, m.map(1920, 1080), EPS);
    }

    @Test
    public void portraitLogicalIsPillarboxed() {
        // App 把逻辑屏转成 1080x1920：放进 1920x1080 的 Surface 中间，宽 1080*1080/1920 = 607，左边距 (1920-607)/2 = 656
        TouchMapper m = new TouchMapper(1920, 1080, 1080, 1920);
        assertEquals(607, m.rectW);
        assertEquals(1080, m.rectH);
        assertEquals(656, m.left);
        assertEquals(0, m.top);
        assertNull(m.map(100, 500)); // 左边黑边
        assertNull(m.map(1800, 500)); // 右边黑边
        float[] c = m.map(656 + 607 / 2f, 540);
        assertEquals(540, c[0], 1);
        assertEquals(960, c[1], 1);
        float[] tl = m.map(656, 0);
        assertArrayEquals(new float[] {0, 0}, tl, EPS);
    }

    @Test
    public void tallerSurfaceIsLetterboxed() {
        TouchMapper m = new TouchMapper(1000, 1000, 2000, 1000);
        assertEquals(1000, m.rectW);
        assertEquals(500, m.rectH);
        assertEquals(250, m.top);
        assertNull(m.map(500, 100));
        assertArrayEquals(new float[] {1000, 500}, m.map(500, 500), EPS);
    }

    @Test
    public void normalizedAndContentRect() {
        TouchMapper m = new TouchMapper(1920, 1080, 1080, 1920);
        assertArrayEquals(m.map(960, 540), m.mapNormalized(0.5f, 0.5f), EPS);
        float[] r = m.contentRect();
        assertEquals(656f / 1920, r[0], 1e-4);
        assertEquals(0, r[1], 1e-4);
        assertEquals(1263f / 1920, r[2], 1e-4);
        assertEquals(1, r[3], 1e-4);
    }

    @Test
    public void degenerateLogicalSizeDoesNotDivideByZero() {
        TouchMapper m = new TouchMapper(1920, 1080, 0, 0);
        float[] p = m.map(960, 540);
        assertEquals(0, p[0], EPS);
    }
}
