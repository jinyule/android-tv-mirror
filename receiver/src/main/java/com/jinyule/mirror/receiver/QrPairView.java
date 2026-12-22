package com.jinyule.mirror.receiver;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.jinyule.mirror.receiver.TvTokens.Colors;
import com.jinyule.mirror.receiver.TvTokens.Fonts;
import com.jinyule.mirror.receiver.TvTokens.Size;
import com.jinyule.mirror.receiver.TvTokens.Space;

/**
 * 二维码配对页的界面（DESIGN-qr-pairing §4.2，1920 × 1080 舞台）：
 * <ul>
 *   <li>T52 不在投屏版（没在投屏，或要配对的就是正在投屏的这台手机，第 33 轮）：整页不透明底（下面的页面看不见），左文右码；</li>
 *   <li>T53 投屏版（别的手机在投屏）：不压暗画面，右侧一张卡（上码下三行）；</li>
 *   <li>T54 已配好 / T55 收起提示：不在投屏版换掉左栏（码同一帧消失），投屏版用左下字幕条位。</li>
 * </ul>
 * 只用 API 19 就有的东西（TvViews.text 已经按版本处理字距和 tnum）。界面和 Activity 分开，Robolectric 可以直接画。
 */
final class QrPairView {
    final FrameLayout content;

    // T52 / T54 / T55（不在投屏）
    private final FrameLayout idle;
    private final LinearLayout idleLeft;
    private final View idleDot;
    private final TextView idleEyebrow;
    private final TextView idleTitle;
    private final TextView idleStep1;
    private final TextView idleStep2;
    private final TextView idleFrom;
    private final TextView idleNote;
    private final QrMatrixView idleQr;
    private final LinearLayout idleKeys;

    // T53 / 投屏中的 T54 / T55
    private final FrameLayout cast;
    private final LinearLayout castCard;
    private final QrMatrixView castQr;
    private final TextView castTitle;
    private final TextView castSub;
    private final LinearLayout castKeys;
    private final LinearLayout castStrip;
    private final View castStripDot;
    private final TextView castStripTitle;
    private final TextView castStripSub;

    QrPairView(Context c) {
        content = new FrameLayout(c);

        // ---------- 不在投屏 ----------
        idle = new FrameLayout(c);
        idle.setBackgroundColor(Colors.QR_SCRIM);
        content.addView(idle, match());

        int leftW = QrPairLayout.idleLeftColumn(Space.QR_CARD);
        LinearLayout left = TvViews.column(c);
        idleLeft = left;
        idle.addView(left, TvViews.at(leftW, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START,
                Space.SAFE_X, Space.QR_TOP, 0, 0));
        LinearLayout eb = TvViews.row(c);
        eb.setGravity(Gravity.CENTER_VERTICAL);
        idleDot = TvViews.dot(c, Colors.AMBER, false);
        eb.addView(idleDot, TvViews.lp(Space.DOT, Space.DOT));
        idleEyebrow = TvViews.text(c, Size.EYEBROW, Fonts.BOLD, Colors.AMBER, TvTokens.Spacing.EYEBROW);
        eb.addView(idleEyebrow, TvViews.margins(Space.STRIP_GAP / 2 + 6, 0, 0, 0));
        left.addView(eb, TvViews.lpWrap());
        idleTitle = TvViews.text(c, Size.QR_TITLE, Fonts.BOLD, Colors.TEXT1);
        left.addView(idleTitle, TvViews.margins(0, 20, 0, 0));
        idleStep1 = TvViews.text(c, Size.QR_STEP, Fonts.REGULAR, Colors.TEXT2);
        // 第 30 轮码放大后左栏只有约 780 px，步骤 ① 放不下一行：在逗号后折成两行，第二行和 ① 后面的字对齐
        idleStep1.setSingleLine(false);
        idleStep1.setMaxLines(2);
        idleStep1.setLineSpacing(idleStep1.getPaddingTop() * 2, 1f);
        left.addView(idleStep1, TvViews.margins(0, 40, 0, 0));
        idleStep2 = TvViews.text(c, Size.QR_STEP, Fonts.REGULAR, Colors.TEXT2);
        left.addView(idleStep2, TvViews.margins(0, Space.QR_STEP_GAP, 0, 0));
        idleFrom = TvViews.text(c, Size.QR_FROM, Fonts.REGULAR, Colors.TEXT2);
        TvViews.tabular(idleFrom);
        left.addView(idleFrom, TvViews.margins(0, 48, 0, 0));
        idleNote = TvViews.text(c, Size.QR_NOTE, Fonts.REGULAR, Colors.TEXT2);
        left.addView(idleNote, TvViews.margins(0, 12, 0, 0));

        idleQr = new QrMatrixView(c);
        idle.addView(idleQr, TvViews.at(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END | Gravity.CENTER_VERTICAL, 0, 0, Space.SAFE_X, 0));
        idleKeys = TvViews.keyLine(c, TvText.TV_QR_KEYS, Size.QR_KEYS, Colors.TEXT2);
        idleKeys.setGravity(Gravity.CENTER_VERTICAL);
        idle.addView(idleKeys, TvViews.at(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.START, Space.SAFE_X, 0, 0, Space.OVERLAY_BOTTOM));

        // ---------- 投屏中 ----------
        cast = new FrameLayout(c);
        content.addView(cast, match());
        castCard = TvViews.column(c);
        castCard.setBackground(TvViews.round(Colors.PANEL_BG86, Space.QR_CAST_PANEL_RADIUS, 0, 0));
        int pad = Space.QR_CAST_PANEL_PAD;
        castCard.setPadding(pad, pad, pad, pad);
        cast.addView(castCard, TvViews.at(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END | Gravity.CENTER_VERTICAL, 0, 0, Space.SAFE_X, 0));
        castQr = new QrMatrixView(c);
        castCard.addView(castQr, TvViews.lpWrap());
        int cardW = Space.QR_CAST_CARD;
        castTitle = TvViews.text(c, Size.QR_CARD_TITLE, Fonts.BOLD, Colors.TEXT1);
        castCard.addView(castTitle, lpW(cardW, 20));
        castSub = TvViews.text(c, Size.QR_CARD_SUB, Fonts.REGULAR, Colors.TEXT2);
        TvViews.tabular(castSub);
        castCard.addView(castSub, lpW(cardW, 6));
        castKeys = TvViews.keyLine(c, TvText.TV_QR_CARD_KEYS, Size.QR_CARD_KEYS, Colors.TEXT2);
        castKeys.setGravity(Gravity.CENTER_VERTICAL);
        castCard.addView(castKeys, TvViews.margins(0, 12, 0, 0));

        castStrip = TvViews.row(c);
        castStrip.setGravity(Gravity.CENTER_VERTICAL);
        castStrip.setBackground(TvViews.round(Colors.STRIP_BG, Space.STRIP_RADIUS, 0, 0));
        castStrip.setPadding(Space.STRIP_PAD_H, Space.STRIP_PAD_V, Space.STRIP_PAD_H, Space.STRIP_PAD_V);
        castStripDot = TvViews.dot(c, Colors.AMBER, false);
        castStrip.addView(castStripDot, TvViews.lp(Space.DOT, Space.DOT));
        LinearLayout stripText = TvViews.column(c);
        castStripTitle = TvViews.text(c, Size.STRIP_TITLE, Fonts.BOLD, Colors.TEXT1, TvTokens.Spacing.STRIP_TITLE);
        stripText.addView(castStripTitle, TvViews.lpWrap());
        castStripSub = TvViews.text(c, Size.STRIP_SUB, Fonts.REGULAR, Colors.TEXT2);
        stripText.addView(castStripSub, TvViews.margins(0, 4, 0, 0));
        castStrip.addView(stripText, TvViews.margins(Space.STRIP_GAP, 0, 0, 0));
        cast.addView(castStrip, TvViews.at(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.START, Space.SAFE_X, 0, 0, Space.OVERLAY_BOTTOM));

        idle.setVisibility(View.GONE);
        cast.setVisibility(View.GONE);
    }

    private static FrameLayout.LayoutParams match() {
        return new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    private static LinearLayout.LayoutParams lpW(int w, int top) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT);
        p.topMargin = top;
        return p;
    }

    /** 不在投屏版（T52 / T54 / T55）在显示：Activity 据此把整个舞台的底也设成不透明（第 33 轮，m1）。 */
    boolean isIdleLayout() {
        return idle.getVisibility() == View.VISIBLE;
    }

    /** 按页面快照刷新；nowMs 用来算「还剩 m:ss」（每秒调一次）。 */
    void bind(QrPairHub.View v, long nowMs) {
        if (v == null || v.phase == QrPairHub.View.Phase.NONE) {
            idle.setVisibility(View.GONE);
            cast.setVisibility(View.GONE);
            idleQr.clear();
            castQr.clear();
            return;
        }
        if (v.casting) {
            idle.setVisibility(View.GONE);
            idleQr.clear();
            cast.setVisibility(View.VISIBLE);
            bindCast(v, nowMs);
        } else {
            cast.setVisibility(View.GONE);
            castQr.clear();
            idle.setVisibility(View.VISIBLE);
            bindIdle(v, nowMs);
        }
    }

    private void bindIdle(QrPairHub.View v, long nowMs) {
        boolean qr = v.phase == QrPairHub.View.Phase.QR;
        boolean done = v.phase == QrPairHub.View.Phase.PAIRED;
        int accent = qr || done ? Colors.AMBER : Colors.TEXT2;
        TvViews.setDot(idleDot, accent, false);
        idleEyebrow.setTextColor(accent);
        idleQr.setVisibility(qr ? View.VISIBLE : View.GONE);
        idleKeys.setVisibility(qr ? View.VISIBLE : View.GONE);
        idleStep2.setVisibility(qr ? View.VISIBLE : View.GONE);
        idleFrom.setVisibility(qr ? View.VISIBLE : View.GONE);
        idleNote.setVisibility(qr ? View.VISIBLE : View.GONE);
        if (qr) {
            idleQr.setMatrix(v.matrix, false);
            int leftW = QrPairLayout.idleLeftColumn(idleQr.side());
            setLeftWidth(leftW);
            TvViews.setText(idleEyebrow, TvText.TV_QR_EB);
            TvViews.setText(idleTitle, TvText.TV_QR_TITLE);
            TvViews.setText(idleStep1, stepLines(TvText.TV_QR_STEP1, idleStep1.getPaint()));
            TvViews.setText(idleStep2, TvText.TV_QR_STEP2);
            TvViews.setText(idleFrom, fromLine(idleFrom, v, nowMs, false, leftW));
            TvViews.setText(idleNote, TvText.TV_QR_NOTE);
            return;
        }
        idleQr.clear();
        // T54 / T55 没有码：左栏用满整页宽（「二维码过期了」的副文约 850 px）
        setLeftWidth(TvTokens.STAGE_W - 2 * Space.SAFE_X);
        TvViews.setText(idleEyebrow, TvText.TV_QR_DONE_EB);
        TvViews.setText(idleTitle, titleOf(v.phase));
        TvViews.setText(idleStep1, subOf(v.phase, false));
    }

    private void bindCast(QrPairHub.View v, long nowMs) {
        boolean qr = v.phase == QrPairHub.View.Phase.QR;
        castCard.setVisibility(qr ? View.VISIBLE : View.GONE);
        castStrip.setVisibility(qr ? View.GONE : View.VISIBLE);
        if (qr) {
            castQr.setMatrix(v.matrix, true);
            int w = castQr.side();
            castTitle.getLayoutParams().width = w;
            castSub.getLayoutParams().width = w;
            TvViews.setText(castTitle, TvText.TV_QR_CARD_TITLE);
            TvViews.setText(castSub, fromLine(castSub, v, nowMs, true, w));
            return;
        }
        castQr.clear();
        TvViews.setDot(castStripDot, v.phase == QrPairHub.View.Phase.PAIRED ? Colors.AMBER : Colors.TEXT2, false);
        TvViews.setText(castStripTitle, titleOf(v.phase));
        TvViews.setText(castStripSub, subOf(v.phase, true));
    }

    private void setLeftWidth(int w) {
        ViewGroup.LayoutParams p = idleLeft.getLayoutParams();
        if (p.width == w) return;
        p.width = w;
        idleLeft.setLayoutParams(p);
    }

    /**
     * 步骤 ①（第 30 轮）：在第一个「，」后面折行，第二行左边缩进到 ① 和空格之后（悬挂缩进），不在「」中间断开。
     * 没有逗号时原样返回。
     */
    static CharSequence stepLines(String s, android.graphics.Paint p) {
        int comma = s.indexOf('，');
        if (comma < 0 || comma == s.length() - 1) return s;
        int space = s.indexOf(' ');
        int indent = space < 0 || space > comma ? 0 : Math.round(p.measureText(s, 0, space + 1));
        android.text.SpannableStringBuilder b = new android.text.SpannableStringBuilder(s.substring(0, comma + 1));
        b.append('\n');
        int start = b.length();
        b.append(s.substring(comma + 1));
        b.setSpan(new android.text.style.LeadingMarginSpan.Standard(indent), start, b.length(),
                android.text.Spanned.SPAN_INCLUSIVE_EXCLUSIVE);
        return b;
    }

    /** 「来自「名字」 · 还剩 m:ss」：名字是唯一能截断的部分（§4.5），最宽 420 px、整句不超过 maxW。 */
    static String fromLine(TextView t, QrPairHub.View v, long nowMs, boolean card, int maxW) {
        long left = v.deadlineMs - nowMs;
        if (v.name.isEmpty()) return TvText.qrFrom(null, left, card);
        String template = TvText.format(card ? TvText.TV_QR_CARD_SUB : TvText.TV_QR_FROM, TvText.qrRemaining(left));
        return TvViews.fitName(t.getPaint(), template, v.name, maxW, Space.QR_NAME_MAX);
    }

    static String titleOf(QrPairHub.View.Phase p) {
        if (p == QrPairHub.View.Phase.PAIRED) return TvText.TV_QR_DONE_TITLE;
        if (p == QrPairHub.View.Phase.FAILED) return TvText.TV_QR_FAIL_TITLE;
        return TvText.TV_QR_GONE_TITLE;
    }

    static String subOf(QrPairHub.View.Phase p, boolean casting) {
        if (p == QrPairHub.View.Phase.PAIRED) return casting ? TvText.TV_QR_DONE_SUB_SHORT : TvText.TV_QR_DONE_SUB;
        if (p == QrPairHub.View.Phase.FAILED) return TvText.TV_QR_FAIL_SUB;
        return TvText.TV_QR_GONE_SUB;
    }

    /** 单测用：当前显示的二维码卡（投屏中 / 不在投屏）。 */
    QrMatrixView visibleQr() {
        if (cast.getVisibility() == View.VISIBLE) return castCard.getVisibility() == View.VISIBLE ? castQr : null;
        if (idle.getVisibility() == View.VISIBLE) return idleQr.getVisibility() == View.VISIBLE ? idleQr : null;
        return null;
    }

    /** 单测用：T52 左栏的宽、步骤 ① 的文字。 */
    int idleLeftWidth() {
        return idleLeft.getLayoutParams().width;
    }

    TextView idleStep1() {
        return idleStep1;
    }

    /** 单测用：T52 左栏的每一行字（眉题、大字、两步、来自、说明）。 */
    TextView[] idleTexts() {
        return new TextView[] {idleEyebrow, idleTitle, idleStep1, idleStep2, idleFrom, idleNote};
    }

    /** 单测用：T53 卡片（含下面三行字）。 */
    View castCard() {
        return castCard;
    }

    boolean isCastLayout() {
        return cast.getVisibility() == View.VISIBLE;
    }

    String fromText() {
        return (isCastLayout() ? castSub : idleFrom).getText().toString();
    }
}
