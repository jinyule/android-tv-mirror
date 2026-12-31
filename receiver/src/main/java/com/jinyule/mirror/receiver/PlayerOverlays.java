package com.jinyule.mirror.receiver;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Build;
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

import com.jinyule.mirror.proto.Protocol;

import java.util.Calendar;
import java.util.Locale;

import static com.jinyule.mirror.receiver.TvTokens.Colors;
import static com.jinyule.mirror.receiver.TvTokens.Fonts;
import static com.jinyule.mirror.receiver.TvTokens.Motion;
import static com.jinyule.mirror.receiver.TvTokens.Size;
import static com.jinyule.mirror.receiver.TvTokens.Space;
import static com.jinyule.mirror.receiver.TvViews.MATCH;
import static com.jinyule.mirror.receiver.TvViews.WRAP;

/**
 * 播放页上画的全部东西（IMPL-SPEC §3.2、§4.3、§4.4）：首帧前过渡页、结束卡（整页，盖住视频层），
 * 以及画在视频上的浮层（字幕条、说明条、填充面板、播放详情两档、换手机长条 / 角卡 / 一句说明）。
 * 只按 {@link PlayerModel.Snapshot} 画，不含行为；所有尺寸按 1920 × 1080 px（放在 {@link TvViews.Stage} 里）。
 */
final class PlayerOverlays {
    private static final long STATS_REFRESH_MS = 1000;

    /** 1920 × 1080 的内容根（放进舞台）。 */
    final FrameLayout content;

    private final CenterPage transition, endCard;
    private final View trFill;
    private boolean trShown;
    private long endWallMs;
    private boolean endTimeTrusted;
    // 浮层
    private final OverlayViews layer;
    private final View[] sessionOverlays;
    private final LinearLayout blackTip, phint;
    private final StripView strip, note, restoring;
    private final FillPanel fill;
    private final StatsPanel statsBrief, statsDetail;
    private final PromptBar prompt;
    private final PromptChip chip;

    private PlayerModel.StatsLevel statsLevel = PlayerModel.StatsLevel.OFF;
    /** 详情上次画的是哪个会话（检视 M4：换了会话立即重画，不等 1 秒节拍）。 */
    private Session statsSession;
    private long statsAt;

    PlayerOverlays(Context c) {
        content = new FrameLayout(c);
        transition = new CenterPage(c, Colors.AMBER, TvText.TV_RECV_EB,
                TvViews.keyLine(c, TvText.TV_RECV_KEYS, Size.KEYS, Colors.TEXT2));
        FrameLayout track = new FrameLayout(c);
        track.setBackgroundColor(Colors.TRACK);
        trFill = new View(c);
        trFill.setBackgroundColor(Colors.AMBER);
        trFill.setPivotX(0f);
        track.addView(trFill, TvViews.match());
        LinearLayout.LayoutParams tp = TvViews.lp(Space.PROGRESS_W, Space.PROGRESS_H);
        tp.topMargin = Space.PROGRESS_TOP;
        transition.col.addView(track, tp);
        transition.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> updateTransitionAvoidance());
        content.addView(transition, TvViews.match());

        TextView endKeys = TvViews.text(c, Size.KEYS, Fonts.REGULAR, Colors.TEXT2);
        endKeys.setText(TvText.TV_END_KEYS);
        endCard = new CenterPage(c, Colors.TEXT2, TvText.TV_END_EB, endKeys);
        TvViews.tabular(endCard.sub);
        content.addView(endCard, TvViews.match());

        // ---- 浮层（在整页之上：过渡页里也能打开播放详情、出换手机提示） ----
        strip = new StripView(c);
        note = new StripView(c);
        restoring = new StripView(c);
        fill = new FillPanel(c);
        statsBrief = new StatsPanel(c);
        statsDetail = new StatsPanel(c, true);
        prompt = new PromptBar(c);
        chip = new PromptChip(c);
        phint = TvViews.row(c);
        phint.setPadding(Space.PHINT_PAD_H, Space.PHINT_PAD_V, Space.PHINT_PAD_H, Space.PHINT_PAD_V);
        phint.setBackground(TvViews.round(Colors.HINT_BG, Space.PHINT_RADIUS, Space.RING, Colors.OVERLAY_RING));
        TvViews.addDot(phint, Colors.TEXT2);
        TvViews.add(phint, TvViews.keyLine(c, TvText.TV_PROMPT_OTHER_KEY, Size.KEYS, Colors.TEXT1), 14, 0);
        // 第 60 节：黑画面中间的一段字。只有字、没有底：万一画面已经回来了，挡得最少
        blackTip = TvViews.column(c, Gravity.CENTER_HORIZONTAL);
        TvViews.heading(blackTip, TvText.TV_BLACK_TITLE, Size.BLACK_TITLE, 0);
        TvViews.body(blackTip, TvText.TV_BLACK_SUB, Size.CENTER_SUB, Colors.BODY, 16);
        sessionOverlays = new View[] {strip, note, restoring, fill, prompt, chip, phint, blackTip};
        layer = new OverlayViews(c);
        content.addView(layer, TvViews.match());
    }

    /** A11 过渡页和 A14 结束卡共用全屏底、眉题、居中两行和底部操作说明。 */
    private static final class CenterPage extends FrameLayout {
        final LinearLayout col;
        final TextView title, sub;
        final View bottom;

        CenterPage(Context c, int color, String eyebrow, View bottom) {
            super(c);
            setBackgroundColor(Colors.PAGE_BG_BLACK);
            setVisibility(GONE);
            col = TvViews.column(c, Gravity.CENTER_HORIZONTAL);
            addView(col, new LayoutParams(WRAP, WRAP, Gravity.CENTER));
            LinearLayout row = TvViews.add(col, TvViews.row(c), 0, 0);
            TvViews.addDot(row, color);
            TextView label = TvViews.text(c, Size.EYEBROW, Fonts.BOLD, color, TvTokens.Spacing.EYEBROW);
            TvViews.add(row, label, 14, 0).setText(eyebrow);
            title = TvViews.text(c, Size.CENTER_BIG, Fonts.BOLD, Colors.TEXT1, TvTokens.Spacing.CENTER_BIG);
            title.setGravity(Gravity.CENTER);
            title.setMaxWidth(Space.CENTER_BIG_MAX_W);
            TvViews.add(col, title, 0, 22);
            sub = TvViews.body(col, null, Size.CENTER_SUB, Colors.TEXT2, 16);
            this.bottom = bottom;
            addView(bottom, TvViews.at(WRAP, WRAP, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL,
                    0, 0, 0, Space.OVERLAY_BOTTOM));
        }
    }

    /** s 可空。填充面板按视频尺寸判断竖屏和 16:9。 */
    void bind(PlayerModel.Snapshot v, Session s, long now, int videoW, int videoH) {
        bindTransition(v);
        bindEndCard(v);
        if (v.phase == PlayerModel.Phase.END_CARD || v.phase == PlayerModel.Phase.NONE) {
            // 检视 M2：浮层排在结束卡上面，会话一结束就立即收掉，不让旧提示在结束卡上淡出 150 ms
            onSessionChanged();
            TvViews.hideNow(statsBrief);
            TvViews.hideNow(statsDetail);
            statsLevel = PlayerModel.StatsLevel.OFF;
            return;
        }
        boolean playing = v.phase == PlayerModel.Phase.PLAYING;
        // 首帧前过渡页里只出播放详情和换手机提示（原型 tvOverlays）；字幕条 / 填充面板只在播放时出
        strip.bind(playing ? v.strip : null, s);
        note.bind(playing ? v.note : null, s);
        restoring.bind(playing ? v.restoring : null, s);
        TvViews.showOverlay(blackTip, v.blackTip);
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
        for (View x : sessionOverlays) TvViews.hideNow(x);
        statsSession = null;
    }

    private void bindTransition(PlayerModel.Snapshot v) {
        if (v.transitionTitle != null) {
            transition.animate().cancel();
            transition.setAlpha(1f);
            transition.setVisibility(View.VISIBLE);
            TvViews.setNamed(transition.title, v.transitionTitle, Space.CENTER_BIG_MAX_W, Space.NAME_MAX_TRANSITION);
            TvViews.setText(transition.sub, v.transitionSub);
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
                        .withEndAction(() -> transition.setVisibility(View.GONE));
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
        TvViews.visible(endCard, ended);
        if (!ended) return;
        TvViews.setText(endCard.title, v.endReason);
        String hhmm = null;
        if (endTimeTrusted) {
            Calendar cal = Calendar.getInstance();
            cal.setTimeInMillis(endWallMs);
            hhmm = String.format(Locale.US, "%02d:%02d", cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE));
        }
        String template = TvText.endSubTemplate(v.endName != null && !v.endName.isEmpty(), hhmm);
        String text = TvViews.fitName(endCard.sub.getPaint(), template, v.endName, 0, Space.NAME_MAX_END_SUB);
        // 检视 m7：时刻用窄体等宽数字
        setNumbered(endCard.sub, text, hhmm, Size.CENTER_SUB);
    }

    private void bindStats(PlayerModel.StatsLevel level, Session s, long now) {
        boolean due = statsDue(level, statsLevel, s, statsSession, now, statsAt);
        statsLevel = level;
        statsSession = s;
        TvViews.showOverlay(statsBrief, level == PlayerModel.StatsLevel.BRIEF && s != null);
        TvViews.showOverlay(statsDetail, level == PlayerModel.StatsLevel.DETAIL && s != null);
        if (!due || level == PlayerModel.StatsLevel.OFF || s == null) return;
        statsAt = now;
        (level == PlayerModel.StatsLevel.BRIEF ? statsBrief : statsDetail).bind(s);
    }

    /** 每秒刷新；换档、换会话（M4）立即刷新。 */
    static boolean statsDue(PlayerModel.StatsLevel level, PlayerModel.StatsLevel lastLevel, Object session,
                            Object lastSession, long now, long lastAt) {
        return level != lastLevel || session != lastSession || now - lastAt >= STATS_REFRESH_MS;
    }

    /** T35 内容只往下让，在详情和底栏之间居中。放不下时优先保留底栏的返回键说明。 */
    static int transitionAvoidOffset(int stageH, int colH, int statsBottom, int bottomLineTop, int gap) {
        if (statsBottom <= 0 || colH <= 0) return 0;
        int centeredTop = (stageH - colH) / 2;
        int minTop = statsBottom + gap;
        if (centeredTop >= minTop) return 0;
        int maxBottom = bottomLineTop - gap;
        int avail = maxBottom - minTop;
        int targetTop = avail >= colH ? minTop + (avail - colH) / 2 : maxBottom - colH;
        return Math.max(0, targetTop - centeredTop);
    }

    private void updateTransitionAvoidance() {
        int dy = 0;
        if (statsLevel == PlayerModel.StatsLevel.DETAIL && statsDetail.getVisibility() != View.GONE
                && transition.getVisibility() == View.VISIBLE) {
            int statsBottom = Space.SAFE_Y + statsDetail.getMeasuredHeight();
            int bottomH = transition.bottom.getMeasuredHeight() > 0 ? transition.bottom.getMeasuredHeight() : Space.KEYCAP_H;
            int bottomLineTop = TvTokens.STAGE_H - Space.OVERLAY_BOTTOM - bottomH;
            dy = transitionAvoidOffset(TvTokens.STAGE_H, transition.col.getMeasuredHeight(), statsBottom, bottomLineTop,
                    Space.OVERLAY_GAP);
        }
        if (transition.col.getTranslationY() != dy) transition.col.setTranslationY(dy);
    }

    private static void setNumbered(TextView line, String text, String tail, int size) {
        if (!TextUtils.equals(text, line.getText())) line.setText(numTail(text, tail, size));
    }

    /** 数字段换成窄体（只换给定的那一段，名字里的数字不动）。 */
    static CharSequence numTail(String text, String tail, int numSizePx) {
        int i = tail == null || tail.isEmpty() ? -1 : text.lastIndexOf(tail);
        if (i < 0) return text;
        SpannableString sp = new SpannableString(text);
        sp.setSpan(new TvViews.NumSpan(numSizePx), i, i + tail.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return sp;
    }

    /**
     * 浮层叠放：底部从下往上 换手机长条 → A5 一句说明 → 填充面板 → 字幕条 → 说明条（→「正在恢复画面…」），离底 72、间距 24；
     * 长条、填充面板和 T38 加大版水平居中，其余左对齐 96；
     * 左上播放详情简要档，详细档铺满上方；换手机角卡右上，详细档开着时排到它下方 24；角卡在时 A5 说明排在角卡下方 16。
     * 黑屏说明（第 60 节）在正中，垫在最下面，碰上别的浮层时只有它让开。
     */
    private final class OverlayViews extends ViewGroup {
        private final View[] bottom;
        private boolean detailOpen;
        /** 底部叠放 6 项（长条、A5 说明、填充面板、字幕条、说明条、正在恢复画面）的预分配数组。 */
        private final int[] stackW = new int[6], stackH = new int[6];
        private final boolean[] stackCenter = new boolean[6];
        private final int[] stackPos = new int[12];
        /** 黑屏说明要避开的浮层上下边（最多 9 个，预分配）。 */
        private final int[] avoidTop = new int[9], avoidBottom = new int[9];

        OverlayViews(Context c) {
            super(c);
            setClipChildren(false);
            setClipToPadding(false);
            // 绘制顺序与底部叠放顺序不同，黑屏提示在所有交互浮层下方。
            bottom = new View[] {prompt, phint, fill, strip, note, restoring};
            for (View v : new View[] {blackTip, statsDetail, statsBrief, fill, strip,
                    note, restoring, prompt, chip, phint}) {
                v.setVisibility(GONE);
                addView(v, new ViewGroup.LayoutParams(WRAP, WRAP));
            }
        }

        void setDetailOpen(boolean open) {
            if (open == detailOpen) return;
            detailOpen = open;
            requestLayout();
        }

        @Override protected void onMeasure(int wSpec, int hSpec) {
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
            measure(blackTip, MeasureSpec.AT_MOST, safeW, h);
        }

        private void measure(View v, int mode, int w, int hSpec) {
            if (v.getVisibility() == GONE) return;
            v.measure(MeasureSpec.makeMeasureSpec(w, mode), hSpec);
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int w = r - l;
            int h = b - t;
            boolean chipOn = chip.getVisibility() != GONE;
            bottom[1] = chipOn ? null : phint;
            for (int i = 0; i < bottom.length; i++) {
                View v = bottom[i];
                boolean on = v != null && v.getVisibility() != GONE;
                stackW[i] = on ? v.getMeasuredWidth() : -1;
                stackH[i] = on ? v.getMeasuredHeight() : 0;
                stackCenter[i] = v == prompt || v == fill || (v instanceof StripView && ((StripView) v).isLarge());
            }
            OverlayLayer.stackBottom(w, h, stackW, stackH, stackCenter, stackPos);
            for (int i = 0; i < bottom.length; i++) {
                if (stackW[i] >= 0) place(bottom[i], stackPos[2 * i], stackPos[2 * i + 1]);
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
            placeBlackTip(w, h);
            updateTransitionAvoidance();
        }

        /** 黑屏说明放在正中；和别的浮层碰上时只有它挪开，挪不开就这会儿不画。 */
        private void placeBlackTip(int w, int h) {
            if (blackTip.getVisibility() == GONE) return;
            int tw = blackTip.getMeasuredWidth();
            int th = blackTip.getMeasuredHeight();
            int x = (w - tw) / 2;
            int n = 0;
            for (int i = 0; i < getChildCount(); i++) {
                View v = getChildAt(i);
                if (v == blackTip || v.getVisibility() == GONE || v.getRight() <= x || v.getLeft() >= x + tw) continue;
                avoidTop[n] = v.getTop() - Space.OVERLAY_GAP;
                avoidBottom[n++] = v.getBottom() + Space.OVERLAY_GAP;
            }
            int y = OverlayLayer.nearestCenter(h, th, avoidTop, avoidBottom, n);
            if (y < 0) blackTip.layout(0, 0, 0, 0);
            else blackTip.layout(x, y, x + tw, y + th);
        }

        private void place(View v, int x, int y) {
            if (v.getVisibility() == GONE) return;
            v.layout(x, y, x + v.getMeasuredWidth(), y + v.getMeasuredHeight());
        }
    }

    /** 纯几何计算，坐标写入预分配数组，布局时不创建对象。 */
    static final class OverlayLayer {
        /**
         * 高 height 的一块放在离正中最近、不碰前 n 段 [top, bottom] 也不出安全区的地方；没有这样的地方返回 -1。
         * 最近的地方只会是正中，或紧挨着某一段的上面、下面。
         */
        static int nearestCenter(int stageH, int height, int[] top, int[] bottom, int n) {
            int mid = (stageH - height) / 2;
            int best = -1;
            for (int i = -1; i < 2 * n; i++) {
                int y = i < 0 ? mid : i % 2 == 0 ? top[i / 2] - height : bottom[i / 2];
                if (y < Space.SAFE_Y || y + height > stageH - Space.SAFE_Y) continue;
                if (best >= 0 && Math.abs(y - mid) >= Math.abs(best - mid)) continue;
                boolean free = true;
                for (int k = 0; k < n && free; k++) free = y >= bottom[k] || y + height <= top[k];
                if (free) best = y;
            }
            return best;
        }

        /**
         * 底部叠放（§4.4）的纯计算：按给定顺序从下往上排，离底 {@code OVERLAY_BOTTOM}、间距 {@code OVERLAY_GAP}；
         * 居中的水平居中，其他左边对齐安全区 {@code SAFE_X}。宽度为负的项不显示、不占位。
         *
         * @param pos 输出：每项的 (left, top)，按 2i、2i+1 存放；不显示的项为 0（预分配，onLayout 里不新建对象）
         */
        static void stackBottom(int stageW, int stageH, int[] widths, int[] heights, boolean[] center, int[] pos) {
            java.util.Arrays.fill(pos, 0);
            int y = stageH - Space.OVERLAY_BOTTOM;
            for (int i = 0; i < widths.length; i++) {
                if (widths[i] < 0) continue;
                pos[2 * i] = center[i] ? (stageW - widths[i]) / 2 : Space.SAFE_X;
                pos[2 * i + 1] = y - heights[i];
                y -= heights[i] + Space.OVERLAY_GAP;
            }
        }
    }

    static final class StripView extends LinearLayout {
        private final View dot;
        private final ImageView icon;
        private final TextView title, sub;
        private final LinearLayout keys, seg;
        private final TextView segLow, segQuality;
        private final LinearLayout.LayoutParams dotLp;
        private PlayerModel.StripKind kind;
        private String keysTarget;
        /** 当前是不是 T38 加大版样式；样式没变时不重设（检视 m6）。 */
        private boolean large;
        private final LinearLayout.LayoutParams iconLp;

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
            icon = TvViews.image(c, R.drawable.ic_tv_info, Space.STRIP_ICON, Colors.AMBER);
            iconLp = TvViews.lp(Space.STRIP_ICON, Space.STRIP_ICON);
            iconLp.gravity = Gravity.TOP;
            addView(icon, iconLp);
            LinearLayout col = TvViews.column(c);
            title = TvViews.text(c, Size.STRIP_TITLE, Fonts.BOLD, Colors.TEXT1, TvTokens.Spacing.STRIP_TITLE);
            col.addView(title, TvViews.lpWrap());
            sub = TvViews.body(col, null, Size.STRIP_SUB, Colors.SUB, 4);
            TvViews.tabular(sub);
            keys = TvViews.add(col, TvViews.row(c), 0, Space.HINT_KEYS_TOP);
            addView(col, TvViews.margins(Space.STRIP_GAP, 0, 0, 0));
            seg = TvViews.row(c);
            seg.setPadding(Space.SEG_PAD, Space.SEG_PAD, Space.SEG_PAD, Space.SEG_PAD);
            seg.setBackground(TvViews.round(0, Space.SEG_RADIUS, Space.SEG_STROKE, Colors.SEG_LINE));
            segLow = TvViews.add(seg, segItem(c, TvText.TV_SEG_LOW), 0, 0);
            segQuality = TvViews.add(seg, segItem(c, TvText.TV_SEG_QUALITY), Space.SEG_PAD, 0);
            addView(seg, TvViews.margins(Space.STRIP_GAP, 0, 0, 0));
        }

        private TextView segItem(Context c, String text) {
            TextView t = TvViews.text(c, Size.SEG, Fonts.BOLD, Colors.TEXT2, TvTokens.Spacing.SEG);
            t.setText(text);
            t.setPadding(Space.SEG_ITEM_PAD_H, t.getPaddingTop() + Space.SEG_ITEM_PAD_V, Space.SEG_ITEM_PAD_H,
                    t.getPaddingBottom() + Space.SEG_ITEM_PAD_V);
            return t;
        }

        /** 按键提示条放宽到 1180（检视 TV-M3），其余 1100。 */
        int maxWidth() { return keys.getVisibility() == VISIBLE ? Space.STRIP_HINT_MAX_W : Space.STRIP_MAX_W; }

        /** T38 使用加大喇叭图标、标题、内边距和琥珀描边，仍在底部叠放。 */
        private void setLarge(boolean on) {
            if (on == large) return;
            large = on;
            int iconPx = on ? Space.STRIP_ICON_LG : Space.STRIP_ICON;
            icon.setImageDrawable(TvViews.icon(getContext(), on ? R.drawable.ic_tv_audio : R.drawable.ic_tv_info,
                    iconPx, Colors.AMBER));
            iconLp.width = iconLp.height = iconPx;
            icon.setLayoutParams(iconLp);
            title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, on ? Size.STRIP_TITLE_LG : Size.STRIP_TITLE);
            TvViews.lineHeight(title, TvViews.LINE_HEIGHT);
            int padV = on ? Space.STRIP_LG_PAD_V : Space.STRIP_PAD_V;
            int padH = on ? Space.STRIP_LG_PAD_H : Space.STRIP_PAD_H;
            setPadding(padH, padV, padH, padV);
            setBackground(on ? TvViews.round(Colors.STRIP_BG, Space.STRIP_RADIUS, Space.PROMPT_RING, Colors.PROMPT_RING)
                    : TvViews.round(Colors.STRIP_BG, Space.STRIP_RADIUS, Space.RING, Colors.OVERLAY_RING));
        }

        /** 现在是不是 T38 加大版（底部叠放时水平居中）。 */
        boolean isLarge() { return large && getVisibility() != GONE; }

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
        private void styleSeg(TextView t, String mode, PlayerModel.Strip st) {
            boolean on = mode.equals(st.segOn), pending = mode.equals(st.segPending);
            int style = pending ? 2 : on ? 1 : 0;
            if (Integer.valueOf(style).equals(t.getTag())) return;
            t.setTag(style);
            t.setBackground(pending ? TvViews.round(0, Space.SEG_ITEM_RADIUS, Space.SEG_STROKE, Colors.AMBER)
                    : on ? TvViews.round(Colors.AMBER, Space.SEG_ITEM_RADIUS, 0, 0) : null);
            t.setTextColor(pending ? Colors.AMBER : on ? Colors.INK : Colors.TEXT2);
        }

        void bind(PlayerModel.Strip st, Session s) {
            if (TvViews.hideIf(this, st == null)) return;
            boolean audio = st.dot == PlayerModel.Dot.AUDIO;
            boolean info = st.dot == PlayerModel.Dot.INFO || audio;
            setLarge(audio);
            TvViews.visible(dot, !info);
            TvViews.visible(icon, info);
            if (!info) {
                int color = st.dot == PlayerModel.Dot.RED ? Colors.RED
                        : st.dot == PlayerModel.Dot.MUTE ? Colors.TEXT2 : Colors.AMBER;
                TvViews.setDot(dot, color, st.dot == PlayerModel.Dot.HOLLOW);
            }
            float textMax = Space.STRIP_MAX_W - 2 * getPaddingLeft() - iconLp.width - Space.STRIP_GAP;
            TvViews.visible(title, st.title != null);
            if (st.title != null) TvViews.setNamed(title, st.title, textMax, 0);
            alignDot(st.title != null ? title : sub);
            TvViews.visible(sub, st.sub != null);
            if (st.sub != null) {
                ((LinearLayout.LayoutParams) sub.getLayoutParams()).topMargin = st.title == null ? 0 : 4;
                String subText = TvViews.fitName(sub.getPaint(), st.sub.template, st.sub.name, textMax,
                        Space.NAME_MAX_PROMPT_SUB);
                setNumbered(sub, subText, st.subNum, Size.STRIP_SUB);
            }
            TvViews.visible(keys, st.keys);
            if (st.keys) bindKeys(TvText.hintOk(s == null ? Protocol.MODE_LOW_LATENCY : s.mode()));
            TvViews.visible(seg, st.seg);
            if (st.seg) {
                styleSeg(segLow, Protocol.MODE_LOW_LATENCY, st);
                styleSeg(segQuality, Protocol.MODE_QUALITY, st);
            }
            boolean wasShown = getVisibility() == VISIBLE && getAlpha() > 0f;
            if (wasShown && kind != null && kind != st.kind) TvViews.replayIn(this);
            else TvViews.showOverlay(this, true);
            kind = st.kind;
        }

        private void bindKeys(String target) {
            if (target.equals(keysTarget)) return;
            keysTarget = target;
            keys.removeAllViews();
            // 确认和齿轮都切模式，合成一项。
            TvViews.keyGroup(keys, Size.KEYS, Colors.BODY, Space.HINT_KEYS_GAP,
                    TvText.K_OK + TvText.K_GEAR + " " + target, TvText.K_LR + " " + TvText.TV_HINT_LR,
                    TvText.K_UP + " " + TvText.TV_HINT_UP, TvText.K_DOWN + " " + TvText.TV_HINT_DOWN,
                    TvText.K_BACK + " " + TvText.TV_HINT_BACK);
        }
    }

    private static LinearLayout panelHeading(LinearLayout panel, String title, int size, float spacing,
                                              String hint, int hintSize, int gap, int bottom) {
        Context c = panel.getContext();
        LinearLayout head = TvViews.row(c);
        TextView t = TvViews.text(c, size, Fonts.BOLD, Colors.TEXT1, spacing);
        t.setText(title);
        head.addView(t, new LinearLayout.LayoutParams(0, WRAP, 1f));
        LinearLayout keys = TvViews.add(head, TvViews.keyLine(c, hint, hintSize, Colors.TEXT2), gap, 0);
        LinearLayout.LayoutParams hp = TvViews.lp(MATCH, WRAP);
        hp.bottomMargin = bottom;
        panel.addView(head, hp);
        return keys;
    }

    static final class FillPanel extends LinearLayout {
        private final LinearLayout switchHint, options, current;
        private final LinearLayout[] opts = new LinearLayout[3];
        private final TextView[] optNames = new TextView[3];
        private final TvViews.OptionFrame[] frames = new TvViews.OptionFrame[3];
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
            switchHint = panelHeading(this, TvText.TV_FILL_HEAD, Size.PANEL_HEAD, TvTokens.Spacing.PANEL_HEAD,
                    TvText.TV_FILL_SWITCH, Size.KEYS, 0, 14);

            options = TvViews.row(c);
            options.setClipChildren(false);
            options.setClipToPadding(false);
            for (int i = 0; i < 3; i++) {
                String fit = PlayerModel.FIT_ORDER[i];
                LinearLayout o = TvViews.column(c, Gravity.CENTER_HORIZONTAL);
                o.setPadding(14, 12, 14, 10);
                TvViews.FitIllustration ill = new TvViews.FitIllustration(c);
                ill.set(fit, false);
                o.addView(ill, TvViews.margins(0, 0, 0, 10));
                TextView name = TvViews.label(o, TvText.fitName(fit), Size.FILL_OPT, Fonts.BOLD, Colors.BODY, 0, 0);
                TvViews.body(o, TvText.fitSub(fit), Size.FILL_OPT_SUB, Colors.TEXT2, 4);
                frames[i] = new TvViews.OptionFrame();
                LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, WRAP, 1f);
                if (i > 0) p.leftMargin = Space.FILL_COL_GAP;
                options.addView(o, p);
                opts[i] = o;
                optNames[i] = name;
            }
            addView(options, TvViews.lp(MATCH, WRAP));

            current = TvViews.row(c);
            current.setPadding(18, 12, 18, 12);
            currentFrame = new TvViews.OptionFrame();
            current.setBackground(currentFrame);
            currentIll = TvViews.add(current, new TvViews.FitIllustration(c, Space.FIT_ILL_SCALE_SMALL), 0, 0);
            currentName = TvViews.label(current, null, Size.FILL_OPT, Fonts.BOLD, Colors.AMBER, 20, 0);
            addView(current, TvViews.lpWrap());

            noteLine = TvViews.text(c, Size.FILL_OPT_SUB, Fonts.REGULAR, Colors.AMBER);
            noteLine.setGravity(Gravity.CENTER);
            LinearLayout.LayoutParams np = TvViews.lp(MATCH, WRAP);
            np.topMargin = 12;
            addView(noteLine, np);
        }

        void bind(boolean on, String fit, boolean pending, int videoW, int videoH) {
            if (TvViews.hideIf(this, !on || fit == null)) return;
            TvViews.setKeyLine(switchHint, TvText.TV_FILL_SWITCH + (pending ? TvText.TV_FILL_SYNC : ""),
                    Size.KEYS, Colors.TEXT2);
            boolean portrait = videoW > 0 && videoH > videoW;
            // 16:9 内容：宽高比和屏幕差 1% 以内
            boolean wide = videoW > 0 && videoH > 0 && Math.abs(videoW * 9L - videoH * 16L) * 100 <= videoW * 9L;
            TvViews.visible(options, !portrait);
            TvViews.visible(current, portrait);
            if (portrait) {
                currentIll.set(fit, true);
                TvViews.setText(currentName, TvText.fitName(fit));
                currentFrame.setDashed(pending);
            } else {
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
            }
            TvViews.optional(noteLine, portrait ? TvText.TV_FILL_PORTRAIT : wide ? TvText.TV_FILL_169 : null);
            TvViews.showOverlay(this, true);
        }
    }

    static final class StatsPanel extends LinearLayout {
        private final boolean detail;
        private final int rowSize, numSize;
        private final java.util.HashMap<String, TextView> values = new java.util.HashMap<>();

        StatsPanel(Context c) { this(c, false); }

        StatsPanel(Context c, boolean detail) {
            super(c);
            this.detail = detail;
            rowSize = detail ? Size.STATS_DEV : Size.STATS_ROW;
            numSize = detail ? Size.STATS_DEV_NUM : Size.STATS_NUM;
            setOrientation(VERTICAL);
            setPadding(Space.STATS_PAD_H, Space.STATS_PAD_TOP, Space.STATS_PAD_H, Space.STATS_PAD_BOTTOM);
            setBackground(TvViews.round(Colors.PANEL_BG86, Space.STATS_RADIUS, Space.RING, Colors.OVERLAY_RING));
            panelHeading(this, detail ? TvText.TV_STATS_DEV_TITLE : TvText.TV_STATS_TITLE,
                    Size.STATS_TITLE, TvTokens.Spacing.STATS_TITLE, detail ? TvText.TV_STATS_DEV_MORE : TvText.TV_STATS_MORE,
                    detail ? Size.STATS_DEV : Size.KEYS, 40, 18);
            if (detail) {
                LinearLayout grid = TvViews.row(c);
                grid.setGravity(Gravity.TOP);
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
                        col.addView(row(c, groups[g][k]), TvViews.margins(0, 0, 0, 4));
                    }
                    LinearLayout.LayoutParams p = TvViews.lp(
                            Space.STATS_DEV_LABEL_W + Space.STATS_LABEL_GAP + Space.STATS_DEV_VALUE_W, WRAP);
                    if (g > 0) p.leftMargin = Space.STATS_COL_GAP;
                    grid.addView(col, p);
                }
                addView(grid, TvViews.lp(MATCH, WRAP));
            } else {
                String[] keys = {TvText.TV_STATS_K_SOURCE, TvText.TV_STATS_K_MODE, TvText.TV_STATS_K_PICTURE,
                        TvText.TV_STATS_K_LATENCY, TvText.TV_STATS_K_NET, TvText.TV_STATS_K_DROP};
                for (String k : keys) addView(row(c, k), TvViews.margins(0, 0, 0, 8));
            }
        }

        /** 标签右对齐，值列宽高固定，每秒更新只重绘。 */
        private LinearLayout row(Context c, String label) {
            LinearLayout r = TvViews.row(c);
            r.setGravity(Gravity.TOP);
            TextView l = TvViews.text(c, rowSize, Fonts.REGULAR, Colors.TEXT2);
            l.setGravity(Gravity.END);
            l.setText(label);
            int lw = detail ? Space.STATS_DEV_LABEL_W
                    : (int) Math.ceil(l.getPaint().measureText("来源")) + l.getPaddingLeft() + l.getPaddingRight();
            r.addView(l, TvViews.lp(lw, WRAP));
            TextView v = TvViews.text(c, rowSize, Fonts.REGULAR, Colors.TEXT1);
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
            values.put(label, v);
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

        void bind(Session s) {
            if (detail) StatsText.detail(s, this::set);
            else StatsText.brief(s, this::set);
        }
    }

    static final class PromptBar extends FrameLayout {
        private final TextView title, sub;
        private final View countdown;
        private final LinearLayout keyCol;
        private int keyColW = -1;
        /** API 19 没有 setClipToOutline：子 View 按圆角路径裁剪（只在 4.4 上用）。 */
        private Path clip;
        private final RectF clipRect = new RectF();

        PromptBar(Context c) {
            super(c);
            setBackground(TvViews.round(Colors.PROMPT_BG, Space.PROMPT_RADIUS, Space.PROMPT_RING, Colors.PROMPT_RING));
            if (Build.VERSION.SDK_INT >= 21) setClipToOutline(true); // 倒计时线贴着圆角底边
            else clip = new Path(); // 见 dispatchDraw
            LinearLayout row = TvViews.row(c);
            row.setPadding(Space.PROMPT_PAD_H, Space.PROMPT_PAD_TOP, Space.PROMPT_PAD_H, Space.PROMPT_PAD_BOTTOM);
            TvViews.phoneBadge(row, Space.PROMPT_ICON_BOX, Space.PROMPT_ICON_RADIUS, Space.PROMPT_ICON);
            LinearLayout texts = TvViews.column(c);
            title = TvViews.heading(texts, null, Size.PROMPT_TITLE, 0);
            sub = TvViews.body(texts, null, Size.PROMPT_SUB, Colors.SUB, 10);
            TvViews.tabular(sub);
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
        }

        @Override protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (clip != null) {
                clip.reset();
                clipRect.set(0, 0, w, h);
                clip.addRoundRect(clipRect, Space.PROMPT_RADIUS, Space.PROMPT_RADIUS, Path.Direction.CW);
            }
        }

        @Override protected void dispatchDraw(Canvas canvas) {
            if (clip == null) {
                super.dispatchDraw(canvas);
                return;
            }
            // 4.4：clipPath 没有抗锯齿，倒计时线两端在圆角处会有一两个像素的锯齿（线只有几 px 高，几乎看不出）
            int save = canvas.save();
            canvas.clipPath(clip);
            super.dispatchDraw(canvas);
            canvas.restoreToCount(save);
        }

        void bind(PlayerModel.Snapshot v) {
            boolean on = v.prompt && !v.promptCompact;
            if (TvViews.hideIf(this, !on)) return;
            if (keyColW < 0) {
                keyCol.measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED);
                keyColW = keyCol.getMeasuredWidth();
            }
            float titleMax = Space.PROMPT_W - 2 * Space.PROMPT_PAD_H - Space.PROMPT_ICON_BOX
                    - 2 * Space.PROMPT_GAP - keyColW;
            TvViews.setText(title, TvViews.fitName(title.getPaint(), TvText.TV_PROMPT_TITLE, v.promptName, titleMax, 0));
            String subText = v.promptNew ? TvText.format(TvText.TV_PROMPT_SUB_NEW, v.promptElapsed)
                    : v.currentName == null || v.currentName.isEmpty()
                    ? TvText.format(TvText.TV_PROMPT_SUB_NONAME, v.promptElapsed)
                    : TvViews.fitName(sub.getPaint(), TvText.format(TvText.TV_PROMPT_SUB, "{phone}", v.promptElapsed),
                    v.currentName, titleMax, Space.NAME_MAX_PROMPT_SUB);
            setNumbered(sub, subText, v.promptElapsed, Size.PROMPT_SUB);
            // 8 秒倒计时线，每秒收一格（从两端往中间收）
            countdown.setScaleX(v.promptCountdown / (float) PlayerModel.PROMPT_COUNTDOWN_STEPS);
            TvViews.showOverlay(this, true);
        }
    }

    static final class PromptChip extends LinearLayout {
        private final TextView title;
        private final LinearLayout keys;
        private final TextPaint keyPaint;

        PromptChip(Context c) {
            super(c);
            setOrientation(VERTICAL);
            setPadding(Space.CHIP_PAD_H, Space.CHIP_PAD_V, Space.CHIP_PAD_H, Space.CHIP_PAD_V);
            setBackground(TvViews.round(Colors.CHIP_BG, Space.CHIP_RADIUS, Space.PROMPT_RING, Colors.PROMPT_RING));
            title = TvViews.text(c, Size.CHIP_TITLE, Fonts.BOLD, Colors.TEXT1);
            TvViews.tabular(title);
            addView(title, TvViews.lpWrap());
            keys = TvViews.row(c);
            addView(keys, TvViews.margins(0, 12, 0, 0));
            keyPaint = TvViews.text(c, Size.KEYS, Fonts.REGULAR, Colors.BODY).getPaint();
        }

        void bind(PlayerModel.Snapshot v, boolean barOnScreen) {
            boolean on = v.prompt && v.promptCompact;
            if (on && barOnScreen && getVisibility() != VISIBLE) return; // 长条还在淡出：先退后进（§2.6）
            if (TvViews.hideIf(this, !on)) return;
            float max = Space.CHIP_MAX_W - 2 * Space.CHIP_PAD_H;
            String t = TvViews.fitName(title.getPaint(), TvText.format(TvText.TV_CHIP_TITLE, v.promptElapsed),
                    v.promptName, max, 0);
            setNumbered(title, t, v.promptElapsed, Size.CHIP_TITLE);
            String ok = TvText.K_OK + " " + TvViews.fitName(keyPaint, TvText.TV_CHIP_OK, v.promptName, 0,
                    Space.NAME_MAX_CHIP_OK);
            if (!ok.equals(keys.getTag())) {
                keys.setTag(ok);
                keys.removeAllViews();
                TvViews.keyGroup(keys, Size.KEYS, Colors.BODY, 26, ok, TvText.K_BACK + " " + TvText.TV_CHIP_BACK);
            }
            TvViews.showOverlay(this, true);
        }
    }
}
