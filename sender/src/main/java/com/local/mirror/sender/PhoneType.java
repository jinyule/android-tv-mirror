package com.local.mirror.sender;

import android.graphics.Typeface;
import android.text.TextUtils;
import android.util.TypedValue;
import android.widget.TextView;

/**
 * 手机端字体和字号令牌（IMPL-SPEC §2.2、§2.3.1）。只用系统字体。
 * <p>
 * 检视 PH-m3：原型里是 600 的令牌用 {@code Typeface.create(DEFAULT, 600, false)}（有这档字重就用，没有会合成加粗），
 * 其余 Medium 用 sans-serif-medium。中文字重的实际效果留真机看。
 */
final class PhoneType {
    private PhoneType() {
    }

    static final Typeface REGULAR = Typeface.create("sans-serif", Typeface.NORMAL);
    static final Typeface MEDIUM = Typeface.create("sans-serif-medium", Typeface.NORMAL);
    static final Typeface SEMIBOLD = Typeface.create(Typeface.DEFAULT, 600, false);
    /** 数字（地址、计时、帧率）：窄体，配合 tnum 等宽数字。 */
    static final Typeface NUM = Typeface.create("sans-serif-condensed", Typeface.NORMAL);
    static final Typeface NUM_MEDIUM = Typeface.create("sans-serif-condensed-medium", Typeface.NORMAL);
    static final Typeface MONO = Typeface.MONOSPACE;

    /** 一种文字样式：字号 sp、字体、字距 em、行高倍数（0 = 系统默认）。 */
    static final class Style {
        final float sp;
        final Typeface face;
        final float letterEm;
        final float lineMult;

        Style(float sp, Typeface face, float letterEm, float lineMult) {
            this.sp = sp;
            this.face = face;
            this.letterEm = letterEm;
            this.lineMult = lineMult;
        }
    }

    static final Style BRAND = new Style(17, SEMIBOLD, 0.32f, 0);
    static final Style SCREEN_EYEBROW = new Style(12, SEMIBOLD, 0.14f, 0);
    static final Style SCREEN_META = new Style(12, REGULAR, 0, 0);
    static final Style SCREEN_NAME = new Style(24, SEMIBOLD, 0.02f, 1.25f);
    static final Style SCREEN_SUB = new Style(13.5f, REGULAR, 0, 0);
    static final Style SCREEN_ADDR = new Style(15, NUM, 0, 0);
    static final Style CHIP = new Style(11.5f, REGULAR, 0, 0);
    static final Style STEP = new Style(11.5f, MEDIUM, 0, 0);
    static final Style SECTION = new Style(13, SEMIBOLD, 0.12f, 0);
    static final Style SECTION_NOTE = new Style(12, REGULAR, 0, 0);
    static final Style LINK = new Style(13.5f, MEDIUM, 0, 0);
    static final Style ROW_TITLE = new Style(16, SEMIBOLD, 0, 0);
    static final Style ROW_TITLE_SMALL = new Style(15, MEDIUM, 0, 0);
    static final Style ROW_SUB = new Style(12.5f, REGULAR, 0, 0);
    static final Style ROW_ADDR = new Style(13.5f, NUM, 0, 0);
    static final Style TAG = new Style(12, REGULAR, 0, 0);
    static final Style MODE_TITLE = new Style(17, SEMIBOLD, 0.06f, 0);
    static final Style MODE_SUB = new Style(12.5f, REGULAR, 0, 1.4f);
    static final Style NOTICE_TITLE = new Style(15, SEMIBOLD, 0, 1.45f);
    static final Style NOTICE_BODY = new Style(13, REGULAR, 0, 1.6f);
    static final Style CODE = new Style(11.5f, MONO, 0, 0);
    static final Style BTN = new Style(14, SEMIBOLD, 0, 0);
    static final Style CTA = new Style(17, SEMIBOLD, 0.12f, 0);
    static final Style DOCK_PRE = new Style(12, REGULAR, 0, 0);
    static final Style AROW = new Style(13.5f, REGULAR, 0, 0);
    static final Style SW_EYEBROW = new Style(12, SEMIBOLD, 0.12f, 0);
    static final Style SW_TITLE = new Style(16, SEMIBOLD, 0, 1.4f);
    static final Style SW_SUB = new Style(13, REGULAR, 0, 1.6f);
    static final Style SNACK = new Style(14, REGULAR, 0, 1.45f);
    static final Style DIALOG_TITLE = new Style(18, SEMIBOLD, 0, 1.4f);
    static final Style DIALOG_BODY = new Style(13.5f, REGULAR, 0, 1.6f);
    static final Style DIALOG_BTN = new Style(15, SEMIBOLD, 0, 0);
    static final Style SHEET_DESC = new Style(13, REGULAR, 0, 1.5f);
    static final Style SUB_HEAD = new Style(13, SEMIBOLD, 0.1f, 0);
    static final Style SEG_TITLE = new Style(15, SEMIBOLD, 0, 0);
    static final Style SEG_SUB = new Style(12, REGULAR, 0, 0);
    static final Style FIELD = new Style(20, NUM, 0.04f, 0);
    static final Style FIELD_HINT = new Style(15, REGULAR, 0, 0);
    static final Style HELP = new Style(12.5f, REGULAR, 0, 1.6f);
    static final Style TIP = new Style(12.5f, REGULAR, 0, 1.6f);
    static final Style TIPS_ITEM = new Style(14, REGULAR, 0, 1.6f);
    static final Style KV = new Style(13.5f, REGULAR, 0, 0);
    static final Style KV_NUM = new Style(15, NUM, 0, 0);
    static final Style EMPTY = new Style(13.5f, REGULAR, 0, 1.6f);

    static void apply(TextView tv, Style s) {
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, s.sp);
        tv.setTypeface(s.face);
        tv.setLetterSpacing(s.letterEm);
        tv.setIncludeFontPadding(true);
        if (s.lineMult > 0) tv.setLineSpacing(0, s.lineMult);
        if (s.face == NUM || s.face == NUM_MEDIUM) tv.setFontFeatureSettings("tnum");
    }

    /** 单行、超长省略。 */
    static void singleLine(TextView tv) {
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
    }
}
