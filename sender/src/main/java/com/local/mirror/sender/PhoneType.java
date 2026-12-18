package com.local.mirror.sender;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Build;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.LineHeightSpan;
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
    static final Typeface MONO = Typeface.MONOSPACE;

    /**
     * 一种文字样式：字号 sp、字体、字距 em、行高倍数（0 = 系统默认）。
     * <p>
     * 行高倍数和原型 CSS 的 {@code line-height} 一样，是<b>相对字号</b>的绝对行高：相邻两行基线的距离 = 字号 × 倍数，
     * 每行上下各留一半行距（dev-verify-4 G1）。不能用 {@code setLineSpacing(0, 倍数)}：那个倍数乘在字体自带的行高
     * （中文字体约 1.12–1.45 倍字号）上，实际行距会变成 1.8–1.9 倍。
     */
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
    /** 银幕卡 / 切换卡右上计时里的数字（§2.3.1「数字 NUM 15」，用 Span 混排）。 */
    static final Style META_NUM = new Style(15, NUM, 0, 0);
    static final Style SCREEN_NAME = new Style(24, SEMIBOLD, 0.02f, 1.25f);
    static final Style SCREEN_SUB = new Style(13.5f, REGULAR, 0, 1.5f);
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

    // ---- 虚拟屏页面（IMPL-SPEC §12.2；规格没写的按原型 CSS） ----
    /** 引导段 {@code .vlead}：14 sp、行高 1.7。 */
    static final Style VD_LEAD = new Style(14, REGULAR, 0, 1.7f);
    /** 步骤标题 {@code .vst .c>b}：15.5 sp 600、行高 1.45；已完成 / 未到降为 500。 */
    static final Style VD_STEP_TITLE = new Style(15.5f, SEMIBOLD, 0, 1.45f);
    static final Style VD_STEP_TITLE_DIM = new Style(15.5f, MEDIUM, 0, 1.45f);
    /** 步骤说明 {@code .vst .c>p}：13 sp、行高 1.65。 */
    static final Style VD_STEP_BODY = new Style(13, REGULAR, 0, 1.65f);
    /** 步骤补充说明 {@code .vst .dm}：12 sp、行高 1.5（原型继承页面的 1.5）。 */
    static final Style VD_STEP_NOTE = new Style(12, REGULAR, 0, 1.5f);
    /** 路径小标签 {@code .crumb span}：12.5 sp、行高 22 dp（由标签高度保证，不另设行高）。 */
    static final Style VD_CRUMB = new Style(12.5f, REGULAR, 0, 0);
    /** 设置成功卡标题 {@code .vok b}：16 sp 600。 */
    static final Style VD_OK_TITLE = new Style(16, SEMIBOLD, 0, 0);
    /** 选项卡状态行 {@code .vopt .st}：12.5 sp 600；Android 10 置灰时 500（{@code .st.mute}）。 */
    static final Style VD_STATE = new Style(12.5f, SEMIBOLD, 0, 0);
    static final Style VD_STATE_MUTE = new Style(12.5f, MEDIUM, 0, 0);
    /** 预览遮罩两行字 {@code .vmask}：13 sp，行高继承页面的 1.5。 */
    static final Style VD_MASK = new Style(13, REGULAR, 0, 1.5f);
    /** 预览右上计时里的数字（§12.2「已投 m:ss」13 sp 数字字体；前面的「已投」是 12 sp，dev-verify-4 G2）。 */
    static final Style VD_TIMER_NUM = new Style(13, NUM, 0, 0);
    /** 全屏操作层按钮说明和竖屏标题 {@code .vfull small / .fcap}：11 sp、行高 1.4。 */
    static final Style VD_FULL_CAP = new Style(11, REGULAR, 0, 1.4f);

    static void apply(TextView tv, Style s) {
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, s.sp);
        tv.setTypeface(s.face);
        tv.setLetterSpacing(s.letterEm);
        int line = lineHeightPx(tv.getTextSize(), s.lineMult);
        // 有行高的样式按 CSS 排：每行（含首行、末行）高度都正好是行高，不再加字体的上下留白
        tv.setIncludeFontPadding(line == 0);
        tv.setLineSpacing(0, 1);
        if (Build.VERSION.SDK_INT >= 33) {
            // 按词组断行：目前平台只对日文、韩文生效（中文没有词组断行数据，设了无副作用），中文靠 display() 的规则
            tv.setLineBreakWordStyle(android.graphics.text.LineBreakConfig.LINE_BREAK_WORD_STYLE_PHRASE);
        }
        if (tv instanceof Text) {
            ((Text) tv).setFixedLineHeight(line);
        } else if (line > 0) {
            // 输入框等不走 Text 的控件：退回平台 setLineHeight（只保证基线距离）
            tv.setFallbackLineSpacing(false);
            tv.setLineHeight(line);
        }
        if (s.face == NUM) tv.setFontFeatureSettings("tnum");
    }

    /** 行高像素 = 字号像素 × 倍数（倍数 ≤ 0 表示不设行高，返回 0）。 */
    static int lineHeightPx(float textPx, float mult) {
        return mult > 0 ? Math.max(1, Math.round(textPx * mult)) : 0;
    }

    /**
     * 把一行的 ascent / descent 按比例缩放到正好 {@code height}（同 {@code LineHeightSpan.Standard}）：
     * 多出来的行距按字体上下比例分到基线上下，相当于 CSS 的上下各半行距。返回 {新 ascent, 新 descent}。
     */
    static int[] fitLine(int ascent, int descent, int height) {
        int origin = descent - ascent;
        if (origin <= 0 || height <= 0) return new int[] {ascent, descent};
        int newDescent = Math.round(descent * (height / (float) origin));
        return new int[] {newDescent - height, newDescent};
    }

    /** 不换行连接符（U+2060 WORD JOINER）：不占宽、不显示，两边不能断行。 */
    static final char JOIN = '\u2060';
    /** 文案里的「词组断点」（U+200B 零宽空格）：段落里有它时，只在它（和空格）处换行。 */
    static final char PHRASE_BREAK = '\u200B';
    /** 段落最后至少几个字（不算标点）连在一起，避免末行只剩一两个字（dev-verify-4 §5.3：P13「行。」、P47「试。」、P32「形」）。 */
    static final int TAIL = 3;
    /** 「」里不超过几个字时整体不拆开（App 名、按键名，dev-verify-3 P4 一类）。 */
    static final int QUOTE_MAX = 8;

    /**
     * 中文断行规则（dev-verify-4 §5.3，WP-S 修改轮）：返回要在哪些下标<b>前面</b>插入 {@link #JOIN}（升序、不重复）。
     * <ul>
     * <li>段落里有 {@link #PHRASE_BREAK}：除了它和空白处，其余相邻两个字之间都不断（文案自己标词组，例如
     *     「电视正在处理​另一台手机的请求」）；</li>
     * <li>否则：段落最后 {@link #TAIL} 个字连在一起（段落不少于 2 × TAIL 个字时才做）；「」里不超过
     *     {@link #QUOTE_MAX} 个字的内容不拆开。</li>
     * </ul>
     * 连在一起的一段比一行还长时，系统会照常在段内强行断开，不会溢出。
     */
    static java.util.List<Integer> gluePoints(String s) {
        java.util.TreeSet<Integer> out = new java.util.TreeSet<>();
        int start = 0;
        while (start <= s.length()) {
            int end = s.indexOf('\n', start);
            if (end < 0) end = s.length();
            glueParagraph(s, start, end, out);
            start = end + 1;
        }
        return new java.util.ArrayList<>(out);
    }

    private static void glueParagraph(String s, int from, int to, java.util.Set<Integer> out) {
        if (s.substring(from, to).indexOf(PHRASE_BREAK) >= 0) {
            for (int i = from + 1; i < to; i++) {
                if (Character.isLowSurrogate(s.charAt(i))) continue;
                if (skip(s.charAt(i - 1)) || skip(s.charAt(i))) continue;
                out.add(i);
            }
            return;
        }
        // 段尾：最后 TAIL 个字（不算空白和标点）之间不断。标点本身按禁则已不会落单到行首
        if (s.codePointCount(from, to) >= 8) {
            int at = to;
            int letters = 0;
            while (at > from && letters < TAIL) {
                int prev = s.offsetByCodePoints(at, -1);
                if (!skip(s.charAt(prev))) {
                    letters++;
                    if (letters < TAIL && prev > from && !skip(s.charAt(prev - 1))) out.add(prev);
                }
                at = prev;
            }
        }
        // 「」里的短内容
        for (int open = s.indexOf('「', from); open >= 0 && open < to; open = s.indexOf('「', open + 1)) {
            int close = s.indexOf('」', open + 1);
            if (close < 0 || close >= to) break;
            if (s.codePointCount(open + 1, close) > QUOTE_MAX) continue;
            for (int i = open + 2; i < close; i++) {
                if (Character.isLowSurrogate(s.charAt(i)) || skip(s.charAt(i - 1)) || skip(s.charAt(i))) continue;
                out.add(i);
            }
        }
    }

    /**
     * 这些字符两边不插 {@link #JOIN}：空白、断点本身是允许断行的地方；标点前后本来就按禁则处理，而且插进去会打断
     * 系统对相邻全角标点的挤压（Android 15 起默认的 chws，例如「」。」之间会多出半个字宽的空）。
     */
    private static boolean skip(char c) {
        if (c == PHRASE_BREAK || Character.isWhitespace(c)) return true;
        switch (Character.getType(c)) {
            case Character.START_PUNCTUATION:
            case Character.END_PUNCTUATION:
            case Character.OTHER_PUNCTUATION:
            case Character.INITIAL_QUOTE_PUNCTUATION:
            case Character.FINAL_QUOTE_PUNCTUATION:
            case Character.DASH_PUNCTUATION:
            case Character.CONNECTOR_PUNCTUATION:
                return true;
            default:
                return false;
        }
    }

    /**
     * 显示用的文字：先去掉上一次加的 {@link #JOIN} 和行高 Span，再按 {@link #gluePoints} 插入 {@link #JOIN}，
     * 最后套上固定行高（{@code px <= 0} 不套）。原文里的其它 Span 跟着字移动，不受影响。
     */
    static CharSequence display(CharSequence text, int px) {
        if (text == null) return null;
        SpannableStringBuilder out = new SpannableStringBuilder(clean(text));
        java.util.List<Integer> points = gluePoints(out.toString());
        for (int i = points.size() - 1; i >= 0; i--) out.insert(points.get(i), String.valueOf(JOIN));
        if (px > 0) out.setSpan(new Line(px), 0, out.length(), Spanned.SPAN_INCLUSIVE_INCLUSIVE);
        return out;
    }

    /** 去掉 {@link #display} 加的东西，还原成调用方给的文字。 */
    static CharSequence clean(CharSequence text) {
        if (text == null) return null;
        boolean joined = TextUtils.indexOf(text, JOIN) >= 0;
        boolean lined = text instanceof Spanned && ((Spanned) text).getSpans(0, text.length(), Line.class).length > 0;
        if (!joined && !lined) return text;
        SpannableStringBuilder out = new SpannableStringBuilder(text);
        for (Line old : out.getSpans(0, out.length(), Line.class)) out.removeSpan(old);
        for (int i = out.length() - 1; i >= 0; i--) if (out.charAt(i) == JOIN) out.delete(i, i + 1);
        return out.getSpans(0, out.length(), Object.class).length == 0 ? out.toString() : out;
    }

    /** 固定行高：不管字体自带行高、中文回退字体和系统的最小行高是多少，每行都正好 {@code height} 像素。 */
    static final class Line implements LineHeightSpan {
        final int height;

        Line(int height) {
            this.height = height;
        }

        @Override
        public void chooseHeight(CharSequence text, int start, int end, int spanstartv, int lineHeight,
                Paint.FontMetricsInt fm) {
            int[] fit = fitLine(fm.ascent, fm.descent, height);
            fm.ascent = fit[0];
            fm.descent = fit[1];
        }
    }

    /** 手机端文字控件：设了行高时，每次 setText 都给文字套上 {@link Line}。 */
    @SuppressLint("ViewConstructor") // 只在代码里创建
    static final class Text extends TextView {
        private int lineHeight;
        /** 调用方给的原文（没有 {@link #JOIN} 和行高 Span）；{@link #getText} 返回它，比较文字时不受显示处理影响。 */
        private CharSequence source;

        Text(Context ctx) {
            super(ctx);
        }

        void setFixedLineHeight(int px) {
            if (px == lineHeight) return;
            lineHeight = px;
            CharSequence current = getText();
            setText(current == null ? "" : current);
        }

        int fixedLineHeight() {
            return lineHeight;
        }

        @Override
        public void setText(CharSequence text, BufferType type) {
            // TextView 内部（如 setSingleLine）也会拿已显示的文字再 setText，所以先 clean 再处理
            source = clean(text);
            super.setText(display(source, lineHeight), type);
        }

        @Override
        public CharSequence getText() {
            return source != null ? source : super.getText();
        }

        /** 读屏 / uiautomator 拿到的是原文，不带断行用的 {@link #JOIN} / {@link #PHRASE_BREAK}。 */
        @Override
        public void onInitializeAccessibilityNodeInfo(android.view.accessibility.AccessibilityNodeInfo info) {
            super.onInitializeAccessibilityNodeInfo(info);
            if (source != null && source.length() > 0 && info.getText() != null) {
                android.text.SpannableStringBuilder plain = new android.text.SpannableStringBuilder(source);
                for (int i = plain.length() - 1; i >= 0; i--) {
                    if (plain.charAt(i) == PHRASE_BREAK) plain.delete(i, i + 1);
                }
                info.setText(plain);
            }
        }

        /**
         * 补检视 m5：StaticLayout 不对最后那一行空行（文字为空、或以 {@code \n} 结尾）调 LineHeightSpan，
         * 那一行只有字体自带的高度。这里把它补到规格行高，文字从空变成有字时控件高度不跳。
         */
        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec);
            if (lineHeight <= 0 || MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY) return;
            CharSequence shown = super.getText();
            if (shown.length() > 0 && shown.charAt(shown.length() - 1) != '\n') return;
            android.text.Layout layout = getLayout();
            if (layout == null) return;
            int last = layout.getLineCount() - 1;
            if (last < 0 || last >= getMaxLines()) return;
            int delta = lineHeight - (layout.getLineBottom(last) - layout.getLineTop(last));
            if (delta <= 0) return;
            int h = getMeasuredHeight() + delta;
            if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.AT_MOST) {
                h = Math.min(h, MeasureSpec.getSize(heightMeasureSpec));
            }
            setMeasuredDimension(getMeasuredWidth(), Math.max(h, getMinimumHeight()));
        }
    }

    /** 单行、超长省略。 */
    static void singleLine(TextView tv) {
        tv.setSingleLine(true);
        tv.setEllipsize(TextUtils.TruncateAt.END);
    }
}
