package com.local.mirror.receiver;

import static org.junit.Assert.*;

import com.local.mirror.receiver.PlayerKeys.Key;
import com.local.mirror.receiver.WaitingPage.Action;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.TimeZone;
import org.junit.Test;

/** 等待页 A16 / A17 / A18，以及 A33 电视名。 */
public class WaitingPageTest {
    private static final TimeZone TZ = TimeZone.getTimeZone("Asia/Shanghai");

    private static long at(int y, int mo, int d, int h, int mi) {
        Calendar c = Calendar.getInstance(TZ);
        c.clear();
        c.set(y, mo - 1, d, h, mi);
        return c.getTimeInMillis();
    }

    @Test
    public void keys() {
        assertEquals(Action.OPEN_HELP, WaitingPage.decide(Key.CONFIRM, false, false));
        assertEquals(Action.OPEN_HELP, WaitingPage.decide(Key.MENU, false, false));
        assertEquals("面板关着时返回离开等待页", Action.PASS, WaitingPage.decide(Key.BACK, false, false));
        assertEquals(Action.PASS, WaitingPage.decide(Key.UP, false, false));
        for (Key k : new Key[] {Key.BACK, Key.CONFIRM, Key.MENU}) {
            assertEquals(Action.CLOSE_HELP, WaitingPage.decide(k, true, false));
            assertEquals(Action.CLOSE_HELP, WaitingPage.decide(k, true, true));
        }
        assertEquals(Action.PASS, WaitingPage.decide(Key.DOWN, true, false));
        assertEquals("A17：监听失败时确认 = 重试", Action.RETRY, WaitingPage.decide(Key.CONFIRM, false, true));
        assertEquals("监听失败时菜单仍打开说明", Action.OPEN_HELP, WaitingPage.decide(Key.MENU, false, true));
    }

    @Test
    public void lastLineWithTime() {
        long now = at(2026, 12, 18, 22, 0);
        assertEquals("上次：手机A · 手机上停止了投屏 · 今天 21:30",
                WaitingPage.lastLine("手机A", EndReason.Kind.PEER_USER, at(2026, 12, 18, 21, 30), now, TZ));
        assertEquals("上次：手机A · 和手机的连接断了 · 昨天",
                WaitingPage.lastLine("手机A", EndReason.Kind.TIMEOUT, at(2026, 12, 17, 23, 59), now, TZ));
        assertEquals("上次：手机A · 手机锁屏或停止了屏幕共享 · 12 月 16 日",
                WaitingPage.lastLine("手机A", EndReason.Kind.PEER_PROJECTION_STOPPED, at(2026, 12, 16, 8, 5), now, TZ));
        assertEquals("dev-verify-3 附记 1：今天时间统一用 HH:mm",
                "今天 09:05", WaitingPage.whenText(at(2027, 1, 1, 9, 5), at(2027, 1, 1, 10, 0), TZ));
        assertEquals("凌晨 1 点补零",
                "今天 01:22", WaitingPage.whenText(at(2026, 12, 19, 1, 22), at(2026, 12, 19, 1, 30), TZ));
        assertEquals("零点补零",
                "今天 00:05", WaitingPage.whenText(at(2026, 12, 19, 0, 5), at(2026, 12, 19, 0, 10), TZ));
        assertEquals("跨年的昨天", "昨天", WaitingPage.whenText(at(2026, 12, 31, 20, 0), at(2027, 1, 1, 10, 0), TZ));
        assertEquals("2025 年 3 月 2 日", WaitingPage.whenText(at(2025, 3, 2, 10, 0), now, TZ));
    }

    /** 检视 m4：等待页、「上次」和结束卡共用的时间可信判据。 */
    @Test
    public void timeTrustedRule() {
        long ok = at(2026, 12, 18, 8, 0);
        long build = at(2026, 6, 1, 0, 0);
        assertTrue(WaitingPage.timeTrusted(true, ok, build));
        assertFalse("没网", WaitingPage.timeTrusted(false, ok, build));
        assertFalse("早于编译时间", WaitingPage.timeTrusted(true, at(2026, 5, 1, 0, 0), build));
        assertFalse("早于 2025 年", WaitingPage.timeTrusted(true, at(2015, 1, 1, 0, 0), 0));
    }

    @Test
    public void untrustedClockOmitsTime() {
        long bad = at(2015, 1, 1, 8, 0);
        assertEquals("上次：手机A · 手机上停止了投屏",
                WaitingPage.lastLine("手机A", EndReason.Kind.PEER_USER, bad, bad + 60000, TZ));
        assertNull("现在的时间不可信", WaitingPage.whenText(at(2026, 12, 18, 8, 0), bad, TZ));
        assertNull("结束时间在未来（时钟往回跳了）",
                WaitingPage.whenText(at(2026, 12, 18, 8, 0), at(2026, 12, 18, 7, 0), TZ));
        assertEquals("没有名字时只写原因", "上次：手机结束了投屏", WaitingPage.lastLine("", null, bad, bad, TZ));
    }

    @Test
    public void listenErrorText() {
        assertTrue(WaitingPage.listenErrorText("监听失败：bind failed: EADDRINUSE (Address already in use)").contains("占用"));
        assertTrue(WaitingPage.listenErrorText("监听失败：Permission denied").contains("权限"));
        assertEquals(TvText.TV_LISTENFAIL_LEAD_OTHER, WaitingPage.listenErrorText(null));
    }

    /** A33：电视名不加「镜投-」前缀；取不到时用厂商 + 型号。 */
    @Test
    public void tvNameHasNoPrefix() {
        assertEquals("示例电视", DeviceInfo.displayName(" 示例电视 ", "Coocaa 8H84"));
        assertEquals("Coocaa 8H84", DeviceInfo.displayName(null, "Coocaa 8H84"));
        assertEquals("Coocaa 8H84", DeviceInfo.displayName("  ", "Coocaa 8H84"));
        assertFalse(DeviceInfo.displayName("示例电视", "x").startsWith("镜投-"));
    }

    /** A16：说明面板不列信息键，菜单写作齿轮。 */
    @Test
    public void helpTextFollowsRemote() {
        StringBuilder t = new StringBuilder();
        for (String[] row : TvText.TV_MENU_ROWS) for (String cell : row) if (cell != null) t.append(cell).append('\n');
        assertFalse(t.toString().contains("信息"));
        assertTrue("菜单键帽画成齿轮", t.toString().contains(TvText.K_MENU));
        assertEquals(6, TvText.TV_MENU_ROWS.length);
    }

    /**
     * dev-verify-5-user C11b：有线 + Wi-Fi 同时在线时，「其他地址」接在端口那一行右边，
     * 不再另起一行（另起一行会被 224 高的底栏裁掉）。只列第二个地址，三个及以上加「等」。
     */
    @Test
    public void moreIpsOnPortLine() {
        assertNull("没有地址", WaitingPage.moreIpsText(null));
        assertNull("没有地址", WaitingPage.moreIpsText(Collections.<String>emptyList()));
        assertNull("单个地址不显示", WaitingPage.moreIpsText(Collections.singletonList("10.0.0.96")));
        assertEquals("双地址", "其他地址：192.168.1.11",
                WaitingPage.moreIpsText(Arrays.asList("10.0.0.96", "192.168.1.11")));
        assertEquals("三个地址只列第二个，加「等」", "其他地址：192.168.1.11 等",
                WaitingPage.moreIpsText(Arrays.asList("10.0.0.96", "192.168.1.11", "192.168.49.1")));
        assertEquals("最长的 IPv4 也只占一个地址的位置", "其他地址：255.255.255.255 等",
                WaitingPage.moreIpsText(Arrays.asList("10.0.0.2", "255.255.255.255", "1.1.1.1", "2.2.2.2")));
    }
}
