package com.local.mirror.sender;

import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.GradientDrawable;
import android.os.PowerManager;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.AccelerateDecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 银幕卡（IMPL-SPEC §3.1.3）：16:9 是最小高度，内容放不下时按内容长高（检视 PH-M3）。
 * 地光（椭圆径向渐变，检视 PH-m6）、投屏中呼吸、搜索扫光、进度条、遥控器示意都在这里画。
 * 模型来自 {@link SessionUi.Screen}，{@link #bind} 只在内容变了时重建子视图。
 */
@SuppressLint("ViewConstructor")
final class ScreenCardView extends FrameLayout {
    private final PhoneUi ui;
    private final PhoneColors c;
    private final LinearLayout content;
    private final PowerManager power;
    private final GradientDrawable background;
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint sweepPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint progPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint remotePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Matrix matrix = new Matrix();
    private final RectF rect = new RectF();

    private SessionUi.Screen model;
    private String boundKey;
    private TextView metaView;
    /** 上行（眉题 + 计时）与下行（标签 / 步骤）：遥控器示意夹在两者之间（检视 M2）。 */
    private View topRow;
    private View botRow;
    private float breathe = 1f;
    private float sweepPos = -1f;
    private float indPos;
    private ValueAnimator breatheAnim;
    private ValueAnimator sweepAnim;
    private ValueAnimator indAnim;

    ScreenCardView(Context ctx, PhoneUi ui) {
        super(ctx);
        this.ui = ui;
        this.c = ui.c;
        power = ctx.getSystemService(PowerManager.class);
        setWillNotDraw(false);
        background = ui.rect(c.screenBg, 12, c.screenBorder, 1);
        setBackground(background);
        setClipToOutline(true);
        if (!c.night) {
            // 检视 PH-m5：日间纸面卡片用浅阴影，夜间不用
            setElevation(ui.dp(4));
            setOutlineAmbientShadowColor(c.screenShadow);
            setOutlineSpotShadowColor(c.screenShadow);
        }
        content = ui.vbox();
        content.setPadding(ui.dp(18), ui.dp(16), ui.dp(18), ui.dp(16));
        addView(content, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        remotePaint.setStyle(Paint.Style.STROKE);
    }

    @Override
    protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
        int w = MeasureSpec.getSize(widthMeasureSpec);
        int minH = w * 9 / 16;
        content.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        int h = Math.max(minH, content.getMeasuredHeight());
        SessionUi.Screen s = model;
        if (s != null && s.remote != SessionUi.Remote.NONE && topRow != null && botRow != null) {
            // 检视 M2：卡片至少能在上下两行之间放下整只遥控器，大字号时不压住计时和步骤条
            h = Math.max(h, remoteMinHeight(content.getPaddingTop(), topRow.getMeasuredHeight(),
                    botRow.getMeasuredHeight(), content.getPaddingBottom(), REMOTE_H_DP * density(), ui.dp(REMOTE_GAP_DP)));
        }
        super.onMeasure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY));
    }

    /** 每次刷新都可以调：结构没变时只更新右上的计时和进度。 */
    void bind(SessionUi.Screen s) {
        SessionUi.Screen old = model;
        SessionUi.Glow oldGlow = old == null ? null : old.glow;
        // 检视 m4：只在卡片自己画的东西（地光、扫光、进度条、遥控器）变了时重绘，首页静止时不每 500 ms 重画
        boolean redraw = needsRedraw(old, s);
        model = s;
        String key = key(s);
        if (!key.equals(boundKey)) {
            boundKey = key;
            rebuild(s);
            redraw = true;
        } else if (metaView != null && s.meta != null) {
            setMeta(s);
        }
        if (oldGlow != s.glow) {
            background.setStroke(Math.max(1, ui.dp(1)), s.glow == SessionUi.Glow.CAST ? c.screenBorderCast : c.screenBorder);
            updateGlow();
        }
        updateAnimations();
        if (redraw) invalidate();
    }

    /** 两次 bind 之间，onDraw / dispatchDraw 画的内容是否可能变了（文字由子 View 自己刷新）。 */
    static boolean needsRedraw(SessionUi.Screen old, SessionUi.Screen s) {
        return old == null || old.glow != s.glow || old.sweep != s.sweep || old.progress != s.progress
                || (s.progress == SessionUi.Progress.DETERMINATE && old.progressValue != s.progressValue)
                || old.remote != s.remote;
    }

    /** 右上小字：计时类的数字段用 NUM 15（§2.3.1，检视 m10），其余照 12 sp；文字没变时不重设。 */
    private void setMeta(SessionUi.Screen s) {
        if (s.metaNum) PhoneUi.updateNumText(metaView, s.meta, PhoneType.SCREEN_META, PhoneType.META_NUM);
        else PhoneUi.updateText(metaView, s.meta);
    }

    private static String key(SessionUi.Screen s) {
        StringBuilder b = new StringBuilder();
        b.append(s.eyebrow).append('|').append(s.tone).append(s.dot).append('|').append(s.meta != null)
                .append('|').append(s.title).append('|').append(s.sub).append('|').append(s.foot).append('|')
                .append(s.remote).append(s.metaNum).append(s.titleIsName).append('|');
        for (SessionUi.Chip ch : s.chips) b.append(ch.text).append(ch.warn).append(',');
        if (s.steps != null) {
            for (int i = 0; i < s.steps.length; i++) b.append(s.steps[i]).append(s.stepLabels[i]);
        }
        return b.toString();
    }

    private void rebuild(SessionUi.Screen s) {
        content.removeAllViews();
        // 上：眉题 + 右侧小字
        LinearLayout top = ui.hbox();
        int ebColor = s.tone == SessionUi.Tone.AMBER ? c.screenAmber
                : s.tone == SessionUi.Tone.RED ? c.screenRed : c.screenText2;
        if (s.dot) {
            View dot = new View(getContext());
            dot.setBackground(ui.rect(ebColor, 3.5f));
            LinearLayout.LayoutParams dp = PhoneUi.lp(ui.dp(7), ui.dp(7));
            dp.rightMargin = ui.dp(7);
            top.addView(dot, dp);
        }
        TextView eb = ui.text(s.eyebrow, PhoneType.SCREEN_EYEBROW, ebColor);
        if (s.meta != null) {
            eb.setMaxLines(2);
            eb.setEllipsize(TextUtils.TruncateAt.END);
        }
        top.addView(eb, PhoneUi.weight1());
        metaView = ui.text("", PhoneType.SCREEN_META, c.screenText2);
        if (s.metaNum) metaView.setFontFeatureSettings("tnum");
        setMeta(s);
        metaView.setVisibility(s.meta == null ? GONE : VISIBLE);
        LinearLayout.LayoutParams mp = PhoneUi.wrap();
        mp.leftMargin = ui.dp(8);
        metaView.setMaxWidth(ui.dp(160));
        top.addView(metaView, mp);
        content.addView(top, PhoneUi.fillW());
        topRow = top;
        content.addView(new View(getContext()), new LinearLayout.LayoutParams(1, 0, 1));
        // 中：大字 + 副文
        LinearLayout mid = ui.vbox();
        TextView name = ui.text(s.title, PhoneType.SCREEN_NAME, c.screenText1);
        if (s.titleIsName) {
            name.setMaxLines(2);
            name.setEllipsize(TextUtils.TruncateAt.END);
        }
        if (s.remote != SessionUi.Remote.NONE) name.setPadding(0, 0, ui.dp(70), 0);
        mid.addView(name);
        if (s.sub != null) {
            TextView sub = ui.text(s.sub, s.subNum ? PhoneType.SCREEN_ADDR : PhoneType.SCREEN_SUB, c.screenText2);
            sub.setMinHeight(ui.dp(20));
            sub.setGravity(Gravity.CENTER_VERTICAL);
            if (s.remote != SessionUi.Remote.NONE) sub.setPadding(0, 0, ui.dp(70), 0);
            mid.addView(sub, ui.topMargin(PhoneUi.fillW(), 3));
        }
        LinearLayout.LayoutParams midP = PhoneUi.fillW();
        midP.topMargin = ui.dp(10);
        content.addView(mid, midP);
        content.addView(new View(getContext()), new LinearLayout.LayoutParams(1, 0, 1));
        // 下：标签 / 步骤 / 说明
        LinearLayout bot = ui.hbox();
        bot.setMinimumHeight(ui.dp(18));
        if (!s.chips.isEmpty()) {
            boolean stack = getResources().getConfiguration().fontScale >= 1.5f;
            if (stack) {
                bot.setOrientation(LinearLayout.VERTICAL);
                bot.setGravity(Gravity.START);
            }
            for (int i = 0; i < s.chips.size(); i++) {
                SessionUi.Chip ch = s.chips.get(i);
                TextView t = ui.text(ch.text, PhoneType.CHIP, ch.warn ? c.screenAmber : c.screenChip);
                t.setBackground(ui.rect(0, 6, ch.warn ? PhoneColors.withAlpha(c.glow, 0.6f) : c.screenLine, 1));
                t.setPadding(ui.dp(7), 0, ui.dp(7), 0);
                t.setMinHeight(ui.dp(20));
                t.setGravity(Gravity.CENTER);
                LinearLayout.LayoutParams p = PhoneUi.wrap();
                if (i > 0) {
                    if (stack) p.topMargin = ui.dp(4);
                    else p.leftMargin = ui.dp(6);
                }
                bot.addView(t, p);
            }
        } else if (s.steps != null) {
            for (int i = 0; i < s.steps.length; i++) {
                if (i > 0) {
                    View line = new View(getContext());
                    line.setBackgroundColor(c.screenLine);
                    LinearLayout.LayoutParams lp = PhoneUi.lp(ui.dp(14), Math.max(1, ui.dp(1)));
                    lp.leftMargin = ui.dp(6);
                    lp.rightMargin = ui.dp(6);
                    bot.addView(line, lp);
                }
                bot.addView(step(s.steps[i], s.stepLabels[i]), PhoneUi.weight1());
            }
        } else if (s.foot != null) {
            bot.addView(ui.text(s.foot, PhoneType.SCREEN_META, c.screenText2));
        }
        LinearLayout.LayoutParams botP = PhoneUi.fillW();
        botP.topMargin = ui.dp(10);
        content.addView(bot, botP);
        botRow = bot;
        // dev-verify-4 R3-3：读屏文字去掉文案里的断行标记（如 P25 标题的 ZWSP）
        setContentDescription(PhoneType.plain(s.eyebrow + "，" + s.title + (s.sub == null ? "" : "，" + s.sub)));
    }

    private View step(SessionUi.Step st, String label) {
        int color = st == SessionUi.Step.DONE ? c.screenChip : st == SessionUi.Step.DOING ? c.screenAmber
                : st == SessionUi.Step.WARN ? c.screenRed : c.screenText2;
        LinearLayout h = ui.hbox();
        View dot = new View(getContext());
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setStroke(ui.dp(1.5f), color);
        if (st != SessionUi.Step.NONE) g.setColor(color);
        dot.setBackground(g);
        h.addView(dot, PhoneUi.lp(ui.dp(6), ui.dp(6)));
        TextView t = ui.text(label, PhoneType.STEP, color);
        LinearLayout.LayoutParams p = PhoneUi.wrap();
        p.leftMargin = ui.dp(5);
        h.addView(t, p);
        return h;
    }

    // ---------------- 动效 ----------------

    private void updateAnimations() {
        boolean on = isAttachedToWindow() && getWindowVisibility() == VISIBLE && PhoneUi.animationsOn()
                && (power == null || !power.isPowerSaveMode());
        SessionUi.Screen s = model;
        boolean cast = s != null && s.glow == SessionUi.Glow.CAST && on;
        if (cast && breatheAnim == null) {
            breatheAnim = ValueAnimator.ofFloat(0.65f, 1f);
            breatheAnim.setDuration(2400);
            breatheAnim.setRepeatMode(ValueAnimator.REVERSE);
            breatheAnim.setRepeatCount(ValueAnimator.INFINITE);
            breatheAnim.setInterpolator(new AccelerateDecelerateInterpolator());
            breatheAnim.addUpdateListener(a -> {
                breathe = (float) a.getAnimatedValue();
                invalidate();
            });
            breatheAnim.start();
        } else if (!cast && breatheAnim != null) {
            breatheAnim.cancel();
            breatheAnim = null;
            breathe = 1f;
        }
        boolean sweep = s != null && s.sweep && on;
        if (sweep && sweepAnim == null) {
            sweepAnim = ValueAnimator.ofFloat(-0.4f, 1f);
            sweepAnim.setDuration(1600);
            sweepAnim.setRepeatCount(ValueAnimator.INFINITE);
            sweepAnim.setInterpolator(PhoneUi.EASE_STD);
            sweepAnim.addUpdateListener(a -> {
                sweepPos = (float) a.getAnimatedValue();
                invalidate();
            });
            sweepAnim.start();
        } else if (!sweep && sweepAnim != null) {
            sweepAnim.cancel();
            sweepAnim = null;
            sweepPos = -1f;
        }
        boolean ind = s != null && s.progress == SessionUi.Progress.INDETERMINATE && on;
        if (ind && indAnim == null) {
            indAnim = ValueAnimator.ofFloat(-0.3f, 1f);
            indAnim.setDuration(1400);
            indAnim.setRepeatCount(ValueAnimator.INFINITE);
            indAnim.setInterpolator(PhoneUi.EASE_STD);
            indAnim.addUpdateListener(a -> {
                indPos = (float) a.getAnimatedValue();
                invalidate();
            });
            indAnim.start();
        } else if (!ind && indAnim != null) {
            indAnim.cancel();
            indAnim = null;
        }
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        updateAnimations();
    }

    @Override
    protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        if (breatheAnim != null) breatheAnim.cancel();
        if (sweepAnim != null) sweepAnim.cancel();
        if (indAnim != null) indAnim.cancel();
        breatheAnim = null;
        sweepAnim = null;
        indAnim = null;
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        updateAnimations();
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldW, int oldH) {
        super.onSizeChanged(w, h, oldW, oldH);
        if (w <= 0 || h <= 0) return;
        sweepPaint.setShader(new LinearGradient(0, 0, 0.4f * w, 0,
                new int[] {0, PhoneColors.withAlpha(c.glow, 0.10f), 0}, new float[] {0, 0.5f, 1},
                Shader.TileMode.CLAMP));
        updateGlow();
    }

    // ---------------- 绘制 ----------------

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        SessionUi.Screen s = model;
        if (s == null) return;
        int w = getWidth();
        int h = getHeight();
        glowPaint.setAlpha(s.glow == SessionUi.Glow.CAST ? Math.round(255 * breathe) : 255);
        canvas.drawRect(0, 0, w, h, glowPaint);
        if (sweepPos > -1f) {
            float x0 = sweepPos * w;
            float bw = 0.4f * w;
            int depth = canvas.save();
            canvas.translate(x0, 0);
            canvas.drawRect(0, 0, bw, h, sweepPaint);
            canvas.restoreToCount(depth);
        }
        if (s.remote != SessionUi.Remote.NONE) drawRemote(canvas, s.remote, w, h);
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        SessionUi.Screen s = model;
        if (s == null || s.progress == SessionUi.Progress.NONE) return;
        int w = getWidth();
        int h = getHeight();
        float ph = ui.dp(3);
        progPaint.setShader(null);
        progPaint.setColor(c.screenProgTrack);
        canvas.drawRect(0, h - ph, w, h, progPaint);
        progPaint.setColor(c.glow);
        if (s.progress == SessionUi.Progress.INDETERMINATE) {
            float x0 = (indAnim == null ? 0f : indPos) * w;
            canvas.drawRect(x0, h - ph, x0 + 0.3f * w, h, progPaint);
        } else {
            canvas.drawRect(0, h - ph, s.progressValue * w, h, progPaint);
        }
    }

    /** 椭圆地光：RadialGradient + 矩阵压扁（检视 PH-m6 的数值）。 */
    private void updateGlow() {
        int w = getWidth();
        int h = getHeight();
        if (model == null || w <= 0 || h <= 0) return;
        float cy;
        float rx = 1.2f * w;
        float ry;
        int[] colors;
        float[] stops;
        float k = model.glow == SessionUi.Glow.DIM ? 0.45f : 1f;
        switch (model.glow) {
            case CAST:
                cy = 1.20f * h;
                ry = 0.85f * h;
                colors = new int[] {PhoneColors.withAlpha(c.glow, 0.34f),
                        PhoneColors.withAlpha(c.glow, 0.08f), 0};
                stops = new float[] {0, 0.50f, 0.75f};
                break;
            case FAIL:
                cy = 1.18f * h;
                ry = 0.75f * h;
                colors = new int[] {PhoneColors.withAlpha(c.glowRed, 0.20f), 0};
                stops = new float[] {0, 0.65f};
                break;
            default:
                cy = 1.18f * h;
                ry = 0.75f * h;
                colors = new int[] {PhoneColors.withAlpha(c.glow, 0.20f * k), PhoneColors.withAlpha(c.glow, 0.05f * k),
                        0};
                stops = new float[] {0, 0.45f, 0.70f};
                break;
        }
        float cx = 0.5f * w;
        RadialGradient g = new RadialGradient(cx, cy, rx, colors, stops, Shader.TileMode.CLAMP);
        matrix.reset();
        matrix.setScale(1f, ry / rx, cx, cy);
        g.setLocalMatrix(matrix);
        glowPaint.setShader(g);
    }

    static final int REMOTE_W_DP = 52;
    static final int REMOTE_H_DP = 104;
    /** 遥控器和上下两行之间至少留的空。 */
    static final int REMOTE_GAP_DP = 6;

    /** 1 dp 的实际像素（不取整；检视 M2：取整后 1.5 / 2.625 / 3.5 倍密度屏上会放大 14%–33%）。 */
    private float density() {
        return getResources().getDisplayMetrics().density;
    }

    /** 放得下遥控器的最小卡高（像素）。 */
    static int remoteMinHeight(int padTop, int topRowH, int botRowH, int padBottom, float remoteH, int gap) {
        return (int) Math.ceil(padTop + topRowH + gap + remoteH + gap + botRowH + padBottom);
    }

    /** 遥控器顶边：垂直居中，但不越过上行底边和下行顶边（各留 gap）；放不下时贴上行。 */
    static float remoteTop(int h, float remoteH, int topRowBottom, int botRowTop, int gap) {
        float top = (h - remoteH) / 2f;
        top = Math.min(top, botRowTop - gap - remoteH);
        return Math.max(top, topRowBottom + gap);
    }

    /** 遥控器示意 52×104（原型 REMOTE_ILL），右 20dp、垂直居中。 */
    private void drawRemote(Canvas canvas, SessionUi.Remote r, int w, int h) {
        float u = density();
        float left = w - ui.dp(20) - REMOTE_W_DP * u;
        float top = topRow == null || botRow == null ? (h - REMOTE_H_DP * u) / 2f
                : remoteTop(h, REMOTE_H_DP * u, topRow.getBottom(), botRow.getTop(), ui.dp(REMOTE_GAP_DP));
        remotePaint.setStyle(Paint.Style.STROKE);
        remotePaint.setStrokeWidth(2 * u);
        remotePaint.setColor(c.screenText2);
        rect.set(left + 6 * u, top + 2 * u, left + 46 * u, top + 102 * u);
        canvas.drawRoundRect(rect, 20 * u, 20 * u, remotePaint);
        canvas.drawCircle(left + 26 * u, top + 36 * u, 13 * u, remotePaint);
        remotePaint.setStyle(Paint.Style.FILL);
        remotePaint.setColor(r == SessionUi.Remote.BUSY ? c.screenLine : c.glow);
        canvas.drawCircle(left + 26 * u, top + 36 * u, 6.5f * u, remotePaint);
        remotePaint.setColor(c.screenLine);
        canvas.drawCircle(left + 18 * u, top + 64 * u, 3 * u, remotePaint);
        canvas.drawCircle(left + 34 * u, top + 64 * u, 3 * u, remotePaint);
        canvas.drawCircle(left + 26 * u, top + 78 * u, 3 * u, remotePaint);
    }
}
