package com.jinyule.mirror.sender.a11y;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class A11yListTest {
    private static final String ME = A11yList.component("com.jinyule.mirror.sender");

    @Test
    public void entriesIgnoreNullAndBlanks() {
        assertTrue(A11yList.entries(null).isEmpty());
        assertTrue(A11yList.entries("null").isEmpty());
        assertEquals(2, A11yList.entries(" a/.B : :c/d.E ").size());
    }

    @Test
    public void withAndWithoutTouchOnlyOwn() {
        assertEquals("x/.Y:" + ME, A11yList.with("x/.Y", ME));
        assertEquals("x/.Y:" + ME, A11yList.with("x/.Y:" + ME, ME));
        assertEquals("x/.Y", A11yList.without("x/.Y:" + ME, ME));
        assertEquals("", A11yList.without(ME, ME));
    }

    @Test
    public void shortFormIsSame() {
        assertTrue(A11yList.contains("com.jinyule.mirror.sender/.a11y.MirrorA11yService", ME));
        assertFalse(A11yList.contains("com.jinyule.mirror.sender.debug/.a11y.MirrorA11yService", ME));
    }
}
