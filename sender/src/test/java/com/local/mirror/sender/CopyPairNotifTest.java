package com.local.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Locale;

/**
 * 配对通知文案（IMPL-SPEC §12.10.12「n_pair_*」和「文案单测」）：逐条对规格；不出现 adb、电脑、端口、Shizuku；
 * 标点是全角。合并时由 UI-A 统一扫描多个常量类，这里先只扫本类。
 */
public class CopyPairNotifTest {
    private static String[][] SPEC = {
            {"N_PAIR_CHANNEL", "配对码"},
            {"N_PAIR_QUIET_TITLE", "填配对码"},
            {"N_PAIR_QUIET_TEXT", "在「无线调试」里点「使用配对码配对设备」，再把 6 位数字填在这里"},
            {"N_PAIR_FOUND_TITLE", "已找到配对码弹框"},
            {"N_PAIR_FOUND_TEXT", "把弹框里的 6 位数字填在这里，弹框不用关"},
            {"N_PAIR_ACTION", "填配对码"},
            {"N_PAIR_INPUT", "6 位数字"},
            {"N_PAIR_CANCEL", "不配了"},
            {"N_PAIR_BAD_FORMAT", "要填 6 位数字，再填一次"},
            {"N_PAIR_BAD_CODE", "配对码不对或已失效。重新点「使用配对码配对设备」，填新的 6 位数字"},
            {"N_PAIR_NO_WINDOW", "没找到配对码弹框。重新点「使用配对码配对设备」，弹框开着时再填"},
            {"N_PAIR_LOCKED", "锁屏后配对码弹框会关掉。重新点「使用配对码配对设备」，弹框开着时再填，中途别锁屏"},
            {"N_PAIR_WORKING", "正在配对…"},
            {"N_PAIR_PREPARING", "配对好了。点这里回到镜投，它会自己准备好镜投助手"},
            {"N_PAIR_DONE_TITLE", "已准备好"},
            {"N_PAIR_DONE_TEXT", "回到镜投就能单独投了"},
            {"N_PAIR_PROBLEM_TITLE", "配对好了，但还没准备好"},
            {"N_PAIR_PROBLEM_TEXT", "回到镜投看看怎么处理"},
    };

    @Test public void matchesSpecTable() throws ReflectiveOperationException {
        for (String[] kv : SPEC) {
            assertEquals(kv[0], kv[1], CopyPairNotif.class.getField(kv[0]).get(null));
        }
    }

    @Test public void rulesForAllConstants() throws IllegalAccessException {
        int n = 0;
        for (Field f : CopyPairNotif.class.getDeclaredFields()) {
            if (f.getType() != String.class || !Modifier.isStatic(f.getModifiers())) continue;
            assertTrue(f.getName(), f.getName().startsWith("N_PAIR_"));
            String v = (String) f.get(null);
            String lower = v.toLowerCase(Locale.ROOT);
            assertFalse(f.getName(), lower.contains("adb"));
            assertFalse(f.getName(), v.contains("电脑"));
            assertFalse(f.getName(), v.contains("端口"));
            assertFalse(f.getName(), lower.contains("shizuku"));
            assertFalse(f.getName(), lower.contains("shell"));
            assertFalse(f.getName(), lower.contains("binder"));
            // 全角标点：不出现半角逗号、句号、冒号、括号、问号、感叹号
            assertFalse(f.getName(), v.matches(".*[,.:;()?!].*"));
            // 中文和数字之间留空格
            assertFalse(f.getName(), v.matches(".*[\\u4e00-\\u9fff][0-9].*") || v.matches(".*[0-9][\\u4e00-\\u9fff].*"));
            n++;
        }
        assertEquals(SPEC.length + 1, n); // 规格表（含 POC 第二段后加的锁屏）+ 频道说明
    }
}
