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

    private PhoneColors(boolean night) {
        this.night = night;
        bg = night ? 0xFF0B0B0D : 0xFFF4F0E9;
        surface1 = night ? 0xFF151517 : 0xFFFFFDF9;
        surface2 = night ? 0xFF1E1D21 : 0xFFEAE5DC;
        surface3 = night ? 0xFF26252A : 0xFFE0DAD0;
        line = night ? 0x14EFEAE2 : 0x171B1915;
        line2 = night ? 0x29EFEAE2 : 0x2E1B1915;
        text1 = night ? 0xFFEFEAE2 : 0xFF1B1915;
        text2 = night ? 0xFFA8A29A : 0xFF5F584F;
        text3 = night ? 0xFF8C877E : 0xFF6B645B;
        amber = night ? 0xFFF3B54A : 0xFFE9A93A;
        amberText = night ? 0xFFF3B54A : 0xFF8A5A00;
        amberSoft = night ? 0x1FF3B54A : 0x29E9A93A;
        amberLine = night ? 0x73F3B54A : 0x8CB07414;
        ink = 0xFF1A1408;
        red = night ? 0xFFF06A55 : 0xFFA33A2A;
        redSoft = night ? 0x1FF06A55 : 0x17A33A2A;
        screenBg = night ? 0xFF0E0E10 : 0xFFFFFDF9;
        screenBorder = night ? 0x1AEFEAE2 : 0x1A1B1915;
        screenBorderCast = night ? 0x8CF3B54A : 0x8CB07414;
        screenText1 = night ? 0xFFEFEAE2 : 0xFF1B1915;
        screenText2 = night ? 0xFFA8A29A : 0xFF5F584F;
        screenLine = night ? 0x29EFEAE2 : 0x291B1915;
        screenChip = night ? 0xFFD9D3CA : 0xFF3D3830;
        screenAmber = night ? 0xFFF3B54A : 0xFF8A5A00;
        screenRed = night ? 0xFFF06A55 : 0xFFA33A2A;
        screenProgTrack = night ? 0x0FEFEAE2 : 0x141B1915;
        glow = night ? 0xFFF3B54A : 0xFFE9A93A;
        glowRed = night ? 0xFFF06A55 : 0xFFA33A2A;
        dialogBg = night ? 0xFF18181B : 0xFFFFFDF9;
        sheetBg = night ? 0xFF18181B : 0xFFFFFDF9;
        snackBg = night ? 0xFF2B2A2F : 0xFF1B1915;
        snackText = night ? 0xFFEFEAE2 : 0xFFF4F0E9;
        snackIcon = night ? 0xFFF3B54A : 0xFFE9A93A;
        switchTrackOff = night ? 0xFF26252A : 0xFF8F877B;
        switchKnobOff = night ? 0xFFEFEAE2 : 0xFFFFFFFF;
        ripple = night ? 0x29EFEAE2 : 0x1F1B1915;
        screenShadow = night ? 0 : 0xFF281C0A;
    }

    static final PhoneColors NIGHT = new PhoneColors(true);
    static final PhoneColors DAY = new PhoneColors(false);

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
