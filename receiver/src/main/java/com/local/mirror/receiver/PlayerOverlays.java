package com.local.mirror.receiver;

import android.content.Context;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.Protocol;

import java.util.Calendar;
import java.util.Locale;

import static com.local.mirror.receiver.TvTokens.Colors;
import static com.local.mirror.receiver.TvTokens.Fonts;
import static com.local.mirror.receiver.TvTokens.Motion;
import static com.local.mirror.receiver.TvTokens.Size;
import static com.local.mirror.receiver.TvTokens.Space;

/**
 * 播放页上画的全部东西（IMPL-SPEC §3.2、§4.3、§4.4）：首帧前过渡页、结束卡（整页，盖住视频层），
 * 以及画在视频上的浮层（字幕条、说明条、填充面板、播放详情两档、换手机长条 / 角卡 / 一句说明）。
 * 只按 {@link PlayerModel.Snapshot} 画，不含行为；所有尺寸按 1920 × 1080 px（放在 {@link TvViews.Stage} 里）。
 */
final class PlayerOverlays {
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final long STATS_REFRESH_MS = 1000;
    /** 统计里还没有值的字段。 */
    private static final String DASH = "—";

    private final Context c;
    /** 1920 × 1080 的内容根（放进舞台）。 */
    final FrameLayout content;

    // 过渡页（A11）
    private final FrameLayout transition;
    private final LinearLayout trCol;
    private final View trBottom;
    private final TextView trTitle;
    private final TextView trSub;
    private final View trFill;
    private boolean trShown;
    // 结束卡（A14）
    private final FrameLayout endCard;
    private final TextView endBig;
    private final TextView endSub;
    private long endWallMs;
    private boolean endTimeTrusted;
    // 浮层
    private final OverlayLayer layer;
    private final StripView strip;
    private final StripView note;
    private final StripView restoring;
    private final FillPanel fill;
    private final StatsPanel statsBrief;
    private final StatsPanel statsDetail;
    private final PromptBar prompt;
    private final PromptChip chip;
    private final LinearLayout phint;

    private PlayerModel.StatsLevel statsLevel = PlayerModel.StatsLevel.OFF;
    /** 详情上次画的是哪个会话（检视 M4：换了会话立即重画，不等 1 秒节拍）。 */
    private Session statsSession;
    private long statsAt;

    PlayerOverlays(Context c) {
        this.c = c;
        content = new FrameLayout(c);

        // ---- 过渡页：不透明铺满，内容居中，底部一行按键说明 ----
        transition = page();
        trCol = centerColumn(transition);
        trCol.addView(eyebrow(Colors.AMBER, TvText.TV_RECV_EB), TvViews.lpWrap());
        trTitle = bigText();
        trCol.addView(trTitle, TvViews.margins(0, 22, 0, 0));
        trSub = TvViews.text(c, Size.CENTER_SUB, Fonts.REGULAR, Colors.TEXT2);
        trCol.addView(trSub, TvViews.margins(0, 16, 0, 0));
        FrameLayout track = new FrameLayout(c);
        track.setBackgroundColor(Colors.TRACK);
        trFill = new View(c);
        trFill.setBackgroundColor(Colors.AMBER);
        trFill.setPivotX(0f);
        track.addView(trFill, new FrameLayout.LayoutParams(MATCH, MATCH));
        LinearLayout.LayoutParams tp = TvViews.lp(Space.PROGRESS_W, Space.PROGRESS_H);
        tp.topMargin = Space.PROGRESS_TOP;
        trCol.addView(track, tp);
        trBottom = TvViews.keyLine(c, TvText.TV_RECV_KEYS, Size.KEYS, Colors.TEXT2);
        bottomLine(transition, trBottom);
        transition.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                updateTransitionAvoidance();
            }
        });
        content.addView(transition, new FrameLayout.LayoutParams(MATCH, MATCH));

        // ---- 结束卡 ----
        endCard = page();
        LinearLayout endCol = centerColumn(endCard);
        endCol.addView(eyebrow(Colors.TEXT2, TvText.TV_END_EB), TvViews.lpWrap());
        endBig = bigText();
        endCol.addView(endBig, TvViews.margins(0, 22, 0, 0));
        endSub = TvViews.text(c, Size.CENTER_SUB, Fonts.REGULAR, Colors.TEXT2);
        TvViews.tabular(endSub);
        endCol.addView(endSub, TvViews.margins(0, 16, 0, 0));
        TextView endKeys = TvViews.text(c, Size.KEYS, Fonts.REGULAR, Colors.TEXT2);
        endKeys.setText(TvText.TV_END_KEYS);
        bottomLine(endCard, endKeys);
        content.addView(endCard, new FrameLayout.LayoutParams(MATCH, MATCH));

        // ---- 浮层（在整页之上：过渡页里也能打开播放详情、出换手机提示） ----
        layer = new OverlayLayer(c);
        strip = new StripView(c);
        note = new StripView(c);
        restoring = new StripView(c);
        fill = new FillPanel(c);
        statsBrief = new StatsPanel(c, false);
        statsDetail = new StatsPanel(c, true);
        prompt = new PromptBar(c);
        chip = new PromptChip(c);
        phint = TvViews.row(c);
        phint.setPadding(Space.PHINT_PAD_H, Space.PHINT_PAD_V, Space.PHINT_PAD_H, Space.PHINT_PAD_V);
        phint.setBackground(TvViews.round(Colors.HINT_BG, Space.PHINT_RADIUS, Space.RING, Colors.OVERLAY_RING));
        phint.addView(TvViews.dot(c, Colors.TEXT2, false), TvViews.lp(Space.DOT, Space.DOT));
        phint.addView(TvViews.keyLine(c, TvText.TV_PROMPT_OTHER_KEY, Size.KEYS, Colors.TEXT1),
                TvViews.margins(14, 0, 0, 0));
        layer.set(strip, note, restoring, fill, statsBrief, statsDetail, prompt, chip, phint, new Runnable() {
            @Override
            public void run() {
                updateTransitionAvoidance();
            }
        });
        content.addView(layer, new FrameLayout.LayoutParams(MATCH, MATCH));
    }

    private FrameLayout page() {
        FrameLayout p = new FrameLayout(c);
        p.setBackgroundColor(Colors.PAGE_BG_BLACK);
        p.setVisibility(View.GONE);
        return p;
    }

    private LinearLayout centerColumn(FrameLayout parent) {
        LinearLayout col = TvViews.column(c);
        col.setGravity(Gravity.CENTER_HORIZONTAL);
        parent.addView(col, new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER));
        return col;
    }

    private void bottomLine(FrameLayout parent, View v) {
        parent.addView(v, TvViews.at(WRAP, WRAP, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL,
                0, 0, 0, Space.OVERLAY_BOTTOM));
    }

    private LinearLayout eyebrow(int color, String text) {
        LinearLayout r = TvViews.row(c);
        r.addView(TvViews.dot(c, color, false), TvViews.lp(Space.DOT, Space.DOT));
        TextView t = TvViews.text(c, Size.EYEBROW, Fonts.BOLD, color, TvTokens.Spacing.EYEBROW);
        t.setText(text);
        r.addView(t, TvViews.margins(14, 0, 0, 0));
        return r;
    }

    private TextView bigText() {
        TextView t = TvViews.text(c, Size.CENTER_BIG, Fonts.BOLD, Colors.TEXT1, TvTokens.Spacing.CENTER_BIG);
        t.setGravity(Gravity.CENTER);
        t.setMaxWidth(Space.CENTER_BIG_MAX_W);
        return t;
    }

    // ================= 绑定 =================

    /**
     * 按快照更新界面。
     *
     * @param s      当前会话（播放详情、按键提示条「切到 X」用）；可为 null
     * @param videoW 视频宽高（填充面板判断竖屏 / 16:9）
     */
    void bind(PlayerModel.Snapshot v, Session s, long now, int videoW, int videoH) {
        bindTransition(v);
        bindEndCard(v);
        if (v.phase == PlayerModel.Phase.END_CARD || v.phase == PlayerModel.Phase.NONE) {
            // 检视 M2：浮层排在结束卡上面，会话一结束就立即收掉，不让旧提示在结束卡上淡出 150 ms
            hideAllNow();
            statsLevel = PlayerModel.StatsLevel.OFF;
            statsSession = null;
            return;
        }
        boolean playing = v.phase == PlayerModel.Phase.PLAYING;
        // 首帧前过渡页里只出播放详情和换手机提示（原型 tvOverlays）；字幕条 / 填充面板只在播放时出
        strip.bind(playing ? v.strip : null, s);
        note.bind(playing ? v.note : null, s);
        restoring.bind(playing ? v.restoring : null, s);
        fill.bind(playing && v.fill, v.fillFit, v.fillPending, videoW, videoH);
        bindStats(v.stats, s, now);
        prompt.bind(v);
        // §2.6 先退后进：长条缩成角卡时，等长条淡出完再出角卡（下一次刷新）
        chip.bind(v, prompt.getVisibility() == View.VISIBLE);
        TvViews.showOverlay(phint, v.prompt && v.promptBlocked);
        layer.setDetailOpen(v.stats == PlayerModel.StatsLevel.DETAIL);
        updateTransitionAvoidance();
    }

    /** 换手机提示的长条 / 角卡此刻还在屏幕上（含淡出中）。 */
    boolean promptOnScreen() {
        return prompt.getVisibility() == View.VISIBLE || chip.getVisibility() == View.VISIBLE;
    }

    /** 过时的换手机提示立即收掉（检视 M2）。 */
    void hidePromptNow() {
        TvViews.hideNow(prompt);
        TvViews.hideNow(chip);
        TvViews.hideNow(phint);
    }

    /** 换了会话：旧会话的交互浮层立即收掉，详情按新会话立即重画（检视 M2、M4）。 */
    void onSessionChanged() {
        for (View x : new View[] {strip, note, restoring, fill, prompt, chip, phint}) TvViews.hideNow(x);
        statsSession = null;
    }

    private void hideAllNow() {
        for (View x : new View[] {strip, note, restoring, fill, prompt, chip, phint, statsBrief, statsDetail}) {
            TvViews.hideNow(x);
        }
    }

    private void bindTransition(PlayerModel.Snapshot v) {
        if (v.transitionTitle != null) {
            transition.animate().cancel();
            transition.setAlpha(1f);
            transition.setVisibility(View.VISIBLE);
            TvViews.setNamed(trTitle, v.transitionTitle, Space.CENTER_BIG_MAX_W, Space.NAME_MAX_TRANSITION);
            TvViews.setText(trSub, v.transitionSub);
            if (!trShown) {
                // 细进度线 1.1 s 走满后停住（只有 280 × 3 px）
                trShown = true;
                trFill.animate().cancel();
                trFill.setScaleX(0f);
                trFill.animate().scaleX(1f).setDuration(Motion.PROGRESS_MS)
                        .setInterpolator(new DecelerateInterpolator()).withLayer();
            }
        } else if (trShown) {
            trShown = false;
            if (transition.getVisibility() == View.VISIBLE && v.phase == PlayerModel.Phase.PLAYING) {
                // 首帧到达：整页 300 ms 淡出后移出绘制（唯一允许的整屏淡出，§2.6）
                transition.animate().alpha(0f).setDuration(Motion.TRANSITION_OUT_MS).withLayer()
                        .withEndAction(new Runnable() {
                            @Override
                            public void run() {
                                transition.setVisibility(View.GONE);
                            }
                        });
            } else {
                transition.animate().cancel();
                transition.setVisibility(View.GONE);
            }
        }
    }

    private void bindEndCard(PlayerModel.Snapshot v) {
        boolean ended = v.phase == PlayerModel.Phase.END_CARD;
        if (ended && endCard.getVisibility() != View.VISIBLE) {
            // 结束卡出现 / 回等待页都是 0 ms 直接切换
            endWallMs = System.currentTimeMillis();
            // 检视 m4：和等待页同一个「时间可信」判据（联网，且不早于编译时间和 2025 年）
            endTimeTrusted = WaitingPage.timeTrusted(!DeviceInfo.ipv4Addresses().isEmpty(), endWallMs, android.os.Build.TIME);
            transition.animate().cancel();
            transition.setVisibility(View.GONE);
            trShown = false;
        }
        endCard.setVisibility(ended ? View.VISIBLE : View.GONE);
        if (!ended) return;
        TvViews.setText(endBig, v.endReason);
        String hhmm = null;
        if (endTimeTrusted) {
            Calendar cal = Calendar.getInstance();
            cal.setTimeInMillis(endWallMs);
            hhmm = String.format(Locale.US, "%02d:%02d", cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE));
        }
        String template = TvText.endSubTemplate(v.endName != null && !v.endName.isEmpty(), hhmm);
        String text = TvViews.fitName(endSub.getPaint(), template, v.endName, 0, Space.NAME_MAX_END_SUB);
        // 检视 m7：时刻用窄体等宽数字
        if (!TextUtils.equals(text, endSub.getText().toString())) endSub.setText(numTail(text, hhmm, Size.CENTER_SUB));
    }

    private void bindStats(PlayerModel.StatsLevel level, Session s, long now) {
        boolean due = statsDue(level, statsLevel, s, statsSession, now, statsAt);
        statsLevel = level;
        statsSession = s;
        TvViews.showOverlay(statsBrief, level == PlayerModel.StatsLevel.BRIEF && s != null);
        TvViews.showOverlay(statsDetail, level == PlayerModel.StatsLevel.DETAIL && s != null);
        if (level == PlayerModel.StatsLevel.OFF || s == null) return;
        if (!due) return;
        statsAt = now;
        if (level == PlayerModel.StatsLevel.BRIEF) statsBrief.bindBrief(s);
        else statsDetail.bindDetail(s);
    }

    /**
     * 播放详情这一次要不要重填值：每秒一次（§3.2.4，只 setText 不重排）；换了档位、或换了会话（检视 M4：接管后
     * 不能沿用上一台手机的值等到下一秒）立即重填。
     */
    static boolean statsDue(PlayerModel.StatsLevel level, PlayerModel.StatsLevel lastLevel, Object session,
                            Object lastSession, long now, long lastAt) {
        return level != lastLevel || session != lastSession || now - lastAt >= STATS_REFRESH_MS;
    }

    /**
     * 详细统计面板开着时，过渡页居中内容块向下避让（dev-verify-3 问题 8，T35）：
     * 在「详细统计底边 + 间距」与「底部按键说明顶边 − 间距」之间重新垂直居中；
     * 本来就不遮挡则返回 0，且不会压到底部按键说明。
     */
    static int transitionAvoidOffset(int stageH, int colH, int statsBottom, int bottomLineTop, int gap) {
        if (statsBottom <= 0 || colH <= 0) return 0;
        int centeredTop = (stageH - colH) / 2;
        int minTop = statsBottom + gap;
        if (centeredTop >= minTop) return 0;
        int maxBottom = bottomLineTop - gap;
        int avail = maxBottom - minTop;
        int targetTop = avail >= colH ? minTop + (avail - colH) / 2 : Math.max(minTop, maxBottom - colH);
        return Math.max(0, targetTop - centeredTop);
    }

    private void updateTransitionAvoidance() {
        int dy = 0;
        if (statsLevel == PlayerModel.StatsLevel.DETAIL && statsDetail.getVisibility() != View.GONE
                && transition.getVisibility() == View.VISIBLE) {
            int statsBottom = Space.SAFE_Y + statsDetail.getMeasuredHeight();
            int bottomH = trBottom.getMeasuredHeight() > 0 ? trBottom.getMeasuredHeight() : Space.KEYCAP_H;
            int bottomLineTop = TvTokens.STAGE_H - Space.OVERLAY_BOTTOM - bottomH;
            dy = transitionAvoidOffset(TvTokens.STAGE_H, trCol.getMeasuredHeight(), statsBottom, bottomLineTop,
                    Space.OVERLAY_GAP);
        }
        if (trCol.getTranslationY() != dy) trCol.setTranslationY(dy);
    }

    /** 数字段换成窄体（只换给定的那一段，名字里的数字不动）。 */
    static CharSequence numTail(String text, String tail, int numSizePx) {
        int i = tail == null || tail.isEmpty() ? -1 : text.lastIndexOf(tail);
        if (i < 0) return text;
        SpannableString sp = new SpannableString(text);
        sp.setSpan(new TvViews.NumSpan(numSizePx), i, i + tail.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return sp;
    }

    // ================= 浮层布局（§4.4） =================

    /**
     * 浮层叠放：底部从下往上 换手机长条 → A5 一句说明 → 填充面板 → 字幕条 → 说明条（→「正在恢复画面…」），离底 72、间距 24；
     * 左上播放详情简要档，详细档铺满上方；换手机角卡右上，详细档开着时排到它下方 24；角卡在时 A5 说明排在角卡下方 16。
     */
    static final class OverlayLayer extends ViewGroup {
        private StripView strip;
        private StripView note;
        private StripView restoring;
        private View fill;
        private View statsBrief;
        private View statsDetail;
        private View prompt;
        private View chip;
        private View phint;
        private boolean detailOpen;
        private Runnable onLayoutDone;

        OverlayLayer(Context c) {
            super(c);
            setClipChildren(false);
            setClipToPadding(false);
        }

        void set(StripView strip, StripView note, StripView restoring, View fill, View statsBrief,
                 View statsDetail, View prompt, View chip, View phint, Runnable onLayoutDone) {
            this.strip = strip;
            this.note = note;
            this.restoring = restoring;
            this.fill = fill;
            this.statsBrief = statsBrief;
            this.statsDetail = statsDetail;
            this.prompt = prompt;
            this.chip = chip;
            this.phint = phint;
            this.onLayoutDone = onLayoutDone;
            for (View v : new View[] {statsDetail, statsBrief, fill, strip, note, restoring, prompt, chip, phint}) {
                v.setVisibility(GONE);
                addView(v, new ViewGroup.LayoutParams(WRAP, WRAP));
            }
        }

        void setDetailOpen(boolean open) {
            if (open == detailOpen) return;
            detailOpen = open;
            requestLayout();
        }

        @Override
        protected void onMeasure(int wSpec, int hSpec) {
            setMeasuredDimension(MeasureSpec.getSize(wSpec), MeasureSpec.getSize(hSpec));
            int safeW = TvTokens.STAGE_W - 2 * Space.SAFE_X;
            int h = MeasureSpec.makeMeasureSpec(TvTokens.STAGE_H, MeasureSpec.AT_MOST);
            measure(strip, MeasureSpec.AT_MOST, strip.maxWidth(), h);
            measure(note, MeasureSpec.AT_MOST, note.maxWidth(), h);
            measure(restoring, MeasureSpec.AT_MOST, Space.STRIP_MAX_W, h);
            measure(fill, MeasureSpec.EXACTLY, Space.FILL_W, h);
            measure(statsBrief, MeasureSpec.AT_MOST, safeW, h);
            measure(statsDetail, MeasureSpec.EXACTLY, safeW, h);
            measure(prompt, MeasureSpec.EXACTLY, Space.PROMPT_W, h);
            measure(chip, MeasureSpec.AT_MOST, Space.CHIP_MAX_W, h);
            measure(phint, MeasureSpec.AT_MOST, safeW, h);
        }

        private static void measure(View v, int mode, int w, int hSpec) {
            if (v.getVisibility() == GONE) return;
            v.measure(MeasureSpec.makeMeasureSpec(w, mode), hSpec);
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int w = r - l;
            int h = b - t;
            boolean chipOn = chip.getVisibility() != GONE;
            int y = h - Space.OVERLAY_BOTTOM;
            View[] bottom = {prompt, chipOn ? null : phint, fill, strip, note, restoring};
            for (View v : bottom) {
                if (v == null || v.getVisibility() == GONE) continue;
                int vw = v.getMeasuredWidth();
                int vh = v.getMeasuredHeight();
                boolean center = v == prompt || v == fill;
                int x = center ? (w - vw) / 2 : Space.SAFE_X;
                v.layout(x, y - vh, x + vw, y);
                y -= vh + Space.OVERLAY_GAP;
            }
            place(statsBrief, Space.SAFE_X, Space.SAFE_Y);
            place(statsDetail, Space.SAFE_X, Space.SAFE_Y);
            int chipTop = Space.SAFE_Y;
            if (detailOpen && statsDetail.getVisibility() != GONE) {
                chipTop = Space.SAFE_Y + statsDetail.getMeasuredHeight() + Space.OVERLAY_GAP;
            }
            if (chipOn) {
                place(chip, w - Space.SAFE_X - chip.getMeasuredWidth(), chipTop);
                if (phint.getVisibility() != GONE) {
                    place(phint, w - Space.SAFE_X - phint.getMeasuredWidth(),
                            chipTop + chip.getMeasuredHeight() + Space.PHINT_BELOW_CHIP);
                }
            }
            if (onLayoutDone != null) onLayoutDone.run();
        }

        private static void place(View v, int x, int y) {
            if (v.getVisibility() == GONE) return;
            v.layout(x, y, x + v.getMeasuredWidth(), y + v.getMeasuredHeight());
        }
    }

    // ================= 字幕条 / 说明条（§3.2.2） =================

    final class StripView extends LinearLayout {
        private final View dot;
        private final ImageView icon;
        private final TextView title;
        private final TextView sub;
        private final LinearLayout keys;
        private final LinearLayout seg;
        private final TextView segLow;
        private final TextView segQuality;
        private final LinearLayout.LayoutParams dotLp;
        private PlayerModel.StripKind kind;
        private String keysTarget;

        StripView(Context c) {
            super(c);
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            setPadding(Space.STRIP_PAD_H, Space.STRIP_PAD_V, Space.STRIP_PAD_H, Space.STRIP_PAD_V);
            setBackground(TvViews.round(Colors.STRIP_BG, Space.STRIP_RADIUS, Space.RING, Colors.OVERLAY_RING));
            dot = new View(c);
            dotLp = TvViews.lp(Space.DOT, Space.DOT);
            dotLp.gravity = Gravity.TOP;
            addView(dot, dotLp);
            icon = new ImageView(c);
            icon.setImageDrawable(TvViews.icon(c, R.drawable.ic_tv_info, Space.STRIP_ICON, Colors.AMBER));
            LinearLayout.LayoutParams ip = TvViews.lp(Space.STRIP_ICON, Space.STRIP_ICON);
            ip.gravity = Gravity.TOP;
            addView(icon, ip);
            LinearLayout col = TvViews.column(c);
            title = TvViews.line(c, Size.STRIP_TITLE, Fonts.BOLD, Colors.TEXT1, TvTokens.Spacing.STRIP_TITLE);
            col.addView(title, TvViews.lpWrap());
            sub = TvViews.line(c, Size.STRIP_SUB, Fonts.REGULAR, Colors.SUB, 0f);
            TvViews.tabular(sub);
            col.addView(sub, TvViews.margins(0, 4, 0, 0));
            keys = TvViews.row(c);
            col.addView(keys, TvViews.margins(0, Space.HINT_KEYS_TOP, 0, 0));
            addView(col, TvViews.margins(Space.STRIP_GAP, 0, 0, 0));
            seg = TvViews.row(c);
            seg.setPadding(Space.SEG_PAD, Space.SEG_PAD, Space.SEG_PAD, Space.SEG_PAD);
            seg.setBackground(TvViews.round(0, Space.SEG_RADIUS, Space.SEG_STROKE, Colors.SEG_LINE));
            segLow = segItem(c, TvText.TV_SEG_LOW);
            segQuality = segItem(c, TvText.TV_SEG_QUALITY);
            seg.addView(segLow, TvViews.lpWrap());
            seg.addView(segQuality, TvViews.margins(Space.SEG_PAD, 0, 0, 0));
            addView(seg, TvViews.margins(Space.STRIP_GAP, 0, 0, 0));
            setVisibility(GONE);
        }

        private TextView segItem(Context c, String text) {
            TextView t = TvViews.text(c, Size.SEG, Fonts.BOLD, Colors.TEXT2, TvTokens.Spacing.SEG);
            t.setText(text);
            t.setPadding(Space.SEG_ITEM_PAD_H, t.getPaddingTop() + Space.SEG_ITEM_PAD_V, Space.SEG_ITEM_PAD_H,
                    t.getPaddingBottom() + Space.SEG_ITEM_PAD_V);
            return t;
        }

        /** 按键提示条放宽到 1180（检视 TV-M3），其余 1100。 */
        int maxWidth() {
            return keys.getVisibility() == VISIBLE ? Space.STRIP_HINT_MAX_W : Space.STRIP_MAX_W;
        }

        /** 圆点和第一行文字垂直居中。 */
        private void alignDot(TextView firstLine) {
            int lineH = Math.round(firstLine.getTextSize() * TvViews.LINE_HEIGHT);
            int top = Math.max(0, (lineH - Space.DOT) / 2);
            if (dotLp.topMargin != top) {
                dotLp.topMargin = top;
                dot.setLayoutParams(dotLp);
            }
        }

        /** 等确认的目标优先画成空心描边（检视 m5）；样式没变时不重设（检视 m6：每 250 ms 刷新不重建 drawable）。 */
        private void styleSeg(TextView t, boolean on, boolean pending) {
            int style = pending ? 2 : on ? 1 : 0;
            Object old = t.getTag();
            if (old instanceof Integer && (Integer) old == style) return;
            t.setTag(style);
            if (pending) {
                t.setBackground(TvViews.round(0, Space.SEG_ITEM_RADIUS, Space.SEG_STROKE, Colors.AMBER));
                t.setTextColor(Colors.AMBER);
            } else if (on) {
                t.setBackground(TvViews.round(Colors.AMBER, Space.SEG_ITEM_RADIUS, 0, 0));
                t.setTextColor(Colors.INK);
            } else {
                t.setBackground(null);
                t.setTextColor(Colors.TEXT2);
            }
        }

        void bind(PlayerModel.Strip st, Session s) {
            if (st == null) {
                TvViews.showOverlay(this, false);
                return;
            }
            boolean info = st.dot == PlayerModel.Dot.INFO;
            dot.setVisibility(info ? GONE : VISIBLE);
            icon.setVisibility(info ? VISIBLE : GONE);
            if (!info) {
                int color = st.dot == PlayerModel.Dot.RED ? Colors.RED
                        : st.dot == PlayerModel.Dot.MUTE ? Colors.TEXT2 : Colors.AMBER;
                TvViews.setDot(dot, color, st.dot == PlayerModel.Dot.HOLLOW);
            }
            float textMax = Space.STRIP_MAX_W - 2 * Space.STRIP_PAD_H - Space.STRIP_ICON - Space.STRIP_GAP;
            if (st.title != null) {
                title.setVisibility(VISIBLE);
                TvViews.setNamed(title, st.title, textMax, 0);
            } else {
                title.setVisibility(GONE);
            }
            alignDot(st.title != null ? title : sub);
            if (st.sub != null) {
                sub.setVisibility(VISIBLE);
                ((LinearLayout.LayoutParams) sub.getLayoutParams()).topMargin = st.title == null ? 0 : 4;
                String subText = TvViews.fitName(sub.getPaint(), st.sub.template, st.sub.name, textMax,
                        Space.NAME_MAX_PROMPT_SUB);
                if (!TextUtils.equals(subText, sub.getText().toString()) || st.subNum != null) {
                    TvViews.setText(sub, st.subNum == null ? subText : numTail(subText, st.subNum, Size.STRIP_SUB));
                }
            } else {
                sub.setVisibility(GONE);
            }
            if (st.keys) {
                keys.setVisibility(VISIBLE);
                String target = TvText.hintOk(s == null ? Protocol.MODE_LOW_LATENCY : s.mode());
                if (!target.equals(keysTarget)) {
                    keysTarget = target;
                    keys.removeAllViews();
                    // 确认和菜单（齿轮）都切模式，合成一项（A10；协调者定 TV-M3）
                    String[] items = {
                            TvText.K_OK + TvText.K_GEAR + " " + target,
                            TvText.K_LR + " " + TvText.TV_HINT_LR,
                            TvText.K_UP + " " + TvText.TV_HINT_UP,
                            TvText.K_DOWN + " " + TvText.TV_HINT_DOWN,
                            TvText.K_BACK + " " + TvText.TV_HINT_BACK};
                    for (int i = 0; i < items.length; i++) {
                        keys.addView(TvViews.keyLine(getContext(), items[i], Size.KEYS, Colors.BODY),
                                TvViews.margins(i == 0 ? 0 : Space.HINT_KEYS_GAP, 0, 0, 0));
                    }
                }
            } else {
                keys.setVisibility(GONE);
            }
            if (st.seg) {
                seg.setVisibility(VISIBLE);
                styleSeg(segLow, Protocol.MODE_LOW_LATENCY.equals(st.segOn),
                        Protocol.MODE_LOW_LATENCY.equals(st.segPending));
                styleSeg(segQuality, Protocol.MODE_QUALITY.equals(st.segOn),
                        Protocol.MODE_QUALITY.equals(st.segPending));
            } else {
                seg.setVisibility(GONE);
            }
            boolean wasShown = getVisibility() == VISIBLE && getAlpha() > 0f;
            if (wasShown && kind != null && kind != st.kind) {
                TvViews.replayIn(this);
            } else {
                TvViews.showOverlay(this, true);
            }
            kind = st.kind;
        }
    }

    // ================= 填充面板（§3.2.3，A8） =================

    final class FillPanel extends LinearLayout {
        private final LinearLayout switchHint;
        private final LinearLayout options;
        private final LinearLayout[] opts = new LinearLayout[3];
        private final TextView[] optNames = new TextView[3];
        private final TvViews.OptionFrame[] frames = new TvViews.OptionFrame[3];
        private final LinearLayout current;
        private final TvViews.FitIllustration currentIll;
        private final TextView currentName;
        private final TvViews.OptionFrame currentFrame;
        private final TextView noteLine;

        FillPanel(Context c) {
            super(c);
            setOrientation(VERTICAL);
            setPadding(Space.FILL_PAD_H, Space.FILL_PAD_TOP, Space.FILL_PAD_H, Space.FILL_PAD_BOTTOM);
            setBackground(TvViews.round(Colors.PANEL_BG86, Space.FILL_RADIUS, Space.RING, Colors.OVERLAY_RING));
            setClipChildren(false);
            setClipToPadding(false);
            LinearLayout head = TvViews.row(c);
            TextView t = TvViews.text(c, Size.PANEL_HEAD, Fonts.BOLD, Colors.TEXT1, TvTokens.Spacing.PANEL_HEAD);
            t.setText(TvText.TV_FILL_HEAD);
            head.addView(t, new LinearLayout.LayoutParams(0, WRAP, 1f));
            switchHint = TvViews.keyLine(c, TvText.TV_FILL_SWITCH, Size.KEYS, Colors.TEXT2);
            head.addView(switchHint, TvViews.lpWrap());
            LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(MATCH, WRAP);
            hp.bottomMargin = 14;
            addView(head, hp);

            options = TvViews.row(c);
            options.setClipChildren(false);
            options.setClipToPadding(false);
            for (int i = 0; i < 3; i++) {
                String fit = PlayerModel.FIT_ORDER[i];
                LinearLayout o = TvViews.column(c);
                o.setGravity(Gravity.CENTER_HORIZONTAL);
                o.setPadding(14, 12, 14, 10);
                TvViews.FitIllustration ill = new TvViews.FitIllustration(c, Space.FIT_ILL_SCALE);
                ill.set(fit, false);
                o.addView(ill, TvViews.margins(0, 0, 0, 10));
                TextView name = TvViews.text(c, Size.FILL_OPT, Fonts.BOLD, Colors.BODY);
                name.setText(TvText.fitName(fit));
                o.addView(name, TvViews.lpWrap());
                TextView sub = TvViews.text(c, Size.FILL_OPT_SUB, Fonts.REGULAR, Colors.TEXT2);
                sub.setText(TvText.fitSub(fit));
                o.addView(sub, TvViews.margins(0, 4, 0, 0));
                frames[i] = new TvViews.OptionFrame();
                LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, WRAP, 1f);
                if (i > 0) p.leftMargin = Space.FILL_COL_GAP;
                options.addView(o, p);
                opts[i] = o;
                optNames[i] = name;
            }
            addView(options, new LinearLayout.LayoutParams(MATCH, WRAP));

            current = TvViews.row(c);
            current.setPadding(18, 12, 18, 12);
            currentFrame = new TvViews.OptionFrame();
            current.setBackground(currentFrame);
            currentIll = new TvViews.FitIllustration(c, Space.FIT_ILL_SCALE_SMALL);
            current.addView(currentIll, TvViews.lpWrap());
            currentName = TvViews.text(c, Size.FILL_OPT, Fonts.BOLD, Colors.AMBER);
            current.addView(currentName, TvViews.margins(20, 0, 0, 0));
            addView(current, TvViews.lpWrap());

            noteLine = TvViews.text(c, Size.FILL_OPT_SUB, Fonts.REGULAR, Colors.AMBER);
            noteLine.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(MATCH, WRAP);
            np.topMargin = 12;
            addView(noteLine, np);
            setVisibility(GONE);
        }

        void bind(boolean on, String fit, boolean pending, int videoW, int videoH) {
            if (!on || fit == null) {
                TvViews.showOverlay(this, false);
                return;
            }
            TvViews.setKeyLine(switchHint, TvText.TV_FILL_SWITCH + (pending ? TvText.TV_FILL_SYNC : ""),
                    Size.KEYS, Colors.TEXT2);
            boolean portrait = videoW > 0 && videoH > videoW;
            // 16:9 内容：宽高比和屏幕差 1% 以内
            boolean wide = videoW > 0 && videoH > 0 && Math.abs(videoW * 9L - videoH * 16L) * 100 <= videoW * 9L;
            if (portrait) {
                options.setVisibility(GONE);
                current.setVisibility(VISIBLE);
                currentIll.set(fit, true);
                TvViews.setText(currentName, TvText.fitName(fit));
                currentFrame.setDashed(pending);
                noteLine.setVisibility(VISIBLE);
                TvViews.setText(noteLine, TvText.TV_FILL_PORTRAIT);
            } else {
                options.setVisibility(VISIBLE);
                current.setVisibility(GONE);
                for (int i = 0; i < 3; i++) {
                    boolean sel = PlayerModel.FIT_ORDER[i].equals(fit);
                    opts[i].setBackground(sel ? frames[i] : null);
                    frames[i].setDashed(pending);
                    optNames[i].setTextColor(sel ? Colors.AMBER : Colors.BODY);
                    float scale = sel ? Space.FILL_OPT_SCALE : 1f;
                    Object target = opts[i].getTag();
                    if (opts[i].getScaleX() != scale && !(target instanceof Float && (Float) target == scale)) {
                        // 选中放大 1.04，150 ms，只对选中那一块
                        opts[i].setTag(scale);
                        opts[i].animate().scaleX(scale).scaleY(scale).setDuration(Motion.FILL_SCALE_MS);
                    }
                }
                noteLine.setVisibility(wide ? VISIBLE : GONE);
                if (wide) TvViews.setText(noteLine, TvText.TV_FILL_169);
            }
            TvViews.showOverlay(this, true);
        }
    }

    // ================= 播放详情（§3.2.4，A3） =================

    final class StatsPanel extends LinearLayout {
        private final boolean detail;
        private final int rowSize;
        private final int numSize;
        private final java.util.HashMap<String, TextView> values = new java.util.HashMap<String, TextView>();
        private final LinearLayout[] cols;

        StatsPanel(Context c, boolean detail) {
            super(c);
            this.detail = detail;
            rowSize = detail ? Size.STATS_DEV : Size.STATS_ROW;
            numSize = detail ? Size.STATS_DEV_NUM : Size.STATS_NUM;
            setOrientation(VERTICAL);
            setPadding(Space.STATS_PAD_H, Space.STATS_PAD_TOP, Space.STATS_PAD_H, Space.STATS_PAD_BOTTOM);
            setBackground(TvViews.round(Colors.PANEL_BG86, Space.STATS_RADIUS, Space.RING, Colors.OVERLAY_RING));
            LinearLayout head = TvViews.row(c);
            TextView t = TvViews.text(c, Size.STATS_TITLE, Fonts.BOLD, Colors.TEXT1, TvTokens.Spacing.STATS_TITLE);
            t.setText(detail ? TvText.TV_STATS_DEV_TITLE : TvText.TV_STATS_TITLE);
            head.addView(t, new LinearLayout.LayoutParams(0, WRAP, 1f));
            head.addView(TvViews.keyLine(c, detail ? TvText.TV_STATS_DEV_MORE : TvText.TV_STATS_MORE,
                    detail ? Size.STATS_DEV : Size.KEYS, Colors.TEXT2), TvViews.margins(40, 0, 0, 0));
            LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(MATCH, WRAP);
            hp.bottomMargin = 18;
            addView(head, hp);
            if (detail) {
                LinearLayout grid = TvViews.row(c);
                grid.setGravity(Gravity.TOP);
                cols = new LinearLayout[3];
                String[][] groups = {
                        {TvText.TV_STATS_COL_VIDEO, TvText.TV_STATS_KD_RES, TvText.TV_STATS_KD_NOMINAL,
                                TvText.TV_STATS_KD_FPS, TvText.TV_STATS_KD_LATENCY, TvText.TV_STATS_KD_DECODE,
                                TvText.TV_STATS_KD_PIPELINE, TvText.TV_STATS_KD_VO},
                        {TvText.TV_STATS_COL_NET, TvText.TV_STATS_KD_RATE, TvText.TV_STATS_KD_RTT,
                                TvText.TV_STATS_KD_BUFFER, TvText.TV_STATS_KD_FRAMES, TvText.TV_STATS_KD_DROP,
                                TvText.TV_STATS_KD_QUEUE, TvText.TV_STATS_KD_SOURCE},
                        {TvText.TV_STATS_COL_AUDIO, TvText.TV_STATS_KD_AUDIO, TvText.TV_STATS_KD_AV,
                                TvText.TV_STATS_KD_ABLOCK, TvText.TV_STATS_KD_BACKLOG, TvText.TV_STATS_KD_ENCODE,
                                TvText.TV_STATS_KD_MODE}};
                for (int g = 0; g < 3; g++) {
                    LinearLayout col = TvViews.column(c);
                    TextView gh = TvViews.text(c, Size.STATS_DEV, Fonts.REGULAR, Colors.AMBER,
                            TvTokens.Spacing.STATS_GROUP);
                    gh.setText(groups[g][0]);
                    col.addView(gh, TvViews.margins(0, 0, 0, 10));
                    for (int k = 1; k < groups[g].length; k++) {
                        col.addView(row(c, groups[g][k], g + ":"), TvViews.margins(0, 0, 0, 4));
                    }
                    LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                            Space.STATS_DEV_LABEL_W + Space.STATS_LABEL_GAP + Space.STATS_DEV_VALUE_W, WRAP);
                    if (g > 0) p.leftMargin = Space.STATS_COL_GAP;
                    grid.addView(col, p);
                    cols[g] = col;
                }
                addView(grid, new LinearLayout.LayoutParams(MATCH, WRAP));
            } else {
                cols = null;
                String[] keys = {TvText.TV_STATS_K_SOURCE, TvText.TV_STATS_K_MODE, TvText.TV_STATS_K_PICTURE,
                        TvText.TV_STATS_K_LATENCY, TvText.TV_STATS_K_NET, TvText.TV_STATS_K_DROP};
                for (String k : keys) addView(row(c, k, ""), TvViews.margins(0, 0, 0, 8));
            }
            setVisibility(GONE);
        }

        /**
         * 一行键值：标签右对齐 TEXT2，值 TEXT1（数字窄体），值单行省略。值列固定宽（检视 TV-m4），
         * 每秒 setText 只重绘不重排。
         */
        private LinearLayout row(Context c, String label, String keyPrefix) {
            LinearLayout r = TvViews.row(c);
            r.setGravity(Gravity.TOP);
            TextView l = TvViews.text(c, rowSize, Fonts.REGULAR, Colors.TEXT2);
            l.setGravity(Gravity.END);
            l.setText(label);
            int lw = detail ? Space.STATS_DEV_LABEL_W
                    : (int) Math.ceil(l.getPaint().measureText("来源")) + l.getPaddingLeft() + l.getPaddingRight();
            r.addView(l, TvViews.lp(lw, WRAP));
            TextView v = TvViews.line(c, rowSize, Fonts.REGULAR, Colors.TEXT1, 0f);
            TvViews.tabular(v);
            if (detail) {
                TvViews.lineHeight(l, TvTokens.LineHeight.STATS_DEV);
                TvViews.lineHeight(v, TvTokens.LineHeight.STATS_DEV);
            }
            // 检视 m6：值固定宽、固定高（按 CJK 与数字较高者留够行高），每秒 setText 只重绘、不重排
            LinearLayout.LayoutParams vp = TvViews.lp(detail ? Space.STATS_DEV_VALUE_W : Space.STATS_VALUE_W,
                    statsRowHeight(v));
            vp.leftMargin = Space.STATS_LABEL_GAP;
            r.addView(v, vp);
            values.put(keyPrefix + label, v);
            return r;
        }

        /** 行高：中文字号和数字窄体字号里较高的那一行，加上行高内边距，固定下来（检视 m6）。 */
        private int statsRowHeight(TextView v) {
            android.text.TextPaint num = new android.text.TextPaint(v.getPaint());
            num.setTypeface(Fonts.NUM);
            num.setTextSize(numSize);
            android.graphics.Paint.FontMetricsInt a = v.getPaint().getFontMetricsInt();
            android.graphics.Paint.FontMetricsInt b = num.getFontMetricsInt();
            int font = Math.max(a.descent, b.descent) - Math.min(a.ascent, b.ascent);
            return font + v.getPaddingTop() + v.getPaddingBottom();
        }

        private void set(String key, String value) {
            TextView v = values.get(key);
            if (v != null) TvViews.setText(v, TvViews.nums(value, numSize));
        }

        void bindBrief(Session s) {
            Stats st = s.stats;
            String name = TakeoverPolicy.sanitizeName(s.senderName, "");
            // C18：经过 NAT 时这是路由器的地址，只当「连接来源」
            set(TvText.TV_STATS_K_SOURCE, (name.isEmpty() ? "" : name + " · ") + s.remoteIp());
            set(TvText.TV_STATS_K_MODE, TvText.modeShort(s.mode()) + " · "
                    + (Protocol.MODE_QUALITY.equals(s.mode()) ? "画质优先" : "延迟优先"));
            // 检视 M4：新会话还没收到的字段写占位，不沿用上一个会话的值
            set(TvText.TV_STATS_K_PICTURE, st.videoWidth <= 0 ? DASH : String.format(Locale.US, "%d×%d · %.0f 帧/秒 · %s",
                    st.videoWidth, st.videoHeight, st.renderFps, s.fellBack() ? "兼容播放" : s.hiVo != null ? "视频层" : "解码器"));
            set(TvText.TV_STATS_K_LATENCY, st.latencyMs >= 0
                    ? String.format(Locale.US, "约 %.2f 秒（手机画面 → 电视）", st.latencyMs / 1000.0) : "—");
            set(TvText.TV_STATS_K_NET, st.videoBytes.get() == 0 ? DASH : String.format(Locale.US, "%.1f Mbps · 往返 %.0f ms",
                    st.recvBitrate / 1e6, s.clock.bestRttUs() / 1000.0));
            set(TvText.TV_STATS_K_DROP, String.valueOf(st.dropped.get()));
        }

        void bindDetail(Session s) {
            Stats st = s.stats;
            PlayoutClock ck = s.clock;
            HiVoVideoPipeline hv = s.hiVo;
            set("0:" + TvText.TV_STATS_KD_RES, st.videoWidth <= 0 ? DASH : st.videoWidth + "×" + st.videoHeight + " · " + st.codec);
            set("0:" + TvText.TV_STATS_KD_NOMINAL, String.format(Locale.US, "%d 帧 · %.1f Mbps",
                    st.senderFps, st.senderBitrate / 1e6));
            set("0:" + TvText.TV_STATS_KD_FPS, String.format(Locale.US, "收 %.1f · 解 %.1f · 显 %.1f",
                    st.recvFps, st.decodeFps, st.renderFps));
            set("0:" + TvText.TV_STATS_KD_LATENCY, st.latencyMs >= 0 ? "采集→显示 " + st.latencyMs + " ms" : DASH);
            set("0:" + TvText.TV_STATS_KD_DECODE, String.format(Locale.US, "%d ms · %.1f 帧",
                    st.decodeDelayMs, st.decodeDepth));
            String pipeline;
            if (hv != null) pipeline = hv.lowDelay() ? TvText.TV_STATS_V_PIPELINE : "视频层 · low delay 关";
            else if (s.fellBack()) pipeline = TvText.format(TvText.TV_STATS_V_PIPELINE_COMPAT, s.fallbackReason());
            else pipeline = "解码器";
            set("0:" + TvText.TV_STATS_KD_PIPELINE, pipeline);
            set("0:" + TvText.TV_STATS_KD_VO, hv == null ? "—" : String.format(Locale.US,
                    "重复 %.1f/s · 追帧 %d · 重建 %d · 管线 %d ms", hv.repeatFps, hv.catchups, hv.playerRebuilds,
                    hv.pipeLatencyMs));
            set("1:" + TvText.TV_STATS_KD_RATE, String.format(Locale.US, "%.2f Mbps", st.recvBitrate / 1e6));
            set("1:" + TvText.TV_STATS_KD_RTT, String.format(Locale.US, "%.1f ms · 抖动 P98 %d ms",
                    ck.bestRttUs() / 1000.0, ck.transitP98Us() / 1000));
            set("1:" + TvText.TV_STATS_KD_BUFFER, s.isQualityMode() ? ck.playoutDelayUs() / 1000 + " ms" + " · 音频主时钟 "
                    + (ck.audioMasterActive(Protocol.nowUs()) ? "是" : "否") : "—");
            set("1:" + TvText.TV_STATS_KD_FRAMES, "收 " + st.videoFrames.get() + " · 显 " + st.rendered.get());
            set("1:" + TvText.TV_STATS_KD_DROP, st.dropped.get() + " · 关键帧 " + st.keyFrames.get()
                    + " · 请求 " + st.keyframeRequests.get() + " · 重建 " + st.decoderResets.get());
            set("1:" + TvText.TV_STATS_KD_QUEUE, "视频 " + s.video.queueSize() + "+" + s.video.inDecoder()
                    + " · 音频 " + s.audio.queueSize());
            String name = TakeoverPolicy.sanitizeName(s.senderName, "");
            set("1:" + TvText.TV_STATS_KD_SOURCE, (name.isEmpty() ? "" : name + " · ") + s.remote());
            set("2:" + TvText.TV_STATS_KD_AUDIO, st.audioLatencyMs + " ms（目标 " + st.audioTargetMs + "）");
            set("2:" + TvText.TV_STATS_KD_AV, "偏差 " + st.avOffsetMs + " ms · 微调 删" + st.audioFramesDropped.get()
                    + "/插" + st.audioFramesInserted.get() + " · 跳变 " + st.audioJumps.get());
            set("2:" + TvText.TV_STATS_KD_ABLOCK, "收 " + st.audioChunks.get() + " · 整块丢 " + st.audioDropped.get());
            KeyValues ph = st.senderStats;
            set("2:" + TvText.TV_STATS_KD_BACKLOG, sender(ph, "netDelayMs", "", " ms") + " · 拥塞 "
                    + ("1".equals(ph.get("congested", "")) || "true".equals(ph.get("congested", "")) ? "是" : "否"));
            set("2:" + TvText.TV_STATS_KD_ENCODE, "丢帧 " + sender(ph, "encDropped", "", "") + " · 发送 "
                    + senderMbps(ph));
            set("2:" + TvText.TV_STATS_KD_MODE, TvText.modeShort(s.mode()) + " · " + TvText.fitName(s.fit()));
        }

        private String sender(KeyValues kv, String key, String prefix, String suffix) {
            String v = kv == null ? "" : kv.get(key, "");
            return v.isEmpty() ? "—" : prefix + v + suffix;
        }

        private String senderMbps(KeyValues kv) {
            String v = kv == null ? "" : kv.get("sendBps", "");
            try {
                return String.format(Locale.US, "%.1f Mbps", Long.parseLong(v) / 1e6);
            } catch (NumberFormatException e) {
                return "—";
            }
        }
    }

    // ================= 换手机长条（§3.2.5，A5 / A6） =================

    final class PromptBar extends FrameLayout {
        private final TextView title;
        private final TextView sub;
        private final View countdown;
        private final LinearLayout keyCol;
        private int keyColW = -1;

        PromptBar(Context c) {
            super(c);
            setBackground(TvViews.round(Colors.PROMPT_BG, Space.PROMPT_RADIUS, Space.PROMPT_RING, Colors.PROMPT_RING));
            setClipToOutline(true); // 倒计时线贴着圆角底边
            LinearLayout row = TvViews.row(c);
            row.setPadding(Space.PROMPT_PAD_H, Space.PROMPT_PAD_TOP, Space.PROMPT_PAD_H, Space.PROMPT_PAD_BOTTOM);
            FrameLayout box = new FrameLayout(c);
            box.setBackground(TvViews.round(Colors.PROMPT_ICON_BG, Space.PROMPT_ICON_RADIUS, 0, 0));
            ImageView ic = new ImageView(c);
            ic.setImageDrawable(TvViews.icon(c, R.drawable.ic_tv_phone, Space.PROMPT_ICON, Colors.AMBER));
            box.addView(ic, new FrameLayout.LayoutParams(Space.PROMPT_ICON, Space.PROMPT_ICON, Gravity.CENTER));
            row.addView(box, TvViews.lp(Space.PROMPT_ICON_BOX, Space.PROMPT_ICON_BOX));
            LinearLayout texts = TvViews.column(c);
            title = TvViews.line(c, Size.PROMPT_TITLE, Fonts.BOLD, Colors.TEXT1, 0f);
            texts.addView(title, TvViews.lpWrap());
            sub = TvViews.line(c, Size.PROMPT_SUB, Fonts.REGULAR, Colors.SUB, 0f);
            TvViews.tabular(sub);
            texts.addView(sub, TvViews.margins(0, 10, 0, 0));
            LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(0, WRAP, 1f);
            tp.leftMargin = Space.PROMPT_GAP;
            tp.rightMargin = Space.PROMPT_GAP;
            row.addView(texts, tp);
            keyCol = TvViews.column(c);
            keyCol.addView(TvViews.keyLine(c, TvText.K_OK + " " + TvText.TV_PROMPT_OK, Size.KEYS, Colors.TEXT1),
                    TvViews.lpWrap());
            keyCol.addView(TvViews.keyLine(c, TvText.K_BACK + " " + TvText.TV_PROMPT_BACK, Size.KEYS, Colors.TEXT1),
                    TvViews.margins(0, 14, 0, 0));
            row.addView(keyCol, TvViews.lpWrap());
            addView(row, new FrameLayout.LayoutParams(MATCH, WRAP));
            countdown = new View(c);
            countdown.setBackgroundColor(Colors.AMBER);
            addView(countdown, new FrameLayout.LayoutParams(MATCH, Space.PROMPT_COUNTDOWN_H, Gravity.BOTTOM));
            setVisibility(GONE);
        }

        void bind(PlayerModel.Snapshot v) {
            boolean on = v.prompt && !v.promptCompact;
            if (!on) {
                TvViews.showOverlay(this, false);
                return;
            }
            if (keyColW < 0) {
                keyCol.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED);
                keyColW = keyCol.getMeasuredWidth();
            }
            float titleMax = Space.PROMPT_W - 2 * Space.PROMPT_PAD_H - Space.PROMPT_ICON_BOX
                    - 2 * Space.PROMPT_GAP - keyColW;
            TvViews.setText(title, TvViews.fitName(title.getPaint(), TvText.TV_PROMPT_TITLE, v.promptName, titleMax, 0));
            String subText = v.currentName == null || v.currentName.isEmpty()
                    ? TvText.format(TvText.TV_PROMPT_SUB_NONAME, v.promptElapsed)
                    : TvViews.fitName(sub.getPaint(), TvText.format(TvText.TV_PROMPT_SUB, "{phone}", v.promptElapsed),
                    v.currentName, titleMax, Space.NAME_MAX_PROMPT_SUB);
            CharSequence styled = numTail(subText, v.promptElapsed, Size.PROMPT_SUB);
            if (!TextUtils.equals(subText, sub.getText().toString())) sub.setText(styled);
            // 8 秒倒计时线，每秒收一格（从两端往中间收）
            countdown.setScaleX(v.promptCountdown / (float) PlayerModel.PROMPT_COUNTDOWN_STEPS);
            TvViews.showOverlay(this, true);
        }
    }

    // ================= 换手机角卡（A7） =================

    final class PromptChip extends LinearLayout {
        private final TextView title;
        private final LinearLayout keys;
        private final TextPaint keyPaint;

        PromptChip(Context c) {
            super(c);
            setOrientation(VERTICAL);
            setPadding(Space.CHIP_PAD_H, Space.CHIP_PAD_V, Space.CHIP_PAD_H, Space.CHIP_PAD_V);
            setBackground(TvViews.round(Colors.CHIP_BG, Space.CHIP_RADIUS, Space.PROMPT_RING, Colors.PROMPT_RING));
            title = TvViews.line(c, Size.CHIP_TITLE, Fonts.BOLD, Colors.TEXT1, 0f);
            TvViews.tabular(title);
            addView(title, TvViews.lpWrap());
            keys = TvViews.row(c);
            addView(keys, TvViews.margins(0, 12, 0, 0));
            keyPaint = TvViews.text(c, Size.KEYS, Fonts.REGULAR, Colors.BODY).getPaint();
            setVisibility(GONE);
        }

        void bind(PlayerModel.Snapshot v, boolean barOnScreen) {
            boolean on = v.prompt && v.promptCompact;
            if (on && barOnScreen && getVisibility() != VISIBLE) return; // 长条还在淡出：先退后进（§2.6）
            if (!on) {
                TvViews.showOverlay(this, false);
                return;
            }
            float max = Space.CHIP_MAX_W - 2 * Space.CHIP_PAD_H;
            String t = TvViews.fitName(title.getPaint(), TvText.format(TvText.TV_CHIP_TITLE, v.promptElapsed),
                    v.promptName, max, 0);
            if (!TextUtils.equals(t, title.getText().toString())) {
                title.setText(numTail(t, v.promptElapsed, Size.CHIP_TITLE));
            }
            String ok = TvText.K_OK + " " + TvViews.fitName(keyPaint, TvText.TV_CHIP_OK, v.promptName, 0,
                    Space.NAME_MAX_CHIP_OK);
            if (!ok.equals(keys.getTag())) {
                keys.setTag(ok);
                keys.removeAllViews();
                keys.addView(TvViews.keyLine(getContext(), ok, Size.KEYS, Colors.BODY), TvViews.lpWrap());
                keys.addView(TvViews.keyLine(getContext(), TvText.K_BACK + " " + TvText.TV_CHIP_BACK, Size.KEYS,
                        Colors.BODY), TvViews.margins(26, 0, 0, 0));
            }
            TvViews.showOverlay(this, true);
        }
    }
}
