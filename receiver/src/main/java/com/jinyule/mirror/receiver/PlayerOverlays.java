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

/**
 * 播放页上画的全部东西（IMPL-SPEC §3.2、§4.3、§4.4）：首帧前过渡页、结束卡（整页，盖住视频层），
 * 以及画在视频上的浮层（字幕条、说明条、填充面板、播放详情两档、换手机长条 / 角卡 / 一句说明）。
 * 只按 {@link PlayerModel.Snapshot} 画，不含行为；所有尺寸按 1920 × 1080 px（放在 {@link TvViews.Stage} 里）。
 */
final class PlayerOverlays {
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final long STATS_REFRESH_MS = 1000;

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
    private final LinearLayout blackTip;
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
        // 第 60 节：黑画面中间的一段字。只有字、没有底：万一画面已经回来了，挡得最少
        blackTip = TvViews.column(c);
        blackTip.setGravity(Gravity.CENTER_HORIZONTAL);
        blackTip.setVisibility(View.GONE);
        TextView blackTitle = TvViews.text(c, Size.BLACK_TITLE, Fonts.BOLD, Colors.TEXT1);
        blackTitle.setText(TvText.TV_BLACK_TITLE);
        blackTip.addView(blackTitle, TvViews.lpWrap());
        TextView blackSub = TvViews.text(c, Size.CENTER_SUB, Fonts.REGULAR, Colors.BODY);
        blackSub.setText(TvText.TV_BLACK_SUB);
        blackTip.addView(blackSub, TvViews.margins(0, 16, 0, 0));
        layer.setBlackTip(blackTip);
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
        for (View x : new View[] {strip, note, restoring, fill, prompt, chip, phint, blackTip}) TvViews.hideNow(x);
        statsSession = null;
    }

    private void hideAllNow() {
        for (View x : new View[] {strip, note, restoring, fill, prompt, chip, phint, statsBrief, statsDetail, blackTip}) {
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
        if (level == PlayerModel.StatsLevel.BRIEF) statsBrief.bind(s);
        else statsDetail.bind(s);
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
     * 在「详细统计底边 + 间距」与「底部按键说明顶边 − 间距」之间重新垂直居中；本来就不遮挡则返回 0。
     * <p>两者之间放不下时（REVIEW-unreviewed-1 n4），优先不压底部按键说明：内容块底边贴「按键说明顶边 − 间距」，
     * 上沿和详细统计重叠。取舍：「按 返回 取消这次投屏」是过渡页上唯一的操作说明，和内容块同在一层，压上去两行字都看不清；
     * 详细统计是用户自己按上键打开的浮层，画在过渡页上面，盖住的只是眉题 / 大字的上沿，再按上键就能关掉。
     * 偏移不小于 0（只往下移）；内容块高到居中时就压着底栏的情况不处理。按现在的尺寸（1080 高舞台）放得下，走不到这一支。
     */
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
     * 长条、填充面板和 T38 加大版水平居中，其余左对齐 96；
     * 左上播放详情简要档，详细档铺满上方；换手机角卡右上，详细档开着时排到它下方 24；角卡在时 A5 说明排在角卡下方 16。
     * 黑屏说明（第 60 节）在正中，垫在最下面，碰上别的浮层时只有它让开。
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
        private View blackTip;
        private boolean detailOpen;
        private Runnable onLayoutDone;
        /** 底部叠放 6 项（长条、A5 说明、填充面板、字幕条、说明条、正在恢复画面）的预分配数组。 */
        private final int[] stackW = new int[6];
        private final int[] stackH = new int[6];
        private final boolean[] stackCenter = new boolean[6];
        private final int[] stackPos = new int[12];
        /** 黑屏说明要避开的浮层上下边（最多 9 个，预分配）。 */
        private final int[] avoidTop = new int[9];
        private final int[] avoidBottom = new int[9];

        OverlayLayer(Context c) {
            super(c);
            setClipChildren(false);
            setClipToPadding(false);
        }

        /** 第 60 节的说明，在 {@link #set} 之前调用：垫在别的浮层下面。 */
        void setBlackTip(View v) {
            blackTip = v;
            addView(v, new ViewGroup.LayoutParams(WRAP, WRAP));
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
            measure(blackTip, MeasureSpec.AT_MOST, safeW, h);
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
            View[] bottom = {prompt, chipOn ? null : phint, fill, strip, note, restoring};
            int n = bottom.length;
            int[] ws = stackW;
            int[] hs = stackH;
            boolean[] center = stackCenter;
            for (int i = 0; i < n; i++) {
                View v = bottom[i];
                boolean on = v != null && v.getVisibility() != GONE;
                ws[i] = on ? v.getMeasuredWidth() : -1;
                hs[i] = on ? v.getMeasuredHeight() : 0;
                // 换手机长条、填充面板居中；T38 加大版也居中（用户决定，dev-verify-5-user A3 复看）
                center[i] = v == prompt || v == fill || (v instanceof StripView && ((StripView) v).isLarge());
            }
            int[] pos = stackPos;
            stackBottom(w, h, ws, hs, center, pos);
            for (int i = 0; i < n; i++) {
                if (ws[i] < 0) continue;
                bottom[i].layout(pos[2 * i], pos[2 * i + 1], pos[2 * i] + ws[i], pos[2 * i + 1] + hs[i]);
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
            if (onLayoutDone != null) onLayoutDone.run();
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
            int y = nearestCenter(h, th, avoidTop, avoidBottom, n);
            if (y < 0) blackTip.layout(0, 0, 0, 0);
            else blackTip.layout(x, y, x + tw, y + th);
        }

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
            icon = new ImageView(c);
            icon.setImageDrawable(TvViews.icon(c, R.drawable.ic_tv_info, Space.STRIP_ICON, Colors.AMBER));
            iconLp = TvViews.lp(Space.STRIP_ICON, Space.STRIP_ICON);
            iconLp.gravity = Gravity.TOP;
            addView(icon, iconLp);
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

        /**
         * T38「已接上手机的声音」加大版（dev-verify-5-user A3）：48 px 琥珀喇叭图标、40 px 标题、内边距 26 / 36、
         * 2 px 琥珀描边（PROMPT_RING）；其他提示回到普通字幕条。位置：底部叠放里水平居中（用户在电视前看过后决定，
         * dev-verify-5-user A3 复看），离底和叠放顺序同普通字幕条，不挡画面中央。
         */
        private void setLarge(boolean on) {
            if (on == large) return;
            large = on;
            int iconPx = on ? Space.STRIP_ICON_LG : Space.STRIP_ICON;
            icon.setImageDrawable(TvViews.icon(getContext(), on ? R.drawable.ic_tv_audio : R.drawable.ic_tv_info,
                    iconPx, Colors.AMBER));
            iconLp.width = iconPx;
            iconLp.height = iconPx;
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
        boolean isLarge() {
            return large && getVisibility() != GONE;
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
            boolean audio = st.dot == PlayerModel.Dot.AUDIO;
            boolean info = st.dot == PlayerModel.Dot.INFO || audio;
            setLarge(audio);
            dot.setVisibility(info ? GONE : VISIBLE);
            icon.setVisibility(info ? VISIBLE : GONE);
            if (!info) {
                int color = st.dot == PlayerModel.Dot.RED ? Colors.RED
                        : st.dot == PlayerModel.Dot.MUTE ? Colors.TEXT2 : Colors.AMBER;
                TvViews.setDot(dot, color, st.dot == PlayerModel.Dot.HOLLOW);
            }
            float textMax = Space.STRIP_MAX_W - 2 * getPaddingLeft() - iconLp.width - Space.STRIP_GAP;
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
                    LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(
                            Space.STATS_DEV_LABEL_W + Space.STATS_LABEL_GAP + Space.STATS_DEV_VALUE_W, WRAP);
                    if (g > 0) p.leftMargin = Space.STATS_COL_GAP;
                    grid.addView(col, p);
                }
                addView(grid, new LinearLayout.LayoutParams(MATCH, WRAP));
            } else {
                String[] keys = {TvText.TV_STATS_K_SOURCE, TvText.TV_STATS_K_MODE, TvText.TV_STATS_K_PICTURE,
                        TvText.TV_STATS_K_LATENCY, TvText.TV_STATS_K_NET, TvText.TV_STATS_K_DROP};
                for (String k : keys) addView(row(c, k), TvViews.margins(0, 0, 0, 8));
            }
            setVisibility(GONE);
        }

        /**
         * 一行键值：标签右对齐 TEXT2，值 TEXT1（数字窄体），值单行省略。值列固定宽（检视 TV-m4），
         * 每秒 setText 只重绘不重排。
         */
        private LinearLayout row(Context c, String label) {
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

    // ================= 换手机长条（§3.2.5，A5 / A6） =================

    final class PromptBar extends FrameLayout {
        private final TextView title;
        private final TextView sub;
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

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            if (clip != null) {
                clip.reset();
                clipRect.set(0, 0, w, h);
                clip.addRoundRect(clipRect, Space.PROMPT_RADIUS, Space.PROMPT_RADIUS, Path.Direction.CW);
            }
        }

        @Override
        protected void dispatchDraw(Canvas canvas) {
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
            String subText = v.promptNew ? TvText.format(TvText.TV_PROMPT_SUB_NEW, v.promptElapsed)
                    : v.currentName == null || v.currentName.isEmpty()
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
