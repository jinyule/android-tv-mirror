package com.local.mirror.receiver;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.Shader;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;

import static com.local.mirror.receiver.TvTokens.Colors;
import static com.local.mirror.receiver.TvTokens.Fonts;
import static com.local.mirror.receiver.TvTokens.Motion;
import static com.local.mirror.receiver.TvTokens.Size;
import static com.local.mirror.receiver.TvTokens.Space;
import static com.local.mirror.receiver.TvTokens.Spacing;

/**
 * 等待页（IMPL-SPEC §4.2，T01–T08）和「遥控器怎么用」面板（§3.2.8，T06）的界面。只管画，
 * 状态由 {@link MainActivity} 算好后通过 {@link State} 交进来。全部按 1920 × 1080 px 排。
 */
final class WaitingView {
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;

    /** 页面的几种样子。 */
    enum Page { WAITING, BOOTING, LISTEN_FAILED, NO_NETWORK }

    /** 一次刷新要画的全部内容。 */
    static final class State {
        Page page = Page.BOOTING;
        String tvName = "";
        /** 第一次（还没投过）：三步引导 + 屏保提示（A18）。 */
        boolean firstTime;
        /** 日常版「上次」一行：模板（名字是 {phone}）和名字；没有记录时为 null。 */
        String lastTemplate;
        String lastName;
        List<String> ips;
        /** 时钟 / 日期（时间不可信时为 null，不显示）。 */
        String clock;
        String date;
        boolean retrying;
        String tech;
        /** 发现二维码的内容（扫码添加电视）；null = 不显示（只在 WAITING 页显示）。 */
        String qr;
        /** 「刚被某某手机扫码添加」提示里的手机名；null = 没有提示，空串 = 不知道名字。 */
        String qrScannedBy;
    }

    private final Context c;
    final FrameLayout content;
    private final TextView clock;
    private final TextView date;
    private final View clockBox;
    private final View eyebrowDot;
    private final TextView eyebrow;
    private final TextView tvName;
    private final TextView lead;
    private final LinearLayout steps;
    private final TextView step2;
    private final LinearLayout screensaver;
    private final LinearLayout last;
    private final TextView lastText;
    private final LinearLayout retryRow;
    private final TextView retry;
    private final TextView tech;
    private final TextView ipLabel;
    private final TextView ip;
    private final LinearLayout portRow;
    private final TextView noIp;
    private final TextView noIpSub;
    private final TextView moreIps;
    private final LinearLayout keysHead;
    private boolean helpOn;
    private final LinearLayout help;
    private Drawable retryFocus;
    private Drawable retryBusy;
    private android.content.res.ColorStateList retryText;
    private String stepTv;
    // 发现二维码（扫码添加电视）
    private final LinearLayout qrBox;
    private final DiscoveryQrView qrView;
    private final TextView qrHint;
    private final TextView qrHintSub;
    private final LinearLayout qrNotice;
    private final TextView qrNoticeText;
    private int nameMaxW = Space.TV_NAME_MAX_W;
    // 闲置变暗（用户 12-19 拍板）：盖在最上面的全黑暗场，只留时钟和电视名（约 30% 亮度），每分钟平移一次
    private final FrameLayout dimLayer;
    private final LinearLayout dimBox;
    private final TextView dimClock;
    private final TextView dimName;
    private boolean dimOn;
    private int dimStep = -1;

    WaitingView(Context c) {
        this.c = c;
        content = new FrameLayout(c);
        content.setBackground(new Backdrop());

        // ---- 左上品牌位 (96, 64) ----
        LinearLayout brand = TvViews.row(c);
        ImageView mark = new ImageView(c);
        mark.setImageDrawable(TvViews.icon(c, R.drawable.ic_mark, Space.BRAND_MARK, 0));
        brand.addView(mark, TvViews.lp(Space.BRAND_MARK, Space.BRAND_MARK));
        TextView b1 = TvViews.text(c, Size.BRAND, Fonts.BOLD, Colors.TEXT1, Spacing.BRAND);
        b1.setText(TvText.TV_BRAND);
        brand.addView(b1, TvViews.margins(Space.BRAND_GAP, 0, 0, 0));
        TextView b2 = TvViews.text(c, Size.BRAND_SUB, Fonts.REGULAR, Colors.TEXT2, Spacing.BRAND_SUB);
        b2.setText(TvText.TV_BRAND_SUB);
        brand.addView(b2, TvViews.margins(Space.BRAND_GAP, 0, 0, 0));
        content.addView(brand, TvViews.at(WRAP, WRAP, Gravity.TOP | Gravity.START, Space.SAFE_X, Space.BRAND_TOP, 0, 0));

        // ---- 右上大时钟（B2-2 保留）----
        LinearLayout cb = TvViews.column(c);
        cb.setGravity(Gravity.END);
        clock = TvViews.text(c, Size.CLOCK, Fonts.NUM, Colors.TEXT1, Spacing.CLOCK);
        TvViews.lineHeight(clock, TvTokens.LineHeight.CLOCK);
        TvViews.tabular(clock);
        cb.addView(clock, TvViews.lpWrap());
        date = TvViews.text(c, Size.DATE, Fonts.REGULAR, Colors.TEXT2, Spacing.DATE);
        TvViews.tabular(date);
        cb.addView(date, TvViews.margins(0, 6, 0, 0));
        clockBox = cb;
        content.addView(cb, TvViews.at(WRAP, WRAP, Gravity.TOP | Gravity.END, 0, Space.CLOCK_TOP, Space.SAFE_X, 0));

        // ---- 标题块：底边离屏幕底 332 ----
        LinearLayout title = TvViews.column(c);
        LinearLayout eb = TvViews.row(c);
        eyebrowDot = TvViews.dot(c, Colors.AMBER, false);
        eb.addView(eyebrowDot, TvViews.lp(Space.DOT, Space.DOT));
        eyebrow = TvViews.text(c, Size.EYEBROW, Fonts.BOLD, Colors.AMBER, Spacing.EYEBROW);
        eb.addView(eyebrow, TvViews.margins(14, 0, 0, 0));
        title.addView(eb, TvViews.lpWrap());
        tvName = TvViews.text(c, Size.TV_NAME, Fonts.BOLD, Colors.TEXT1, Spacing.TV_NAME);
        tvName.setMaxWidth(Space.TV_NAME_MAX_W);
        title.addView(tvName, TvViews.margins(0, 18, 0, 0));
        lead = TvViews.text(c, Size.LEAD, Fonts.REGULAR, Colors.BODY, Spacing.LEAD);
        title.addView(lead, TvViews.margins(0, 16, 0, 0));

        steps = TvViews.row(c);
        steps.setGravity(Gravity.TOP);
        steps.addView(step(c, "01", TvText.TV_WAIT_STEP1, TvText.TV_WAIT_STEP1_SUB, null), TvViews.lpWrap());
        step2 = TvViews.text(c, Size.STEP, Fonts.REGULAR, Colors.TEXT1);
        steps.addView(step(c, "02", null, TvText.TV_WAIT_STEP2_SUB, step2), TvViews.margins(Space.STEP_GAP, 0, 0, 0));
        steps.addView(step(c, "03", TvText.TV_WAIT_STEP3, TvText.TV_WAIT_STEP3_SUB, null),
                TvViews.margins(Space.STEP_GAP, 0, 0, 0));
        title.addView(steps, TvViews.margins(0, 40, 0, 0));
        // 屏保提示排两行（第 16 轮加了后半句，一行会压到发现二维码的说明）：在「；」处断开，第二行和第一行的字对齐
        String[] saverLines = TvText.screensaverLines();
        screensaver = TvViews.column(c);
        LinearLayout saver1 = TvViews.row(c);
        saver1.addView(infoIcon(c), TvViews.lp(Space.INFO_ICON, Space.INFO_ICON));
        saver1.addView(TvViews.keyLine(c, saverLines[0], Size.LAST, Colors.TEXT2), TvViews.margins(14, 0, 0, 0));
        screensaver.addView(saver1, TvViews.lpWrap());
        if (saverLines.length > 1) {
            screensaver.addView(TvViews.keyLine(c, saverLines[1], Size.LAST, Colors.TEXT2),
                    TvViews.margins(Space.INFO_ICON + 14, Space.SAVER_LINE_GAP, 0, 0));
        }
        title.addView(screensaver, TvViews.margins(0, 22, 0, 0));

        last = TvViews.row(c);
        last.addView(infoIcon(c), TvViews.lp(Space.INFO_ICON, Space.INFO_ICON));
        lastText = TvViews.text(c, Size.LAST, Fonts.REGULAR, Colors.TEXT2);
        TvViews.tabular(lastText);
        last.addView(lastText, TvViews.margins(14, 0, 0, 0));
        title.addView(last, TvViews.margins(0, 22, 0, 0));

        // 监听失败：「重试」按钮（唯一可聚焦控件，A17）+ 说明；按钮外有 8 px 焦点环，往左上外扩 8 让按钮本体对齐左 96
        retryRow = TvViews.row(c);
        retry = TvViews.text(c, Size.BUTTON, Fonts.BOLD, Colors.INK, Spacing.BUTTON);
        retry.setGravity(Gravity.CENTER);
        int o = Space.FOCUS_OUTSET;
        retry.setPadding(Space.BUTTON_PAD_H + o, 0, Space.BUTTON_PAD_H + o, 0);
        retry.setMinWidth(Space.BUTTON_MIN_W + 2 * o);
        retry.setFocusable(true);
        retryText = new android.content.res.ColorStateList(
                new int[][] {{android.R.attr.state_focused}, {}}, new int[] {Colors.INK, Colors.TEXT1});
        retry.setTextColor(retryText);
        buildRetryBackgrounds();
        retryRow.addView(retry, new LinearLayout.LayoutParams(WRAP, Space.BUTTON_H + 2 * o));
        retryRow.addView(TvViews.keyLine(c, TvText.TV_RETRY_HINT, Size.KEYS, Colors.TEXT2),
                TvViews.margins(28 - o, 0, 0, 0));
        LinearLayout.LayoutParams rp = TvViews.margins(-o, 36 - o, 0, -o);
        title.addView(retryRow, rp);
        tech = TvViews.text(c, Size.TECH, Fonts.MONO, Colors.TEXT2);
        tech.setMaxWidth(Space.TV_NAME_MAX_W);
        title.addView(tech, TvViews.margins(0, 22, 0, 0));
        content.addView(title, TvViews.at(MATCH, WRAP, Gravity.BOTTOM | Gravity.START,
                Space.SAFE_X, 0, Space.SAFE_X, Space.TITLE_BOTTOM));

        // ---- 底栏：高 224、离底 54，顶部 1 px 分隔线 ----
        FrameLayout foot = new FrameLayout(c);
        View divider = new View(c);
        divider.setBackgroundColor(Colors.DIVIDER);
        foot.addView(divider, new FrameLayout.LayoutParams(MATCH, 1, Gravity.TOP));
        LinearLayout ipb = TvViews.column(c);
        ipLabel = TvViews.text(c, Size.LABEL, Fonts.REGULAR, Colors.TEXT2, Spacing.LABEL);
        ipb.addView(ipLabel, TvViews.lpWrap());
        ip = TvViews.text(c, Size.IP, Fonts.NUM, Colors.AMBER, Spacing.IP);
        TvViews.lineHeight(ip, TvTokens.LineHeight.IP);
        TvViews.tabular(ip);
        ipb.addView(ip, TvViews.margins(0, 6, 0, 0));
        noIp = TvViews.text(c, Size.NO_IP, Fonts.BOLD, Colors.RED);
        noIp.setText(TvText.TV_IP_NONE);
        ipb.addView(noIp, TvViews.margins(0, 12, 0, 0));
        // 端口一行；有多个地址时「其他地址」接在同一行右边，不另起一行（底栏只有 224 高，C11b）
        portRow = TvViews.row(c);
        TextView port = TvViews.text(c, Size.LABEL, Fonts.REGULAR, Colors.TEXT2);
        port.setText(TvText.TV_PORT);
        portRow.addView(port, TvViews.lpWrap());
        moreIps = TvViews.text(c, Size.LABEL, Fonts.REGULAR, Colors.TEXT2);
        TvViews.tabular(moreIps);
        moreIps.setMaxWidth(Space.IP_MORE_MAX_W);
        portRow.addView(moreIps, TvViews.margins(Space.IP_MORE_GAP, 0, 0, 0));
        ipb.addView(portRow, TvViews.margins(0, 2, 0, 0));
        noIpSub = TvViews.text(c, Size.LABEL, Fonts.REGULAR, Colors.TEXT2);
        noIpSub.setText(TvText.TV_IP_NONE_SUB);
        ipb.addView(noIpSub, TvViews.margins(0, 2, 0, 0));
        foot.addView(ipb, new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM | Gravity.START));

        LinearLayout keys = TvViews.column(c);
        keys.setPadding(0, 0, 0, 12);
        keysHead = TvViews.keyLine(c, TvText.TV_KEYS_HEAD, Size.KEYS, Colors.TEXT2, Spacing.LABEL);
        keys.addView(keysHead, TvViews.margins(0, 0, 0, 16));
        keyGrid(c, keys);
        foot.addView(keys, new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM | Gravity.END));
        content.addView(foot, TvViews.at(MATCH, Space.FOOT_H, Gravity.BOTTOM, Space.SAFE_X, 0, Space.SAFE_X,
                Space.FOOT_BOTTOM));

        // ---- 发现二维码（扫码添加电视）：右侧、按键图例上方；左边两行说明右对齐，底边和码对齐 ----
        qrBox = TvViews.row(c);
        qrBox.setGravity(Gravity.BOTTOM);
        LinearLayout cap = TvViews.column(c);
        cap.setGravity(Gravity.END);
        qrHint = TvViews.text(c, Size.STEP, Fonts.REGULAR, Colors.TEXT1);
        qrHint.setText(TvText.TV_QR_HINT);
        qrHint.setMaxWidth(Space.QR_CAPTION_MAX_W);
        cap.addView(qrHint, TvViews.lpWrap());
        qrHintSub = TvViews.text(c, Size.LABEL, Fonts.REGULAR, Colors.TEXT2);
        qrHintSub.setText(TvText.TV_QR_HINT_SUB);
        qrHintSub.setMaxWidth(Space.QR_CAPTION_MAX_W);
        cap.addView(qrHintSub, TvViews.margins(0, 4, 0, 0));
        qrNotice = TvViews.row(c);
        qrNotice.addView(TvViews.dot(c, Colors.AMBER, false), TvViews.lp(Space.DOT, Space.DOT));
        qrNoticeText = TvViews.text(c, Size.STEP, Fonts.REGULAR, Colors.AMBER);
        qrNoticeText.setMaxWidth(Space.QR_CAPTION_MAX_W);
        qrNotice.addView(qrNoticeText, TvViews.margins(14, 0, 0, 0));
        qrNotice.setVisibility(View.GONE);
        cap.addView(qrNotice, TvViews.lpWrap());
        qrBox.addView(cap, TvViews.margins(0, 0, Space.QR_CAPTION_GAP, 0));
        qrView = new DiscoveryQrView(c);
        qrBox.addView(qrView, TvViews.lpWrap());
        qrBox.setVisibility(View.GONE);
        content.addView(qrBox, TvViews.at(WRAP, WRAP, Gravity.BOTTOM | Gravity.END, 0, 0, Space.SAFE_X, Space.QR_BOTTOM));

        // ---- 「遥控器怎么用」面板（盖在右侧，等待页内容不动）----
        help = helpPanel(c);
        content.addView(help, new FrameLayout.LayoutParams(Space.MENU_W, MATCH, Gravity.END));

        // ---- 闲置变暗的暗场（盖住整页，包括二维码、按键说明、说明面板）----
        dimLayer = new FrameLayout(c);
        dimLayer.setBackgroundColor(Colors.PAGE_BG_BLACK);
        dimBox = TvViews.column(c);
        dimBox.setGravity(Gravity.CENTER_HORIZONTAL);
        int dimText = dimColor(Colors.TEXT1);
        dimClock = TvViews.text(c, Size.CLOCK, Fonts.NUM, dimText, Spacing.CLOCK);
        TvViews.lineHeight(dimClock, TvTokens.LineHeight.CLOCK);
        TvViews.tabular(dimClock);
        dimBox.addView(dimClock, TvViews.lpWrap());
        dimName = TvViews.text(c, Size.TV_NAME_SMALL, Fonts.BOLD, dimText, Spacing.TV_NAME);
        dimName.setMaxWidth(TvTokens.Dim.NAME_MAX_W);
        dimBox.addView(dimName, TvViews.margins(0, TvTokens.Dim.NAME_GAP, 0, 0));
        dimLayer.addView(dimBox, new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER));
        dimLayer.setVisibility(View.GONE);
        content.addView(dimLayer, new FrameLayout.LayoutParams(MATCH, MATCH));
    }

    /** 暗场文字色：同样的颜色，不透明度乘 {@link TvTokens.Dim#TEXT_ALPHA}（黑底上约等于 30% 亮度）。 */
    static int dimColor(int color) {
        int a = Math.round(((color >>> 24) & 0xFF) * TvTokens.Dim.TEXT_ALPHA);
        return (a << 24) | (color & 0x00FFFFFF);
    }

    private View infoIcon(Context c) {
        ImageView i = new ImageView(c);
        i.setImageDrawable(TvViews.icon(c, R.drawable.ic_tv_info, Space.INFO_ICON, Colors.TEXT2));
        return i;
    }

    /**
     * 第 2 步「选择「电视名」」：名字最多 {@link Space#NAME_MAX_STEP_TV}；显示二维码时三步整行也不能伸到码左边
     * {@link Space#QR_NAME_GAP} 以内（和电视名同一条规则）。码改成 https 网址后变大，长名字要再缩一点。
     */
    private void fitStep2(String tvName, int rowMaxW) {
        String key = tvName + '\u0000' + rowMaxW;
        if (key.equals(stepTv)) return;
        stepTv = key;
        String tpl = TvText.TV_WAIT_STEP2.replace("{tv}", "{phone}");
        TvViews.setText(step2, TvViews.fitName(step2.getPaint(), tpl, tvName, 0, Space.NAME_MAX_STEP_TV));
        steps.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
        int over = steps.getMeasuredWidth() - rowMaxW;
        if (over <= 0) return;
        float nameW = Math.min(Space.NAME_MAX_STEP_TV, step2.getPaint().measureText(tvName));
        TvViews.setText(step2, TvViews.fitName(step2.getPaint(), tpl, tvName, 0, Math.max(1f, nameW - over)));
    }

    private LinearLayout step(Context c, String num, String text, String sub, TextView textView) {
        LinearLayout r = TvViews.row(c);
        r.setGravity(Gravity.TOP);
        TextView n = TvViews.text(c, Size.STEP_NUM, Fonts.NUM, Colors.AMBER);
        TvViews.lineHeight(n, 1.0f);
        n.setText(num);
        r.addView(n, TvViews.lpWrap());
        LinearLayout col = TvViews.column(c);
        TextView t = textView != null ? textView : TvViews.text(c, Size.STEP, Fonts.REGULAR, Colors.TEXT1);
        TvViews.lineHeight(t, TvTokens.LineHeight.STEP);
        if (text != null) t.setText(text);
        col.addView(t, TvViews.lpWrap());
        TextView s = TvViews.text(c, Size.STEP_SUB, Fonts.REGULAR, Colors.TEXT2);
        s.setText(sub);
        col.addView(s, TvViews.lpWrap());
        LinearLayout.LayoutParams p = TvViews.lpWrap();
        p.leftMargin = 18;
        r.addView(col, p);
        t.setMaxWidth(Space.STEP_MAX_W);
        s.setMaxWidth(Space.STEP_MAX_W);
        return r;
    }

    /** 底栏按键图例：4 列（键帽 / 说明 / 键帽 / 说明），行距 16、列距 18；同一列键帽等宽（原型网格）。 */
    private void keyGrid(Context c, LinearLayout parent) {
        String[][] cells = {{"确认", TvText.TV_KEYS_OK, "左右", TvText.TV_KEYS_LR},
                {"上", TvText.TV_KEYS_UP, "返回", TvText.TV_KEYS_BACK}};
        TextView[][] caps = new TextView[2][2];
        TextView[][] texts = new TextView[2][2];
        int[] capW = new int[2];
        int[] textW = new int[2];
        for (int r = 0; r < 2; r++) {
            for (int k = 0; k < 2; k++) {
                caps[r][k] = TvViews.keycap(c, cells[r][2 * k]);
                caps[r][k].measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
                capW[k] = Math.max(capW[k], caps[r][k].getMeasuredWidth());
                texts[r][k] = TvViews.text(c, Size.KEYS, Fonts.REGULAR, Colors.BODY);
                texts[r][k].setText(cells[r][2 * k + 1]);
                texts[r][k].measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED);
                textW[k] = Math.max(textW[k], texts[r][k].getMeasuredWidth());
            }
        }
        for (int r = 0; r < 2; r++) {
            LinearLayout row = TvViews.row(c);
            for (int k = 0; k < 2; k++) {
                LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(capW[k], Space.KEYCAP_H);
                if (k > 0) cp.leftMargin = 18 + 22;
                // 同列等宽拉宽时包进 wideKeycap，使无字图标键帽（[◀▶]/[▲]）居中（dev-verify-3 问题 7）
                row.addView(TvViews.wrapWideKeycap(c, caps[r][k], capW[k]), cp);
                LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(textW[k], WRAP);
                tp.leftMargin = 18;
                row.addView(texts[r][k], tp);
            }
            parent.addView(row, TvViews.margins(0, r == 0 ? 0 : 16, 0, 0));
        }
    }

    /** 「重试」三种底（§3.2.7 + 检视 TV-m3）：有焦点 = 琥珀底 + 4 px 暗缝 + 4 px 白环；无焦点 = 2 px 描边；正在重试 = 浅底。 */
    private void buildRetryBackgrounds() {
        int o = Space.FOCUS_OUTSET;
        GradientDrawable ring = TvViews.round(Colors.FOCUS_RING, Space.FOCUS_RING_RADIUS, 0, 0);
        GradientDrawable gap = TvViews.round(Colors.FOCUS_GAP, Space.FOCUS_GAP_RADIUS, 0, 0);
        GradientDrawable fill = TvViews.round(Colors.AMBER, Space.BUTTON_RADIUS, 0, 0);
        LayerDrawable focused = new LayerDrawable(new Drawable[] {ring, gap, fill});
        focused.setLayerInset(1, Space.FOCUS_RING, Space.FOCUS_RING, Space.FOCUS_RING, Space.FOCUS_RING);
        focused.setLayerInset(2, o, o, o, o);
        LayerDrawable plain = new LayerDrawable(new Drawable[] {
                TvViews.round(0, Space.BUTTON_RADIUS, 2, Colors.BTN_LINE)});
        plain.setLayerInset(0, o, o, o, o);
        StateListDrawable sl = new StateListDrawable();
        sl.addState(new int[] {android.R.attr.state_focused}, focused);
        sl.addState(new int[0], plain);
        retryFocus = sl;
        LayerDrawable busy = new LayerDrawable(new Drawable[] {TvViews.round(Colors.BTN_BUSY_BG, Space.BUTTON_RADIUS, 0, 0)});
        busy.setLayerInset(0, o, o, o, o);
        retryBusy = busy;
    }

    /**
     * 说明面板的键帽列（T06，检视 m7）：固定 200 宽；一格里只有一个键时键帽铺满列宽、内容居中；
     * 「确认」「菜单」两个键上下排、左对齐，间距 4。
     */
    private static View keyCell(Context c, String keys) {
        java.util.List<String> names = new java.util.ArrayList<String>();
        for (int i = keys.indexOf('['); i >= 0; i = keys.indexOf('[', i + 1)) {
            names.add(keys.substring(i + 1, keys.indexOf(']', i)));
        }
        if (names.size() == 1) {
            LinearLayout cell = TvViews.column(c);
            cell.addView(TvViews.wideKeycap(c, names.get(0), Space.MENU_KEY_COL),
                    new LinearLayout.LayoutParams(MATCH, Space.KEYCAP_H));
            return cell;
        }
        LinearLayout cell = TvViews.column(c);
        for (int i = 0; i < names.size(); i++) {
            LinearLayout.LayoutParams p = TvViews.keycapLp();
            if (i > 0) p.topMargin = 4;
            cell.addView(TvViews.keycap(c, names.get(i)), p);
        }
        return cell;
    }

    private LinearLayout helpPanel(Context c) {
        LinearLayout p = TvViews.column(c);
        p.setBackground(new LayerDrawable(new Drawable[] {panelBg()}));
        p.setPadding(Space.MENU_PAD_LEFT, Space.MENU_PAD_TOP, Space.MENU_PAD_RIGHT, Space.MENU_PAD_BOTTOM);
        TextView t = TvViews.text(c, Size.MENU_TITLE, Fonts.BOLD, Colors.TEXT1, Spacing.MENU_TITLE);
        t.setText(TvText.TV_MENU_TITLE);
        p.addView(t, TvViews.margins(0, 0, 0, 34));
        String[][] rows = TvText.TV_MENU_ROWS;
        for (int i = 0; i < rows.length; i++) {
            LinearLayout r = TvViews.row(c);
            r.addView(keyCell(c, rows[i][0]), new LinearLayout.LayoutParams(Space.MENU_KEY_COL, WRAP));
            LinearLayout col = TvViews.column(c);
            TextView a = TvViews.text(c, Size.MENU_ROW, Fonts.REGULAR, Colors.TEXT1);
            a.setText(rows[i][1]);
            col.addView(a, TvViews.lpWrap());
            if (rows[i][2] != null) {
                TextView b = TvViews.text(c, Size.MENU_SUB, Fonts.REGULAR, Colors.TEXT2);
                b.setText(rows[i][2]);
                col.addView(b, TvViews.lpWrap());
            }
            r.addView(col, new LinearLayout.LayoutParams(0, WRAP, 1f));
            ((LinearLayout.LayoutParams) col.getLayoutParams()).leftMargin = Space.MENU_COL_GAP;
            p.addView(r, TvViews.margins(0, i == 0 ? 0 : Space.MENU_ROW_GAP, 0, 0));
        }
        View spacer = new View(c);
        p.addView(spacer, new LinearLayout.LayoutParams(MATCH, 0, 1f));
        p.addView(TvViews.keyLine(c, TvText.TV_MENU_CLOSE, Size.KEYS, Colors.TEXT2), TvViews.lpWrap());
        p.setVisibility(View.GONE);
        return p;
    }

    /** 面板底：不透明 PANEL_BG，左边 1 px OVERLAY_RING。 */
    private static Drawable panelBg() {
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(Colors.PANEL_BG);
        GradientDrawable edge = new GradientDrawable();
        edge.setColor(Colors.OVERLAY_RING);
        LayerDrawable d = new LayerDrawable(new Drawable[] {bg, edge});
        d.setLayerInset(1, 0, 0, Space.MENU_W - Space.RING, 0);
        return d;
    }

    // ================= 闲置变暗 =================

    boolean dimShown() {
        return dimOn;
    }

    /**
     * 进入 / 退出暗场。进入：说明面板直接收起，暗场约 1 秒淡入，从原位开始；退出：暗场很快淡出。
     * animate=false 时立刻到位（渲染图、单测用）。
     */
    void showDim(boolean on, boolean animate) {
        if (on == dimOn) return;
        dimOn = on;
        dimLayer.animate().cancel();
        dimBox.animate().cancel();
        if (on) {
            if (helpOn) {
                helpOn = false;
                help.animate().cancel();
                help.setVisibility(View.GONE);
            }
            dimStep = -1;
            setDrift(0, false);
            dimLayer.setVisibility(View.VISIBLE);
            if (animate) {
                dimLayer.setAlpha(0f);
                dimLayer.animate().alpha(1f).setDuration(TvTokens.Dim.FADE_IN_MS).withLayer();
            } else {
                dimLayer.setAlpha(1f);
            }
        } else if (animate) {
            dimLayer.animate().alpha(0f).setDuration(TvTokens.Dim.FADE_OUT_MS).withLayer().withEndAction(new Runnable() {
                @Override
                public void run() {
                    if (!dimOn) dimLayer.setVisibility(View.GONE);
                }
            });
        } else {
            dimLayer.setAlpha(0f);
            dimLayer.setVisibility(View.GONE);
        }
    }

    /** 暗场上的时钟（时间不可信时为 null，不显示）和电视名。 */
    void bindDim(String clockText, String name) {
        dimClock.setVisibility(clockText == null ? View.GONE : View.VISIBLE);
        if (clockText != null) TvViews.setText(dimClock, clockText);
        TvViews.setText(dimName, name == null ? "" : name);
    }

    /** 暗场内容移到第 step 个位置（{@link WaitingAwake#driftOffset}）；animate 时慢慢平移过去。 */
    void setDrift(int step, boolean animate) {
        if (step == dimStep) return;
        dimStep = step;
        int[] d = WaitingAwake.driftOffset(step);
        dimBox.animate().cancel();
        if (animate) {
            dimBox.animate().translationX(d[0]).translationY(d[1]).setDuration(TvTokens.Dim.DRIFT_ANIM_MS)
                    .setInterpolator(new android.view.animation.AccelerateDecelerateInterpolator());
        } else {
            dimBox.setTranslationX(d[0]);
            dimBox.setTranslationY(d[1]);
        }
    }

    // ================= 绑定 =================

    /** 面板在逻辑上开着（关闭时立即为 false，150 ms 淡出期间按键已按关闭后的含义处理，检视 m2）。 */
    boolean helpOpen() {
        return helpOn;
    }

    /** A16：面板从右 40 px 平移 + 淡入 200 ms；关闭直接收起（150 ms 淡出）。淡出中又打开：从当前样子接着进场。 */
    void showHelp(boolean on) {
        if (on == helpOn) return;
        helpOn = on;
        help.animate().cancel();
        if (on) {
            boolean fading = help.getVisibility() == View.VISIBLE;
            help.setVisibility(View.VISIBLE);
            if (!fading) {
                help.setAlpha(0f);
                help.setTranslationX(Motion.MENU_IN_DX);
            }
            help.animate().alpha(1f).translationX(0f).setDuration(Motion.MENU_IN_MS)
                    .setInterpolator(new DecelerateInterpolator()).withLayer();
        } else {
            help.animate().alpha(0f).setDuration(Motion.OVERLAY_OUT_MS).withLayer().withEndAction(new Runnable() {
                @Override
                public void run() {
                    help.setVisibility(View.GONE);
                }
            });
        }
    }

    void bind(State st) {
        boolean failed = st.page == Page.LISTEN_FAILED;
        boolean noNet = st.page == Page.NO_NETWORK;
        boolean waiting = st.page == Page.WAITING;
        // 时钟只在时间可信（联网）时显示
        clockBox.setVisibility(st.clock == null ? View.GONE : View.VISIBLE);
        if (st.clock != null) {
            TvViews.setText(clock, st.clock);
            TvViews.setText(date, st.date);
        }
        int ebColor;
        String ebText;
        String leadText;
        switch (st.page) {
            case BOOTING:
                ebColor = Colors.TEXT2;
                ebText = TvText.TV_BOOTING_EB;
                leadText = TvText.TV_BOOTING_LEAD;
                break;
            case LISTEN_FAILED:
                ebColor = Colors.RED;
                ebText = TvText.TV_LISTENFAIL_EB;
                // A17 / 检视 m3：主文按这一次失败的原因写（端口占用 / 没有权限 / 其他），原文仍在技术信息里
                leadText = TvText.listenFailLead(st.tech);
                break;
            case NO_NETWORK:
                ebColor = Colors.RED;
                ebText = TvText.TV_NONET_EB;
                leadText = TvText.TV_NONET_LEAD;
                break;
            default:
                ebColor = Colors.AMBER;
                ebText = TvText.TV_WAIT_EB;
                leadText = TvText.TV_WAIT_LEAD;
                break;
        }
        TvViews.setDot(eyebrowDot, ebColor, false);
        eyebrow.setTextColor(ebColor);
        TvViews.setText(eyebrow, ebText);
        boolean showQr = waiting && st.qr != null;
        bindQr(showQr ? st.qr : null, st.qrScannedBy);
        int titleMaxW = showQr
                ? Space.TV_NAME_MAX_W - DiscoveryQrView.tileSize(qrView.modulesPerSide()) - Space.QR_NAME_GAP
                : Space.TV_NAME_MAX_W;
        bindTvName(st.tvName, titleMaxW);
        boolean first = waiting && st.firstTime;
        lead.setVisibility(first ? View.GONE : View.VISIBLE);
        TvViews.setText(lead, leadText);
        steps.setVisibility(first ? View.VISIBLE : View.GONE);
        screensaver.setVisibility(first ? View.VISIBLE : View.GONE);
        if (first) fitStep2(st.tvName, titleMaxW);
        // A18 / 检视 m4：没网时也保留「上次」（时间已按不可信省掉）
        boolean showLast = (waiting || noNet) && !st.firstTime && st.lastTemplate != null;
        last.setVisibility(showLast ? View.VISIBLE : View.GONE);
        if (showLast) {
            TvViews.setText(lastText, TvViews.fitName(lastText.getPaint(), st.lastTemplate, st.lastName, 0,
                    Space.NAME_MAX_LAST));
        }
        retryRow.setVisibility(failed ? View.VISIBLE : View.GONE);
        tech.setVisibility(failed && st.tech != null && !st.tech.isEmpty() ? View.VISIBLE : View.GONE);
        if (failed) {
            TvViews.setText(tech, TvText.format(TvText.TV_TECH, st.tech));
            bindRetry(st.retrying);
        } else if (retry.isFocused()) {
            retry.clearFocus();
        }
        // 底栏：IP（最后一段琥珀，前段 BODY）/ 没联网
        boolean hasIp = st.ips != null && !st.ips.isEmpty();
        TvViews.setText(ipLabel, hasIp ? TvText.TV_IP_LABEL : TvText.TV_IP_LABEL_NONET);
        ip.setVisibility(hasIp ? View.VISIBLE : View.GONE);
        portRow.setVisibility(hasIp ? View.VISIBLE : View.GONE);
        noIp.setVisibility(hasIp || !noNet ? View.GONE : View.VISIBLE);
        noIpSub.setVisibility(noIp.getVisibility());
        if (hasIp) {
            String a = st.ips.get(0);
            if (!a.contentEquals(ip.getText())) {
                SpannableString sp = new SpannableString(a);
                int dot = a.lastIndexOf('.');
                if (dot > 0) sp.setSpan(new ForegroundColorSpan(Colors.BODY), 0, dot + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                ip.setText(sp);
            }
            String more = WaitingPage.moreIpsText(st.ips);
            moreIps.setVisibility(more != null ? View.VISIBLE : View.GONE);
            if (more != null) TvViews.setText(moreIps, more);
        }
        // 检视 TV-M4：监听失败时确认 = 重试，底栏改说「按 菜单 看全部」
        TvViews.setKeyLine(keysHead, failed ? TvText.TV_KEYS_HEAD_MENU : TvText.TV_KEYS_HEAD, Size.KEYS,
                Colors.TEXT2, Spacing.LABEL);
    }

    /**
     * 发现二维码和说明 / 提示；content 为 null 时整块隐藏。
     * scannedBy 不为 null 时（有手机刚扫码连上，约 5 秒）用琥珀提示替换两行说明。
     */
    private void bindQr(String content, String scannedBy) {
        qrView.setContent(content);
        qrBox.setVisibility(content != null ? View.VISIBLE : View.GONE);
        if (content == null) return;
        boolean notice = scannedBy != null;
        qrHint.setVisibility(notice ? View.GONE : View.VISIBLE);
        qrHintSub.setVisibility(notice ? View.GONE : View.VISIBLE);
        qrNotice.setVisibility(notice ? View.VISIBLE : View.GONE);
        if (notice) {
            TvViews.setText(qrNoticeText, scannedBy.isEmpty() ? TvText.TV_QR_SCANNED_NONAME
                    : TvViews.fitName(qrNoticeText.getPaint(), TvText.TV_QR_SCANNED, scannedBy,
                            Space.QR_CAPTION_MAX_W - 8, Space.NAME_MAX_LAST));
        }
    }

    /** 电视名：先 96 px，放不下最大宽度（1728；显示二维码时到码左边为止）降到 72 px，还放不下末尾省略（§11.1）。 */
    private void bindTvName(String name, int maxW) {
        if (name.contentEquals(tvName.getText()) && maxW == nameMaxW) return;
        nameMaxW = maxW;
        tvName.setMaxWidth(maxW);
        tvName.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, Size.TV_NAME);
        if (tvName.getPaint().measureText(name) > maxW) {
            tvName.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, Size.TV_NAME_SMALL);
        }
        TvViews.lineHeight(tvName, TvTokens.LineHeight.TV_NAME);
        tvName.setText(name);
    }

    private void bindRetry(boolean busy) {
        TvViews.setText(retry, busy ? TvText.TV_RETRYING : TvText.TV_RETRY);
        if (busy) {
            // 正在重试：浅底、无描边、无焦点环，字 TEXT2
            if (retry.getBackground() != retryBusy) retry.setBackground(retryBusy);
            retry.setTextColor(Colors.TEXT2);
            retry.setFocusable(false);
        } else {
            if (retry.getBackground() != retryFocus) retry.setBackground(retryFocus);
            retry.setFocusable(true);
            retry.setTextColor(retryText);
            // 进入页面即获得焦点（唯一可聚焦控件，A17）
            if (!retry.isFocused()) retry.requestFocus();
        }
    }

    // ================= 背景（§4.2；检视 TV-m7） =================

    /**
     * 等待页底：PAGE_BG + 四周压暗（椭圆径向渐变，中心 55% 以内全透明）+ 左下琥珀地光。
     * 两个椭圆都用 RadialGradient 加 y 轴缩放矩阵（GradientDrawable 只能画正圆）；开抖动减轻暗部色带。
     * 等待页底下没有视频，静态背景只在整页重画时画一次。
     */
    static final class Backdrop extends Drawable {
        private final Paint paint = new Paint();
        private RadialGradient vignette;
        private RadialGradient glow;

        Backdrop() {
            paint.setDither(true);
        }

        @Override
        protected void onBoundsChange(Rect b) {
            vignette = ellipse(Space.VIGNETTE_CX, Space.VIGNETTE_CY, Space.VIGNETTE_RX, Space.VIGNETTE_RY,
                    new int[] {0, 0, Colors.VIGNETTE_EDGE}, new float[] {0f, Space.VIGNETTE_CLEAR, 1f});
            glow = ellipse(Space.GLOW_CX, Space.GLOW_CY, Space.GLOW_RX, Space.GLOW_RY,
                    new int[] {Colors.VIGNETTE_GLOW, Colors.VIGNETTE_GLOW & 0x00FFFFFF},
                    new float[] {0f, Space.GLOW_END});
        }

        private static RadialGradient ellipse(float cx, float cy, float rx, float ry, int[] colors, float[] stops) {
            RadialGradient g = new RadialGradient(cx, cy, rx, colors, stops, Shader.TileMode.CLAMP);
            Matrix m = new Matrix();
            m.setScale(1f, ry / rx, cx, cy);
            g.setLocalMatrix(m);
            return g;
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            canvas.drawColor(Colors.PAGE_BG);
            if (vignette == null) onBoundsChange(b);
            paint.setShader(glow);
            canvas.drawRect(b, paint);
            paint.setShader(vignette);
            canvas.drawRect(b, paint);
        }

        @Override
        public void setAlpha(int alpha) {
        }

        @Override
        public void setColorFilter(ColorFilter cf) {
        }

        @Override
        public int getOpacity() {
            return PixelFormat.OPAQUE;
        }
    }
}
