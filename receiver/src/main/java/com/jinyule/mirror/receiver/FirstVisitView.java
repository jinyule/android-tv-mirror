package com.jinyule.mirror.receiver;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import static com.jinyule.mirror.receiver.TvTokens.Colors;
import static com.jinyule.mirror.receiver.TvTokens.Fonts;
import static com.jinyule.mirror.receiver.TvTokens.Size;
import static com.jinyule.mirror.receiver.TvTokens.Space;
import static com.jinyule.mirror.receiver.TvViews.WRAP;

/**
 * 第一次来访确认页的界面：左边问话、按键和剩余时间，右边发现码。按 1920 × 1080 px 排。只管画，状态由
 * {@link FirstVisitActivity} 交进来。
 */
final class FirstVisitView {
    private static final int TITLE = 76, SUB = 36, KEYS = 40;
    private static final int ICON_BOX = 128, ICON = 76;
    /** 左边一栏最宽：右边留给发现码（和等待页用同一块码，那边改大小这里跟着让），中间至少空 60。 */
    static final int TEXT_MAX_W = TvTokens.STAGE_W - 2 * Space.SAFE_X - Space.QR_TILE_MAX - 60;

    final FrameLayout content;
    private final TextView name, ask, sub, left;
    /** 「确认 允许」还不能按时的不透明度。 */
    static final float UNARMED_ALPHA = 0.3f;
    private final LinearLayout keys;
    private final View ok;
    /** 按键行下面的一行提示：按早了，或按了这一页用不到的键。 */
    private final TextView hint;
    private boolean earlyShown;
    private final LinearLayout qrBox;
    private final DiscoveryQrView qrView;

    FirstVisitView(Context c) {
        content = new FrameLayout(c);
        content.setBackground(new WaitingView.Backdrop());

        LinearLayout col = TvViews.column(c);
        TvViews.phoneBadge(col, ICON_BOX, 32, ICON);

        // 名字单独一行：长名字也放得下
        name = TvViews.heading(col, null, TITLE, 40);
        name.setMaxWidth(TEXT_MAX_W);
        ask = TvViews.heading(col, TvText.TV_FIRST_ASK2, TITLE, 4);
        sub = TvViews.body(col, null, SUB, Colors.BODY, 28);

        keys = TvViews.add(col, TvViews.row(c), 0, 56);
        ok = TvViews.keyGroup(keys, KEYS, Colors.TEXT1, 72, TvText.TV_FIRST_OK, TvText.TV_FIRST_BACK);
        setArmed(false);
        hint = TvViews.label(col, TvText.TV_FIRST_EARLY, KEYS, Fonts.BOLD, Colors.AMBER, 0, 20);
        hint.setVisibility(View.INVISIBLE); // 始终占位
        left = TvViews.body(col, null, Size.LEAD, Colors.TEXT2, 20);
        TvViews.tabular(left);
        content.addView(col, TvViews.at(WRAP, WRAP, Gravity.CENTER_VERTICAL | Gravity.START, Space.SAFE_X, 0, 0, 0));

        qrBox = TvViews.column(c, Gravity.CENTER_HORIZONTAL);
        qrView = TvViews.add(qrBox, new DiscoveryQrView(c), 0, 0);
        TvViews.body(qrBox, TvText.TV_FIRST_QR, Size.LEAD, Colors.TEXT1, 28);
        TvViews.body(qrBox, TvText.TV_FIRST_QR_SUB, Size.LABEL, Colors.TEXT2, 8);
        qrBox.setVisibility(View.GONE);
        content.addView(qrBox, TvViews.rightCenter());
    }

    /** 正在问。 */
    void ask(String phone, long leftMs) {
        showName(TvText.TV_FIRST_ASK1, phone);
        ask.setVisibility(View.VISIBLE);
        TvViews.setText(sub, TvText.TV_FIRST_SUB);
        keys.setVisibility(View.VISIBLE);
        left.setVisibility(View.VISIBLE);
        TvViews.setText(left, TvText.format(TvText.TV_FIRST_LEFT, TvText.qrRemaining(leftMs)));
    }

    /** 「确认」现在算不算：不算时置灰。 */
    void setArmed(boolean armed) {
        ok.setAlpha(armed ? 1f : UNARMED_ALPHA);
    }

    /** 没到时间就按了「确认」：按键行下面说一句。 */
    void setEarly(boolean shown) {
        if (shown) showHint(TvText.TV_FIRST_EARLY);
        else if (earlyShown) clearHint();
        earlyShown = shown;
    }

    /** 按了方向、菜单这类用不到的键：说清该按哪个。按早了的那句还在时不换掉它。 */
    void setWrongKey() {
        if (!earlyShown) showHint(TvText.TV_FIRST_KEYS);
    }

    void clearHint() {
        earlyShown = false;
        hint.setVisibility(View.INVISIBLE);
    }

    private void showHint(String text) {
        TvViews.setText(hint, text);
        hint.setVisibility(View.VISIBLE);
    }

    boolean armedShown() { return ok.getAlpha() == 1f; }

    /** 按了确认，等它连上来。 */
    void allowed(String phone) {
        showName(TvText.TV_FIRST_ALLOWED, phone);
        ask.setVisibility(View.GONE);
        TvViews.setText(sub, TvText.TV_FIRST_ALLOWED_SUB);
        keys.setVisibility(View.INVISIBLE);
        clearHint();
        left.setVisibility(View.INVISIBLE);
        qrBox.setVisibility(View.INVISIBLE);
    }

    private void showName(String template, String phone) {
        if (phone == null || phone.isEmpty()) phone = TvText.TV_FIRST_NONAME;
        TvViews.setText(name, TvViews.fitName(name.getPaint(), template, phone, TEXT_MAX_W, 0));
    }

    void setQr(String text) {
        qrView.setContent(text);
        if (qrBox.getVisibility() != View.INVISIBLE) TvViews.visible(qrBox, text != null);
    }

    String qrContent() { return qrBox.getVisibility() == View.VISIBLE ? qrView.content() : null; }
}
