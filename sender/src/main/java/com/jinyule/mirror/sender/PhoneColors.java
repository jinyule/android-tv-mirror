package com.jinyule.mirror.sender;

import android.content.Context;
import android.content.res.Configuration;

/**
 * 手机端颜色令牌（方案 2 影院暗场 IMPL-SPEC §2.1.1），夜间 / 日间两套，跟随系统（B2-3 b）。
 * 界面所有颜色都从这里取，不在视图代码里写色值。
 */
final class PhoneColors {
    final boolean night;
    final int bg;
    final int surface1;
    final int surface2;
    final int surface3;
    final int line;
    final int line2;
    final int text1;
    final int text2;
    final int text3;
    final int amber;
    final int amberText;
    final int amberSoft;
    final int amberLine;
    final int ink;
    final int red;
    final int redSoft;
    final int scrim;
    final int screenBg;
    final int screenBorder;
    final int screenBorderCast;
    final int screenText1;
    final int screenText2;
    final int screenLine;
    final int screenChip;
    final int screenAmber;
    final int screenRed;
    final int screenProgTrack;
    final int glow;
    final int glowRed;
    final int dialogBg;
    final int sheetBg;
    final int snackBg;
    final int snackText;
    final int snackIcon;
    final int switchTrackOff;
    final int switchKnobOff;
    /** 波纹色（IMPL-SPEC §3 开头）。 */
    final int ripple;
    /** 日间银幕卡阴影色（检视 PH-m5），夜间不用。 */
    final int screenShadow;

    private PhoneColors(boolean night, int[] c, int ripple, int screenShadow) {
        this.night = night;
        int i = 0;
        bg = c[i++];
        surface1 = c[i++];
        surface2 = c[i++];
        surface3 = c[i++];
        line = c[i++];
        line2 = c[i++];
        text1 = c[i++];
        text2 = c[i++];
        text3 = c[i++];
        amber = c[i++];
        amberText = c[i++];
        amberSoft = c[i++];
        amberLine = c[i++];
        ink = c[i++];
        red = c[i++];
        redSoft = c[i++];
        scrim = c[i++];
        screenBg = c[i++];
        screenBorder = c[i++];
        screenBorderCast = c[i++];
        screenText1 = c[i++];
        screenText2 = c[i++];
        screenLine = c[i++];
        screenChip = c[i++];
        screenAmber = c[i++];
        screenRed = c[i++];
        screenProgTrack = c[i++];
        glow = c[i++];
        glowRed = c[i++];
        dialogBg = c[i++];
        sheetBg = c[i++];
        snackBg = c[i++];
        snackText = c[i++];
        snackIcon = c[i++];
        switchTrackOff = c[i++];
        switchKnobOff = c[i];
        this.ripple = ripple;
        this.screenShadow = screenShadow;
    }

    static final PhoneColors NIGHT = new PhoneColors(true, new int[] {
            0xFF0B0B0D, 0xFF151517, 0xFF1E1D21, 0xFF26252A, 0x14EFEAE2, 0x29EFEAE2,
            0xFFEFEAE2, 0xFFA8A29A, 0xFF8C877E,
            0xFFF3B54A, 0xFFF3B54A, 0x1FF3B54A, 0x73F3B54A, 0xFF1A1408,
            0xFFF06A55, 0x1FF06A55, 0x99000000,
            0xFF0E0E10, 0x1AEFEAE2, 0x8CF3B54A, 0xFFEFEAE2, 0xFFA8A29A, 0x29EFEAE2, 0xFFD9D3CA, 0xFFF3B54A,
            0xFFF06A55, 0x0FEFEAE2,
            0xFFF3B54A, 0xFFF06A55,
            0xFF18181B, 0xFF18181B, 0xFF2B2A2F, 0xFFEFEAE2, 0xFFF3B54A,
            0xFF26252A, 0xFFEFEAE2,
    }, 0x29EFEAE2, 0);

    static final PhoneColors DAY = new PhoneColors(false, new int[] {
            0xFFF4F0E9, 0xFFFFFDF9, 0xFFEAE5DC, 0xFFE0DAD0, 0x171B1915, 0x2E1B1915,
            0xFF1B1915, 0xFF5F584F, 0xFF6B645B,
            0xFFE9A93A, 0xFF8A5A00, 0x29E9A93A, 0x8CB07414, 0xFF1A1408,
            0xFFA33A2A, 0x17A33A2A, 0x73140F0A,
            0xFFFFFDF9, 0x1A1B1915, 0x8CB07414, 0xFF1B1915, 0xFF5F584F, 0x291B1915, 0xFF3D3830, 0xFF8A5A00,
            0xFFA33A2A, 0x141B1915,
            0xFFE9A93A, 0xFFA33A2A,
            0xFFFFFDF9, 0xFFFFFDF9, 0xFF1B1915, 0xFFF4F0E9, 0xFFE9A93A,
            0xFF8F877B, 0xFFFFFFFF,
    }, 0x1F1B1915, 0xFF281C0A);

    static boolean isNight(Context ctx) {
        int mode = ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        return mode == Configuration.UI_MODE_NIGHT_YES;
    }

    static PhoneColors of(Context ctx) {
        return isNight(ctx) ? NIGHT : DAY;
    }

    /** 把颜色的 alpha 乘以 a（0–1）。 */
    static int alpha(int color, float a) {
        int al = Math.round(((color >>> 24) & 0xFF) * a);
        return (al << 24) | (color & 0x00FFFFFF);
    }

    /** 同色相、指定 alpha（0–1）。 */
    static int withAlpha(int color, float a) {
        return (Math.round(a * 255) << 24) | (color & 0x00FFFFFF);
    }
}
