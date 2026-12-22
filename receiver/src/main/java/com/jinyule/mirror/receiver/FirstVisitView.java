package com.jinyule.mirror.receiver;

import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import static com.jinyule.mirror.receiver.TvTokens.Colors;
import static com.jinyule.mirror.receiver.TvTokens.Fonts;
import static com.jinyule.mirror.receiver.TvTokens.Size;
import static com.jinyule.mirror.receiver.TvTokens.Space;

/**
 * 第一次来访确认页的界面：左边问话、按键和剩余时间，右边发现码。按 1920 × 1080 px 排。只管画，状态由
 * {@link FirstVisitActivity} 交进来。
 */
final class FirstVisitView {
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;
    private static final int TITLE = 76;
    private static final int SUB = 36;
    private static final int KEYS = 40;
    private static final int ICON_BOX = 128;
    private static final int ICON = 76;
    /** 左边一栏最宽：右边留给发现码（和等待页用同一块码，那边改大小这里跟着让），中间至少空 60。 */
    static final int TEXT_MAX_W = TvTokens.STAGE_W - 2 * Space.SAFE_X - Space.QR_TILE_MAX - 60;

    final FrameLayout content;
    private final TextView name;
    private final TextView ask;
    private final TextView sub;
    /** 「确认 允许」还不能按时的不透明度。 */
    static final float UNARMED_ALPHA = 0.3f;
    private final LinearLayout keys;
    private final View ok;
    /** 按键行下面的一行提示：按早了，或按了这一页用不到的键。 */
    private final TextView hint;
    private boolean earlyShown;
    private final TextView left;
    private final LinearLayout qrBox;
    private final DiscoveryQrView qrView;

    FirstVisitView(Context c) {
        content = new FrameLayout(c);
        content.setBackground(new WaitingView.Backdrop());

        LinearLayout col = TvViews.column(c);
        FrameLayout iconBox = new FrameLayout(c);
        iconBox.setBackground(TvViews.round(Colors.PROMPT_ICON_BG, 32, 0, 0));
        ImageView icon = new ImageView(c);
        icon.setImageDrawable(TvViews.icon(c, R.drawable.ic_tv_phone, ICON, Colors.AMBER));
        iconBox.addView(icon, new FrameLayout.LayoutParams(ICON, ICON, Gravity.CENTER));
        col.addView(iconBox, TvViews.lp(ICON_BOX, ICON_BOX));

        // 名字单独一行：长名字也放得下
        name = TvViews.text(c, TITLE, Fonts.BOLD, Colors.TEXT1);
        name.setMaxWidth(TEXT_MAX_W);
        col.addView(name, TvViews.margins(0, 40, 0, 0));
        ask = TvViews.text(c, TITLE, Fonts.BOLD, Colors.TEXT1);
        ask.setText(TvText.TV_FIRST_ASK2);
        col.addView(ask, TvViews.margins(0, 4, 0, 0));
        sub = TvViews.text(c, SUB, Fonts.REGULAR, Colors.BODY);
        col.addView(sub, TvViews.margins(0, 28, 0, 0));

        keys = TvViews.row(c);
        ok = TvViews.keyLine(c, TvText.TV_FIRST_OK, KEYS, Colors.TEXT1);
        keys.addView(ok, TvViews.lpWrap());
        setArmed(false);
        keys.addView(TvViews.keyLine(c, TvText.TV_FIRST_BACK, KEYS, Colors.TEXT1), TvViews.margins(72, 0, 0, 0));
        col.addView(keys, TvViews.margins(0, 56, 0, 0));
        // 一直占着位置，出来和收起时别的字不跳
        hint = TvViews.text(c, KEYS, Fonts.BOLD, Colors.AMBER);
        hint.setText(TvText.TV_FIRST_EARLY);
        hint.setVisibility(View.INVISIBLE);
        col.addView(hint, TvViews.margins(0, 20, 0, 0));
        left = TvViews.text(c, Size.LEAD, Fonts.REGULAR, Colors.TEXT2);
        TvViews.tabular(left);
        col.addView(left, TvViews.margins(0, 20, 0, 0));
        content.addView(col, TvViews.at(WRAP, WRAP, Gravity.CENTER_VERTICAL | Gravity.START, Space.SAFE_X, 0, 0, 0));

        qrBox = TvViews.column(c);
        qrBox.setGravity(Gravity.CENTER_HORIZONTAL);
        qrView = new DiscoveryQrView(c);
        qrBox.addView(qrView, TvViews.lpWrap());
        TextView qrHint = TvViews.text(c, Size.LEAD, Fonts.REGULAR, Colors.TEXT1);
        qrHint.setText(TvText.TV_FIRST_QR);
        qrBox.addView(qrHint, TvViews.margins(0, 28, 0, 0));
        TextView hintSub = TvViews.text(c, Size.LABEL, Fonts.REGULAR, Colors.TEXT2);
        hintSub.setText(TvText.TV_FIRST_QR_SUB);
        qrBox.addView(hintSub, TvViews.margins(0, 8, 0, 0));
        qrBox.setVisibility(View.GONE);
        content.addView(qrBox, TvViews.at(WRAP, WRAP, Gravity.CENTER_VERTICAL | Gravity.END, 0, 0, Space.SAFE_X, 0));
    }

    /** 正在问。 */
    void ask(String phone, long leftMs) {
        phone = shown(phone);
        TvViews.setText(name, TvViews.fitName(name.getPaint(), TvText.TV_FIRST_ASK1, phone, TEXT_MAX_W, 0));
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

    boolean armedShown() {
        return ok.getAlpha() == 1f;
    }

    /** 按了确认，等它连上来。 */
    void allowed(String phone) {
        phone = shown(phone);
        TvViews.setText(name, TvViews.fitName(name.getPaint(), TvText.TV_FIRST_ALLOWED, phone, TEXT_MAX_W, 0));
        ask.setVisibility(View.GONE);
        TvViews.setText(sub, TvText.TV_FIRST_ALLOWED_SUB);
        keys.setVisibility(View.INVISIBLE);
        clearHint();
        left.setVisibility(View.INVISIBLE);
        qrBox.setVisibility(View.INVISIBLE);
    }

    private static String shown(String phone) {
        return phone == null || phone.isEmpty() ? TvText.TV_FIRST_NONAME : phone;
    }

    void setQr(String text) {
        qrView.setContent(text);
        if (qrBox.getVisibility() != View.INVISIBLE) qrBox.setVisibility(text == null ? View.GONE : View.VISIBLE);
    }

    String qrContent() {
        return qrBox.getVisibility() == View.VISIBLE ? qrView.content() : null;
    }
}
