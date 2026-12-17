package com.local.mirror.sender;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.List;

public class DeviceHistoryTest {
    @Test
    public void mergeMovesToFrontAndKeepsName() {
        String raw = DeviceHistory.merge("", "客厅电视", "192.168.1.11", 27183);
        raw = DeviceHistory.merge(raw, "卧室", "192.168.1.12", 27183);
        // 手动输入地址时没有名字：沿用历史里的名字
        raw = DeviceHistory.merge(raw, null, "192.168.1.11", 27183);
        List<DeviceHistory.Entry> l = DeviceHistory.parse(raw);
        assertEquals(2, l.size());
        assertEquals("客厅电视", l.get(0).name);
        assertEquals("192.168.1.11:27183", l.get(0).address());
        assertEquals("卧室", l.get(1).name);
    }

    @Test
    public void mergeKeepsAtMost8() {
        String raw = "";
        for (int i = 1; i <= 10; i++) raw = DeviceHistory.merge(raw, "tv" + i, "10.0.0." + i, 27183);
        List<DeviceHistory.Entry> l = DeviceHistory.parse(raw);
        assertEquals(8, l.size());
        assertEquals("tv10", l.get(0).name);
    }

    @Test
    public void missingTargetLeavesHistoryUnchanged() {
        // S2：授权对话框期间 Activity 被重建，pendingHost/pendingName 丢失后以 null 调进来
        String raw = DeviceHistory.merge("", "客厅电视", "192.168.1.11", 27183);
        assertEquals(raw, DeviceHistory.merge(raw, null, null, 0));
        assertEquals(raw, DeviceHistory.merge(raw, null, "", 27183));
    }

    @Test
    public void deviceIdValidation() {
        assertEquals(true, DeviceHistory.isDeviceId(java.util.UUID.randomUUID().toString()));
        assertEquals(false, DeviceHistory.isDeviceId(null));
        assertEquals(false, DeviceHistory.isDeviceId(""));
        assertEquals(false, DeviceHistory.isDeviceId("not-a-uuid"));
    }
}
