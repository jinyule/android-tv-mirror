package com.jinyule.mirror.sender.vd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class VdServiceVersionTest {
    @Test
    public void positiveStableAndChangesOnReinstall() {
        int a = VdServiceConnector.serviceVersion(1, 1_766_000_000_000L);
        assertTrue(a > 0);
        assertEquals(a, VdServiceConnector.serviceVersion(1, 1_766_000_000_000L));
        // 同一 versionCode 重装 debug 包（更新时间变了）要换新服务
        assertNotEquals(a, VdServiceConnector.serviceVersion(1, 1_766_000_005_000L));
        assertNotEquals(a, VdServiceConnector.serviceVersion(2, 1_766_000_000_000L));
        assertTrue(VdServiceConnector.serviceVersion(0, 0) > 0);
    }
}
