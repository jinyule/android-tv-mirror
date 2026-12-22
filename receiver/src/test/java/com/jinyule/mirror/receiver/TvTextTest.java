package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.Protocol;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.Test;

/** 电视文案（IMPL-SPEC §6.10–§6.12 + Fable 检视 REVIEW-IMPL-SPEC 新增的 key）：key 齐全、内容和规格一致、写法约定。 */
public class TvTextTest {
    /** 规格 §6.10–§6.12 的全部 key（「_sub」等缩写已展开；tv_stats_k_* 按 BO-m1 逐个列出）。 */
    private static final List<String> SPEC_KEYS = Arrays.asList(
            // §6.10
            "tv_brand", "tv_brand_sub", "tv_date", "tv_wait_lead",
            "tv_wait_step1", "tv_wait_step2", "tv_wait_step3", "tv_wait_first_screensaver", "tv_wait_last", "tv_booting_eb", "tv_booting_lead",
            "tv_listenfail_eb", "tv_listenfail_lead", "tv_retry", "tv_retrying", "tv_retry_hint", "tv_tech",
            "tv_nonet_eb", "tv_nonet_lead", "tv_noip_eb", "tv_noip_lead", "tv_noip_sub", "tv_qr_soon",
            "tv_net_label", "tv_net_wired", "tv_net_wifi_named", "tv_net_wifi_unknown", "tv_net_wired_wifi",
            "tv_net_wired_wifi_named", "tv_net_other", "tv_net_none", "tv_ip_label", "tv_ip_two", "tv_ip_two_etc",
            "tv_qr_scanned", "tv_qr_scanned_noname", "tv_keys_head", "tv_menu_title",
            "tv_menu_mode", "tv_menu_mode_sub", "tv_menu_fill", "tv_menu_fill_sub", "tv_menu_stats",
            "tv_menu_stats_sub", "tv_menu_hint", "tv_menu_back", "tv_menu_back_sub", "tv_menu_home",
            "tv_menu_home_sub", "tv_menu_close",
            // §6.11
            "tv_recv_eb", "tv_recv_title", "tv_recv_sub", "tv_recv_sub_late", "tv_recv_keys", "tv_hint_title",
            "tv_hint_lr", "tv_hint_up", "tv_hint_down", "tv_hint_back", "tv_mode_low", "tv_mode_low_desc",
            "tv_mode_quality", "tv_mode_quality_desc", "tv_mode_pending", "tv_mode_pending_sub", "tv_mode_done",
            "tv_no_response", "tv_no_response_mode", "tv_no_response_fill", "tv_stall_mode", "tv_stall_fill",
            "tv_fill_head", "tv_fill_switch", "tv_fill_sync", "tv_fill_portrait", "tv_fill_169",
            "tv_fill_from_phone", "tv_stats_title", "tv_stats_more", "tv_stats_dev_title", "tv_stats_dev_more",
            // §6.13：tv_stats_k_* / tv_stats_kd_* 逐个列出（26 个）+ 三列标题（检视 m8）
            "tv_stats_k_source", "tv_stats_k_mode", "tv_stats_k_picture", "tv_stats_k_latency",
            "tv_stats_k_net", "tv_stats_k_drop",
            "tv_stats_kd_res", "tv_stats_kd_nominal", "tv_stats_kd_fps", "tv_stats_kd_latency", "tv_stats_kd_decode",
            "tv_stats_kd_pipeline", "tv_stats_kd_vo",
            "tv_stats_kd_rate", "tv_stats_kd_rtt", "tv_stats_kd_buffer", "tv_stats_kd_frames", "tv_stats_kd_drop",
            "tv_stats_kd_queue", "tv_stats_kd_source",
            "tv_stats_kd_audio", "tv_stats_kd_av", "tv_stats_kd_ablock", "tv_stats_kd_backlog", "tv_stats_kd_encode",
            "tv_stats_kd_mode",
            "tv_stats_col_video", "tv_stats_col_net", "tv_stats_col_audio",
            "tv_stats_v_pipeline", "tv_prompt_title", "tv_prompt_sub", "tv_prompt_ok", "tv_prompt_back",
            "tv_chip_title", "tv_chip_ok", "tv_chip_back", "tv_prompt_other_key", "tv_allowed", "tv_denied",
            "tv_denied_sub", "tv_compat", "tv_compat_sub", "tv_audio_joined", "tv_stall", "tv_stall_sub",
            "tv_recovered", "tv_end_eb", "tv_end_sub", "tv_end_keys",
            // §6.12
            "tv_reason_tvback", "tv_reason_user", "tv_reason_projection_stopped", "tv_reason_encoder_error",
            "tv_reason_switched", "tv_reason_lost", "tv_reason_other", "tv_reason_tv_exit",
            "tv_reason_vd_lost", "tv_reason_switch_failed");

    /** 检视 REVIEW-IMPL-SPEC 新增（TV-M1、TV-M2、TV-M4、TV-m11、BO-m1）。 */
    private static final List<String> REVIEW_KEYS = Arrays.asList(
            "tv_restoring", "tv_recv_title_noname", "tv_end_sub_noname", "tv_wait_last_noname",
            "tv_hint_title_noname", "tv_prompt_sub_noname", "tv_denied_sub_noname", "tv_keys_head_menu",
            "tv_fit_contain", "tv_fit_contain_desc", "tv_fit_cover", "tv_fit_cover_desc", "tv_fit_stretch",
            "tv_fit_stretch_desc", "tv_reason_no_picture", "tv_hint_ok_to_low", "tv_hint_ok_to_quality");

    private static String get(String key) throws Exception {
        Field f = TvText.class.getDeclaredField(key.toUpperCase());
        return (String) f.get(null);
    }

    @Test
    public void allSpecKeysPresent() throws Exception {
        for (String k : SPEC_KEYS) {
            try {
                String v = get(k);
                assertNotNull(k, v);
                assertFalse(k, v.trim().isEmpty());
            } catch (NoSuchFieldException e) {
                fail("缺少文案 key：" + k);
            }
        }
        for (String k : REVIEW_KEYS) {
            try {
                assertFalse(k, get(k).trim().isEmpty());
            } catch (NoSuchFieldException e) {
                fail("缺少检视新增的文案 key：" + k);
            }
        }
    }

    /** 逐条核对规格原文（抽查易错的几条）。 */
    @Test
    public void specWording() throws Exception {
        assertEquals("用手机相机或镜投扫一扫，就能添加这台电视", get("tv_wait_lead"));
        assertEquals("dev-verify-5-user C10：说清是屏保吞了确认键；第 16 轮：关掉屏保后可能不在等待页",
                "出现屏保时先按 [返回] 关掉（确认键没反应）；没回到这一页就重新打开镜投",
                get("tv_wait_first_screensaver"));
        assertEquals("按 [确认] 立即重试", get("tv_retry_hint"));
        assertEquals("在手机上点「开始投屏」", get("tv_wait_step3"));
        assertFalse("只投一个 App 不需要允许录屏", get("tv_wait_step3").contains("录屏"));
        assertEquals("用手机相机扫这个二维码", get("tv_wait_step2"));
        assertEquals("说清在哪里输入，和手机上「输入电视地址」对得上", "扫不了，就在手机上输入电视地址：", get("tv_ip_label"));
        assertEquals("可能被电视上别的应用占着，重启电视再试", get("tv_listenfail_lead"));
        assertEquals("电视连的网络", get("tv_net_label"));
        assertEquals("读不到名字不乱猜，告诉去哪里看", "Wi‑Fi（名字在电视的网络设置里看）", get("tv_net_wifi_unknown"));
        assertEquals("按 [确认] 看遥控器怎么用", get("tv_keys_head"));
        assertEquals("按 [菜单] 看遥控器怎么用", get("tv_keys_head_menu"));
        assertEquals("按 [返回]、[确认] 或 [菜单] 关闭", get("tv_menu_close"));
        assertEquals("正在接收「{phone}」的画面…", get("tv_recv_title"));
        assertEquals("「{phone}」想投屏到这台电视", get("tv_prompt_title"));
        assertEquals("正在投「%1$s」 · 已请求 %2$s", get("tv_prompt_sub"));
        assertEquals("先处理换手机请求：[确认] 切换 / [返回] 拒绝", get("tv_prompt_other_key"));
        assertEquals("继续投「%1$s」；1 分钟内它再来也会被拒绝", get("tv_denied_sub"));
        assertEquals("还有 %1$d 秒回到等待页", get("tv_stall_sub"));
        assertEquals("视频层 · low delay 开", get("tv_stats_v_pipeline"));
        assertEquals("手机锁屏或停止了屏幕共享", get("tv_reason_projection_stopped"));
        assertEquals("电视离开了投屏画面", get("tv_reason_tv_exit"));
        assertEquals("没有收到手机的画面", get("tv_reason_no_picture"));
        assertEquals("正在恢复画面…", get("tv_restoring"));
        assertEquals("手机的后台投屏服务停止了", get("tv_reason_vd_lost"));
        assertEquals("切换到另一台手机时连接中断，请在手机上重新投屏", get("tv_reason_switch_failed"));
    }

    /** §6.13 统计标签逐条核对（检视 m8：详细档和简要档同名的也各自一个 key）。 */
    @Test
    public void statsLabels() throws Exception {
        String[][] want = {
                {"tv_stats_k_source", "来源"}, {"tv_stats_k_mode", "模式"}, {"tv_stats_k_picture", "画面"},
                {"tv_stats_k_latency", "延迟"}, {"tv_stats_k_net", "网络"}, {"tv_stats_k_drop", "丢帧"},
                {"tv_stats_kd_res", "分辨率"}, {"tv_stats_kd_nominal", "标称"}, {"tv_stats_kd_fps", "帧率"},
                {"tv_stats_kd_latency", "延迟"}, {"tv_stats_kd_decode", "解码"}, {"tv_stats_kd_pipeline", "管线"},
                {"tv_stats_kd_vo", "视频层"}, {"tv_stats_kd_rate", "码率"}, {"tv_stats_kd_rtt", "往返"},
                {"tv_stats_kd_buffer", "缓冲"}, {"tv_stats_kd_frames", "帧数"}, {"tv_stats_kd_drop", "丢帧"},
                {"tv_stats_kd_queue", "队列"}, {"tv_stats_kd_source", "来源"}, {"tv_stats_kd_audio", "音频"},
                {"tv_stats_kd_av", "音画"}, {"tv_stats_kd_ablock", "音频块"}, {"tv_stats_kd_backlog", "积压"},
                {"tv_stats_kd_encode", "编码"}, {"tv_stats_kd_mode", "模式"},
                {"tv_stats_col_video", "画面与解码"}, {"tv_stats_col_net", "网络"}, {"tv_stats_col_audio", "音频与手机"}};
        for (String[] kv : want) assertEquals(kv[0], kv[1], get(kv[0]));
    }

    /** 检视 m9：名字里有 %、%1$s、{phone}、「 · 」时照原样放进去，不进 String.format。 */
    @Test
    public void namesAreNotFormatPatterns() {
        assertEquals("上次：100% · 手机上停止了投屏 · 昨天", TvText.waitLast("100%", TvText.TV_REASON_USER, "昨天"));
        assertEquals("上次：%1$s · 手机上停止了投屏", TvText.waitLast("%1$s", TvText.TV_REASON_USER, null));
        assertEquals("上次：a · b · 手机上停止了投屏", TvText.waitLast("a · b", TvText.TV_REASON_USER, null));
        assertEquals("上次：{phone} · 手机上停止了投屏", TvText.waitLast("{phone}", TvText.TV_REASON_USER, null));
        assertEquals("上次：手机A · 手机上停止了投屏",
                WaitingPage.lastLine("手机A", EndReason.Kind.PEER_USER, 0, 0, java.util.TimeZone.getTimeZone("UTC")));
        assertEquals("上次：50%off · 手机上停止了投屏",
                WaitingPage.lastLine("50%off", EndReason.Kind.PEER_USER, 0, 0, java.util.TimeZone.getTimeZone("UTC")));
    }

    /** A17 / 检视 m3：监听失败主文按原因分开写。 */
    @Test
    public void listenFailLead() {
        assertEquals(TvText.TV_LISTENFAIL_LEAD, TvText.listenFailLead("bind failed: EADDRINUSE (Address already in use)"));
        assertEquals(TvText.TV_LISTENFAIL_LEAD_PERM, TvText.listenFailLead("bind failed: EACCES (Permission denied)"));
        assertEquals(TvText.TV_LISTENFAIL_LEAD_OTHER, TvText.listenFailLead("java.net.SocketException: boom"));
        assertEquals(TvText.TV_LISTENFAIL_LEAD_OTHER, TvText.listenFailLead(null));
    }

    /** 约定：键帽标记只用遥控器上有的键（C6：没有信息键）；不出现「信息键」；占位符只有 {phone} / %n$s / %n$d。 */
    @Test
    public void conventions() throws Exception {
        Set<String> keys = new HashSet<String>(Arrays.asList("确认", "返回", "菜单", "左右", "上", "下", "主页", "齿轮"));
        Pattern cap = Pattern.compile("\\[([^\\]]*)\\]");
        Pattern brace = Pattern.compile("\\{([^}]*)\\}");
        for (Field f : TvText.class.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) || f.getType() != String.class) continue;
            String v = (String) f.get(null);
            assertFalse(f.getName(), v.contains("信息键"));
            for (String bad : new String[] {"端口", "27183"}) assertFalse(f.getName() + " 含「" + bad + "」", v.contains(bad));
            Matcher m = cap.matcher(v);
            while (m.find()) assertTrue(f.getName() + " 键帽：" + m.group(1), keys.contains(m.group(1)));
            m = brace.matcher(v);
            while (m.find()) {
                assertTrue(f.getName() + " 占位符：" + m.group(1), m.group(1).equals("phone"));
            }
        }
    }

    @Test
    public void helpers() {
        assertEquals("上次：iQOO 12 · 手机上停止了投屏 · 今天 21:30",
                TvText.waitLast("iQOO 12", TvText.TV_REASON_USER, "今天 21:30"));
        assertEquals("名字为空", "上次：手机上停止了投屏 · 昨天", TvText.waitLast("", TvText.TV_REASON_USER, "昨天"));
        assertEquals("时间不可信", "上次：iQOO 12 · 手机上停止了投屏", TvText.waitLast("iQOO 12", TvText.TV_REASON_USER, null));
        assertEquals("上次：手机上停止了投屏", TvText.waitLast(null, TvText.TV_REASON_USER, null));
        assertEquals("{phone} · 21:33 · 马上回到等待页", TvText.endSubTemplate(true, "21:33"));
        assertEquals("21:33 · 马上回到等待页", TvText.endSubTemplate(false, "21:33"));
        assertEquals("马上回到等待页", TvText.endSubTemplate(false, null));
        assertEquals("12 月 18 日 星期五", TvText.date(12, 18, java.util.Calendar.FRIDAY));
        assertEquals("1 月 4 日 星期日", TvText.date(1, 4, java.util.Calendar.SUNDAY));
        assertEquals("切到观影", TvText.hintOk(Protocol.MODE_LOW_LATENCY));
        assertEquals("切到跟手", TvText.hintOk(Protocol.MODE_QUALITY));
        assertEquals("跟手模式", TvText.modeName(Protocol.MODE_LOW_LATENCY));
        assertEquals("观影", TvText.modeShort(Protocol.MODE_QUALITY));
        assertEquals("放大铺满", TvText.fitName(Protocol.FIT_COVER));
        assertEquals("铺满，但画面变形", TvText.fitSub(Protocol.FIT_STRETCH));
        assertEquals("完整显示", TvText.fitName("unknown"));
        assertEquals("「小王」想投屏到这台电视", TvText.fill(TvText.TV_PROMPT_TITLE, "小王"));
    }

    /** A14 原因表全部走文案表。 */
    @Test
    public void reasonsComeFromTable() {
        assertEquals(TvText.TV_REASON_TVBACK, EndReason.textOf(EndReason.Kind.TV_USER));
        assertEquals(TvText.TV_REASON_TV_EXIT, EndReason.textOf(EndReason.Kind.TV_EXIT));
        assertEquals(TvText.TV_REASON_USER, EndReason.textOf(EndReason.Kind.PEER_USER));
        assertEquals(TvText.TV_REASON_PROJECTION_STOPPED, EndReason.textOf(EndReason.Kind.PEER_PROJECTION_STOPPED));
        assertEquals(TvText.TV_REASON_ENCODER_ERROR, EndReason.textOf(EndReason.Kind.PEER_ENCODER_ERROR));
        assertEquals(TvText.TV_REASON_SWITCHED, EndReason.textOf(EndReason.Kind.PEER_SWITCHED));
        assertEquals(TvText.TV_REASON_LOST, EndReason.textOf(EndReason.Kind.TIMEOUT));
        assertEquals(TvText.TV_REASON_LOST, EndReason.textOf(EndReason.Kind.CONNECTION_ERROR));
        assertEquals(TvText.TV_REASON_OTHER, EndReason.textOf(EndReason.Kind.PEER_OTHER));
        assertEquals(TvText.TV_REASON_VD_LOST, EndReason.peerBye(Protocol.BYE_VD_LOST).text());
        assertEquals(EndReason.Category.PEER_END, EndReason.peerBye(Protocol.BYE_VD_LOST).category());
        assertEquals("持久化代码能还原", EndReason.Kind.PEER_VD_LOST, EndReason.fromCode("peer_vd_lost").kind);
        assertEquals(TvText.TV_REASON_SWITCH_FAILED, EndReason.textOf(EndReason.Kind.SWITCH_FAILED));
    }

    // ---------------- 二维码配对（DESIGN-qr-pairing §4.3） ----------------

    private static final List<String> QR_KEYS = Arrays.asList(
            "tv_qr_eb", "tv_qr_title", "tv_qr_step1", "tv_qr_step2", "tv_qr_from", "tv_qr_from_noname", "tv_qr_note",
            "tv_qr_keys", "tv_qr_card_title", "tv_qr_card_sub", "tv_qr_card_sub_noname", "tv_qr_card_keys",
            "tv_qr_done_eb", "tv_qr_done_title", "tv_qr_done_sub", "tv_qr_done_sub_short", "tv_qr_gone_title",
            "tv_qr_gone_sub", "tv_qr_fail_title", "tv_qr_fail_sub");

    @Test
    public void qrKeysAndWording() throws Exception {
        for (String k : QR_KEYS) {
            try {
                assertFalse(k, get(k).trim().isEmpty());
            } catch (NoSuchFieldException e) {
                fail("缺少二维码配对文案 key：" + k);
            }
        }
        assertEquals("用手机扫右边的二维码", get("tv_qr_title"));
        assertEquals("① 在手机「设置」的「无线调试」里，点「使用二维码配对设备」", get("tv_qr_step1"));
        assertEquals("来自「{phone}」 · 还剩 %1$s", get("tv_qr_from"));
        assertEquals("按 [返回] 关掉二维码", get("tv_qr_keys"));
        assertEquals("[返回] 关掉", get("tv_qr_card_keys"));
        assertEquals("要配对的话，在手机上再点一次「在电视上显示二维码」", get("tv_qr_gone_sub"));
    }

    /** 小白原则：二维码文案不出现 adb、shell、端口、Binder、电脑；不写死分钟数（显示期是 5 分钟，Q2-B）。 */
    @Test
    public void qrWordingIsPlain() throws Exception {
        for (String k : QR_KEYS) {
            String v = get(k).toLowerCase(java.util.Locale.ROOT);
            for (String bad : new String[] {"adb", "shell", "端口", "binder", "电脑", "3 分钟", "三分钟"}) {
                assertFalse(k + " 含「" + bad + "」", v.contains(bad));
            }
        }
    }

    @Test
    public void qrFromLine() {
        assertEquals("来自「iQOO 12」 · 还剩 5:00", TvText.qrFrom("iQOO 12", 300_000, false));
        assertEquals("来自「iQOO 12」 · 还剩 4:59", TvText.qrFrom("iQOO 12", 299_000, false));
        assertEquals("向上取整", "来自「iQOO 12」 · 还剩 5:00", TvText.qrFrom("iQOO 12", 299_001, false));
        assertEquals("不足一秒按一秒", "来自一台手机 · 还剩 0:01", TvText.qrFrom("", 200, false));
        assertEquals("来自一台手机 · 还剩 0:00", TvText.qrFrom(null, -5, true));
        assertEquals("来自「100%」 · 还剩 2:41", TvText.qrFrom("100%", 161_000, true));
        assertEquals("名字里的占位符照原样", "来自「%1$s」 · 还剩 0:30", TvText.qrFrom("%1$s", 30_000, false));
        assertEquals("10:00", TvText.qrRemaining(600_000));
    }
}
