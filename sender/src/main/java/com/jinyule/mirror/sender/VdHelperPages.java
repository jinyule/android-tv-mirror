package com.jinyule.mirror.sender;

import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.res.ColorStateList;
import android.os.Build;
import android.os.Bundle;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.style.ForegroundColorSpan;
import android.view.Gravity;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import com.jinyule.mirror.sender.vd.ShizukuClient;
import com.jinyule.mirror.sender.vd.ShizukuStartWatch;
import com.jinyule.mirror.sender.vd.ShizukuStatus;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltin;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions.Result;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;

/**
 * 镜投助手设置页（V55–V58）、「不让配对过期」同意面板（V54）、隐私说明（V61）、配对通知示意（V60 夹具）
 * （IMPL-SPEC §12.10.8–§12.10.11；WP-P1-UI-B）。
 *
 * <p>整页画在 MainActivity 的「上层」（{@link MainActivity#showVdTop}），盖在首页和 UI-A 的二级页上面；
 * 下面那一页照常刷新，返回时原样露出来（§12.10.9「返回 = 回进来的那一页」）。面板和确认框是对话框窗口。
 *
 * <p>给别的包用的入口（公共跳转方法，UI-A 调）：{@link #entryLink()}、{@link #openManage()}、{@link #openShizuku()}、
 * {@link #openPrivacy()}、{@link #openConsent(Runnable)}；拿实例用 {@link MainActivity#vdHelper()}。
 */
final class VdHelperPages {
    private static final int REQ_SHIZUKU = 43;
    /** 子标题（§12.10.8：13 sp 600 text1）。 */
    private static final PhoneType.Style SUBSEC = new PhoneType.Style(13, PhoneType.SEMIBOLD, 0, 1.4f);
    /** 开关卡标题。 */
    private static final PhoneType.Style SWITCH_TITLE = PhoneType.SEG_TITLE;

    enum Page { MANAGE, SHIZUKU, NOTIF }

    /** 从哪里进来的：「投什么」面板进来的，退出时把面板再打开。 */
    private enum Origin { HOME, OPTIONS }

    private final MainActivity activity;
    private final PhoneUi ui;
    private final ShizukuClient shizuku;
    private final android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    private final VdBuiltinActions.Listener listener = s -> changed();
    private final ShizukuClient.Listener shizukuListener = s -> changed();
    private final Runnable tick = this::changed;
    private VdBuiltinActions actions;
    private VdHelperFixture fixture;

    private final List<Page> stack = new ArrayList<>();
    private Origin origin = Origin.HOME;
    private boolean resumed;
    private Object drawnKey;
    private ScrollView scroll;
    /** 进 V58 时 Shizuku 已经就绪：不自动关页（只在这一页里从没就绪变成就绪时才关页提示）。 */
    private boolean shizukuReadyAtOpen;

    private boolean autoBusy;
    /** autoBusy 时正在拨向的值。 */
    private boolean autoTarget;
    private boolean expiryBusy;
    private boolean unpairBusy;

    private Dialog consent;
    private LinearLayout consentBody;
    private boolean consentChecked;
    private boolean consentWorking;
    /** 面板的结果回调（检视 m2）：面板关掉、且「打开」的请求有了结果后回调一次，给最终开没开。 */
    private Consumer<Boolean> consentResult;
    /** 「打开」的请求还在等结果。 */
    private boolean consentInFlight;
    /** 这次面板里「打开」的结果；没点过为 null（关掉时按快照）。 */
    private Boolean consentOutcome;
    private Dialog privacy;
    private Dialog ask;

    VdHelperPages(MainActivity activity, PhoneUi ui) {
        this.activity = activity;
        this.ui = ui;
        this.shizuku = ShizukuClient.get(activity);
        this.actions = VdBuiltin.get(activity);
    }

    // ---------------- 对外 ----------------

    /** 当前用的引擎（夹具里是假的）。 */
    VdBuiltinActions actions() { return actions; }

    boolean open() { return !stack.isEmpty(); }

    /**
     * 「镜投助手设置」文字链接（Q7：「投什么」面板单独投选项卡下面；V10、V49、V52 页底也用它）。
     * 从面板里点：先关面板，返回时再打开。
     */
    View entryLink() {
        TextView link = ui.link(CopyVdHelper.VD_HM_ENTRY, "gear", true, false, v -> {
            if (activity.vdOptionsShowing()) {
                activity.closeVdOptionsNow();
                origin = Origin.OPTIONS;
                push(Page.MANAGE);
            } else {
                openManage();
            }
        });
        link.setPadding(ui.dp(4), 0, ui.dp(8), 0);
        return link;
    }

    /** 打开镜投助手设置页（V55）。 */
    void openManage() {
        if (stack.isEmpty()) origin = Origin.HOME;
        push(Page.MANAGE);
    }

    /** 打开「已经在用 Shizuku」（V58；首次设置页「遇到问题？」里的 {@code vd_hz_link} 也调这里）。 */
    void openShizuku() {
        if (stack.isEmpty()) origin = Origin.HOME;
        push(Page.SHIZUKU);
    }

    /** 打开「镜投助手是什么、安全吗」面板（V61；首次设置页 {@code vd_hx_link} 也调这里）。 */
    void openPrivacy() {
        if (privacy != null) return;
        LinearLayout body = ui.vbox();
        section(body, CopyVdHelper.VD_HX_WHAT_TITLE, CopyVdHelper.VD_HX_WHAT, 0);
        section(body, CopyVdHelper.VD_HX_DOES_TITLE, CopyVdHelper.VD_HX_DOES, 14);
        section(body, CopyVdHelper.VD_HX_SAFE_TITLE, CopyVdHelper.VD_HX_SAFE, 14);
        section(body, CopyVdHelper.VD_HX_OFF_TITLE, CopyVdHelper.VD_HX_OFF, 14);
        body.addView(ui.btn2(CopyVdHelper.VD_HX_CLOSE, false, v -> Overlays.dismissAnimated(privacy)),
                ui.topMargin(PhoneUi.fillW(), 12));
        Dialog d = Overlays.sheet(activity, ui, CopyVdHelper.VD_HX_TITLE, "shield", null, body);
        privacy = d;
        d.setOnDismissListener(x -> {
            if (privacy == x) privacy = null;
        });
    }

    /**
     * 打开「不让配对过期？」同意面板（V54）。拨开开关 = 打开面板，面板里确认才算数；按返回、点遮罩、点「先不用」都不改。
     * {@code onClosed} 在面板关掉时回调（按快照重画开关）。
     */
    void openConsent(Runnable onClosed) {
        Consumer<Boolean> onResult = onClosed == null ? null : ok -> onClosed.run();
        openConsent(onResult);
    }

    /**
     * 同上，V10 的开关卡（UI-A）用这个：{@code onResult} 给最终开没开（检视 m2）。点了「打开」后面板被提前关掉（返回键、下拉），
     * 也等引擎回了结果再回调，不在关面板那一刻读可能还没更新的快照。
     */
    void openConsent(Consumer<Boolean> onResult) {
        if (consent != null) return;
        consentChecked = fixture != null && fixture.consentChecked();
        consentWorking = fixture != null && fixture.consentWorking();
        consentResult = onResult;
        consentInFlight = false;
        consentOutcome = null;
        if (fixture == null) actions.refreshNoExpiry();
        consentBody = ui.vbox();
        renderConsent();
        Dialog d = Overlays.sheet(activity, ui, CopyVdHelper.VD_HC_TITLE, "shield", null, consentBody);
        consent = d;
        d.setOnDismissListener(x -> {
            if (consent != x) return;
            consent = null;
            consentBody = null;
            drawnKey = null;
            changed();
            if (!consentInFlight) deliverConsent();
        });
    }

    /** 面板结果回调一次：点过「打开」用它的结果，否则按快照（系统里已设置 = 开着）。 */
    private void deliverConsent() {
        Consumer<Boolean> result = consentResult;
        consentResult = null;
        if (result == null) return;
        result.accept(consentOutcome != null ? consentOutcome : snapshot().noExpiryOn());
    }

    /** V59「重新准备」：按选路准备（引擎幂等）；就绪后不自动重新开始投屏，留在首页（§12.10.7）。 */
    void prepareFromCard() {
        actions.prepare(VdBuiltinActions.Trigger.USER_RETRY);
    }

    boolean back() {
        if (stack.isEmpty()) return false;
        stack.remove(stack.size() - 1);
        if (stack.isEmpty()) {
            closeLayer();
        } else {
            drawnKey = null;
            render(true);
        }
        return true;
    }

    /** 关掉整个上层（不管开了几层）。 */
    void closeAll() {
        if (stack.isEmpty()) return;
        stack.clear();
        closeLayer();
    }

    void resume() {
        resumed = true;
        actions.addListener(listener);
        shizuku.addListener(shizukuListener);
        if (fixture == null && top() == Page.MANAGE) actions.refreshNoExpiry();
        drawnKey = null;
        changed();
    }

    void pause() {
        resumed = false;
        actions.removeListener(listener);
        shizuku.removeListener(shizukuListener);
        main.removeCallbacks(tick);
    }

    void save(Bundle out) {
        if (fixture != null) out.putString("vdHelperFixture", fixture.key());
        if (stack.isEmpty()) return;
        String[] pages = new String[stack.size()];
        for (int i = 0; i < pages.length; i++) pages[i] = stack.get(i).name();
        out.putStringArray("vdHelperPages", pages);
        out.putString("vdHelperOrigin", origin.name());
    }

    /** 恢复页面栈（不恢复对话框：面板关掉 = 不改，安全）。 */
    void restore(Bundle state) {
        String[] pages = state.getStringArray("vdHelperPages");
        if (pages == null || pages.length == 0) return;
        stack.clear();
        for (String p : pages) stack.add(Page.valueOf(p));
        origin = Origin.valueOf(state.getString("vdHelperOrigin", Origin.HOME.name()));
        drawnKey = null;
        render(true);
    }

    /** 保存下来的夹具键（MainActivity 恢复时用）。 */
    static String savedFixture(Bundle state) {
        return state.getString("vdHelperFixture");
    }

    void destroy() {
        dropDialogs();
        main.removeCallbacks(tick);
    }

    /** 立即关掉面板和确认框（对话框的关闭回调是异步的，字段先清掉，免得紧接着再开时以为还开着）。 */
    private void dropDialogs() {
        Dialog c = consent;
        consent = null;
        consentBody = null;
        consentResult = null;
        consentInFlight = false;
        Overlays.dismissNow(c);
        Dialog p = privacy;
        privacy = null;
        Overlays.dismissNow(p);
        Dialog a = ask;
        ask = null;
        Overlays.dismissNow(a);
    }

    /** debug 夹具（V54–V61）；null = 回到真实状态。 */
    void test(VdHelperFixture sample) {
        dropDialogs();
        closeAll();
        actions.removeListener(listener);
        fixture = sample;
        actions = sample == null ? VdBuiltin.get(activity) : VdHelperFake.onMain(sample.state());
        if (resumed) actions.addListener(listener);
        autoBusy = expiryBusy = unpairBusy = false;
        if (sample == null) return;
        switch (sample.kind) {
            case V54: push(Page.MANAGE); openConsent((Runnable) null); break;
            case V55: push(Page.MANAGE); break;
            case V56: push(Page.MANAGE); stop(); break;
            case V57: push(Page.MANAGE); askUnpair(); break;
            case V58: push(Page.SHIZUKU); break;
            case V60: push(Page.NOTIF); break;
            case V61: push(Page.MANAGE); openPrivacy(); break;
            default: break;
        }
    }

    // ---------------- 状态 ----------------

    private Page top() {
        return stack.isEmpty() ? null : stack.get(stack.size() - 1);
    }

    private VdBuiltinSnapshot snapshot() {
        return actions.snapshot();
    }

    private ShizukuClient.Snapshot shizukuSnapshot() {
        if (fixture != null) {
            return new ShizukuClient.Snapshot(0, fixture.kind == VdHelperFixture.Case.V58 ? fixture.shizuku()
                    : fixture.shizukuReady() ? ShizukuStatus.READY : ShizukuStatus.NOT_RUNNING,
                    fixture.shizukuPhase(), -1, 0, 0);
        }
        return shizuku.snapshot(shizuku.now());
    }

    private boolean shizukuReady(ShizukuClient.Snapshot s) {
        return s.status.ready() && s.phase != ShizukuStartWatch.Phase.CONFIRMING;
    }

    private VdHelperUi.Brand brand() {
        return fixture != null ? fixture.brand() : VdHelperUi.brand(Build.MANUFACTURER);
    }

    /** 正在单独投的 App 名（V56 用）；没在单独投为 null。 */
    private String castingApp() {
        VdUi.Live live = activity.vdLive();
        return live == null ? null : live.app.label;
    }

    private void changed() {
        if (consentBody != null) renderConsent();
        if (!resumed || stack.isEmpty()) return;
        render(false);
    }

    private void push(Page page) {
        if (top() == page) return;
        stack.add(page);
        if (page == Page.SHIZUKU) shizukuReadyAtOpen = shizukuReady(shizukuSnapshot());
        if (page == Page.MANAGE && fixture == null) actions.refreshNoExpiry();
        drawnKey = null;
        render(true);
    }

    private void closeLayer() {
        main.removeCallbacks(tick);
        drawnKey = null;
        scroll = null;
        activity.showVdTop(null);
        activity.refreshStatus();
        if (origin == Origin.OPTIONS) {
            origin = Origin.HOME;
            activity.showVdOptions();
        }
    }

    private void render(boolean fresh) {
        Page page = top();
        if (page == null) return;
        switch (page) {
            case MANAGE: renderManage(fresh); break;
            case SHIZUKU: renderShizuku(fresh); break;
            case NOTIF: renderNotif(fresh); break;
        }
    }

    // ---------------- V55 镜投助手设置页 ----------------

    private void renderManage(boolean fresh) {
        VdBuiltinSnapshot s = snapshot();
        ShizukuClient.Snapshot z = shizukuSnapshot();
        boolean zReady = shizukuReady(z);
        VdHelperUi.StateCard card = VdHelperUi.stateCard(s, zReady);
        VdHelperUi.Toggle auto = VdHelperUi.auto(s, brand(), autoBusy ? autoTarget : null);
        VdHelperUi.Toggle expire = VdHelperUi.expire(s);
        String cardSub = VdHelperUi.cardSub(card, s);
        Object key = Arrays.asList(Page.MANAGE, card, cardSub, auto.on, auto.enabled, auto.sub, auto.hint, expire.on, expire.sub,
                VdHelperUi.expireVisible(s), VdHelperUi.stopVisible(s), VdHelperUi.unpairVisible(s), autoBusy,
                expiryBusy, unpairBusy, consent != null);
        if (!fresh && Objects.equals(key, drawnKey)) return;
        drawnKey = key;

        LinearLayout content = page(CopyVdHelper.VD_HM_TITLE, fresh);
        content.addView(stateCard(card, cardSub), PhoneUi.fillW());
        content.addView(switchCard(CopyVdHelper.VD_HM_AUTO_TITLE, auto, autoBusy, this::toggleAuto, false),
                ui.topMargin(PhoneUi.fillW(), 12));
        if (VdHelperUi.expireVisible(s)) {
            // 面板开着时开关先显示为「要开」，面板关掉（没确认）就拨回关（§12.10.8）
            VdHelperUi.Toggle shown = consent != null && !expire.on
                    ? new VdHelperUi.Toggle(true, true, expire.sub, null) : expire;
            content.addView(switchCard(CopyVdHelper.VD_HM_EXPIRE_TITLE, shown, expiryBusy, this::toggleExpire, false),
                    ui.topMargin(PhoneUi.fillW(), 10));
        }
        LinearLayout group = ui.group();
        if (VdHelperUi.stopVisible(s)) {
            group.addView(ui.row(ui.iconBox("stop", false, false), CopyVdHelper.VD_HM_STOP, CopyVdHelper.VD_HM_STOP_SUB,
                    null, false, true, v -> stop()));
        }
        group.addView(ui.row(ui.iconBox("bolt", false, false), CopyVdHelper.VD_HM_SHIZUKU,
                CopyVdHelper.VD_HM_SHIZUKU_SUB, ui.chevron(false), false, true, v -> push(Page.SHIZUKU)));
        group.addView(ui.row(ui.iconBox("shield", false, false), CopyVdHelper.VD_HX_LINK, null, ui.chevron(false),
                false, true, v -> openPrivacy()));
        content.addView(group, ui.topMargin(PhoneUi.fillW(), 16));
        if (VdHelperUi.unpairVisible(s)) content.addView(dangerRow(), ui.topMargin(PhoneUi.fillW(), 24));
    }

    /** 状态卡（§12.10.3）：同设置成功卡尺寸，左侧圆按状态换，标题 16 sp 600，副文 13 sp text2，可带卡内按钮。 */
    private View stateCard(VdHelperUi.StateCard card, String sub) {
        LinearLayout box = ui.hbox();
        box.setGravity(Gravity.TOP);
        box.setPadding(ui.dp(16), ui.dp(18), ui.dp(16), ui.dp(18));
        boolean ok = card.badge == VdHelperUi.Badge.OK;
        box.setBackground(ui.rect(ui.c.surface1, 14, ok ? ui.c.amberLine : ui.c.line, 1));
        FrameLayout badge = new FrameLayout(activity);
        switch (card.badge) {
            case OK:
                badge.setBackground(ui.rect(ui.c.amber, 16));
                badge.addView(ui.icon("check", 18, ui.c.ink), centered(18));
                break;
            case ATTENTION:
                badge.setBackground(ui.rect(ui.c.amberSoft, 16));
                badge.addView(ui.icon("info", 18, ui.c.amberText), centered(18));
                break;
            case BUSY:
                badge.setBackground(ui.rect(ui.c.surface2, 16));
                badge.addView(spinner(18, ui.c.amber), centered(18));
                break;
            default:
                badge.setBackground(ui.rect(ui.c.surface2, 16));
                badge.addView(ui.icon("power", 18, ui.c.text2), centered(18));
                break;
        }
        box.addView(badge, PhoneUi.lp(ui.dp(32), ui.dp(32)));
        LinearLayout words = ui.vbox();
        TextView title = ui.text(card.title, PhoneType.VD_OK_TITLE, ui.c.text1);
        words.addView(title);
        if (sub != null) {
            boolean failed = card == VdHelperUi.StateCard.FAILED;
            words.addView(ui.text(sub, PhoneType.NOTICE_BODY, failed ? ui.c.amberText : ui.c.text2),
                    ui.topMargin(PhoneUi.fillW(), 2));
        }
        if (card.button != null) {
            TextView button = ui.nbtn(card.button, v -> stateAction(card.action));
            if (card.action != VdHelperUi.CardAction.PREPARE) {
                button.setTextColor(ui.c.ink);
                ui.clickable(button, ui.rect(ui.c.amber, 22), 22, v -> stateAction(card.action));
            }
            words.addView(button, ui.topMargin(PhoneUi.wrap(), 10));
        }
        LinearLayout.LayoutParams wp = PhoneUi.weight1();
        wp.leftMargin = ui.dp(12);
        box.addView(words, wp);
        box.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        return box;
    }

    private void stateAction(VdHelperUi.CardAction action) {
        if (fixture != null && action != VdHelperUi.CardAction.PREPARE) return;
        switch (action) {
            case PREPARE: actions.prepare(VdBuiltinActions.Trigger.USER_RETRY); break;
            case REPAIR: closeAll(); activity.openBuiltinSetup(true); break;
            case SETUP: closeAll(); activity.openBuiltinSetup(false); break;
            default: break;
        }
    }

    /**
     * 开关卡（§12.10.3：沿用 §3.1.11 开关行，加一行副文 12.5 sp text2，可两行）。读屏当作开关读；
     * 不可拨时开关半透明、整行不可点；正在做时开关换成转圈。
     */
    private View switchCard(String title, VdHelperUi.Toggle t, boolean busy, Runnable action, boolean emphasized) {
        LinearLayout row = ui.hbox();
        row.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
        row.setMinimumHeight(ui.dp(64));
        LinearLayout labels = ui.vbox();
        labels.addView(ui.text(title, SWITCH_TITLE, ui.c.text1));
        labels.addView(ui.text(t.sub, PhoneType.HELP, ui.c.text2), ui.topMargin(PhoneUi.fillW(), 3));
        if (t.hint != null) labels.addView(ui.text(t.hint, PhoneType.HELP, ui.c.amberText),
                ui.topMargin(PhoneUi.fillW(), 4));
        LinearLayout.LayoutParams bounds = PhoneUi.weight1();
        bounds.rightMargin = ui.dp(12);
        row.addView(labels, bounds);
        View right;
        if (busy) {
            FrameLayout f = new FrameLayout(activity);
            f.addView(spinner(20, ui.c.amber), centered(20));
            f.setLayoutParams(PhoneUi.lp(ui.dp(46), ui.dp(28)));
            right = f;
        } else {
            right = ui.toggle(t.on);
            if (!t.enabled) right.setAlpha(.4f);
        }
        row.addView(right);
        android.graphics.drawable.Drawable bg = ui.rect(ui.c.surface1, 14, emphasized ? ui.c.amberLine : ui.c.line, 1);
        if (t.enabled && !busy) ui.clickable(row, bg, 14, v -> action.run());
        else row.setBackground(bg);
        row.setSelected(t.on);
        boolean enabled = t.enabled && !busy;
        row.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName("android.widget.Switch");
                info.setCheckable(true);
                info.setChecked(t.on);
                info.setEnabled(enabled);
            }
        });
        return row;
    }

    /** 危险行「解除配对」（§12.10.3）：列表行，标题 red 600，副文 text2。 */
    private View dangerRow() {
        LinearLayout group = ui.group();
        LinearLayout row = ui.hbox();
        row.setMinimumHeight(ui.dp(64));
        row.setPadding(ui.dp(16), ui.dp(12), ui.dp(12), ui.dp(12));
        LinearLayout words = ui.vbox();
        words.addView(ui.text(CopyVdHelper.VD_HM_UNPAIR, PhoneType.ROW_TITLE, ui.c.red));
        words.addView(ui.text(CopyVdHelper.VD_HM_UNPAIR_SUB, PhoneType.ROW_SUB, ui.c.text2),
                ui.topMargin(PhoneUi.fillW(), 2));
        row.addView(words, PhoneUi.weight1());
        if (unpairBusy) {
            row.addView(spinner(20, ui.c.red), PhoneUi.lp(ui.dp(20), ui.dp(20)));
            row.setEnabled(false);
        } else {
            ui.clickable(row, ui.rect(0, 0), 0, v -> askUnpair());
        }
        group.addView(row);
        return group;
    }

    private void toggleAuto() {
        if (autoBusy || fixture != null && fixture.kind != VdHelperFixture.Case.V55) return;
        boolean on = !VdHelperUi.auto(snapshot(), brand()).on;
        autoBusy = true;
        autoTarget = on;
        render(false);
        actions.setAutoPrepare(on, r -> {
            autoBusy = false;
            String text = VdHelperUi.autoSnack(r, on, VdHelperUi.auto(snapshot(), brand()));
            if (text != null) activity.showSnack(text, "alert", 4000);
            drawnKey = null;
            changed();
        });
    }

    private void toggleExpire() {
        if (expiryBusy) return;
        if (!VdHelperUi.expire(snapshot()).on) {
            openConsent((Runnable) null);
            return;
        }
        // 撤销不再确认（§12.10.8）
        expiryBusy = true;
        render(false);
        actions.setNoExpiry(false, r -> {
            expiryBusy = false;
            activity.showSnack(VdHelperUi.expirySnack(false, r), r == Result.OK ? "check" : "alert",
                    r == Result.OK ? 3000 : 4000);
            drawnKey = null;
            changed();
        });
    }

    /** 停止镜投助手（§12.10.9 第 4 条）：单独投中先确认（V56），确认后先停投屏再停助手。 */
    private void stop() {
        String app = castingApp();
        if (VdHelperUi.stopNeedsConfirm(app)) {
            Overlays.dismissNow(ask);
            ask = Overlays.confirm(activity, ui, CopyVdHelper.VD_HM_STOP_ASK_TITLE, VdHelperUi.stopAskBody(app),
                    CopyVdHelper.VD_HM_STOP_ASK_OK, CopyVdHelper.VD_HM_CANCEL, true,
                    () -> activity.stopCastThen(this::stopHelper));
            return;
        }
        stopHelper();
    }

    private void stopHelper() {
        actions.stopHelper(r -> {
            if (r == Result.OK) activity.showSnack(CopyVdHelper.VD_HM_SNACK_STOPPED, "check", 3000);
        });
    }

    /** V57 解除配对确认；确认后先停投屏，再交给引擎按顺序收回（§12.10.9）。 */
    private void askUnpair() {
        Overlays.dismissNow(ask);
        ask = Overlays.confirm(activity, ui, CopyVdHelper.VD_HM_UNPAIR_TITLE,
                CopyVdHelper.VD_HM_UNPAIR_BODY + "\n\n" + CopyVdHelper.VD_HM_UNPAIR_BODY2, CopyVdHelper.VD_HM_UNPAIR_OK,
                CopyVdHelper.VD_HM_CANCEL, true, () -> {
                    unpairBusy = true;
                    render(false);
                    activity.stopCastThen(() -> actions.unpair(r -> {
                        unpairBusy = false;
                        activity.showSnack(VdHelperUi.unpairSnack(r), r == Result.OK ? "check" : "info",
                                r == Result.OK ? 3000 : 6000);
                        drawnKey = null;
                        changed();
                    }));
                });
    }

    // ---------------- V54 同意面板 ----------------

    private void renderConsent() {
        LinearLayout body = consentBody;
        if (body == null) return;
        body.removeAllViews();
        VdBuiltinSnapshot s = snapshot();
        boolean already = VdHelperUi.consentAlreadySet(s) && !consentWorking;
        body.addView(ui.text(marked(CopyVdHelper.VD_HC_LEAD), PhoneType.DIALOG_BODY, ui.c.text2), PhoneUi.fillW());
        section(body, CopyVdHelper.VD_HC_GOOD_TITLE, CopyVdHelper.VD_HC_GOOD, 14);
        section(body, CopyVdHelper.VD_HC_COST_TITLE, CopyVdHelper.VD_HC_COST, 12);
        section(body, CopyVdHelper.VD_HC_UNDO_TITLE, CopyVdHelper.VD_HC_UNDO, 12);
        if (already) {
            // POC 修订 2：系统里本来就是不过期，不用再确认
            LinearLayout note = ui.hbox();
            note.setGravity(Gravity.TOP);
            note.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
            note.setBackground(ui.rect(ui.c.amberSoft, 12));
            LinearLayout.LayoutParams ip = PhoneUi.lp(ui.dp(18), ui.dp(18));
            ip.topMargin = ui.dp(2);
            note.addView(ui.icon("check", 18, ui.c.amberText), ip);
            LinearLayout.LayoutParams tp = PhoneUi.weight1();
            tp.leftMargin = ui.dp(10);
            note.addView(ui.text(CopyVdHelper.VD_HC_SYSTEM, PhoneType.DIALOG_BODY, ui.c.text1), tp);
            body.addView(note, ui.topMargin(PhoneUi.fillW(), 16));
            body.addView(ui.btn2(CopyVdHelper.VD_HC_SYSTEM_OK, false, v -> Overlays.dismissAnimated(consent)),
                    ui.topMargin(PhoneUi.fillW(), 12));
            return;
        }
        body.addView(checkRow(), ui.topMargin(PhoneUi.fillW(), 14));
        body.addView(consentOk(), ui.topMargin(PhoneUi.fillW(), 12));
        body.addView(ui.btn2(CopyVdHelper.VD_HC_CANCEL, false, v -> Overlays.dismissAnimated(consent)));
    }

    /** 复选框行（§12.10.3）：左 22 dp 方框，选中 amber 底 + ink 对勾；整行可点，最小高 48。 */
    private View checkRow() {
        LinearLayout row = ui.hbox();
        row.setGravity(Gravity.TOP);
        row.setMinimumHeight(ui.dp(48));
        row.setPadding(ui.dp(4), ui.dp(12), ui.dp(4), ui.dp(12));
        FrameLayout box = new FrameLayout(activity);
        if (consentChecked) {
            box.setBackground(ui.rect(ui.c.amber, 6));
            box.addView(ui.icon("check", 15, ui.c.ink), centered(15));
        } else {
            box.setBackground(ui.rect(0, 6, ui.c.text3, 1.5f));
        }
        LinearLayout.LayoutParams bp = PhoneUi.lp(ui.dp(22), ui.dp(22));
        bp.topMargin = ui.dp(1);
        row.addView(box, bp);
        LinearLayout.LayoutParams tp = PhoneUi.weight1();
        tp.leftMargin = ui.dp(12);
        row.addView(ui.text(CopyVdHelper.VD_HC_CHECK, PhoneType.DIALOG_BODY, ui.c.text1), tp);
        if (consentWorking) {
            row.setAlpha(.6f);
        } else {
            ui.clickable(row, ui.rect(0, 12), 12, v -> {
                consentChecked = !consentChecked;
                renderConsent();
            });
        }
        row.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName("android.widget.CheckBox");
                info.setCheckable(true);
                info.setChecked(consentChecked);
            }
        });
        return row;
    }

    /** 主按钮「不让配对过期」：没勾时不可点（40% 不透明）；确认后转圈「正在设置…」。 */
    private View consentOk() {
        boolean enabled = VdHelperUi.consentOkEnabled(consentChecked, consentWorking);
        LinearLayout b = ui.hbox();
        b.setGravity(Gravity.CENTER);
        b.setMinimumHeight(ui.dp(48));
        if (consentWorking) b.addView(spinner(18, ui.c.ink), PhoneUi.lp(ui.dp(18), ui.dp(18)));
        TextView label = ui.text(consentWorking ? CopyVdHelper.VD_HC_WORKING : CopyVdHelper.VD_HC_OK,
                PhoneType.DIALOG_BTN, ui.c.ink);
        LinearLayout.LayoutParams lp = PhoneUi.wrap();
        if (consentWorking) lp.leftMargin = ui.dp(8);
        b.addView(label, lp);
        android.graphics.drawable.Drawable bg = ui.rect(ui.c.amber, 24);
        if (enabled) ui.clickable(b, bg, 24, v -> confirmConsent());
        else b.setBackground(bg);
        b.setAlpha(enabled || consentWorking ? 1f : .4f);
        b.setEnabled(enabled);
        b.setContentDescription(label.getText());
        return b;
    }

    private void confirmConsent() {
        if (consentWorking || !consentChecked) return;
        consentWorking = true;
        renderConsent();
        if (fixture != null && fixture.kind == VdHelperFixture.Case.V54) return;
        consentInFlight = true;
        actions.setNoExpiry(true, r -> {
            consentWorking = false;
            consentInFlight = false;
            consentOutcome = r == Result.OK;
            // 成功后快照里也是「不过期」：别把面板重画成「系统里已设置」
            if (r == Result.OK) consentBody = null;
            activity.showSnack(VdHelperUi.expirySnack(true, r), r == Result.OK ? "check" : "alert",
                    r == Result.OK ? 3000 : 4000);
            // 成功或失败都关面板：失败时开关拨回关（§12.10.8 确认后第 2、3 条）
            if (consent != null) Overlays.dismissAnimated(consent);
            else deliverConsent(); // 面板已经被关掉了，结果到了再回调
        });
    }

    // ---------------- V58 已经在用 Shizuku ----------------

    private void renderShizuku(boolean fresh) {
        ShizukuClient.Snapshot z = shizukuSnapshot();
        boolean denied = z.status == ShizukuStatus.PERMISSION_DENIED || fixture == null && shizuku.lastPermissionDenied();
        if (fixture == null && !shizukuReadyAtOpen && shizukuReady(z)) {
            shizukuBecameReady();
            return;
        }
        scheduleTick(z);
        Object key = Arrays.asList(Page.SHIZUKU, z.status, z.phase, denied);
        if (!fresh && Objects.equals(key, drawnKey)) return;
        drawnKey = key;
        LinearLayout content = page(CopyVdHelper.VD_HZ_TITLE, fresh);
        content.addView(lead(CopyVdHelper.VD_HZ_LEAD), PhoneUi.fillW());
        if (z.status == ShizukuStatus.NOT_INSTALLED) {
            LinearLayout card = ui.vbox();
            card.setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(16));
            card.setBackground(ui.rect(ui.c.surface1, 14, ui.c.line, 1));
            card.addView(ui.text(CopyVdHelper.VD_HZ_NONE, PhoneType.NOTICE_BODY, ui.c.text1), PhoneUi.fillW());
            TextView button = ui.nbtn(CopyVdHelper.VD_HZ_BACK, v -> useBuiltin());
            button.setTextColor(ui.c.ink);
            ui.clickable(button, ui.rect(ui.c.amber, 22), 22, v -> useBuiltin());
            card.addView(button, ui.topMargin(PhoneUi.wrap(), 12));
            content.addView(card, ui.topMargin(PhoneUi.fillW(), 16));
        } else {
            int current = z.status.ready() ? 3 : z.status == ShizukuStatus.NEED_PERMISSION || denied ? 2 : 1;
            LinearLayout steps = ui.group();
            steps.setPadding(ui.dp(14), ui.dp(2), ui.dp(14), ui.dp(2));
            // 启动判定只用「等待中 / 确认中」两档，不出 V32 / V33 的重新配对卡（§12.10.9）
            String body1 = z.phase == ShizukuStartWatch.Phase.WAITING ? Copy.VD_START_WAITING
                    : z.phase == ShizukuStartWatch.Phase.CONFIRMING ? Copy.VD_START_CONFIRMING : CopyVdHelper.VD_HZ1_BODY;
            String button1 = z.phase == ShizukuStartWatch.Phase.CONFIRMING ? null : Copy.VD_REACT2_BTN;
            steps.addView(step(1, current, false, CopyVdHelper.VD_HZ1_TITLE, body1, button1, this::startShizuku));
            steps.addView(step(2, current, denied, Copy.VD_STEP5_TITLE, denied ? Copy.VD_STEP5_DENIED : Copy.VD_STEP5_BODY,
                    denied ? Copy.VD_STEP5_RETRY : Copy.VD_STEP5_BTN, this::grantShizuku));
            content.addView(steps, ui.topMargin(PhoneUi.fillW(), 16));
        }
        content.addView(ui.tip("info", CopyVdHelper.VD_HZ_NOTE), ui.topMargin(PhoneUi.fillW(), 12));
    }

    /**
     * 两步都好：关页，轻提示。从首次设置页「遇到问题？」进来的，下面的首次设置页也收掉（已经能用 Shizuku 单独投了；
     * 检视 m8），由 VdPages.builtinDone 按「接着投屏 / 去选 App」收尾。
     */
    void shizukuBecameReady() {
        back();
        activity.showSnack(CopyVdHelper.VD_HZ_SNACK_OK, "check", 3000);
        activity.finishBuiltinSetupIfOpen();
    }

    private void scheduleTick(ShizukuClient.Snapshot z) {
        main.removeCallbacks(tick);
        if (fixture != null || !resumed || z.recheckIn < 0) return;
        main.postDelayed(tick, Math.max(1, z.recheckIn));
    }

    /** 「用镜投自带的方式」：配对过就回上一页；没配对过去首次设置页。 */
    private void useBuiltin() {
        if (fixture != null) return;
        if (snapshot().paired() && stack.size() > 1) {
            back();
            return;
        }
        closeAll();
        if (!snapshot().paired()) activity.openBuiltinSetup(false);
    }

    private void startShizuku() {
        if (fixture != null) return;
        Intent intent = activity.getPackageManager().getLaunchIntentForPackage(ShizukuClient.MANAGER_PACKAGE);
        boolean launched = false;
        if (intent != null) {
            try {
                activity.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                launched = true;
            } catch (ActivityNotFoundException | SecurityException ignored) {
                launched = false;
            }
        }
        if (!launched) {
            activity.showSnack(Copy.VD_SNACK_NO_SHIZUKU, "alert", 4000);
            return;
        }
        shizuku.watch().tryStart(shizuku.now());
        changed();
    }

    private void grantShizuku() {
        if (fixture == null) shizuku.requestPermission(REQ_SHIZUKU);
    }

    /** 步骤行（同首次设置页 §12.2 样式：序号圈、当前步展开说明和按钮，已完成打勾）。 */
    private View step(int index, int current, boolean error, String title, String body, String label, Runnable action) {
        boolean active = index == current;
        boolean complete = index < current;
        LinearLayout row = ui.hbox();
        row.setGravity(Gravity.TOP);
        row.setPadding(0, ui.dp(14), 0, ui.dp(14));
        TextView number = ui.text(complete ? "✓" : Integer.toString(index), PhoneType.ROW_ADDR,
                complete ? ui.c.amberText : active ? error ? ui.c.red : ui.c.ink : ui.c.text2);
        number.setGravity(Gravity.CENTER);
        number.setBackground(ui.rect(complete ? ui.c.surface2 : active && !error ? ui.c.amber : 0, 13,
                active && error ? ui.c.red : ui.c.line2, active && !error || complete ? 0 : 1.5f));
        row.addView(number, PhoneUi.lp(ui.dp(26), ui.dp(26)));
        LinearLayout words = ui.vbox();
        words.addView(ui.text(title, active ? PhoneType.VD_STEP_TITLE : PhoneType.VD_STEP_TITLE_DIM,
                active ? ui.c.text1 : ui.c.text2));
        if (active) {
            words.addView(ui.text(marked(body, error ? ui.c.red : ui.c.text1), PhoneType.VD_STEP_BODY,
                    error ? ui.c.red : ui.c.text2), ui.topMargin(PhoneUi.fillW(), 3));
            if (label != null) {
                TextView button = ui.nbtn(label, v -> action.run());
                button.setTextColor(ui.c.ink);
                ui.clickable(button, ui.rect(ui.c.amber, 22), 22, v -> action.run());
                words.addView(button, ui.topMargin(PhoneUi.wrap(), 10));
            }
        }
        LinearLayout.LayoutParams p = PhoneUi.weight1();
        p.leftMargin = ui.dp(12);
        row.addView(words, p);
        return row;
    }

    // ---------------- V60 配对通知示意（只给夹具） ----------------

    private void renderNotif(boolean fresh) {
        if (!fresh && drawnKey != null) return;
        VdHelperFixture.Notif n = fixture == null ? VdHelperFixture.Notif.QUIET : fixture.notif();
        drawnKey = n;
        LinearLayout content = page(VdHelperFixture.NOTIF_PAGE_TITLE, fresh);
        LinearLayout shade = ui.vbox();
        shade.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(12));
        shade.setBackground(ui.rect(ui.c.bg, 14, ui.c.line2, 1));
        LinearLayout head = ui.hbox();
        head.addView(ui.text(Copy.VD_SKETCH_HEAD, PhoneType.VD_STEP_NOTE, ui.c.text3), PhoneUi.weight1());
        View handle = new View(activity);
        handle.setBackground(ui.rect(ui.c.line2, 2));
        head.addView(handle, PhoneUi.lp(ui.dp(28), ui.dp(4)));
        shade.addView(head, PhoneUi.fillW());

        LinearLayout card = ui.vbox();
        card.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(12));
        card.setBackground(ui.rect(ui.c.surface2, 12));
        LinearLayout app = ui.hbox();
        FrameLayout dot = new FrameLayout(activity);
        dot.setBackground(ui.rect(ui.c.amberSoft, 9));
        ImageView stat = new ImageView(activity);
        stat.setImageResource(R.drawable.ic_notify);
        stat.setImageTintList(ColorStateList.valueOf(ui.c.amberText));
        dot.addView(stat, centered(12));
        app.addView(dot, PhoneUi.lp(ui.dp(18), ui.dp(18)));
        LinearLayout.LayoutParams an = PhoneUi.wrap();
        an.leftMargin = ui.dp(6);
        app.addView(ui.text(VdHelperFixture.NOTIF_APP + " · " + VdHelperFixture.NOTIF_NOW, PhoneType.VD_STEP_NOTE,
                ui.c.text2), an);
        card.addView(app, PhoneUi.fillW());
        card.addView(ui.text(n.title, PhoneType.ROW_TITLE, ui.c.text1), ui.topMargin(PhoneUi.fillW(), 6));
        if (n.text != null) card.addView(ui.text(n.text, PhoneType.HELP, ui.c.text2), ui.topMargin(PhoneUi.fillW(), 2));
        if (n.buttons != VdHelperFixture.Buttons.NONE) {
            boolean code = n.buttons == VdHelperFixture.Buttons.CODE;
            LinearLayout actionsRow = ui.hbox();
            // 二维码 N11 的两个按钮都是次要的：主操作是点正文（我已扫码）
            actionsRow.addView(chip(code ? VdHelperFixture.NOTIF_ACTION : VdHelperFixture.NOTIF_QR_TOCODE, code),
                    PhoneUi.wrap());
            LinearLayout.LayoutParams cp = PhoneUi.wrap();
            cp.leftMargin = ui.dp(8);
            actionsRow.addView(chip(VdHelperFixture.NOTIF_CANCEL, false), cp);
            card.addView(actionsRow, ui.topMargin(PhoneUi.fillW(), 10));
        }
        if (n.buttons == VdHelperFixture.Buttons.CODE) {
            LinearLayout field = ui.hbox();
            field.setPadding(ui.dp(10), 0, ui.dp(6), 0);
            field.setMinimumHeight(ui.dp(32));
            field.setBackground(ui.rect(ui.c.bg, 10, ui.c.amberLine, 1.5f));
            field.addView(ui.text(VdHelperFixture.NOTIF_INPUT, PhoneType.VD_STEP_NOTE, ui.c.text3), PhoneUi.weight1());
            field.addView(ui.icon("chev", 16, ui.c.amberText), PhoneUi.lp(ui.dp(16), ui.dp(16)));
            card.addView(field, ui.topMargin(PhoneUi.fillW(), 8));
        }
        shade.addView(card, ui.topMargin(PhoneUi.fillW(), 8));
        content.addView(shade, PhoneUi.fillW());
        content.addView(ui.tip("bell", n.id + " · " + n.behavior), ui.topMargin(PhoneUi.fillW(), 12));
    }

    private TextView chip(String label, boolean primary) {
        TextView t = ui.text(label, PhoneType.VD_STEP_NOTE, primary ? ui.c.amberText : ui.c.text2);
        t.setGravity(Gravity.CENTER);
        t.setPadding(ui.dp(10), 0, ui.dp(10), 0);
        t.setMinHeight(ui.dp(28));
        t.setBackground(primary ? ui.rect(ui.c.amberSoft, 14, ui.c.amber, 1.5f) : ui.rect(0, 14, ui.c.line2, 1));
        return t;
    }

    // ---------------- 页面骨架和小部件 ----------------

    /** 整页（§12.2 二级页顶栏 + 滚动内容）；同一页重画时保留滚动位置。 */
    private LinearLayout page(String title, boolean fresh) {
        int keepY = !fresh && scroll != null ? scroll.getScrollY() : 0;
        LinearLayout root = ui.vbox();
        root.setFocusableInTouchMode(true);
        root.setBackgroundColor(ui.c.bg);
        root.setClickable(true);
        LinearLayout top = ui.hbox();
        FrameLayout backButton = new FrameLayout(activity);
        backButton.setContentDescription(Copy.VD_PAGE_BACK);
        backButton.addView(ui.icon("arrowl", 22, ui.c.text1), centered(22));
        ui.clickable(backButton, ui.rect(0, 24), 24, v -> back());
        top.addView(backButton, PhoneUi.lp(ui.dp(48), ui.dp(48)));
        TextView name = ui.text(title, PhoneType.DIALOG_TITLE, ui.c.text1);
        name.setAccessibilityHeading(true);
        PhoneType.singleLine(name);
        top.addView(name, PhoneUi.weight1());
        top.setPadding(ui.dp(8), 0, ui.dp(20), 0);
        root.addView(top, PhoneUi.lp(-1, ui.dp(56)));
        ScrollView sv = new ScrollView(activity);
        sv.setEdgeEffectColor(ui.c.amber);
        sv.setVerticalScrollBarEnabled(false);
        LinearLayout content = ui.vbox();
        content.setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(32));
        sv.addView(content);
        root.addView(sv, new LinearLayout.LayoutParams(-1, 0, 1));
        scroll = sv;
        activity.showVdTop(root);
        if (keepY > 0) sv.post(() -> sv.scrollTo(0, keepY));
        if (fresh) root.requestFocus();
        return content;
    }

    /** 小节：13 sp 600 text1 小标题 + 13.5 sp text2 行高 1.6 正文（** 加粗 text1）。 */
    private void section(LinearLayout parent, String title, String body, float top) {
        TextView t = ui.text(title, SUBSEC, ui.c.text1);
        t.setAccessibilityHeading(true);
        parent.addView(t, ui.topMargin(PhoneUi.fillW(), top));
        parent.addView(ui.text(marked(body), PhoneType.DIALOG_BODY, ui.c.text2), ui.topMargin(PhoneUi.fillW(), 4));
    }

    private TextView lead(String value) {
        TextView lead = ui.text(marked(value), PhoneType.VD_LEAD, ui.c.text2);
        lead.setPadding(ui.dp(4), ui.dp(2), ui.dp(4), 0);
        return lead;
    }

    private CharSequence marked(String value) {
        return marked(value, ui.c.text1);
    }

    /** 文案里 **…** 的部分加粗（同首次设置页的标记）。 */
    private CharSequence marked(String value, int boldColor) {
        VdUi.Marked m = VdUi.marked(value);
        if (m.bold.length == 0) return m.text;
        SpannableString text = new SpannableString(m.text);
        for (int i = 0; i + 1 < m.bold.length; i += 2) {
            text.setSpan(new android.text.style.TypefaceSpan(PhoneType.SEMIBOLD), m.bold[i], m.bold[i + 1],
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            text.setSpan(new ForegroundColorSpan(boldColor), m.bold[i], m.bold[i + 1], Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return text;
    }

    private FrameLayout.LayoutParams centered(float sizeDp) {
        return new FrameLayout.LayoutParams(ui.dp(sizeDp), ui.dp(sizeDp), Gravity.CENTER);
    }

    private View spinner(float sizeDp, int color) {
        ProgressBar p = new ProgressBar(activity);
        p.setIndeterminate(true);
        p.setIndeterminateTintList(ColorStateList.valueOf(color));
        p.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        p.setLayoutParams(PhoneUi.lp(ui.dp(sizeDp), ui.dp(sizeDp)));
        return p;
    }
}
