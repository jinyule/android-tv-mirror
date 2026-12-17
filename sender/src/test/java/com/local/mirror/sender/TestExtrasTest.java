package com.local.mirror.sender;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class TestExtrasTest {
    @Test
    public void onlyDebuggableBuildsHandleExtras() {
        // ApplicationInfo.FLAG_DEBUGGABLE = 1 << 1（编译期常量，已内联）
        assertTrue(TestExtras.enabled(1 << 1));
        assertTrue(TestExtras.enabled((1 << 1) | (1 << 0) | (1 << 3)));
        assertFalse(TestExtras.enabled(0));
        assertFalse(TestExtras.enabled((1 << 0) | (1 << 3)));
    }
}
