package com.jinyule.mirror.receiver;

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

import static com.jinyule.mirror.receiver.TvTokens.Colors;
import static com.jinyule.mirror.receiver.TvTokens.Fonts;
import static com.jinyule.mirror.receiver.TvTokens.Motion;
import static com.jinyule.mirror.receiver.TvTokens.Size;
import static com.jinyule.mirror.receiver.TvTokens.Space;
import static com.jinyule.mirror.receiver.TvTokens.Spacing;

/**
 * 等待页（IMPL-SPEC §4.2，T01–T08；第 43 轮重做：二维码居中）和「遥控器怎么用」面板（§3.2.8，T06）的界面。只管画，
 * 状态由 {@link MainActivity} 算好后通过 {@link State} 交进来。全部按 1920 × 1080 px 排。
 */
final class WaitingView {
    private static final int WRAP = ViewGroup.LayoutParams.WRAP_CONTENT;
    private static final int MATCH = ViewGroup.LayoutParams.MATCH_PARENT;

    /** 页面的几种样子。 */
    enum Page { WAITING, BOOTING, LISTEN_FAILED, NO_NETWORK, MEDIA_STUCK }

    /** 一次刷新要画的全部内容。 */
    static final class State {
        Page page = Page.BOOTING;
        /** 电视名（不带短号）和短号（{@link com.jinyule.mirror.proto.TvLabel#code}）；显示成「电视名-短号」，太长只截电视名。 */
        String tvName = "";
        String tvCode = "";
        /** 第一次（还没投过）：一行三步 + 屏保提示（A18）。 */
        boolean firstTime;
        /** 日常版「上次」一行：模板（名字是 {phone}）和名字；没有记录时为 null。 */
        String lastTemplate;
        String lastName;
        List<String> ips;
        /** 电视连的是哪个网络；null = 还不知道（左下角先不写）。名字只用来显示，不进日志。 */
        TvNetwork net;
        /** 时钟 / 日期（时间不可信时为 null，两样都不显示）。 */
        String clock;
        String date;
        /** 现在的系统时间；0 = 不可信（「记住的手机」里写今天 / 昨天用）。 */
        long wallMs;
        boolean retrying;
        String tech;
        /** 发现二维码的内容（扫码添加电视）；null = 不显示（只在 WAITING 页显示）。 */
        String qr;
        /** 「刚被某某手机扫码添加」提示里的手机名；null = 没有提示，空串 = 不知道名字。 */
        String qrScannedBy;
    }

    private final Context c;
    final FrameLayout content;
    private final LinearLayout clockBox;
    private final TextView clock;
    private final TextView date;
    private final TextView tvName;
    private String nameKey;
    // 二维码下面：一句话 / 三步 / 谁扫了码，三选一
    private final TextView lead;
    private final LinearLayout steps;
    private final LinearLayout qrNotice;
    private final TextView qrNoticeText;
    private final LinearLayout screensaver;
    private final LinearLayout last;
    private final TextView lastText;
    // 没有二维码时，中间的说明框
    private final LinearLayout msgBox;
    private final TextView msgTitle;
    private final TextView msgLead;
    private final TextView msgSub;
    private final TextView retry;
    private final LinearLayout retryHint;
    private final TextView tech;
    // 左下角两行：连的网络、手动输入用的地址
    private final LinearLayout netRow;
    private final TextView netLabel;
    private final TextView netName;
    private final LinearLayout ipRow;
    private final TextView ip;
    private final LinearLayout keysHead;
    private boolean helpOn;
    private final FrameLayout help;
    /** 正中的二维码和下面两行里，这一刻该显示的那几块；说明面板开着时先藏起来（{@link #applyCenter}）。 */
    private final java.util.Set<View> centerOn = new java.util.HashSet<View>();
    private Drawable retryFocus;
    private Drawable retryBusy;
    private android.content.res.ColorStateList retryText;
    // 发现二维码（扫码添加电视）
    private final FrameLayout qrBox;
    private final DiscoveryQrView qrView;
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

        // ---- 左上品牌位 (96, 54) ----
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

        // ---- 右上时间、日期（第 43 轮小一档）----
        clockBox = TvViews.column(c);
        clockBox.setGravity(Gravity.END);
        clock = TvViews.text(c, Size.CLOCK_WAIT, Fonts.NUM, Colors.TEXT1, Spacing.CLOCK);
        TvViews.lineHeight(clock, TvTokens.LineHeight.CLOCK);
        TvViews.tabular(clock);
        clockBox.addView(clock, TvViews.lpWrap());
        date = TvViews.text(c, Size.DATE, Fonts.REGULAR, Colors.TEXT2, Spacing.DATE);
        TvViews.tabular(date);
        clockBox.addView(date, TvViews.margins(0, Space.DATE_GAP, 0, 0));
        content.addView(clockBox, TvViews.at(WRAP, WRAP, Gravity.TOP | Gravity.END, 0, Space.CLOCK_TOP, Space.SAFE_X, 0));

        // ---- 电视名（紧挨着二维码上边）----
        tvName = TvViews.text(c, Size.TV_NAME, Fonts.BOLD, Colors.TEXT1, Spacing.TV_NAME);
        tvName.setGravity(Gravity.CENTER_VERTICAL);
        tvName.setPadding(0, 0, 0, 0);
        tvName.setMaxWidth(Space.TV_NAME_MAX_W);
        content.addView(tvName, center(WRAP, Space.WAIT_NAME_H, Space.WAIT_NAME_TOP));

        // ---- 二维码：正中，占位固定，码小一点时在占位里居中 ----
        qrBox = new FrameLayout(c);
        qrView = new DiscoveryQrView(c);
        qrBox.addView(qrView, new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER));
        qrBox.setVisibility(View.GONE);
        content.addView(qrBox, center(Space.QR_TILE_MAX, Space.QR_TILE_MAX, Space.WAIT_QR_TOP));

        // ---- 二维码下面第一行：一句话 / 三步（第一次）/ 谁刚扫了码 ----
        lead = TvViews.text(c, Size.LEAD, Fonts.REGULAR, Colors.TEXT1);
        lead.setText(TvText.TV_WAIT_LEAD);
        content.addView(lead, center(WRAP, WRAP, Space.WAIT_SAY_TOP));
        steps = TvViews.row(c);
        String[] st = {TvText.TV_WAIT_STEP1, TvText.TV_WAIT_STEP2, TvText.TV_WAIT_STEP3};
        for (int i = 0; i < st.length; i++) {
            TextView n = TvViews.text(c, Size.STEP_NUM, Fonts.NUM, Colors.AMBER);
            TvViews.lineHeight(n, 1.0f);
            n.setText(String.valueOf(i + 1));
            steps.addView(n, TvViews.margins(i == 0 ? 0 : Space.WAIT_STEP_GAP, 0, 0, 0));
            TextView t = TvViews.text(c, Size.STEP, Fonts.REGULAR, Colors.TEXT1);
            t.setText(st[i]);
            steps.addView(t, TvViews.margins(Space.WAIT_STEP_NUM_GAP, 0, 0, 0));
        }
        content.addView(steps, center(WRAP, WRAP, Space.WAIT_SAY_TOP));
        qrNotice = TvViews.row(c);
        qrNotice.addView(TvViews.dot(c, Colors.AMBER, false), TvViews.lp(Space.DOT, Space.DOT));
        qrNoticeText = TvViews.text(c, Size.LEAD, Fonts.REGULAR, Colors.AMBER);
        qrNotice.addView(qrNoticeText, TvViews.margins(14, 0, 0, 0));
        content.addView(qrNotice, center(WRAP, WRAP, Space.WAIT_SAY_TOP));

        // ---- 第二行：「上次」（日常）/ 屏保提示（第一次）----
        last = TvViews.row(c);
        last.addView(infoIcon(c), TvViews.lp(Space.INFO_ICON, Space.INFO_ICON));
        lastText = TvViews.text(c, Size.LAST, Fonts.REGULAR, Colors.TEXT2);
        TvViews.tabular(lastText);
        last.addView(lastText, TvViews.margins(14, 0, 0, 0));
        content.addView(last, center(WRAP, WRAP, Space.WAIT_LAST_TOP));
        screensaver = TvViews.row(c);
        screensaver.addView(infoIcon(c), TvViews.lp(Space.INFO_ICON, Space.INFO_ICON));
        screensaver.addView(TvViews.keyLine(c, TvText.TV_WAIT_FIRST_SCREENSAVER, Size.LAST, Colors.TEXT2),
                TvViews.margins(14, 0, 0, 0));
        content.addView(screensaver, center(WRAP, WRAP, Space.WAIT_LAST_TOP));

        // ---- 没有二维码时：同一位置的说明框（启动中 / 没网 / 没地址 / 监听失败 / 播放功能卡住）----
        msgBox = TvViews.column(c);
        msgBox.setGravity(Gravity.CENTER);
        msgBox.setPadding(Space.WAIT_MSG_PAD, 0, Space.WAIT_MSG_PAD, 0);
        msgBox.setBackground(TvViews.round(Colors.WAIT_MSG_BG, Space.WAIT_MSG_RADIUS, 2, Colors.DIVIDER));
        msgTitle = TvViews.text(c, Size.MSG_TITLE, Fonts.BOLD, Colors.TEXT1);
        msgBox.addView(msgTitle, TvViews.lpWrap());
        msgLead = TvViews.text(c, Size.MSG_LEAD, Fonts.REGULAR, Colors.BODY);
        msgBox.addView(msgLead, TvViews.margins(0, 20, 0, 0));
        msgSub = TvViews.text(c, Size.MSG_LEAD, Fonts.REGULAR, Colors.BODY);
        msgBox.addView(msgSub, TvViews.margins(0, 6, 0, 0));
        // 监听失败：「重试」（唯一可聚焦控件，A17）；按钮外有 8 px 焦点环，算在 View 尺寸里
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
        LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(WRAP, Space.BUTTON_H + 2 * o);
        rp.topMargin = 38 - o;
        msgBox.addView(retry, rp);
        retryHint = TvViews.keyLine(c, TvText.TV_RETRY_HINT, Size.KEYS, Colors.TEXT2);
        msgBox.addView(retryHint, TvViews.margins(0, 22 - o, 0, 0));
        tech = TvViews.text(c, Size.TECH, Fonts.MONO, Colors.TEXT2);
        msgBox.addView(tech, TvViews.margins(0, 24, 0, 0));
        content.addView(msgBox, center(Space.WAIT_MSG_W, Space.QR_TILE_MAX, Space.WAIT_QR_TOP));

        // ---- 左下角：电视连的网络；下面一行是手动输入用的 IP（扫不了时才用，不抢眼）----
        LinearLayout foot = TvViews.column(c);
        netRow = TvViews.row(c);
        netLabel = TvViews.text(c, Size.LABEL, Fonts.REGULAR, Colors.TEXT2);
        netRow.addView(netLabel, TvViews.lpWrap());
        netName = TvViews.text(c, Size.LABEL, Fonts.REGULAR, Colors.BODY);
        netRow.addView(netName, TvViews.margins(Space.WAIT_FOOT_GAP, 0, 0, 0));
        foot.addView(netRow, new LinearLayout.LayoutParams(WRAP, Space.WAIT_FOOT_H));
        ipRow = TvViews.row(c);
        TextView ipLabel = TvViews.text(c, Size.LABEL, Fonts.REGULAR, Colors.TEXT2);
        ipLabel.setText(TvText.TV_IP_LABEL);
        ipRow.addView(ipLabel, TvViews.lpWrap());
        ip = TvViews.text(c, Size.LABEL, Fonts.REGULAR, Colors.BODY);
        TvViews.tabular(ip);
        ipRow.addView(ip, TvViews.lpWrap());
        foot.addView(ipRow, new LinearLayout.LayoutParams(WRAP, Space.WAIT_FOOT_H));
        content.addView(foot, TvViews.at(WRAP, WRAP, Gravity.BOTTOM | Gravity.START,
                Space.SAFE_X, 0, 0, Space.WAIT_FOOT_BOTTOM));

        // ---- 底行右：遥控器说明只留一句，全部说明在面板里 ----
        keysHead = TvViews.keyLine(c, TvText.TV_KEYS_HEAD, Size.KEYS, Colors.TEXT2);
        content.addView(keysHead, TvViews.at(WRAP, Space.WAIT_FOOT_H, Gravity.BOTTOM | Gravity.END,
                0, 0, Space.SAFE_X, Space.WAIT_FOOT_BOTTOM));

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
        dimName = TvViews.text(c, Size.DIM_NAME, Fonts.BOLD, dimText, Spacing.DIM_NAME);
        dimName.setMaxWidth(TvTokens.Dim.NAME_MAX_W);
        dimBox.addView(dimName, TvViews.margins(0, TvTokens.Dim.NAME_GAP, 0, 0));
        dimLayer.addView(dimBox, new FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER));
        dimLayer.setVisibility(View.GONE);
        content.addView(dimLayer, new FrameLayout.LayoutParams(MATCH, MATCH));
        // 还没绑定数据时也是一张完整的页（「正在准备…」）：从桌面点开、马上又跳到播放页时，可能先画出一帧
        bind(new State());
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

    /** 水平居中、离顶 top。 */
    private static FrameLayout.LayoutParams center(int w, int h, int top) {
        return TvViews.at(w, h, Gravity.TOP | Gravity.CENTER_HORIZONTAL, 0, top, 0, 0);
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

    /** 「记住的手机」：按 [下] 后代替面板里的说明（第 59 节）。面板开着时按键先给它。 */
    PhonesPage phones;

    private FrameLayout helpPanel(Context c) {
        FrameLayout panel = new FrameLayout(c);
        panel.setBackground(new LayerDrawable(new Drawable[] {panelBg()}));
        LinearLayout p = TvViews.column(c);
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
        // 「看记住的手机」和「按 … 关闭」
        phones = new PhonesPage(c, MirrorHub.PHONES, p);
        p.addView(phones.entry, TvViews.lpWrap());
        panel.addView(p, new FrameLayout.LayoutParams(MATCH, MATCH));
        panel.addView(phones.view, new FrameLayout.LayoutParams(MATCH, MATCH));
        panel.setVisibility(View.GONE);
        return panel;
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
            closeHelpNow();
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

    /** 暗场上的时钟（时间不可信时为 null，不显示）和电视名（带短号）。 */
    void bindDim(String clockText, String name, String code) {
        dimClock.setVisibility(clockText == null ? View.GONE : View.VISIBLE);
        if (clockText != null) TvViews.setText(dimClock, clockText);
        TvViews.setText(dimName, fitLabel(dimName, name, code, TvTokens.Dim.NAME_MAX_W));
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

    /** 变暗、切走：面板直接收起，下次从头开始。 */
    void closeHelpNow() {
        if (!helpOn) return;
        helpOn = false;
        help.animate().cancel();
        help.setVisibility(View.GONE);
        phones.reset();
        applyCenter();
    }

    /** A16：面板从右 40 px 平移 + 淡入 200 ms；关闭直接收起（150 ms 淡出）。淡出中又打开：从当前样子接着进场。 */
    void showHelp(boolean on) {
        if (on == helpOn) return;
        helpOn = on;
        applyCenter();
        help.animate().cancel();
        if (on) {
            phones.reset();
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

    /** 说明面板会盖住右边一截，露出来的半个二维码扫不了、三步也断成几截：面板开着时正中的码和下面两行都不显示。 */
    private void applyCenter() {
        for (View v : new View[] {qrBox, lead, steps, qrNotice, last, screensaver}) {
            v.setVisibility(centerOn.contains(v) && !helpOn ? View.VISIBLE : View.GONE);
        }
    }

    private void center(View v, boolean on) {
        if (on) centerOn.add(v);
        else centerOn.remove(v);
    }

    /**
     * 按 st 画整页。暗场开着时整页不动：变暗时停了换码、没有新码，跟着刷新的话，淡入那 1 秒里二维码会先变成
     * 「二维码马上就好」。叫醒的地方都会马上再刷新一次。
     */
    void bind(State st) {
        if (dimOn) return;
        phones.setNow(st.wallMs);
        boolean failed = st.page == Page.LISTEN_FAILED;
        boolean noNet = st.page == Page.NO_NETWORK;
        boolean waiting = st.page == Page.WAITING;
        // 时钟只在时间可信（联网）时显示
        clockBox.setVisibility(st.clock == null ? View.GONE : View.VISIBLE);
        if (st.clock != null) {
            TvViews.setText(clock, st.clock);
            TvViews.setText(date, st.date);
        }
        bindTvName(st.tvName, st.tvCode);

        // 正中：二维码，或同一位置的说明框
        boolean showQr = waiting && st.qr != null;
        qrView.setContent(showQr ? st.qr : null);
        center(qrBox, showQr);
        msgBox.setVisibility(showQr ? View.GONE : View.VISIBLE);
        if (!showQr) bindMessage(st);

        // 二维码下面两行
        boolean notice = showQr && st.qrScannedBy != null;
        boolean first = waiting && st.firstTime;
        center(lead, showQr && !notice && !first);
        center(steps, showQr && !notice && first);
        center(qrNotice, notice);
        if (notice) {
            TvViews.setText(qrNoticeText, st.qrScannedBy.isEmpty() ? TvText.TV_QR_SCANNED_NONAME
                    : TvViews.fitName(qrNoticeText.getPaint(), TvText.TV_QR_SCANNED, st.qrScannedBy, 0,
                            Space.NAME_MAX_SCANNED));
        }
        center(screensaver, first);
        // A18 / 检视 m4：没网时也保留「上次」（时间已按不可信省掉）
        boolean showLast = (waiting || noNet) && !st.firstTime && st.lastTemplate != null;
        center(last, showLast);
        if (showLast) {
            TvViews.setText(lastText, TvViews.fitName(lastText.getPaint(), st.lastTemplate, st.lastName, 0,
                    Space.NAME_MAX_LAST));
        }
        applyCenter();
        // 没显示重试按钮时不留焦点
        if (failed) bindRetry(st.retrying);
        else if (retry.isFocused()) retry.clearFocus();

        bindFoot(st, showQr);
        // 检视 TV-M4：监听失败时确认 = 重试，改说「按 菜单」
        TvViews.setKeyLine(keysHead, failed ? TvText.TV_KEYS_HEAD_MENU : TvText.TV_KEYS_HEAD, Size.KEYS, Colors.TEXT2);
    }

    /** 没有二维码时说明框里写什么。 */
    private void bindMessage(State st) {
        boolean failed = st.page == Page.LISTEN_FAILED;
        boolean noIp = st.page == Page.NO_NETWORK && st.net != null && st.net.obtaining;
        int color = Colors.RED;
        String title;
        String text;
        String sub = noIp ? TvText.TV_NOIP_SUB : null;
        switch (st.page) {
            case BOOTING:
                color = Colors.TEXT1;
                title = TvText.TV_BOOTING_EB;
                text = TvText.TV_BOOTING_LEAD;
                break;
            case LISTEN_FAILED:
                title = TvText.TV_LISTENFAIL_EB;
                // A17 / 检视 m3：主文按这一次失败的原因写（端口占用 / 没有权限 / 其他），原文仍在技术信息里
                text = TvText.listenFailLead(st.tech);
                break;
            case NO_NETWORK:
                title = noIp ? TvText.TV_NOIP_EB : TvText.TV_NONET_EB;
                text = noIp ? TvText.TV_NOIP_LEAD : TvText.TV_NONET_LEAD;
                break;
            case MEDIA_STUCK:
                title = TvText.TV_MEDIA_STUCK_EB;
                text = TvText.TV_MEDIA_STUCK_LEAD;
                sub = TvText.TV_MEDIA_STUCK_SUB;
                break;
            default:
                // 有网、在等手机，只是这一刻还没有码（刚叫醒、刚回到这一页）
                color = Colors.TEXT1;
                title = TvText.TV_QR_SOON;
                text = "";
                break;
        }
        msgTitle.setTextColor(color);
        TvViews.setText(msgTitle, title);
        TvViews.setText(msgLead, text);
        msgLead.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
        msgSub.setVisibility(sub == null ? View.GONE : View.VISIBLE);
        if (sub != null) TvViews.setText(msgSub, sub);
        retry.setVisibility(failed ? View.VISIBLE : View.GONE);
        retryHint.setVisibility(failed ? View.VISIBLE : View.GONE);
        boolean showTech = failed && st.tech != null && !st.tech.isEmpty();
        tech.setVisibility(showTech ? View.VISIBLE : View.GONE);
        if (showTech) TvViews.setText(tech, TvText.format(TvText.TV_TECH, st.tech));
    }

    /** 左下角：连的是哪个网络；有二维码时下面再写扫不了时手动输入的地址（没有二维码时输入了也连不上，不写）。 */
    private void bindFoot(State st, boolean showQr) {
        String ips = showQr ? WaitingPage.ipsText(st.ips) : null;
        netRow.setVisibility(st.net == null ? View.GONE : View.VISIBLE);
        if (st.net != null) {
            String net = st.net.template();
            TvViews.setText(netLabel, net == null ? TvText.TV_NET_NONE : TvText.TV_NET_LABEL);
            netName.setVisibility(net == null ? View.GONE : View.VISIBLE);
            if (net != null) {
                TvViews.setText(netName, TvViews.fitName(netName.getPaint(), net, st.net.ssid, Space.NET_MAX_W, 0));
            }
        }
        ipRow.setVisibility(ips == null ? View.GONE : View.VISIBLE);
        if (ips != null) TvViews.setText(ip, ips);
        // 只有一行时和右边的遥控器说明对齐
        int h = ips == null ? Space.WAIT_FOOT_H : Space.WAIT_FOOT_NET_H;
        if (netRow.getLayoutParams().height != h) {
            netRow.getLayoutParams().height = h;
            netRow.requestLayout();
        }
    }

    /** 电视名（带短号）：先 72 px，放不下降到 48 px，还放不下只截电视名、短号一直在。短号用琥珀色。 */
    private void bindTvName(String name, String code) {
        String key = name + '\u0000' + code;
        if (key.equals(nameKey)) return;
        nameKey = key;
        tvName.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, Size.TV_NAME);
        if (tvName.getPaint().measureText(label(name, code)) > Space.TV_NAME_MAX_W) {
            tvName.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, Size.TV_NAME_SMALL);
        }
        String text = fitLabel(tvName, name, code, Space.TV_NAME_MAX_W);
        SpannableString sp = new SpannableString(text);
        if (!code.isEmpty() && text.length() > code.length()) {
            sp.setSpan(new ForegroundColorSpan(Colors.AMBER), text.length() - code.length() - 1, text.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        tvName.setText(sp);
    }

    /** 和 {@link com.jinyule.mirror.proto.TvLabel#full} 同一种写法。 */
    private static String label(String name, String code) {
        return code.isEmpty() ? name : name.isEmpty() ? code : name + "-" + code;
    }

    /** 「电视名-短号」放进 maxW：放不下时只截电视名（短号是用来和手机上对照的，不能截掉）。 */
    private static String fitLabel(TextView t, String name, String code, int maxW) {
        if (code.isEmpty() || name.isEmpty()) return label(name, code);
        // 留 2 px：分段量宽和整段排版可能差零点几像素，差了会被 TextView 再省略一次、吃掉短号
        return TvViews.fitName(t.getPaint(), "{phone}-" + code, name, maxW - 2, 0);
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
