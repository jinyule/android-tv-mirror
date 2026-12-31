package com.jinyule.mirror.receiver;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.DashPathEffect;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.style.MetricAffectingSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AccelerateInterpolator;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.jinyule.mirror.proto.Protocol;

import static com.jinyule.mirror.receiver.TvTokens.Colors;
import static com.jinyule.mirror.receiver.TvTokens.Fonts;
import static com.jinyule.mirror.receiver.TvTokens.Motion;
import static com.jinyule.mirror.receiver.TvTokens.Size;
import static com.jinyule.mirror.receiver.TvTokens.Space;

/** 电视端舞台与组件（IMPL-SPEC §3.2）。全部按 px 排版。 */
final class TvViews {
    private TvViews() {}

    static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;

    static final float LINE_HEIGHT = 1.3f;

    /** 固定 px，单行末尾省略，行高用上下内边距补足。 */
    static TextView text(Context c, int sizePx, Typeface tf, int color, float letterSpacingEm) {
        TextView t = new TextView(c);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, sizePx);
        t.setTypeface(tf);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        t.setSingleLine(true);
        t.setEllipsize(TextUtils.TruncateAt.END);
        // API 19 没有字距：4.4 上按字体默认字距显示（略紧一点）
        if (letterSpacingEm != 0f && Build.VERSION.SDK_INT >= 21) t.setLetterSpacing(letterSpacingEm);
        lineHeight(t, LINE_HEIGHT);
        return t;
    }

    /** 行高 = 字号 × mult：字体自身高度之外的部分平分到上下内边距（左右内边距不动）。 */
    static void lineHeight(TextView t, float mult) {
        Paint.FontMetricsInt fm = t.getPaint().getFontMetricsInt();
        int natural = fm == null ? 0 : fm.descent - fm.ascent;
        int pad = Math.max(0, Math.round(t.getTextSize() * mult) - natural) / 2;
        t.setPadding(t.getPaddingLeft(), pad, t.getPaddingRight(), pad);
    }

    static TextView text(Context c, int sizePx, Typeface tf, int color) {
        return text(c, sizePx, tf, color, 0f);
    }

    /** 时钟、计时、统计值：等宽数字（§2.2 tnum）。 */
    static void tabular(TextView t) {
        // API 19 没有 OpenType 特性开关；4.4 的 Roboto / Droid Sans 数字本来就是等宽的，不设也不会跳动
        if (Build.VERSION.SDK_INT >= 21) t.setFontFeatureSettings("tnum");
    }

    /** 圆角实色底 + 可选描边。 */
    static GradientDrawable round(int fill, int radiusPx, int strokePx, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(fill);
        d.setCornerRadius(radiusPx);
        if (strokePx > 0) d.setStroke(strokePx, strokeColor);
        return d;
    }

    /** 样式没变时不重建 drawable（检视 m6：断流条每 250 ms 刷新一次）。 */
    static void setDot(View v, int color, boolean hollow) {
        Long style = ((long) color << 1) | (hollow ? 1L : 0L);
        if (style.equals(v.getTag(R.id.tv_dot))) return;
        v.setTag(R.id.tv_dot, style);
        GradientDrawable d = new GradientDrawable();
        d.setShape(GradientDrawable.OVAL);
        d.setColor(hollow ? 0 : color);
        if (hollow) d.setStroke(Space.DOT_HOLLOW_STROKE, color);
        v.setBackground(d);
    }

    /** 4.4 的 PNG 用 SRC_IN 代替 tint，0 保留原色。 */
    @SuppressWarnings("deprecation")
    static Drawable icon(Context c, int resId, int sizePx, int tint) {
        Drawable d = c.getResources().getDrawable(resId).mutate();
        if (tint != 0) {
            if (Build.VERSION.SDK_INT >= 21) d.setTint(tint);
            else d.setColorFilter(tint, PorterDuff.Mode.SRC_IN);
        }
        d.setBounds(0, 0, sizePx, sizePx);
        return d;
    }

    static LinearLayout row(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL);
        return l;
    }

    static LinearLayout column(Context c) {
        LinearLayout l = new LinearLayout(c);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    static LinearLayout.LayoutParams lp(int w, int h) { return new LinearLayout.LayoutParams(w, h); }
    static LinearLayout.LayoutParams lpWrap() { return lp(WRAP, WRAP); }

    static LinearLayout.LayoutParams margins(int l, int t, int r, int b) {
        LinearLayout.LayoutParams p = lpWrap();
        p.setMargins(l, t, r, b);
        return p;
    }

    /** 舞台上的绝对定位（px，左上角）。 */
    static FrameLayout.LayoutParams at(int w, int h, int gravity, int l, int t, int r, int b) {
        FrameLayout.LayoutParams p = new FrameLayout.LayoutParams(w, h, gravity);
        p.setMargins(l, t, r, b);
        return p;
    }

    /** 直接按调用顺序挂到父容器，不增加层级。间距为舞台 px。 */
    static <T extends View> T add(LinearLayout parent, T child, int left, int top) {
        parent.addView(child, margins(left, top, 0, 0));
        return child;
    }

    static TextView label(LinearLayout parent, String value, int size, Typeface font, int color, int left, int top) {
        TextView t = text(parent.getContext(), size, font, color);
        if (value != null) t.setText(value);
        return add(parent, t, left, top);
    }

    static TextView body(LinearLayout parent, String value, int size, int color, int top) {
        return label(parent, value, size, Fonts.REGULAR, color, 0, top);
    }

    static TextView heading(LinearLayout parent, String value, int size, int top) {
        return label(parent, value, size, Fonts.BOLD, Colors.TEXT1, 0, top);
    }

    static LinearLayout column(Context c, int gravity) {
        LinearLayout col = column(c);
        col.setGravity(gravity);
        return col;
    }

    static void visible(View v, boolean on) {
        v.setVisibility(on ? View.VISIBLE : View.GONE);
    }

    /** null 时收起，保留原文字供下次复用。 */
    static void optional(TextView line, CharSequence value) {
        visible(line, value != null);
        if (value != null) setText(line, value);
    }

    static View addDot(LinearLayout row, int color) {
        View dot = new View(row.getContext());
        setDot(dot, color, false);
        row.addView(dot, lp(Space.DOT, Space.DOT));
        return dot;
    }

    static ImageView image(Context c, int res, int size, int tint) {
        ImageView v = new ImageView(c);
        v.setImageDrawable(icon(c, res, size, tint));
        return v;
    }

    static LinearLayout iconRow(Context c, int res, int size, int tint) {
        LinearLayout row = row(c);
        row.addView(image(c, res, size, tint), lp(size, size));
        return row;
    }

    static void phoneBadge(LinearLayout parent, int boxSize, int radius, int size) {
        Context c = parent.getContext();
        FrameLayout box = new FrameLayout(c);
        box.setBackground(round(Colors.PROMPT_ICON_BG, radius, 0, 0));
        box.addView(image(c, R.drawable.ic_tv_phone, size, Colors.AMBER),
                new FrameLayout.LayoutParams(size, size, Gravity.CENTER));
        parent.addView(box, lp(boxSize, boxSize));
    }

    /** 一组遥控器提示。首项可独立置灰，按键处理仍由各页负责。 */
    static View keyGroup(LinearLayout row, int size, int color, int gap, String first, String... rest) {
        Context c = row.getContext();
        View start = add(row, keyLine(c, first, size, color), 0, 0);
        for (String item : rest) add(row, keyLine(c, item, size, color), gap, 0);
        return start;
    }

    /** 键帽：标记里的字（确认 / 返回 / 菜单 / 左右 / 上 / 下 / 主页）。 */
    static TextView keycap(Context c, String key) {
        TextView t = text(c, Size.KEYCAP, Fonts.BOLD, Colors.TEXT1);
        t.setGravity(Gravity.CENTER);
        t.setBackground(round(0, Space.KEYCAP_RADIUS, Space.KEYCAP_STROKE, Colors.KEYCAP_LINE));
        t.setMinWidth(Space.KEYCAP_MIN_W);
        t.setMinimumWidth(Space.KEYCAP_MIN_W);
        int iconRes = keyIcon(key);
        boolean iconOnly = iconRes != 0 && !"菜单".equals(key) && !"返回".equals(key);
        String label = iconOnly ? "" : key;
        t.setText(label);
        if (iconRes != 0) {
            t.setCompoundDrawables(icon(c, iconRes, Space.KEYCAP_ICON, Colors.TEXT1), null, null, null);
            t.setCompoundDrawablePadding(label.isEmpty() ? 0 : Space.KEYCAP_ICON_GAP);
        }
        // 只有图标的键帽：左右内边距让 32 px 图标正好居中在 64 宽里
        int padH = label.isEmpty() ? (Space.KEYCAP_MIN_W - Space.KEYCAP_ICON) / 2 : Space.KEYCAP_PAD_H;
        t.setPadding(padH, 0, padH, 0);
        return t;
    }

    private static int keyIcon(String key) {
        switch (key) {
            case "返回": return R.drawable.ic_key_back;
            case "菜单":
            case "齿轮": return R.drawable.ic_key_gear;
            case "左右": return R.drawable.ic_key_lr;
            case "上": return R.drawable.ic_key_up;
            case "下": return R.drawable.ic_key_down;
            default: return 0;
        }
    }

    /** T06 固定宽描边，图标和字作为一组居中。 */
    static FrameLayout wideKeycap(Context c, String key, int widthPx) {
        TextView k = keycap(c, key);
        k.setBackground(null);
        FrameLayout f = new FrameLayout(c);
        f.setBackground(round(0, Space.KEYCAP_RADIUS, Space.KEYCAP_STROKE, Colors.KEYCAP_LINE));
        f.addView(k, new FrameLayout.LayoutParams(WRAP, Space.KEYCAP_H, Gravity.CENTER));
        f.setMinimumWidth(widthPx);
        return f;
    }

    static LinearLayout.LayoutParams keycapLp() { return lp(WRAP, Space.KEYCAP_H); }

    /**
     * 一行带键帽的说明（文案里的 {@code [确认]} 等标记换成键帽，§6 约定）：拆成「文字、键帽、文字…」横排，
     * 键帽和文字之间 12 px。内容没变不重建。
     */
    static LinearLayout keyLine(Context c, String text, int sizePx, int color) {
        LinearLayout l = row(c);
        setKeyLine(l, text, sizePx, color);
        return l;
    }

    static void setKeyLine(LinearLayout l, String text, int sizePx, int color) {
        if (text.equals(l.getTag())) return;
        l.setTag(text);
        l.removeAllViews();
        Context c = l.getContext();
        int i = 0;
        String prev = null; // 上一段文字（键帽记为 null）
        boolean first = true;
        while (i < text.length()) {
            int open = text.indexOf('[', i);
            int close = open < 0 ? -1 : text.indexOf(']', open);
            String plain = close < 0 ? text.substring(i) : text.substring(i, open);
            String trimmed = plain.trim();
            if (!trimmed.isEmpty()) {
                label(l, trimmed, sizePx, Fonts.REGULAR, color, first ? 0 : gapBefore(trimmed), 0);
                first = false;
                prev = trimmed;
            }
            if (close < 0) break;
            TextView k = keycap(c, text.substring(open + 1, close));
            LinearLayout.LayoutParams p = keycapLp();
            // 两个键帽紧挨着（「确认」「齿轮」）时间距 8（检视 TV-M3）
            if (!first) p.leftMargin = prev == null ? Space.KEYCAP_PAIR_GAP : gapBefore(prev);
            l.addView(k, p);
            first = false;
            prev = null;
            i = close + 1;
        }
    }

    /** 键帽和文字之间 12 px；只有一个标点（「、」「/」）时收紧到 6 px。 */
    private static int gapBefore(String segment) {
        return segment.length() == 1 && !Character.isLetterOrDigit(segment.charAt(0))
                ? Space.KEYCAP_ICON_GAP : Space.KEYCAP_TEXT_GAP;
    }

    /** 仅截断 {phone}，动词和引号保留。整句和名字的上限各自为 0 时不限。 */
    static String fitName(TextPaint paint, String template, String name, float totalMaxPx, float nameMaxPx) {
        if (name == null || name.isEmpty() || !template.contains("{phone}")) return TvText.fill(template, name);
        float avail = Float.MAX_VALUE;
        if (totalMaxPx > 0) avail = totalMaxPx - paint.measureText(TvText.fill(template, ""));
        if (nameMaxPx > 0) avail = Math.min(avail, nameMaxPx);
        if (avail == Float.MAX_VALUE) return TvText.fill(template, name);
        CharSequence n = TextUtils.ellipsize(name, paint, Math.max(0f, avail), TextUtils.TruncateAt.END);
        return TvText.fill(template, n.length() == 0 ? "…" : n.toString());
    }

    static void setNamed(TextView t, PlayerModel.Named named, float totalMaxPx, float nameMaxPx) {
        setText(t, fitName(t.getPaint(), named.template, named.name, totalMaxPx, nameMaxPx));
    }

    /** 内容没变不 setText（避免每个节拍都触发重新布局；UI 层只有 30 Hz）。 */
    static void setText(TextView t, CharSequence s) {
        if (!TextUtils.equals(s, t.getText())) t.setText(s);
    }

    /** 把一段文字里的数字（含小数点、冒号、×、+、/）换成窄体数字，可选换字号。 */
    static CharSequence nums(CharSequence s, int numSizePx) {
        SpannableStringBuilder b = new SpannableStringBuilder(s);
        int n = s.length();
        int i = 0;
        while (i < n) {
            if (!Character.isDigit(s.charAt(i))) {
                i++;
                continue;
            }
            int j = i;
            while (j < n && (Character.isDigit(s.charAt(j)) || ".:×+-/".indexOf(s.charAt(j)) >= 0)) j++;
            b.setSpan(new NumSpan(numSizePx), i, j, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            i = j;
        }
        return b;
    }

    /** 窄体数字 span（等宽数字由所在 TextView 的 tnum 负责）。 */
    static final class NumSpan extends MetricAffectingSpan {
        private final int sizePx;

        NumSpan(int sizePx) { this.sizePx = sizePx; }
        @Override public void updateMeasureState(TextPaint p) { apply(p); }
        @Override public void updateDrawState(TextPaint p) { apply(p); }

        private void apply(TextPaint p) {
            p.setTypeface(Fonts.NUM);
            if (sizePx > 0) p.setTextSize(sizePx);
        }
    }

    /** 立即收起，不播淡出（会话结束 / 换会话 / 过时的换手机提示，检视 M2）。 */
    static void hideNow(View v) {
        v.animate().cancel();
        v.setTag(R.id.tv_anim, null);
        v.setVisibility(View.GONE);
        v.setAlpha(1f);
        v.setTranslationY(0f);
    }

    static boolean hideIf(View v, boolean hide) {
        if (hide) showOverlay(v, false);
        return hide;
    }

    private static final Object LEAVING = new Object();

    /** 浮层出现 200 ms（淡入 + 上移 16 px）/ 消失 150 ms（只淡出）；动画期间走硬件层。已在目标状态时不动。 */
    static void showOverlay(View v, boolean on) {
        boolean visible = v.getVisibility() == View.VISIBLE;
        boolean leaving = v.getTag(R.id.tv_anim) == LEAVING;
        if (on) {
            if (visible && !leaving) return;
            replayIn(v);
        } else {
            if (!visible || leaving) return;
            v.animate().cancel();
            v.setTag(R.id.tv_anim, LEAVING);
            v.animate().alpha(0f).translationY(0f).setDuration(Motion.OVERLAY_OUT_MS)
                    .setInterpolator(new AccelerateInterpolator()).withLayer().withEndAction(() -> {
                        v.setVisibility(View.GONE);
                        v.setTag(R.id.tv_anim, null);
                    });
        }
    }

    /** 内容换了一类（例如按键提示条换成模式提示）：重新播一次出现动效。 */
    static void replayIn(View v) {
        v.animate().cancel();
        v.setTag(R.id.tv_anim, null);
        v.setVisibility(View.VISIBLE);
        v.setAlpha(0f);
        v.setTranslationY(Motion.OVERLAY_IN_DY);
        v.animate().alpha(1f).translationY(0f).setDuration(Motion.OVERLAY_IN_MS)
                .setInterpolator(new DecelerateInterpolator()).withLayer().withEndAction(null);
    }

    /** 16:9 画框里画 2.39:1 的内容和一个圆（看得出裁切 / 变形）；竖屏内容画成一条竖条。 */
    static final class FitIllustration extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private final float scale;
        private String fit = Protocol.FIT_CONTAIN;
        private boolean portrait;

        FitIllustration(Context c) { this(c, Space.FIT_ILL_SCALE); }

        FitIllustration(Context c, float scale) {
            super(c);
            this.scale = scale;
        }

        void set(String fit, boolean portrait) {
            if (fit.equals(this.fit) && portrait == this.portrait) return;
            this.fit = fit;
            this.portrait = portrait;
            invalidate();
        }

        @Override protected void onMeasure(int w, int h) {
            setMeasuredDimension(Math.round(64 * scale), Math.round(36 * scale));
        }

        @Override protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float s = scale;
            float rad = 3 * s;
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(Colors.PAGE_BG_BLACK);
            r.set(0.75f, 0.75f, w - 0.75f, h - 0.75f);
            canvas.drawRoundRect(r, rad, rad, paint);
            canvas.save();
            canvas.clipRect(r);
            paint.setColor(Colors.FIT_CONTENT);
            float cx = w / 2;
            float cy = h / 2;
            if (portrait) {
                float ch = h - 6 * s;
                float cw = ch * 9 / 19;
                r.set((w - cw) / 2, 3 * s, (w + cw) / 2, 3 * s + ch);
                canvas.drawRoundRect(r, 1.5f * s, 1.5f * s, paint);
                paint.setColor(Colors.AMBER);
                canvas.drawCircle(cx, cy, 4 * s, paint);
            } else if (Protocol.FIT_COVER.equals(fit)) {
                canvas.drawRect(1.5f, 1.5f, w - 1.5f, h - 1.5f, paint);
                paint.setColor(Colors.AMBER);
                canvas.drawCircle(cx, cy, 9.4f * s, paint);
            } else if (Protocol.FIT_STRETCH.equals(fit)) {
                canvas.drawRect(1.5f, 1.5f, w - 1.5f, h - 1.5f, paint);
                paint.setColor(Colors.AMBER);
                r.set(cx - 7 * s, cy - 9.4f * s, cx + 7 * s, cy + 9.4f * s);
                canvas.drawOval(r, paint);
            } else {
                float ch = w / 2.39f;
                canvas.drawRect(1.5f, (h - ch) / 2, w - 1.5f, (h + ch) / 2, paint);
                paint.setColor(Colors.AMBER);
                canvas.drawCircle(cx, cy, 7 * s, paint);
            }
            canvas.restore();
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.5f);
            paint.setColor(Colors.FIT_FRAME);
            r.set(0.75f, 0.75f, w - 0.75f, h - 0.75f);
            canvas.drawRoundRect(r, rad, rad, paint);
        }
    }

    /** 填充选项的选中框：2 px 琥珀描边 + FILL_ON_BG 底；等手机确认时描边是虚线（DashPathEffect(12, 8)）。 */
    static final class OptionFrame extends android.graphics.drawable.Drawable {
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF r = new RectF();
        private boolean dashed;

        OptionFrame() {
            fill.setColor(Colors.FILL_ON_BG);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(Space.FILL_OPT_STROKE);
            stroke.setColor(Colors.AMBER);
        }

        void setDashed(boolean d) {
            if (d == dashed) return;
            dashed = d;
            stroke.setPathEffect(d ? new DashPathEffect(new float[] {Space.FILL_DASH, Space.FILL_DASH_GAP}, 0) : null);
            invalidateSelf();
        }

        @Override public void draw(Canvas c) {
            float half = Space.FILL_OPT_STROKE / 2f;
            r.set(getBounds());
            r.inset(half, half);
            c.drawRoundRect(r, Space.FILL_OPT_RADIUS, Space.FILL_OPT_RADIUS, fill);
            c.drawRoundRect(r, Space.FILL_OPT_RADIUS, Space.FILL_OPT_RADIUS, stroke);
        }

        @Override public void setAlpha(int a) {}

        @Override public void setColorFilter(android.graphics.ColorFilter cf) {}

        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    static FrameLayout.LayoutParams match() { return new FrameLayout.LayoutParams(MATCH, MATCH); }

    static FrameLayout.LayoutParams rightCenter() {
        return at(WRAP, WRAP, Gravity.END | Gravity.CENTER_VERTICAL, 0, 0, Space.SAFE_X, 0);
    }

    static FrameLayout.LayoutParams bottomLeft() {
        return at(WRAP, WRAP, Gravity.BOTTOM | Gravity.START, Space.SAFE_X, 0, 0, Space.OVERLAY_BOTTOM);
    }

    /** 子 View 始终按 1920 × 1080 排版，以宽高缩放比的较小值等比居中。 */
    static final class Stage extends FrameLayout {
        Stage(View content, boolean opaque) {
            this(content.getContext());
            if (opaque) setBackgroundColor(Colors.PAGE_BG);
            addView(content, match());
        }

        Stage(Context c) { super(c); }

        @Override protected void onMeasure(int wSpec, int hSpec) {
            int w = MeasureSpec.getSize(wSpec);
            int h = MeasureSpec.getSize(hSpec);
            setMeasuredDimension(w, h);
            int ew = MeasureSpec.makeMeasureSpec(TvTokens.STAGE_W, MeasureSpec.EXACTLY);
            int eh = MeasureSpec.makeMeasureSpec(TvTokens.STAGE_H, MeasureSpec.EXACTLY);
            for (int i = 0; i < getChildCount(); i++) getChildAt(i).measure(ew, eh);
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int w = r - l;
            int h = b - t;
            float s = Math.min(w / (float) TvTokens.STAGE_W, h / (float) TvTokens.STAGE_H);
            if (s <= 0f) s = 1f;
            int dx = Math.round((w - TvTokens.STAGE_W * s) / 2);
            int dy = Math.round((h - TvTokens.STAGE_H * s) / 2);
            for (int i = 0; i < getChildCount(); i++) {
                View c = getChildAt(i);
                c.layout(0, 0, TvTokens.STAGE_W, TvTokens.STAGE_H);
                c.setPivotX(0f);
                c.setPivotY(0f);
                c.setScaleX(s);
                c.setScaleY(s);
                c.setTranslationX(dx);
                c.setTranslationY(dy);
            }
        }
    }
}
