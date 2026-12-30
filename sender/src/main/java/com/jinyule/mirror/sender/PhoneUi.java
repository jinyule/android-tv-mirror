package com.jinyule.mirror.sender;

import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.TypefaceSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 手机端组件（IMPL-SPEC §3.1）：按 {@link PhoneColors} 和 {@link PhoneType} 用代码搭视图。只管外观，
 * 显示什么由 {@link SessionUi} 的模型决定，点了做什么由调用方传入。
 */
final class PhoneUi {
    final Context ctx;
    final PhoneColors c;

    PhoneUi(Context ctx, PhoneColors c) {
        this.ctx = ctx;
        this.c = c;
    }

    static final PathInterpolator EASE_STD = new PathInterpolator(0.2f, 0f, 0f, 1f);
    static final PathInterpolator EASE_OUT = new PathInterpolator(0.2f, 0.8f, 0.2f, 1f);
    static final PathInterpolator EASE_IN = new PathInterpolator(0.4f, 0f, 1f, 1f);

    /** 系统关了动画（开发者选项 / 无障碍）时不做动效（IMPL-SPEC §2.6）。 */
    static boolean animationsOn() {
        return ValueAnimator.areAnimatorsEnabled();
    }

    int dp(float v) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v,
                ctx.getResources().getDisplayMetrics()));
    }

    // ---------------- 背景 ----------------

    GradientDrawable rect(int fill, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setColor(fill);
        g.setCornerRadius(dp(radiusDp));
        return g;
    }

    GradientDrawable rect(int fill, float radiusDp, int stroke, float strokeDp) {
        GradientDrawable g = rect(fill, radiusDp);
        if (strokeDp > 0) g.setStroke(Math.max(1, dp(strokeDp)), stroke);
        return g;
    }

    /** 带同圆角遮罩的波纹（检视 PH-m9：不画到圆角外）。 */
    Drawable ripple(Drawable base, float radiusDp) {
        return new RippleDrawable(ColorStateList.valueOf(c.ripple), base, rect(0xFFFFFFFF, radiusDp));
    }

    /** 让 view 可点：波纹 + 无障碍焦点描边（2dp amber 系，IMPL-SPEC §3；日间用 amberText，检视 PH-m4）。 */
    void clickable(View v, Drawable base, float radiusDp, View.OnClickListener l) {
        v.setBackground(ripple(base, radiusDp));
        v.setClickable(true);
        v.setFocusable(true);
        v.setOnClickListener(l);
        v.setDefaultFocusHighlightEnabled(false);
        v.setOnFocusChangeListener((view, has) -> view.setForeground(has
                ? rect(0, radiusDp, c.night ? c.amber : c.amberText, 2) : null));
    }

    /** 每次读屏查询时再取勾选状态。没有覆盖 enabled 的行沿用 View 本身的状态。 */
    static void checkable(View row, Class<? extends View> role, java.util.function.BooleanSupplier checked, Boolean enabled) {
        row.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @SuppressWarnings("deprecation") // 新的写法要 API 36
            @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(role.getName());
                info.setCheckable(true);
                info.setChecked(checked.getAsBoolean());
                if (enabled != null) info.setEnabled(enabled);
            }
        });
    }

    // ---------------- 文字 ----------------

    TextView text(CharSequence s, PhoneType.Style style, int color) {
        TextView tv = new PhoneType.Text(ctx);
        PhoneType.apply(tv, style);
        tv.setTextColor(color);
        tv.setText(s);
        return tv;
    }

    /** 文案里 **…** 的部分加粗、用 text1。 */
    CharSequence marked(String value) {
        VdUi.Marked marked = VdUi.marked(value);
        SpannableStringBuilder text = new SpannableStringBuilder(marked.text);
        for (int i = 0; i + 1 < marked.bold.length; i += 2) {
            text.setSpan(new android.text.style.StyleSpan(android.graphics.Typeface.BOLD), marked.bold[i],
                    marked.bold[i + 1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            text.setSpan(new ForegroundColorSpan(c.text1), marked.bold[i], marked.bold[i + 1],
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return text;
    }

    /** 截短电视名：末尾有短号就截短号前面的部分，把短号留住（同名的两台就靠它分）；连短号都放不下时照常截尾。 */
    static CharSequence ellipsizeName(String name, android.text.TextPaint paint, float width) {
        if (TvNames.endsWithCode(name)) {
            int cut = name.lastIndexOf('-');
            String code = name.substring(cut);
            CharSequence head = android.text.TextUtils.ellipsize(name.substring(0, cut), paint,
                    width - paint.measureText(code), android.text.TextUtils.TruncateAt.END);
            if (head.length() > 0) return head + code;
        }
        return android.text.TextUtils.ellipsize(name, paint, width, android.text.TextUtils.TruncateAt.END);
    }

    /** 宽度连大字号下的一行都紧张（窄屏加大字号）：去掉装饰、让文字折行。 */
    boolean tight() {
        return textWidthDp() < 270;
    }

    /** 屏幕宽度按字号折算：1.5 倍字的 384 dp 屏只相当于 256 dp。 */
    float textWidthDp() {
        android.content.res.Configuration cfg = ctx.getResources().getConfiguration();
        return cfg.screenWidthDp / cfg.fontScale;
    }

    /**
     * 装一个电视名：最多 {@code lines} 行，放不下时按 {@link #ellipsizeName} 的规矩截（末尾的短号留住）。
     * 可用宽度要排版时才知道，所以在测量时定。
     */
    @android.annotation.SuppressLint("ViewConstructor") // 只在代码里建，不从布局文件加载
    static final class NameBox extends FrameLayout {
        private final TextView view;
        private final String name;
        private final int lines;

        NameBox(TextView view, String name, int lines) {
            super(view.getContext());
            this.view = view;
            this.name = name;
            this.lines = lines;
            view.setSingleLine(lines == 1);
            view.setMaxLines(lines);
            view.setEllipsize(android.text.TextUtils.TruncateAt.END);
            view.setContentDescription(name); // 截短了也读完整的名字
            addView(view);
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            int width = MeasureSpec.getSize(widthSpec) - view.getPaddingLeft() - view.getPaddingRight();
            if (MeasureSpec.getMode(widthSpec) != MeasureSpec.UNSPECIFIED && width > 0) {
                String fit = Copy.verbatim(fit(width));
                if (!fit.contentEquals(view.getText())) view.setText(fit);
            }
            super.onMeasure(widthSpec, heightSpec);
        }

        private String fit(int width) {
            android.text.TextPaint paint = view.getPaint();
            if (lineCount(name, paint, width) <= lines) return name;
            String fit = name;
            // 从能排下的总宽度开始收，直到不超行
            for (float w = width * (float) lines; w > 0; w -= paint.getTextSize() / 2) {
                fit = ellipsizeName(name, paint, w).toString();
                if (lineCount(fit, paint, width) <= lines) break;
            }
            return fit;
        }

        private static int lineCount(String s, android.text.TextPaint paint, int width) {
            return android.text.StaticLayout.Builder.obtain(s, 0, s.length(), paint, width).build().getLineCount();
        }
    }

    static void updateText(TextView view, String value) {
        String text = value == null ? "" : value;
        if (!android.text.TextUtils.equals(view.getText(), text)) view.setText(text);
    }

    /**
     * 中文里夹数字（地址等）：数字用 NUM 字体（IMPL-SPEC §2.2），字号按 {@code numStyle} 相对 {@code baseStyle}
     * 放大（列表地址 ROW_ADDR 13.5 对 ROW_SUB 12.5，检视 m10）。
     */
    static CharSequence numSpan(String prefix, String num, String suffix, int suffixColor,
            PhoneType.Style baseStyle, PhoneType.Style numStyle) {
        SpannableStringBuilder sb = new SpannableStringBuilder();
        if (prefix != null) sb.append(prefix);
        int a = sb.length();
        sb.append(num);
        if (!num.isEmpty()) {
            sb.setSpan(new TypefaceSpan(PhoneType.NUM), a, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (numStyle.sp != baseStyle.sp) {
                sb.setSpan(new RelativeSizeSpan(numStyle.sp / baseStyle.sp), a, sb.length(),
                        Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        if (suffix != null) {
            int b = sb.length();
            sb.append(suffix);
            if (suffixColor != 0) {
                sb.setSpan(new ForegroundColorSpan(suffixColor), b, sb.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
        }
        return sb;
    }

    private static final Pattern NUMBER = Pattern.compile("\\d(?:[\\d:.,×]*\\d)?");

    /** 文字里的数字段 [start, end)：以数字开头和结尾，中间可夹 : . , ×（「0:14」「1920×1080」「12.3」）。 */
    static List<int[]> numberRanges(String s) {
        List<int[]> out = new ArrayList<>();
        if (s == null) return out;
        Matcher m = NUMBER.matcher(s);
        while (m.find()) out.add(new int[] {m.start(), m.end()});
        return out;
    }

    /**
     * 混排文字里的数字段用 NUM 字体、按 {@code numStyle} 相对 {@code baseStyle} 放大（IMPL-SPEC §2.3.1：
     * 银幕卡计时、连接详情值里的数字 NUM 15；§11.1 用 TypefaceSpan，检视 m10）。
     */
    static CharSequence numRuns(String s, PhoneType.Style baseStyle, PhoneType.Style numStyle) {
        String text = s == null ? "" : s;
        SpannableStringBuilder sb = new SpannableStringBuilder(text);
        float scale = numStyle.sp / baseStyle.sp;
        for (int[] r : numberRanges(text)) {
            sb.setSpan(new TypefaceSpan(numStyle.face), r[0], r[1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            if (scale != 1f) sb.setSpan(new RelativeSizeSpan(scale), r[0], r[1], Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return sb;
    }

    /** 同 {@link #updateText}，但数字段按 {@link #numRuns} 排版；文字没变时不重设。 */
    static void updateNumText(TextView view, String value, PhoneType.Style baseStyle, PhoneType.Style numStyle) {
        String text = value == null ? "" : value;
        if (!android.text.TextUtils.equals(view.getText(), text)) view.setText(numRuns(text, baseStyle, numStyle));
    }

    // ---------------- 图标 ----------------

    static int iconRes(String name) {
        switch (name) {
            case "alert": return R.drawable.ic_ui_alert;
            case "back": return R.drawable.ic_ui_back;
            case "bell": return R.drawable.ic_ui_bell;
            case "bolt": return R.drawable.ic_ui_bolt;
            case "cast": return R.drawable.ic_ui_cast;
            case "check": return R.drawable.ic_ui_check;
            case "chev": return R.drawable.ic_ui_chev;
            case "chevd": return R.drawable.ic_ui_chevd;
            case "film": return R.drawable.ic_ui_film;
            case "gear": return R.drawable.ic_ui_gear;
            case "help": return R.drawable.ic_ui_help;
            case "link": return R.drawable.ic_ui_link;
            case "lock": return R.drawable.ic_ui_lock;
            case "lr": return R.drawable.ic_ui_lr;
            case "micoff": return R.drawable.ic_ui_micoff;
            case "phone": return R.drawable.ic_ui_phone;
            case "play": return R.drawable.ic_ui_play;
            case "plus": return R.drawable.ic_ui_plus;
            case "refresh": return R.drawable.ic_ui_refresh;
            case "remote": return R.drawable.ic_ui_remote;
            case "shield": return R.drawable.ic_ui_shield;
            case "sliders": return R.drawable.ic_ui_sliders;
            case "stop": return R.drawable.ic_ui_stop;
            case "tv": return R.drawable.ic_ui_tv;
            case "up": return R.drawable.ic_ui_up;
            case "wifi": return R.drawable.ic_ui_wifi;
            case "x": return R.drawable.ic_ui_x;
            case "vd": return R.drawable.ic_ui_vd;
            case "arrowl": return R.drawable.ic_ui_arrowl;
            case "pp": return R.drawable.ic_ui_pp;
            case "expand": return R.drawable.ic_ui_expand;
            case "shrink": return R.drawable.ic_ui_shrink;
            case "tophone": return R.drawable.ic_ui_tophone;
            case "apps": return R.drawable.ic_ui_apps;
            case "search": return R.drawable.ic_ui_search;
            case "power": return R.drawable.ic_ui_power;
            case "scan": return R.drawable.ic_ui_scan;
            case "del": return R.drawable.ic_ui_del;
            case "pen": return R.drawable.ic_ui_pen;
            case "trash": return R.drawable.ic_ui_trash;
            default: return R.drawable.ic_ui_info;
        }
    }

    ImageView icon(String name, float sizeDp, int color) {
        ImageView iv = new ImageView(ctx);
        iv.setImageResource(iconRes(name));
        iv.setImageTintList(ColorStateList.valueOf(color));
        iv.setLayoutParams(new LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)));
        iv.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        return iv;
    }

    Drawable iconDrawable(String name, float sizeDp, int color) {
        Drawable d = ctx.getDrawable(iconRes(name)).mutate();
        d.setTint(color);
        d.setBounds(0, 0, dp(sizeDp), dp(sizeDp));
        return d;
    }

    // ---------------- 布局小工具 ----------------

    LinearLayout vbox() {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    LinearLayout hbox() {
        return hbox(Gravity.CENTER_VERTICAL);
    }

    LinearLayout topRow() {
        return hbox(Gravity.TOP);
    }

    private LinearLayout hbox(int gravity) {
        LinearLayout l = new LinearLayout(ctx);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(gravity);
        return l;
    }

    static LinearLayout.LayoutParams lp(int w, int h) {
        return new LinearLayout.LayoutParams(w, h);
    }

    static LinearLayout.LayoutParams wrap() {
        return lp(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    static LinearLayout.LayoutParams fillW() {
        return lp(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    static LinearLayout.LayoutParams weight1() {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
    }

    LinearLayout.LayoutParams weight1(float leftDp, float rightDp) {
        LinearLayout.LayoutParams p = weight1();
        if (leftDp != 0) p.leftMargin = dp(leftDp);
        if (rightDp != 0) p.rightMargin = dp(rightDp);
        return p;
    }

    LinearLayout.LayoutParams fillW(float topDp) {
        return topMargin(fillW(), topDp);
    }

    LinearLayout.LayoutParams wrap(float topDp) {
        return topMargin(wrap(), topDp);
    }

    LinearLayout.LayoutParams topMargin(LinearLayout.LayoutParams p, float dpTop) {
        p.topMargin = dp(dpTop);
        return p;
    }

    // ---------------- 组件 ----------------

    /** 区块标题（IMPL-SPEC §4.1 sec-h）：左标题，右侧可选小字或链接。 */
    LinearLayout sectionHeader(String title, View right) {
        // 右边是一句说明、又放不下时，说明放到标题下面，不把标题挤成竖排
        boolean stack = right instanceof TextView && tight();
        LinearLayout h = stack ? vbox() : hbox();
        h.setMinimumHeight(dp(28));
        LinearLayout.LayoutParams p = fillW();
        p.topMargin = dp(14);
        p.bottomMargin = dp(10);
        p.leftMargin = dp(4);
        p.rightMargin = dp(4);
        h.setLayoutParams(p);
        TextView t = text(title, PhoneType.SECTION, c.text2);
        t.setAccessibilityHeading(true);
        h.addView(t, stack ? fillW() : weight1());
        if (right != null) h.addView(right);
        return h;
    }

    TextView sectionNote(String s) {
        return text(s, PhoneType.SECTION_NOTE, c.text3);
    }

    /** 文字链接（重新搜索 / 正在搜索…），触摸区 48 高。 */
    TextView link(String label, String iconName, boolean enabled, boolean spinning, View.OnClickListener l) {
        TextView tv = text(label, PhoneType.LINK, enabled ? c.amberText : c.text3);
        tv.setGravity(Gravity.CENTER_VERTICAL);
        tv.setMinHeight(dp(48));
        tv.setPadding(dp(8), 0, dp(8), 0);
        if (iconName != null) {
            Drawable d = iconDrawable(iconName, 16, enabled ? c.amberText : c.text3);
            tv.setCompoundDrawables(d, null, null, null);
            tv.setCompoundDrawablePadding(dp(5));
            if (spinning && animationsOn()) {
                ValueAnimator a = ValueAnimator.ofInt(0, 10000);
                a.setDuration(1000);
                a.setRepeatCount(ValueAnimator.INFINITE);
                a.setInterpolator(null);
                android.graphics.drawable.RotateDrawable rd = new android.graphics.drawable.RotateDrawable();
                rd.setDrawable(d);
                rd.setFromDegrees(0);
                rd.setToDegrees(360);
                rd.setBounds(d.getBounds());
                tv.setCompoundDrawables(rd, null, null, null);
                a.addUpdateListener(v -> rd.setLevel((int) v.getAnimatedValue()));
                tv.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                    @Override
                    public void onViewAttachedToWindow(View v) {
                        a.start();
                    }

                    @Override
                    public void onViewDetachedFromWindow(View v) {
                        a.cancel();
                    }
                });
            }
        }
        if (enabled && l != null) clickable(tv, rect(0, 24), 24, l);
        return tv;
    }

    /** 组：圆角 14、surface1、1dp line 描边，行间 1dp 分隔线。 */
    LinearLayout group() {
        LinearLayout g = vbox();
        g.setBackground(rect(c.surface1, 14, c.line, 1));
        g.setClipToOutline(true);
        g.setShowDividers(LinearLayout.SHOW_DIVIDER_MIDDLE);
        GradientDrawable div = new GradientDrawable();
        div.setColor(c.line);
        div.setSize(1, Math.max(1, dp(1)));
        g.setDividerDrawable(div);
        return g;
    }

    /** 行左侧 38×38 图标框。 */
    FrameLayout iconBox(String name, boolean selected, boolean dashed) {
        FrameLayout box = new FrameLayout(ctx);
        if (dashed) {
            GradientDrawable g = new GradientDrawable();
            g.setCornerRadius(dp(10));
            g.setStroke(dp(1.5f), c.line2, dp(4), dp(3));
            box.setBackground(g);
        } else {
            box.setBackground(rect(selected ? c.amberSoft : c.surface2, 10));
        }
        ImageView iv = icon(name, dashed ? 18 : 20, selected ? c.amberText : c.text2);
        box.addView(iv, new FrameLayout.LayoutParams(dp(dashed ? 18 : 20), dp(dashed ? 18 : 20), Gravity.CENTER));
        LinearLayout.LayoutParams p = lp(dp(38), dp(38));
        box.setLayoutParams(p);
        return box;
    }

    /** 列表行骨架：图标框 + 标题 / 副文 + 右侧（可为 null）。 */
    LinearLayout row(View iconBox, CharSequence title, CharSequence sub, View right, boolean small,
                     View.OnClickListener l) {
        return row(iconBox, title, sub, right, small, false, l);
    }

    /** @param wrapSub 副文可以折行（不截断）。 */
    LinearLayout row(View iconBox, CharSequence title, CharSequence sub, View right, boolean small, boolean wrapSub,
                     View.OnClickListener l) {
        return row(iconBox, title, sub, right, small, wrapSub, false, l);
    }

    /** 设置页固定文案在窄屏、大字号下标题和副文都要完整显示。 */
    LinearLayout wrappingRow(View iconBox, CharSequence title, CharSequence sub, View right, View.OnClickListener l) {
        return row(iconBox, title, sub, right, false, true, true, l);
    }

    private LinearLayout row(View iconBox, CharSequence title, CharSequence sub, View right, boolean small,
                             boolean wrapSub, boolean wrapTitle, View.OnClickListener l) {
        LinearLayout r = hbox();
        r.setMinimumHeight(dp(small ? 56 : 64));
        r.setPadding(dp(14), dp(10), dp(12), dp(10));
        r.addView(iconBox);
        LinearLayout texts = vbox();
        TextView t = text(title, small ? PhoneType.ROW_TITLE_SMALL : PhoneType.ROW_TITLE, c.text1);
        if (!wrapTitle) PhoneType.singleLine(t);
        texts.addView(t);
        if (sub != null) {
            TextView s = text(sub, PhoneType.ROW_SUB, c.text2);
            if (!wrapSub) PhoneType.singleLine(s);
            texts.addView(s, fillW(1));
        }
        r.addView(texts, weight1(14, 8));
        if (right != null) r.addView(right);
        if (l != null) clickable(r, rect(0, 0), 0, l);
        return r;
    }

    /** 单选圈 22dp；选中实心 amber + ink 勾。 */
    View radio(boolean on) {
        FrameLayout f = new FrameLayout(ctx);
        if (on) {
            f.setBackground(rect(c.amber, 11));
            ImageView iv = icon("check", 13, c.ink);
            f.addView(iv, new FrameLayout.LayoutParams(dp(13), dp(13), Gravity.CENTER));
        } else {
            f.setBackground(rect(0, 11, c.line2, 1.5f));
        }
        f.setLayoutParams(lp(dp(22), dp(22)));
        return f;
    }

    View chevron(boolean down) {
        return icon(down ? "chevd" : "chev", 18, c.text3);
    }

    /** 行右侧的小标签（正在投 / 切换中 / 已断开）。 */
    TextView tag(String s) {
        TextView tv = text(s, PhoneType.TAG, c.amberText);
        tv.setBackground(rect(0, 6, c.amberLine, 1));
        tv.setPadding(dp(7), 0, dp(7), 0);
        tv.setMinHeight(dp(20));
        tv.setGravity(Gravity.CENTER);
        return tv;
    }

    /** 文字按钮 nbtn：高 44、圆角 22、surface2 底、amberText 字。 */
    TextView nbtn(String label, View.OnClickListener l) {
        return nbtn(label, false, l);
    }

    TextView nbtn(String label, boolean primary, View.OnClickListener l) {
        TextView b = text(label, PhoneType.BTN, primary ? c.ink : c.amberText);
        b.setGravity(Gravity.CENTER);
        b.setMinHeight(dp(44));
        b.setPadding(dp(16), 0, dp(16), 0);
        clickable(b, rect(primary ? c.amber : c.surface2, 22), 22, l);
        return b;
    }

    /** 面板底部整宽按钮 btn2（高 48、圆角 24）。 */
    TextView btn2(String label, boolean primary, View.OnClickListener l) {
        TextView b = text(label, PhoneType.DIALOG_BTN, primary ? c.ink : c.text1);
        b.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams p = fillW();
        b.setMinHeight(dp(48));
        p.topMargin = dp(10);
        b.setLayoutParams(p);
        clickable(b, rect(primary ? c.amber : c.surface2, 24), 24, l);
        return b;
    }

    /** 提示卡 notice（IMPL-SPEC §3.1.6）。onClose 为 null 时没有关闭按钮（过程提示卡）。 */
    View notice(SessionUi.Card card, TextView[] extraOut, View.OnClickListener onClose, ButtonHandler onButton) {
        FrameLayout outer = new FrameLayout(ctx);
        outer.setBackground(rect(c.surface1, 14, c.line, 1));
        LinearLayout h = new LinearLayout(ctx);
        h.setOrientation(LinearLayout.HORIZONTAL);
        h.setPadding(dp(14), dp(14), dp(14), dp(12));
        FrameLayout ic = new FrameLayout(ctx);
        int icBg = card.kind == SessionUi.CardKind.ERR ? c.redSoft
                : card.kind == SessionUi.CardKind.WARN ? c.amberSoft : c.surface2;
        int icFg = card.kind == SessionUi.CardKind.ERR ? c.red
                : card.kind == SessionUi.CardKind.WARN ? c.amberText : c.text2;
        ic.setBackground(rect(icBg, 16));
        ic.addView(icon(card.icon, 18, icFg), new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER));
        h.addView(ic, lp(dp(32), dp(32)));
        LinearLayout b = vbox();
        b.setPadding(0, 0, onClose != null ? dp(30) : 0, 0);
        TextView t = text(card.title, PhoneType.NOTICE_TITLE, c.text1);
        b.addView(t);
        b.addView(text(card.body, PhoneType.NOTICE_BODY, c.text2), fillW(3));
        if (extraOut != null) {
            TextView extra = text(card.extra, PhoneType.NOTICE_BODY, c.text2);
            extra.setVisibility(card.extra == null ? View.GONE : View.VISIBLE);
            b.addView(extra, fillW(6));
            extraOut[0] = extra;
        }
        if (card.code != null) {
            TextView code = text(card.code, PhoneType.CODE, c.text3);
            b.addView(code, fillW(6));
        }
        if (!card.buttons.isEmpty() && onButton != null) {
            // dev-verify-4 A2：按钮按内容定宽、放不下就换行（原型 .n-acts flex-wrap, gap 8），不再均分宽度把字挤折行
            Flow acts = new Flow(ctx, dp(8), dp(8));
            for (SessionUi.CardButton cb : card.buttons) {
                acts.addView(nbtn(cb.label, v -> onButton.onButton(cb.action)));
            }
            b.addView(acts, fillW(10));
        }
        h.addView(b, weight1(12, 0));
        outer.addView(h);
        if (onClose != null) {
            FrameLayout x = new FrameLayout(ctx);
            x.addView(icon("x", 18, c.text3), new FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER));
            x.setContentDescription(Copy.P_CLOSE);
            clickable(x, rect(0, 24), 24, onClose);
            outer.addView(x, new FrameLayout.LayoutParams(dp(48), dp(48), Gravity.END | Gravity.TOP));
        }
        outer.setLayoutParams(fillW(12));
        return outer;
    }

    /**
     * 自动换行的横排容器（原型的 {@code display:flex; flex-wrap:wrap; gap}）：子项按内容定宽，一行放不下就换到下一行，
     * 同一行里的子项垂直居中。用于提示卡按钮行、路径小标签。
     */
    @SuppressLint("ViewConstructor") // 只在代码里创建
    static final class Flow extends ViewGroup {
        private final int hGap;
        private final int vGap;

        Flow(Context ctx, int hGap, int vGap) {
            super(ctx);
            this.hGap = hGap;
            this.vGap = vGap;
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            int mode = MeasureSpec.getMode(widthSpec);
            int max = mode == MeasureSpec.UNSPECIFIED ? Integer.MAX_VALUE
                    : MeasureSpec.getSize(widthSpec) - getPaddingLeft() - getPaddingRight();
            int childSpec = mode == MeasureSpec.UNSPECIFIED ? MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
                    : MeasureSpec.makeMeasureSpec(Math.max(0, max), MeasureSpec.AT_MOST);
            int x = 0, y = 0, rowH = 0, used = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View child = getChildAt(i);
                if (child.getVisibility() == GONE) continue;
                child.measure(childSpec, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
                int w = child.getMeasuredWidth();
                if (x > 0 && x + hGap + w > max) {
                    y += rowH + vGap;
                    x = 0;
                    rowH = 0;
                }
                x += (x > 0 ? hGap : 0) + w;
                rowH = Math.max(rowH, child.getMeasuredHeight());
                used = Math.max(used, x);
            }
            int width = mode == MeasureSpec.EXACTLY ? MeasureSpec.getSize(widthSpec)
                    : used + getPaddingLeft() + getPaddingRight();
            if (mode == MeasureSpec.AT_MOST) width = Math.min(width, MeasureSpec.getSize(widthSpec));
            setMeasuredDimension(width, resolveSize(y + rowH + getPaddingTop() + getPaddingBottom(), heightSpec));
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int max = r - l - getPaddingLeft() - getPaddingRight();
            int start = 0;
            int y = getPaddingTop();
            while (start < getChildCount()) {
                // 先找出这一行有哪些子项和行高，再按行高垂直居中摆放
                int end = start, x = 0, rowH = 0;
                for (; end < getChildCount(); end++) {
                    View child = getChildAt(end);
                    if (child.getVisibility() == GONE) continue;
                    int w = child.getMeasuredWidth();
                    if (x > 0 && x + hGap + w > max) break;
                    x += (x > 0 ? hGap : 0) + w;
                    rowH = Math.max(rowH, child.getMeasuredHeight());
                }
                x = getPaddingLeft();
                for (int i = start; i < end; i++) {
                    View child = getChildAt(i);
                    if (child.getVisibility() == GONE) continue;
                    int top = y + (rowH - child.getMeasuredHeight()) / 2;
                    child.layout(x, top, x + child.getMeasuredWidth(), top + child.getMeasuredHeight());
                    x += child.getMeasuredWidth() + hGap;
                }
                if (end == start) end++; // 防御：单个子项比整行还宽时也要前进
                y += rowH + vGap;
                start = end;
            }
        }
    }

    interface ButtonHandler {
        void onButton(SessionUi.CardAction action);
    }

    /** 常驻提示行 arow（IMPL-SPEC §3.1.7）。 */
    View infoRow(SessionUi.InfoRow r, View.OnClickListener onLink) {
        LinearLayout h = hbox();
        h.setMinimumHeight(dp(48));
        h.setPadding(dp(14), 0, dp(6), 0);
        h.setBackground(rect(c.surface1, 12, c.line, 1));
        int icColor = r.kind == SessionUi.RowKind.PLAIN ? c.text2 : c.amberText;
        h.addView(icon(r.icon, 18, icColor));
        TextView t = text(r.text, PhoneType.AROW, c.text1);
        // dev-verify-4 C7：两行时按平衡断行排，避免最后一个字单独占一行（360 dp 宽放不下一行时）
        t.setBreakStrategy(android.graphics.text.LineBreaker.BREAK_STRATEGY_BALANCED);
        LinearLayout.LayoutParams tp = weight1();
        tp.leftMargin = dp(10);
        tp.topMargin = dp(12);
        tp.bottomMargin = dp(12);
        h.addView(t, tp);
        if (r.link != null) h.addView(link(r.link, null, true, false, onLink));
        h.setLayoutParams(fillW(10));
        return h;
    }

    /** 切换卡 swc（IMPL-SPEC §3.1.8）。返回的 meta 文字由调用方每秒刷新。 */
    View switchCard(SessionUi.SwitchCard sc, TextView[] metaOut, View.OnClickListener onButton) {
        LinearLayout v = vbox();
        v.setPadding(dp(14), dp(14), dp(14), dp(12));
        v.setBackground(rect(c.surface1, 14, c.amberLine, 1));
        LinearLayout top = hbox();
        View dot = new View(ctx);
        dot.setBackground(rect(c.amberText, 3.5f));
        top.addView(dot, lp(dp(7), dp(7)));
        TextView eb = text(sc.eyebrow, PhoneType.SW_EYEBROW, c.amberText);
        top.addView(eb, weight1(7, 0));
        TextView meta = text("", PhoneType.SCREEN_META, c.amberText);
        meta.setFontFeatureSettings("tnum");
        updateNumText(meta, sc.meta, PhoneType.SCREEN_META, PhoneType.META_NUM);
        top.addView(meta);
        if (metaOut != null) metaOut[0] = meta;
        v.addView(top);
        TextView t = text(sc.title, PhoneType.SW_TITLE, c.text1);
        t.setMaxLines(2);
        t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        v.addView(t, fillW(8));
        TextView s = text(sc.sub, PhoneType.SW_SUB, c.text2);
        s.setMaxLines(2);
        s.setEllipsize(android.text.TextUtils.TruncateAt.END);
        v.addView(s, fillW(3));
        LinearLayout acts = hbox();
        acts.addView(nbtn(sc.button, onButton));
        v.addView(acts, fillW(10));
        v.setLayoutParams(fillW(12));
        return v;
    }

    /** 模式卡（两列，IMPL-SPEC §3.1.5）。 */
    View modeCards(String current, ModeHandler h) {
        LinearLayout row = topRow();
        String[] modes = {com.jinyule.mirror.proto.Protocol.MODE_LOW_LATENCY, com.jinyule.mirror.proto.Protocol.MODE_QUALITY};
        for (int i = 0; i < 2; i++) {
            String m = modes[i];
            boolean on = m.equals(current);
            FrameLayout card = new FrameLayout(ctx);
            LinearLayout v = vbox();
            v.setPadding(dp(14), dp(14), dp(14), dp(13));
            v.addView(icon(i == 0 ? "bolt" : "film", 22, on ? c.amberText : c.text2));
            v.addView(text(i == 0 ? Copy.P_MODE_LOW : Copy.P_MODE_QUALITY, PhoneType.MODE_TITLE, c.text1),
                    fillW(6));
            v.addView(text(i == 0 ? Copy.P_MODE_LOW_DESC : Copy.P_MODE_QUALITY_DESC, PhoneType.MODE_SUB, c.text2),
                    fillW(6));
            card.addView(v);
            GradientDrawable bg;
            if (on) {
                bg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                        new int[] {c.amberSoft, PhoneColors.alpha(c.amberSoft, 0.15f)});
                bg.setCornerRadius(dp(14));
                bg.setStroke(Math.max(1, dp(1)), c.amberLine);
                FrameLayout ck = new FrameLayout(ctx);
                ck.setBackground(rect(c.amber, 10));
                ck.addView(icon("check", 14, c.ink), new FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER));
                FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(dp(20), dp(20), Gravity.END | Gravity.TOP);
                cp.topMargin = dp(12);
                cp.rightMargin = dp(12);
                card.addView(ck, cp);
            } else {
                bg = rect(c.surface1, 14, c.line, 1);
            }
            clickable(card, bg, 14, v2 -> h.onMode(m));
            card.setSelected(on);
            card.setContentDescription((i == 0 ? Copy.P_MODE_LOW : Copy.P_MODE_QUALITY) + (on ? "，已选中" : ""));
            LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
            p.height = ViewGroup.LayoutParams.MATCH_PARENT;
            if (i == 1) p.leftMargin = dp(10);
            row.addView(card, p);
        }
        return row;
    }

    interface ModeHandler {
        void onMode(String mode);
    }

    /** 页面底部提示（图标 16 + 12.5sp）。 */
    View tip(String iconName, String s) {
        LinearLayout h = new LinearLayout(ctx);
        h.setOrientation(LinearLayout.HORIZONTAL);
        ImageView iv = icon(iconName, 16, c.text3);
        LinearLayout.LayoutParams ip = lp(dp(16), dp(16));
        ip.topMargin = dp(2);
        h.addView(iv, ip);
        LinearLayout.LayoutParams tp = weight1();
        tp.leftMargin = dp(10);
        h.addView(text(s, PhoneType.TIP, c.text2), tp);
        LinearLayout.LayoutParams p = fillW();
        p.topMargin = dp(18);
        p.leftMargin = dp(4);
        p.rightMargin = dp(4);
        h.setLayoutParams(p);
        return h;
    }

    /** 列表空态文字。 */
    TextView empty(String s) {
        TextView t = text(s, PhoneType.EMPTY, c.text2);
        t.setPadding(dp(16), dp(18), dp(16), dp(18));
        return t;
    }

    /** 连接详情键值表（2 列）；返回值 TextView 由调用方每秒刷新。 */
    LinearLayout kvTable(List<String[]> rows, TextView[] valuesOut) {
        LinearLayout v = vbox();
        v.setPadding(dp(16), dp(14), dp(16), dp(14));
        for (int i = 0; i < rows.size(); i++) {
            LinearLayout h = topRow();
            h.addView(text(rows.get(i)[0], PhoneType.KV, c.text2), lp(dp(80), ViewGroup.LayoutParams.WRAP_CONTENT));
            TextView val = text("", PhoneType.KV, c.text1);
            val.setFontFeatureSettings("tnum");
            updateNumText(val, rows.get(i)[1], PhoneType.KV, PhoneType.KV_NUM);
            h.addView(val, weight1());
            if (valuesOut != null && i < valuesOut.length) valuesOut[i] = val;
            v.addView(h, fillW(i == 0 ? 0 : 8));
        }
        return v;
    }

    /** 开关 46×28（IMPL-SPEC §3.1.11）。 */
    View toggle(boolean on) {
        FrameLayout f = new FrameLayout(ctx);
        f.setBackground(rect(on ? c.amber : (c.night ? c.surface3 : c.switchTrackOff), 14));
        View knob = new View(ctx);
        knob.setBackground(rect(on ? c.ink : c.switchKnobOff, 11));
        FrameLayout.LayoutParams kp = new FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER_VERTICAL);
        kp.leftMargin = dp(on ? 21 : 3);
        f.addView(knob, kp);
        f.setLayoutParams(lp(dp(46), dp(28)));
        return f;
    }

    /**
     * 底部主按钮的文字：「[图标] 标签 · 电视名」，电视名放不下就截短加「…」。
     *
     * <p>按整行最终文字量宽（图标、放宽的空格、字距、省略号都在里面），超了再截短名字。主按钮是单行横向滚动的，
     * 系统不会替它再截一次：文字比按钮内容区宽就从左边排起，右边被内边距裁掉（dev-verify-4 §8.3，「Example TV T··」）。
     * 以前按「标签」「名字」分开量再相加，比整行实际宽度少几 dp，所以会超。
     *
     * @param name 电视名，null 表示只显示标签
     * @param icon 已设好大小的图标，null 表示没有
     * @param maxWidth 按钮内容区宽度（已减去内边距和安全余量）
     * @param nameCap 电视名最多占多宽
     */
    static CharSequence dockText(android.text.TextPaint paint, String label, String name, int separatorColor,
            Drawable icon, float maxWidth, float nameCap) {
        if (name == null || name.isEmpty()) return dockLine(label, null, separatorColor, icon);
        CharSequence prefix = dockLine(label, "", separatorColor, icon);
        float budget = Math.min(nameCap, maxWidth - android.text.Layout.getDesiredWidth(prefix, paint));
        // 每轮按超出的量收紧预算；截短只会让行变窄，几轮内就收敛
        for (int round = 0; round < 8 && budget > 0; round++) {
            CharSequence shown = ellipsizeName(name, paint, budget);
            if (shown.length() == 0) break;
            CharSequence line = dockLine(label, shown, separatorColor, icon);
            float over = android.text.Layout.getDesiredWidth(line, paint) - maxWidth;
            if (over <= 0) return line;
            budget -= Math.max(1f, over);
        }
        // 连一个字加省略号都放不下：只显示标签（完整名字在读屏说明里）
        return dockLine(label, null, separatorColor, icon);
    }

    private static CharSequence dockLine(String label, CharSequence name, int separatorColor, Drawable icon) {
        SpannableStringBuilder b = new SpannableStringBuilder();
        if (icon != null) {
            b.append("  ");
            b.setSpan(new android.text.style.ImageSpan(icon, android.text.style.ImageSpan.ALIGN_CENTER), 0, 1,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            b.setSpan(new android.text.style.ScaleXSpan(2f), 1, 2, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        b.append(label);
        if (name != null) {
            int at = b.length();
            b.append(" · ");
            b.setSpan(new ForegroundColorSpan(separatorColor), at, b.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            b.append(name);
        }
        return b;
    }

    /** 按下缩到 0.98（主按钮，100ms）。 */
    @SuppressLint("ClickableViewAccessibility") // 返回 false，TextView 仍用自己的点击与无障碍动作。
    static void pressScale(View v) {
        v.setOnTouchListener((view, ev) -> {
            // 检视 m9：禁用（未选电视 / 等待授权）时按下不缩放；松手时照常复原，防止禁用前按下的停在 0.98
            int action = ev.getActionMasked();
            if (!animationsOn() || (!view.isEnabled() && action == MotionEvent.ACTION_DOWN)) return false;
            if (action == MotionEvent.ACTION_DOWN) {
                view.animate().scaleX(0.98f).scaleY(0.98f).setDuration(100).start();
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                view.animate().scaleX(1f).scaleY(1f).setDuration(100).start();
            }
            return false;
        });
    }
}
