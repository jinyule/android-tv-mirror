package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.Test;

/** IMPL-SPEC §12.10.12 文案规则（P1 新加的文案类：CopyVdSetup，以及合并后的 CopyVdHelper / CopyPairNotif / CopyVdEngine）。 */
public class CopyVdSetupTest {
    private static List<CopyClasses.Entry> added() { return CopyClasses.entries(CopyClasses.added()); }

    /** 主路径里不提 Shizuku：VD_HS_*、VD_HP_*、VD_HR_*、N_PAIR_*，两条例外。 */
    @Test public void mainPathNeverMentionsShizuku() {
        Set<String> allowed = new HashSet<>(Arrays.asList("VD_HP_HELP_SHIZUKU", "VD_HS_LEAD_FROM_SHIZUKU"));
        int checked = 0;
        for (CopyClasses.Entry e : CopyClasses.entries(CopyClasses.all())) {
            if (!(e.name.startsWith("VD_HS_") || e.name.startsWith("VD_HS1") || e.name.startsWith("VD_HS2")
                    || e.name.startsWith("VD_HS3") || e.name.startsWith("VD_HS4") || e.name.startsWith("VD_HP_")
                    || e.name.startsWith("VD_HR_") || e.name.startsWith("N_PAIR_"))) continue;
            checked++;
            if (allowed.contains(e.name)) {
                assertTrue(e.toString(), e.value.contains("Shizuku"));
                continue;
            }
            assertFalse(e.toString(), e.value.contains("Shizuku"));
        }
        assertTrue(checked > 80);
    }

    /** 新文案里不出现「端口」，只有手动填码的端口框例外（那是系统弹框上的原字）。 */
    @Test public void noPortExceptManualPortField() {
        for (CopyClasses.Entry e : added()) {
            if (e.name.startsWith("VD_HP_MANUAL_PORT")) continue;
            assertFalse(e.toString(), e.value.contains("端口"));
        }
        assertTrue(CopyVdSetup.VD_HP_MANUAL_PORT.contains("端口"));
    }

    /** 界面上不出现 adb、shell、Binder、端口、电脑这些词（B1；电脑只有 VD_HC_COST 例外，见 VdUiTest）。 */
    @Test public void noTechWords() {
        for (CopyClasses.Entry e : added()) {
            String v = e.value.toLowerCase(java.util.Locale.ROOT);
            for (String w : new String[] {"adb", "shell", "binder", "app_process"}) assertFalse(e + " " + w, v.contains(w));
            if (!e.name.equals("VD_HC_COST")) assertFalse(e.toString(), v.contains("电脑"));
        }
    }

    /** Wi‑Fi 一律用 U+2011 不断行连字符。 */
    @Test public void wifiUsesNonBreakingHyphen() {
        for (CopyClasses.Entry e : added()) {
            assertFalse(e.toString(), e.value.contains("Wi-Fi") || e.value.contains("WiFi") || e.value.contains("wifi"));
        }
        assertTrue(CopyVdSetup.VD_HR_ROW_WIFI.contains("Wi\u2011Fi"));
    }

    /** V66 tvlost 和别处「手机和电视连在同一个网络」同一个说法（协调者审定），不说「同一个 Wi‑Fi」。 */
    @Test public void tvLostSaysSameNetwork() {
        assertTrue(CopyVdSetup.VD_HQ_ERR_TVLOST, CopyVdSetup.VD_HQ_ERR_TVLOST.contains("和手机连在同一个网络"));
        assertFalse(CopyVdSetup.VD_HQ_ERR_TVLOST, CopyVdSetup.VD_HQ_ERR_TVLOST.contains("Wi\u2011Fi"));
    }

    /** V66 tvoff 同样说「同一个网络」（电视可能走网线），不说「同一个 Wi‑Fi」。 */
    @Test public void tvOffSaysSameNetwork() {
        assertTrue(CopyVdSetup.VD_HQ_ERR_TVOFF, CopyVdSetup.VD_HQ_ERR_TVOFF.contains("和手机连在同一个网络"));
        assertFalse(CopyVdSetup.VD_HQ_ERR_TVOFF, CopyVdSetup.VD_HQ_ERR_TVOFF.contains("Wi\u2011Fi"));
    }

    /** 全角标点：中文文案里不用半角逗号、分号、冒号、问号、感叹号、括号。 */
    @Test public void fullWidthPunctuation() {
        Pattern half = Pattern.compile("[,;:?!()]");
        for (CopyClasses.Entry e : added()) {
            String v = e.value.replaceAll("%\\d+\\$[a-z]", "");
            Matcher m = half.matcher(v);
            assertFalse(e + "：" + v, m.find());
        }
    }

    /** 中文和英文、数字之间留空格（数字和单位之间也留）；①②③ 后面紧跟中文不算。 */
    @Test public void spaceBetweenHanAndLatin() {
        Pattern tight = Pattern.compile("[\\u4e00-\\u9fff][A-Za-z0-9%]|[A-Za-z0-9][\\u4e00-\\u9fff]");
        List<String> bad = new ArrayList<>();
        for (CopyClasses.Entry e : added()) {
            String v = e.value.replaceAll("%\\d+\\$[a-z]", "9");
            if (tight.matcher(v).find()) bad.add(e + "：" + v);
        }
        assertEquals(new ArrayList<String>(), bad);
    }

    /** 「约 3 秒」那种拆行的教训：VD_HS4_CONFIRM 不再写秒数。 */
    @Test public void confirmLineHasNoSeconds() {
        assertFalse(CopyVdSetup.VD_HS4_CONFIRM.contains("秒"));
    }

    /** POC 修订 1：第 3 步主路径是在通知里填码，不承诺会弹横幅。 */
    @Test public void stepThreeDoesNotPromiseBanner() {
        assertTrue(CopyVdSetup.VD_HS3_B.contains("往下拉"));
        assertTrue(CopyVdSetup.VD_HS3_B.contains("镜投的通知"));
        assertFalse(CopyVdSetup.VD_HS3_B.startsWith("② 屏幕顶部会弹出"));
        assertFalse(CopyVdSetup.VD_HP_WAITING.contains("就会弹出来"));
    }

    /** 时间估算：引导段说约 3 分钟，四步耗时和 §12.10.4 一致。 */
    @Test public void stepTimes() {
        assertTrue(CopyVdSetup.VD_HS_LEAD.contains("约 3 分钟"));
        assertEquals("约 1 分钟", CopyVdSetup.VD_HS1_TIME);
        assertEquals("约 30 秒", CopyVdSetup.VD_HS2_TIME);
        assertEquals("约 1 分钟", CopyVdSetup.VD_HS3_TIME);
        assertEquals("几秒", CopyVdSetup.VD_HS4_TIME);
        assertEquals("第一次要设置，约 3 分钟", CopyVdSetup.VD_STATE_SETUP_IN);
    }

    @Test public void wirelessOffCopyExplainsRouterChangeAndRecovery() {
        String[] copies = new String[] {
                CopyVdSetup.VD_HR_ROW_WIRELESS, CopyVdSetup.VD_HR_DOCK_WIRELESS,
                CopyVdSetup.VD_HR_WD_LEAD, CopyVdSetup.VD_HS4_WD_OFF,
                CopyVdHelper.VD_HM_FAIL_CONNECT, Copy.VD_REACT1_BODY
        };
        for (String copy : copies) {
            assertTrue(copy, copy.contains("另一台路由器"));
            assertTrue(copy, copy.contains("无线调试"));
            assertTrue(copy, copy.contains("重新打开"));
        }
        assertTrue(CopyVdSetup.VD_HR_WD_LEAD_NA.contains("每台路由器要分别允许一次"));
        assertTrue(CopyVdSetup.VD_HR_WD_LEAD_NA.contains("始终允许使用此网络"));
        for (String firstSetup : new String[] {CopyVdSetup.VD_HS_LEAD, CopyVdSetup.VD_HS_LEAD_FROM_SHIZUKU,
                CopyVdSetup.VD_HS2_BODY, Copy.VD_PAIR1_BODY, CopyVdSetup.VD_HR_WD_STEP_BODY}) {
            assertFalse(firstSetup, firstSetup.contains("另一台路由器"));
        }
    }

    /** 面板状态行和首页行副文是一条文案一个 key，内容相同。 */
    @Test public void stateKeysMirrorRowKeys() {
        assertEquals(CopyVdSetup.VD_HR_ROW_PREPARING, CopyVdSetup.VD_HR_STATE_PREPARING);
        assertEquals(CopyVdSetup.VD_HR_ROW_WIRELESS, CopyVdSetup.VD_HR_STATE_WIRELESS);
        assertEquals(CopyVdSetup.VD_HR_ROW_WIFI, CopyVdSetup.VD_HR_STATE_WIFI);
        assertEquals(CopyVdSetup.VD_HR_ROW_REPAIR, CopyVdSetup.VD_HR_STATE_REPAIR);
        assertEquals(CopyVdSetup.VD_HR_ROW_DEV, CopyVdSetup.VD_HR_STATE_DEV);
        assertEquals(CopyVdSetup.VD_HR_ROW_FAILED, CopyVdSetup.VD_HR_STATE_FAILED);
    }

    /** 12+ 专用的新 key 不再提 Shizuku（§12.10.12「改」表）。 */
    @Test public void replacedKeysDropShizuku() {
        for (String v : new String[] {CopyVdSetup.VD_OPT_APP_DESC_IN, CopyVdSetup.VD_OPT_APP_DESC_IN_A12,
                CopyVdSetup.VD_STATE_SETUP_IN, CopyVdSetup.VD_ROW_APP_SETUP_IN, CopyVdSetup.VD_DOCK_PRE_SETUP_IN,
                CopyVdSetup.VD_HS_OK_BODY, CopyVdSetup.VD_HS_SCOPE, CopyVdSetup.VD_HS_WHY, CopyVdSetup.VD_HELP_TIP_IN,
                CopyVdHelper.VD_HR_END_TITLE, CopyVdHelper.VD_HR_END_BODY, CopyVdSetup.VD_HR_SNACK_READY}) {
            assertFalse(v, v.contains("Shizuku"));
        }
        // Android 11 的原 key 不动
        assertTrue(Copy.VD_OPT_APP_DESC.contains("Shizuku"));
        assertTrue(Copy.VD_HELP_TIP.contains("Shizuku"));
    }

    /** 成功页的范围说明限定在「投屏时」，其余用途指向 V61 的入口（和 V61「它会做什么」一致，协调者 12-19）。 */
    @Test public void scopeLimitedToCastAndPointsToPrivacy() {
        assertTrue(CopyVdSetup.VD_HS_SCOPE.startsWith("投屏时"));
        assertTrue(CopyVdSetup.VD_HS_SCOPE.contains("「" + CopyVdHelper.VD_HX_LINK + "」"));
    }

    /** 集成检视 m6：几处说法和实际行为对上。 */
    @Test public void wordingMatchesBehaviour() {
        // 锁屏出错时第 3 步只有「再打开无线调试」，没有「开始配对」按钮：不说「重新点一次配对」
        for (String v : new String[] {CopyVdSetup.VD_HS3_NOLOCK, CopyVdSetup.VD_HP_HELP_LOCKED}) {
            org.junit.Assert.assertTrue(v, v.contains("「使用配对码配对设备」"));
            org.junit.Assert.assertFalse(v, v.contains("重新点一次配对"));
        }
        // 开机恢复只记录、不发通知：不说「到时镜投会提醒」
        for (String v : new String[] {CopyVdSetup.VD_HS_OK_BODY, CopyVdSetup.VD_HS_OK_AUTO_REFUSED}) {
            org.junit.Assert.assertFalse(v, v.contains("提醒"));
            org.junit.Assert.assertTrue(v, v.contains("打开镜投时会告诉你"));
        }
        // 用户自己点的重新配对：不说「失效了」「7 天」
        org.junit.Assert.assertFalse(CopyVdSetup.VD_HR_REPAIR_LEAD_AGAIN.contains("失效"));
        org.junit.Assert.assertFalse(CopyVdSetup.VD_HR_REPAIR_LEAD_AGAIN.contains("7 天"));
        org.junit.Assert.assertEquals(CopyVdSetup.VD_HC_CARD_BODY,
                VdSetupFlow.expireBody(VdSetupFlow.Flow.REPAIR, true));
        org.junit.Assert.assertEquals(CopyVdSetup.VD_HC_CARD_BODY_REPAIR,
                VdSetupFlow.expireBody(VdSetupFlow.Flow.REPAIR, false));
    }

    /** DESIGN-qr-pairing §3.8：二维码版和相关文案不出现 adb、shell、端口、Binder、电脑、Shizuku、密码。 */
    @Test public void qrCopyHasNoTechWords() {
        int checked = 0;
        for (CopyClasses.Entry e : CopyClasses.entries(CopyClasses.all())) {
            if (!(e.name.startsWith("VD_HQ") || e.name.equals("VD_HP_TOQR") || e.name.startsWith("VD_HP_QR_")
                    || e.name.equals("VD_HP_HELP_QR_NONE"))) continue;
            checked++;
            String v = e.value.toLowerCase(java.util.Locale.ROOT);
            for (String w : new String[] {"adb", "shell", "端口", "binder", "电脑", "shizuku", "密码"}) {
                assertFalse(e + " " + w, v.contains(w));
            }
        }
        assertTrue(checked > 50);
    }

    /** 用户 12-19 拍板：二维码显示 5 分钟（不是设计稿的 3 分钟）；没找到电视那一行用原话。 */
    @Test public void qrDecisions() {
        assertTrue(CopyVdSetup.VD_HQ_ERR_TIMEOUT.startsWith("5 分钟没扫"));
        for (CopyClasses.Entry e : CopyClasses.all("VD_HQ")) assertFalse(e.toString(), e.value.contains("3 分钟"));
        assertEquals("没找到能显示二维码的电视", CopyVdSetup.VD_HP_QR_NONE);
        assertEquals("找电视", CopyVdSetup.VD_HP_QR_FIND);
        // 频道改名「配对」（协调者 12-19 裁定 1）
        for (String v : new String[] {CopyVdSetup.VD_HP_NOTIF_OFF, CopyVdSetup.VD_HP_NOTIF_OFF_BTN,
                CopyVdSetup.VD_HP_NOTIF_LOW, CopyVdSetup.VD_HQ_NOTIF_OFF}) {
            assertFalse(v, v.contains("「配对码」"));
            assertTrue(v, v.contains("「配对」"));
        }
        assertFalse(CopyVdSetup.VD_HQ_NOTIF_PERM.contains("填配对码"));
        assertFalse(CopyVdSetup.VD_HQ_NOTIF_OFF.contains("填配对码"));
    }
}
