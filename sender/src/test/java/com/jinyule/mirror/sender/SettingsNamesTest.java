package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;

import org.junit.Test;

/** 手动步骤的路径按这台手机的叫法写；读不全就用默认的（OriginOS）。 */
public class SettingsNamesTest {
    private static final SettingsNames MAGIC = new SettingsNames("系统和更新", "开发人员选项", "无线调试", "关于手机", "版本号");

    @Test
    public void magicOsPathsAndWords() {
        assertEquals("设置 › 系统和更新 › 开发人员选项 › 无线调试", MAGIC.wirelessPath());
        assertEquals("设置 › 关于手机 › 版本号", MAGIC.buildPath());
        assertEquals("打开「开发人员选项」", MAGIC.text(CopyVdSetup.VD_HS1_TITLE));
        assertEquals(-1, MAGIC.text(CopyVdSetup.VD_HS1_BODY).indexOf("软件版本号"));
        assertEquals(-1, MAGIC.text(CopyVdSetup.VD_HS2_BODY).indexOf("开发者选项"));
    }

    @Test
    public void defaultsWhenAnythingMissing() {
        for (SettingsNames n : new SettingsNames[]{SettingsNames.DEFAULT,
                new SettingsNames(null, "开发者选项", "无线调试", "关于手机", "软件版本号"),
                new SettingsNames("系统和更新", null, "无线调试", "关于手机", "版本号")}) {
            assertEquals(Copy.VD_REACT1_PATH, n.wirelessPath());
            assertEquals(Copy.VD_STEP2_PATH, n.buildPath());
            assertSame(CopyVdSetup.VD_HS1_BODY, n.text(CopyVdSetup.VD_HS1_BODY));
        }
    }
}
