package com.local.mirror.receiver;

import static org.junit.Assert.*;

import java.lang.reflect.Field;
import java.util.Arrays;
import java.util.List;
import org.junit.Test;

/** 电视令牌（IMPL-SPEC §2.1.2 / §2.3.2 / §2.4 / §2.6 + 检视意见）：值和规格一致、字号下限。 */
public class TvTokensTest {
    @Test
    public void colors() {
        assertEquals(0xFF08080A, TvTokens.Colors.PAGE_BG);
        assertEquals(0xFF050506, TvTokens.Colors.PAGE_BG_BLACK);
        assertEquals(0xFF121214, TvTokens.Colors.PANEL_BG);
        assertEquals(0x8C000000, TvTokens.Colors.VIGNETTE_EDGE);
        assertEquals(0x1AF3B54A, TvTokens.Colors.VIGNETTE_GLOW);
        assertEquals(0xFFEFEAE2, TvTokens.Colors.TEXT1);
        assertEquals(0xFFCFC9C0, TvTokens.Colors.BODY);
        assertEquals(0xFFBDB7AE, TvTokens.Colors.SUB);
        assertEquals(0xFFA8A29A, TvTokens.Colors.TEXT2);
        assertEquals(0xFFF3B54A, TvTokens.Colors.AMBER);
        assertEquals(0xFFF06A55, TvTokens.Colors.RED);
        assertEquals(0xFF1A1408, TvTokens.Colors.INK);
        assertEquals(0xD60B0B0D, TvTokens.Colors.STRIP_BG);
        assertEquals(0xDB0B0B0D, TvTokens.Colors.PANEL_BG86);
        assertEquals(0xE60B0B0D, TvTokens.Colors.HINT_BG);
        assertEquals(0xF2100F0E, TvTokens.Colors.PROMPT_BG);
        assertEquals(0xEB100F0E, TvTokens.Colors.CHIP_BG);
        assertEquals(0x0FEFEAE2, TvTokens.Colors.OVERLAY_RING);
        assertEquals(0x59F3B54A, TvTokens.Colors.PROMPT_RING);
        assertEquals(0x8CEFEAE2, TvTokens.Colors.KEYCAP_LINE);
        assertEquals(0x24EFEAE2, TvTokens.Colors.DIVIDER);
        assertEquals(0x38EFEAE2, TvTokens.Colors.SEG_LINE);
        assertEquals(0x59EFEAE2, TvTokens.Colors.BTN_LINE);
        assertEquals(0x1AEFEAE2, TvTokens.Colors.BTN_BUSY_BG);
        assertEquals(0x1FEFEAE2, TvTokens.Colors.TRACK);
        assertEquals(0xFF0B0B0D, TvTokens.Colors.FOCUS_GAP);
        assertEquals(0xFFEFEAE2, TvTokens.Colors.FOCUS_RING);
        assertEquals(0x14F3B54A, TvTokens.Colors.FILL_ON_BG);
    }

    /** 浮层底只能是固定透明度的实色（不模糊）：alpha 都在 84%～95%。 */
    @Test
    public void overlayAlphas() {
        for (int c : new int[] {TvTokens.Colors.STRIP_BG, TvTokens.Colors.PANEL_BG86, TvTokens.Colors.HINT_BG,
                TvTokens.Colors.PROMPT_BG, TvTokens.Colors.CHIP_BG}) {
            int a = c >>> 24;
            assertTrue(Integer.toHexString(c), a >= 0xD6 && a <= 0xF2);
        }
    }

    @Test
    public void sizes() {
        assertEquals(32, TvTokens.Size.BRAND);
        assertEquals(128, TvTokens.Size.CLOCK);
        assertEquals(96, TvTokens.Size.TV_NAME);
        assertEquals(72, TvTokens.Size.TV_NAME_SMALL);
        assertEquals(104, TvTokens.Size.IP);
        assertEquals(32, TvTokens.Size.STRIP_TITLE);
        assertEquals(38, TvTokens.Size.PROMPT_TITLE);
        assertEquals(64, TvTokens.Size.CENTER_BIG);
        assertEquals(44, TvTokens.Size.MENU_TITLE);
        assertEquals(24, TvTokens.Size.TECH);
        assertEquals(0.32f, TvTokens.Spacing.BRAND, 0f);
        assertEquals(0.16f, TvTokens.Spacing.EYEBROW, 0f);
    }

    /** 电视最小字号 24（只给技术信息和详细档统计），其余用户要读的 ≥ 28。 */
    @Test
    public void minimumFontSizes() throws Exception {
        List<String> small = Arrays.asList("TECH", "STATS_DEV", "STATS_DEV_NUM", "MIN");
        for (Field f : TvTokens.Size.class.getDeclaredFields()) {
            if (f.getType() != int.class) continue;
            int v = f.getInt(null);
            assertTrue(f.getName(), v >= TvTokens.Size.MIN);
            if (!small.contains(f.getName())) assertTrue(f.getName() + "=" + v, v >= TvTokens.Size.MIN_READ);
        }
    }

    @Test
    public void spacing() {
        assertEquals(96, TvTokens.Space.SAFE_X);
        assertEquals(54, TvTokens.Space.SAFE_Y);
        assertEquals(72, TvTokens.Space.OVERLAY_BOTTOM);
        assertEquals(24, TvTokens.Space.OVERLAY_GAP);
        assertEquals(1100, TvTokens.Space.STRIP_MAX_W);
        assertEquals("检视 TV-M3", 1180, TvTokens.Space.STRIP_HINT_MAX_W);
        assertEquals(940, TvTokens.Space.FILL_W);
        assertEquals(1300, TvTokens.Space.PROMPT_W);
        assertEquals(780, TvTokens.Space.CHIP_MAX_W);
        assertEquals(52, TvTokens.Space.KEYCAP_H);
        assertEquals(72, TvTokens.Space.BUTTON_H);
        assertEquals(760, TvTokens.Space.MENU_W);
        assertEquals(332, TvTokens.Space.TITLE_BOTTOM);
        assertEquals(224, TvTokens.Space.FOOT_H);
        // C11b：「其他地址」接在端口右边。端口文字实测 430 px、按键图例实测 650 px（酷开 1920 × 1080 截图），
        // 「其他地址：255.255.255.255 等」约 380 px；最大宽放满时离按键图例仍有 ≥ 100 px
        assertTrue("其他地址不挤到按键图例", TvTokens.Space.SAFE_X + 430 + TvTokens.Space.IP_MORE_GAP
                + TvTokens.Space.IP_MORE_MAX_W <= TvTokens.STAGE_W - TvTokens.Space.SAFE_X - 650 - 100);
        assertTrue("最长一条放得下", TvTokens.Space.IP_MORE_MAX_W >= 400);
        assertEquals("安全区内", TvTokens.STAGE_W - 2 * TvTokens.Space.SAFE_X, TvTokens.Space.TV_NAME_MAX_W);
        assertEquals("检视 TV-m4：详细档三列等宽", (1728 - 72 - 2 * TvTokens.Space.STATS_COL_GAP) / 3,
                TvTokens.Space.STATS_DEV_LABEL_W + TvTokens.Space.STATS_LABEL_GAP + TvTokens.Space.STATS_DEV_VALUE_W);
    }

    @Test
    public void motion() {
        assertEquals(200, TvTokens.Motion.OVERLAY_IN_MS);
        assertEquals(150, TvTokens.Motion.OVERLAY_OUT_MS);
        assertEquals(300, TvTokens.Motion.TRANSITION_OUT_MS);
        assertEquals(1100, TvTokens.Motion.PROGRESS_MS);
        assertEquals(8, TvTokens.Motion.COUNTDOWN_STEPS);
    }

    /** DESIGN-qr-pairing §4.2：白底黑码、整页底不透明（第 31 轮，原 92%）、卡片和模块边长、左栏放得下。 */
    @Test
    public void qrTokens() {
        assertEquals(0xFFFFFFFF, TvTokens.Colors.QR_BG);
        assertEquals(0xFF000000, TvTokens.Colors.QR_INK);
        assertEquals(TvTokens.Colors.PAGE_BG & 0xFFFFFF, TvTokens.Colors.QR_SCRIM & 0xFFFFFF);
        assertEquals("不在投屏版整页底不透明", 0xFF, TvTokens.Colors.QR_SCRIM >>> 24);
        assertEquals(852, TvTokens.Space.QR_CARD);
        assertEquals(640, TvTokens.Space.QR_CAST_CARD);
        assertEquals(4, TvTokens.Space.QR_QUIET);
        // 第 30 轮：版本 3（29 模块）T52 每模块 23 px、卡 851；老手机的版本 4（33 模块）T52 20 px、820
        // 第 33 轮：T53（别的手机在投屏）版本 3 17 px、629，版本 4 15 px、615
        assertEquals(23, QrPairLayout.idleModule(29));
        assertEquals(851, QrPairLayout.cardSide(29, QrPairLayout.idleModule(29)));
        assertEquals(17, QrPairLayout.castModule(29));
        assertEquals(20, QrPairLayout.idleModule(33));
        assertEquals(15, QrPairLayout.castModule(33));
        assertTrue("卡上下都在页面里", QrPairLayout.cardSide(29, 23) <= TvTokens.STAGE_H - 2 * 96);
        int leftCol = QrPairLayout.idleLeftColumn(TvTokens.Space.QR_CARD);
        assertTrue("大字（10 字 × 72 px）放得下", 10 * TvTokens.Size.QR_TITLE <= leftCol);
        assertTrue("步骤 ① 逗号前（约 17 字 × 34 px）、步骤 ②（约 20 字）放得下", 20 * TvTokens.Size.QR_STEP <= leftCol);
        assertEquals(2000, TvTokens.Motion.QR_DONE_MS);
        assertEquals(3000, TvTokens.Motion.QR_GONE_MS);
    }
}
