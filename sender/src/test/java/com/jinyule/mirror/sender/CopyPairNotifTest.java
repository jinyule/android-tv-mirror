package com.jinyule.mirror.sender;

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
            {"N_PAIR_CHANNEL", "配对"},
            {"N_PAIR_QR_TITLE", "扫完二维码后点这里"},
            {"N_PAIR_QR_TEXT", "手机停在「正在配对」不动时，点一下这条通知，镜投会接着配好"},
            {"N_PAIR_QR_RETRY", "还没找到你扫的码。确认手机停在「正在配对」那一页，再点一次这条通知"},
            {"N_PAIR_QR_LOCKED", "锁屏后扫码页关掉了。解锁后回到扫码页，再扫一次电视上的二维码"},
            {"N_PAIR_QR_TOCODE", "改用配对码"},
            {"N_PAIR_QR_FAILED_TITLE", "没配上"},
            {"N_PAIR_QR_FAILED_TEXT", "先在扫码页按返回退出，再点这里回到镜投"},
            {"N_PAIR_QR_HIJACK_TITLE", "配对可能被别的设备抢先了"},
            {"N_PAIR_QR_HIJACK_TEXT", "点这里回到镜投，看看怎么检查"},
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

    @Test public void channelDescriptionChanged() {
        assertEquals("配对时用的通知，只在配对的那几分钟里出现", CopyPairNotif.N_PAIR_CHANNEL_DESC);
    }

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
            // 二维码版（DESIGN-qr-pairing §3.8 末）：密码只给开发看，界面上不提
            if (f.getName().startsWith("N_PAIR_QR_")) assertFalse(f.getName(), v.contains("密码"));
            // 全角标点：不出现半角逗号、句号、冒号、括号、问号、感叹号
            assertFalse(f.getName(), v.matches(".*[,.:;()?!].*"));
            // 中文和数字之间留空格
            assertFalse(f.getName(), v.matches(".*[\\u4e00-\\u9fff][0-9].*") || v.matches(".*[0-9][\\u4e00-\\u9fff].*"));
            n++;
        }
        assertEquals(SPEC.length + 1, n); // 规格表（含 POC 第二段后加的锁屏、二维码版）+ 频道说明
    }
}
