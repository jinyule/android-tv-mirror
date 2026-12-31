package com.jinyule.mirror.sender;

import android.app.Dialog;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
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
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions.UnpairIssue;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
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
    private final VdPages host;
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
    private StopFeedback stop;
    private View stopSnack;
    private UnpairFeedback unpair;
    private View unpairSnack;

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
    private Dialog unpairResult;

    VdHelperPages(VdPages host, MainActivity activity, PhoneUi ui) {
        this.host = host;
        this.activity = activity;
        this.ui = ui;
        this.shizuku = ShizukuClient.get(activity);
        this.actions = VdBuiltin.get(activity);
    }

    // ---------------- 对外 ----------------

    /** 当前用的引擎（夹具里是假的）。 */
    VdBuiltinActions actions() { return actions; }

    boolean open() { return !stack.isEmpty(); }

    /** 面板入口先关「投什么」，返回时再打开。首页入口直接进入 V55。 */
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
                ui.fillW(12));
        Dialog d = Overlays.sheet(activity, ui, CopyVdHelper.VD_HX_TITLE, "shield", null, body);
        privacy = d;
        d.setOnDismissListener(x -> {
            if (privacy == x) privacy = null;
        });
    }

    /** V54 只有面板内确认才修改，返回、遮罩和取消不改。关闭后用最新快照刷新开关。 */
    void openConsent(Runnable onClosed) {
        Consumer<Boolean> onResult = onClosed == null ? null : ok -> onClosed.run();
        openConsent(onResult);
    }

    /** V10 等面板关闭且引擎结果已到才回调。提前关闭时不能读尚未更新的快照（m2）。 */
    void openConsent(Consumer<Boolean> onResult) {
        if (consent != null) return;
        consentChecked = fixture != null && fixture.consentChecked();
        consentWorking = fixture != null && fixture.consentWorking();
        consentResult = onResult;
        consentInFlight = false;
        consentOutcome = null;
        if (fixture == null) actions.refreshNoExpiry();
        consentBody = ui.vbox();
        renderConsent(snapshot());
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
        if (stop != null) stop.page = new WeakReference<>(this);
        if (unpair != null) {
            unpair.page = new WeakReference<>(this);
            // 恢复轻提示时等新窗口完成布局，用新尺寸重测。
            if (!unpairBusy()) activity.getWindow().getDecorView().post(this::showUnpairResult);
        }
        actions.addListener(listener);
        shizuku.addListener(shizukuListener);
        if (fixture == null && top() == Page.MANAGE) actions.refreshNoExpiry();
        drawnKey = null;
        changed();
    }

    void pause() {
        resumed = false;
        if (stop != null) stop.page.clear();
        if (unpair != null) unpair.page.clear();
        actions.removeListener(listener);
        shizuku.removeListener(shizukuListener);
        main.removeCallbacks(tick);
    }

    void save(Bundle out) {
        if (pendingUnpair() != null && !unpairBusy()) unpair.save(out);
        VdBuiltinSnapshot s = snapshot();
        if (hasStop(s) && stopResult(s) != Result.OK) {
            out.putBoolean("vdStopUnknown", true);
            out.putBoolean("vdStopSent", stopResult(s) == Result.PARTIAL);
        }
        if (fixture != null) {
            // 假引擎随页面重建，保留已摘下助手的状态，不重新弹 V56。
            out.putString("vdHelperFixture", hasStop(s) && s.stoppedByUser ? "V55:stopped" : fixture.key());
        }
        if (stack.isEmpty()) return;
        String[] pages = new String[stack.size()];
        for (int i = 0; i < pages.length; i++) pages[i] = stack.get(i).name();
        out.putStringArray("vdHelperPages", pages);
        out.putString("vdHelperOrigin", origin.name());
    }

    /** 恢复页面栈，不恢复操作确认框。只读的解除结果单独恢复。 */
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
        Dialog result = unpairResult;
        unpairResult = null;
        Overlays.dismissNow(result);
    }

    /** debug 夹具（V54–V61）；null = 回到真实状态。 */
    void test(VdHelperFixture sample) {
        dropDialogs();
        closeAll();
        actions.removeListener(listener);
        fixture = sample;
        actions = sample == null ? VdBuiltin.get(activity) : VdHelperFake.onMain(sample.state());
        if (resumed) actions.addListener(listener);
        autoBusy = expiryBusy = false;
        clearStop();
        unpair = null;
        unpairSnack = null;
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
        if (consentBody == null && (!resumed || stop == null && stack.isEmpty())) return;
        VdBuiltinSnapshot s = consentBody != null || stop != null || top() == Page.MANAGE ? snapshot() : null;
        if (resumed && stop != null) updateStop(s);
        if (consentBody != null) renderConsent(s);
        if (resumed && !stack.isEmpty()) render(false, s);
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
        render(fresh, top() == Page.MANAGE ? snapshot() : null);
    }

    private void render(boolean fresh, VdBuiltinSnapshot s) {
        Page page = top();
        if (page == null) return;
        switch (page) {
            case MANAGE -> renderManage(fresh, s);
            case SHIZUKU -> renderShizuku(fresh);
            case NOTIF -> {
                if (BuildConfig.DEBUG) renderNotif(fresh);
            }
        }
    }

    // ---------------- V55 镜投助手设置页 ----------------

    private void renderManage(boolean fresh, VdBuiltinSnapshot s) {
        ShizukuClient.Snapshot z = shizukuSnapshot();
        boolean zReady = shizukuReady(z);
        VdHelperUi.StateCard card = VdHelperUi.stateCard(s, zReady);
        if (hasStop(s)) card = VdHelperUi.stopCard(card, stopResult(s));
        boolean canRetry = s.stoppedByUser && (s.manualStop != null || stop != null && !stop.restored);
        String stopLabel = unpairBusy() ? null : VdHelperUi.stopLabel(card, canRetry);
        VdHelperUi.Toggle auto = VdHelperUi.auto(s, brand(), autoBusy ? autoTarget : null);
        VdHelperUi.Toggle expire = VdHelperUi.expire(s);
        String cardSub = VdHelperUi.cardSub(card, s);
        Object key = Arrays.asList(Page.MANAGE, card, cardSub, auto.on, auto.enabled, auto.sub, auto.hint, expire.on, expire.sub, expire.hint,
                VdHelperUi.expireVisible(s), stopLabel, VdHelperUi.unpairVisible(s), autoBusy,
                expiryBusy, unpairBusy(), consent != null);
        if (!fresh && Objects.equals(key, drawnKey)) return;
        drawnKey = key;

        LinearLayout content = page(CopyVdHelper.VD_HM_TITLE, fresh);
        VdHelperUi.CardAction action = card.action;
        content.addView(host.stateCard(card.title, cardSub, card, () -> stateAction(action)), PhoneUi.fillW());
        content.addView(switchCard(CopyVdHelper.VD_HM_AUTO_TITLE, auto, autoBusy, this::toggleAuto),
                ui.fillW(12));
        if (VdHelperUi.expireVisible(s)) {
            // 面板开着时开关先显示为「要开」，面板关掉（没确认）就拨回关（§12.10.8）
            VdHelperUi.Toggle shown = consent != null && !expire.on
                    ? new VdHelperUi.Toggle(true, true, expire.sub, null) : expire;
            content.addView(switchCard(CopyVdHelper.VD_HM_EXPIRE_TITLE, shown, expiryBusy, this::toggleExpire),
                    ui.fillW(10));
        }
        LinearLayout group = ui.group();
        if (stopLabel != null) {
            View row = ui.wrappingRow(ui.iconBox("stop", false, false), stopLabel, CopyVdHelper.VD_HM_STOP_SUB,
                    null, v -> stop());
            row.setContentDescription(stopLabel + "。" + CopyVdHelper.VD_HM_STOP_SUB);
            group.addView(row);
        }
        group.addView(ui.wrappingRow(ui.iconBox("bolt", false, false), CopyVdHelper.VD_HM_SHIZUKU,
                CopyVdHelper.VD_HM_SHIZUKU_SUB, ui.chevron(false), v -> push(Page.SHIZUKU)));
        group.addView(ui.wrappingRow(ui.iconBox("shield", false, false), CopyVdHelper.VD_HX_LINK, null,
                ui.chevron(false), v -> openPrivacy()));
        content.addView(group, ui.fillW(16));
        if (VdHelperUi.unpairVisible(s)) content.addView(dangerRow(), ui.fillW(24));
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

    /** 整行读作开关。禁用时半透明且不可点，处理中改为转圈。副文可换行（§12.10.3）。 */
    private View switchCard(String title, VdHelperUi.Toggle t, boolean busy, Runnable action) {
        LinearLayout row = ui.hbox();
        row.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
        row.setMinimumHeight(ui.dp(64));
        LinearLayout labels = ui.vbox();
        labels.addView(ui.text(title, SWITCH_TITLE, ui.c.text1));
        labels.addView(ui.text(t.sub, PhoneType.HELP, ui.c.text2), ui.fillW(3));
        if (t.hint != null) labels.addView(ui.text(t.hint, PhoneType.HELP, ui.c.amberText),
                ui.fillW(4));
        row.addView(labels, ui.weight1(0, 12));
        View right;
        if (busy) {
            FrameLayout f = new FrameLayout(activity);
            f.addView(spinner(20, ui.c.amber), host.centered(20));
            f.setLayoutParams(PhoneUi.lp(ui.dp(46), ui.dp(28)));
            right = f;
        } else {
            right = ui.toggle(t.on);
            if (!t.enabled) right.setAlpha(.4f);
        }
        row.addView(right);
        android.graphics.drawable.Drawable bg = ui.rect(ui.c.surface1, 14, ui.c.line, 1);
        if (t.enabled && !busy) ui.clickable(row, bg, 14, v -> action.run());
        else row.setBackground(bg);
        row.setSelected(t.on);
        // 在同一个开关节点读出来源、关闭后果和上次读数提示。
        row.setContentDescription(title + "。" + t.sub + (t.hint == null ? "" : "。" + t.hint));
        PhoneUi.checkable(row, android.widget.Switch.class, () -> t.on, t.enabled && !busy);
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
                ui.fillW(2));
        row.addView(words, PhoneUi.weight1());
        if (unpairBusy()) {
            row.addView(spinner(20, ui.c.red), host.square(20));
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
            boolean success = VdHelperUi.expirySuccess(r);
            activity.showSnack(VdHelperUi.expirySnack(false, r), success ? "check" : "alert", success ? 3000 : 6000);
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
                    () -> stopHelper(true));
            return;
        }
        stopHelper(false);
    }

    private boolean hasStop(VdBuiltinSnapshot s) {
        return s.manualStop != null || stop != null;
    }

    /** 正式结论跟随引擎。新请求还没发布快照、重建夹具或只有保存状态时才用页面的临时值。 */
    private Result stopResult(VdBuiltinSnapshot s) {
        if (s.manualStop != null && (stop == null || s.manualStop.generation() != stop.previousGeneration)) {
            return s.manualStop.result();
        }
        return stop.result;
    }

    private void stopHelper(boolean endCast) {
        VdBuiltinSnapshot s = snapshot();
        if (unpairBusy() || stop != null && stop.result == null
                || s.manualStop != null && s.manualStop.result() == null) return;
        clearStop();
        StopFeedback feedback = new StopFeedback(s.roundStartedAt, s.manualStop == null ? -1 : s.manualStop.generation());
        feedback.page = new WeakReference<>(this);
        stop = feedback;
        changed();
        VdBuiltinActions engine = actions;
        if (endCast) activity.stopCastThen(() -> engine.stopHelper(feedback));
        else engine.stopHelper(feedback);
    }

    /** IDLE 只说明连接已摘下。确认退出的回调和快照各自异步，先到的可能是任意一个。 */
    private static final class StopFeedback implements VdBuiltinActions.Done {
        final long round;
        final long previousGeneration;
        WeakReference<VdHelperPages> page = new WeakReference<>(null);
        boolean detached;
        boolean announced;
        boolean restored;
        boolean sawStoppedByUser;
        Result result;

        StopFeedback(long round, long previousGeneration) {
            this.round = round;
            this.previousGeneration = previousGeneration;
        }

        @Override public void onDone(Result value) {
            result = value;
            VdHelperPages current = page.get();
            if (current != null && current.stop == this) current.changed();
        }
    }

    private void clearStop() {
        if (stop != null) stop.page.clear();
        stop = null;
        activity.dismissSnack(stopSnack);
        stopSnack = null;
    }

    private void updateStop(VdBuiltinSnapshot s) {
        if (stop.restored && s.isInitial()) return;
        if (s.manualStop != null && (stop.restored || stop.result == Result.PARTIAL && stopResult(s) == Result.OK)) {
            clearStop();
            return;
        }
        // 回调可能比 IDLE 早：同一轮的旧 READY 不能当成重连。页面关着时也要清掉已过期的结果。
        boolean reconnected = s.ready() && (stop.detached || s.roundStartedAt != stop.round);
        // 暂停可能错过整个重启和死亡。Bundle 恢复时首份 IDLE 可能早于偏好读回，
        // 必须先见过停止意图，再用它的消失判断重启。恢复的反馈仍没有可重试的句柄。
        if (s.stoppedByUser) stop.sawStoppedByUser = true;
        boolean superseded = stop.detached && (!stop.restored || stop.sawStoppedByUser)
                && !s.stoppedByUser && s.manualStop == null;
        if (reconnected || superseded || s.launching() || !s.paired()) {
            clearStop();
            return;
        }
        if (!s.ready()) stop.detached = true;
        if (stop.result == null || stop.announced || activity.isFinishing() || activity.isDestroyed()) return;
        stop.announced = true;
        if (unpairBusy()) return;
        if (stop.result == Result.OK) {
            stopSnack = activity.showSnack(CopyVdHelper.VD_HM_SNACK_STOPPED, "check", 3000);
        } else if (stop.result == Result.PARTIAL) {
            stopSnack = activity.showSnack(CopyVdHelper.VD_HM_SNACK_STOP_PARTIAL, "info", 6000);
        } else {
            stopSnack = activity.showSnack(CopyVdHelper.VD_HM_SNACK_STOP_FAILED, "alert", 6000);
        }
    }

    /** 每次确认各有一个主线程回调。跨重建保留它，不保留窗口、引擎或页面强引用。 */
    private static final class UnpairFeedback implements VdBuiltinActions.Done {
        WeakReference<VdHelperPages> page = new WeakReference<>(null);
        Result result; // null 表示还没回调
        final EnumSet<UnpairIssue> issues = EnumSet.noneOf(UnpairIssue.class);
        boolean panel;
        long snackUntil;

        @Override public void onUnpaired(Set<UnpairIssue> details) {
            issues.addAll(details);
            onDone(details.isEmpty() ? Result.OK : Result.PARTIAL);
        }

        @Override public void onDone(Result value) {
            result = value;
            VdHelperPages current = page.get();
            if (current != null && current.unpair == this) current.showUnpairResult();
        }

        void save(Bundle out) {
            String[] names = new String[issues.size()];
            int i = 0;
            for (UnpairIssue issue : issues) names[i++] = issue.name();
            out.putStringArray("vdUnpairIssues", names);
            out.putBoolean("vdUnpairOk", result == Result.OK);
            if (panel) out.putBoolean("vdUnpairPanel", true);
            else if (snackUntil > 0) out.putLong("vdUnpairUntil", snackUntil);
        }

        static UnpairFeedback restore(Bundle state) {
            String[] names = state == null ? null : state.getStringArray("vdUnpairIssues");
            if (names == null) return null;
            UnpairFeedback saved = new UnpairFeedback();
            saved.result = state.getBoolean("vdUnpairOk") ? Result.OK : Result.PARTIAL;
            for (String name : names) saved.issues.add(UnpairIssue.valueOf(name));
            saved.panel = state.getBoolean("vdUnpairPanel");
            saved.snackUntil = state.getLong("vdUnpairUntil");
            return saved;
        }
    }

    private record Feedback(StopFeedback stop, UnpairFeedback unpair) {}

    void restoreFeedback(Bundle state, Object retained) {
        // 同进程回调可能比保存页面状态更晚，优先使用它。
        if (retained instanceof Feedback feedback) {
            stop = feedback.stop;
            unpair = feedback.unpair;
            return;
        }
        unpair = UnpairFeedback.restore(state);
        if (state != null && state.getBoolean("vdStopUnknown")) {
            // 进程重启后已无回调，也没有可复查的停止句柄。只恢复说明，不重发请求或一直转圈。
            stop = new StopFeedback(0, -1);
            stop.result = state.getBoolean("vdStopSent") ? Result.PARTIAL : Result.UNVERIFIED;
            stop.restored = stop.detached = stop.announced = true;
        }
    }

    Object pendingFeedback() {
        return new Feedback(stop, pendingUnpair());
    }

    private UnpairFeedback pendingUnpair() {
        // 关闭动画、异步 dismiss 尚未结束，或轻提示已过期 / 已被其他提示替换。
        if (unpairResult != null && (!unpairResult.isShowing() || Overlays.isDismissing(unpairResult))) return null;
        if (unpairSnack != null && (unpairSnack.getParent() == null
                || unpair.snackUntil <= SystemClock.uptimeMillis())) return null;
        return unpair;
    }

    private boolean unpairBusy() {
        return unpair != null && unpair.result == null;
    }

    /** V57 解除配对确认；确认后先停投屏，再交给引擎按顺序收回（§12.10.9）。 */
    private void askUnpair() {
        Overlays.dismissNow(ask);
        ask = Overlays.confirm(activity, ui, CopyVdHelper.VD_HM_UNPAIR_TITLE,
                CopyVdHelper.VD_HM_UNPAIR_BODY + "\n\n" + CopyVdHelper.VD_HM_UNPAIR_BODY2, CopyVdHelper.VD_HM_UNPAIR_OK,
                CopyVdHelper.VD_HM_CANCEL, true, () -> {
                    if (unpairBusy()) return;
                    UnpairFeedback feedback = new UnpairFeedback();
                    feedback.page = new WeakReference<>(this);
                    unpair = feedback;
                    unpairSnack = null;
                    render(false);
                    VdBuiltinActions engine = actions;
                    activity.stopCastThen(() -> engine.unpair(feedback));
                });
    }

    private void showUnpairResult() {
        if (!resumed || activity.isFinishing() || activity.isDestroyed() || unpair == null || unpairBusy()
                || unpairResult != null || unpairSnack != null) return;
        drawnKey = null;
        changed();
        Set<UnpairIssue> issues = unpair.issues;
        boolean success = unpair.result == Result.OK;
        String text = issues.isEmpty() ? VdHelperUi.unpairSnack(unpair.result) : VdHelperUi.unpairSnack(issues);
        if (!unpair.panel && issues.size() <= 2) {
            long now = SystemClock.uptimeMillis();
            if (unpair.snackUntil == 0) unpair.snackUntil = now + (success ? 3000 : Math.max(6000, text.length() * 160L));
            if (unpair.snackUntil <= now) {
                unpair = null;
                return;
            }
            unpairSnack = activity.showUnpairSnackIfFits(text, success ? "check" : "info", unpair.snackUntil - now);
            if (unpairSnack != null) return;
        }
        unpair.panel = true;
        // V57 多项结果或放不下的短结果，逐项滚动阅读，关闭只收起结果。
        LinearLayout body = ui.vbox();
        body.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        List<String> lines = issues.isEmpty()
                ? java.util.Collections.singletonList(text) : VdHelperUi.unpairDetails(issues);
        for (String line : lines) {
            body.addView(ui.text(line, PhoneType.SNACK, ui.c.text1), ui.fillW(body.getChildCount() == 0 ? 0 : 12));
        }
        body.addView(ui.btn2(Copy.P_CLOSE, false, v -> Overlays.dismissAnimated(unpairResult)), ui.fillW(18));
        String title = Copy.f(CopyVdHelper.VD_HM_UNPAIR_RESULT, lines.size());
        Dialog d = Overlays.sheet(activity, ui, title, "info", null, body);
        unpairResult = d;
        UnpairFeedback shown = unpair;
        d.setTitle(title);
        d.setOnDismissListener(x -> {
            if (unpairResult == x) {
                unpairResult = null;
                if (unpair == shown) unpair = null;
            }
        });
    }

    // ---------------- V54 同意面板 ----------------

    private void renderConsent(VdBuiltinSnapshot s) {
        LinearLayout body = consentBody;
        if (body == null) return;
        body.removeAllViews();
        boolean already = VdHelperUi.consentAlreadySet(s) && !consentWorking;
        body.addView(ui.text(marked(CopyVdHelper.VD_HC_LEAD), PhoneType.DIALOG_BODY, ui.c.text2), PhoneUi.fillW());
        section(body, CopyVdHelper.VD_HC_GOOD_TITLE, CopyVdHelper.VD_HC_GOOD, 14);
        section(body, CopyVdHelper.VD_HC_COST_TITLE, CopyVdHelper.VD_HC_COST, 12);
        section(body, CopyVdHelper.VD_HC_UNDO_TITLE, CopyVdHelper.VD_HC_UNDO, 12);
        if (already) {
            // POC 修订 2：系统里本来就是不过期，不用再确认
            LinearLayout note = ui.topRow();
            note.setPadding(ui.dp(14), ui.dp(12), ui.dp(14), ui.dp(12));
            note.setBackground(ui.rect(ui.c.amberSoft, 12));
            LinearLayout.LayoutParams ip = host.square(18);
            ip.topMargin = ui.dp(2);
            note.addView(ui.icon("check", 18, ui.c.amberText), ip);
            LinearLayout.LayoutParams tp = ui.weight1(10, 0);
            String description = s.noExpiry == VdBuiltinSnapshot.NoExpiry.ON_UNVERIFIED || s.noExpiryReadFailed
                    ? VdHelperUi.expire(s).sub : CopyVdHelper.VD_HC_SYSTEM;
            if (s.noExpiryReadFailed) description = CopyVdHelper.VD_HM_EXPIRE_STALE + "。" + description;
            note.addView(ui.text(description, PhoneType.DIALOG_BODY, ui.c.text1), tp);
            body.addView(note, ui.fillW(16));
            body.addView(ui.btn2(CopyVdHelper.VD_HC_SYSTEM_OK, false, v -> Overlays.dismissAnimated(consent)),
                    ui.fillW(12));
            return;
        }
        body.addView(checkRow(), ui.fillW(14));
        body.addView(consentOk(), ui.fillW(12));
        body.addView(ui.btn2(CopyVdHelper.VD_HC_CANCEL, false, v -> Overlays.dismissAnimated(consent)));
    }

    /** 复选框行（§12.10.3）：左 22 dp 方框，选中 amber 底 + ink 对勾；整行可点，最小高 48。 */
    private View checkRow() {
        LinearLayout row = ui.topRow();
        row.setMinimumHeight(ui.dp(48));
        row.setPadding(ui.dp(4), ui.dp(12), ui.dp(4), ui.dp(12));
        FrameLayout box = new FrameLayout(activity);
        if (consentChecked) {
            box.setBackground(ui.rect(ui.c.amber, 6));
            box.addView(ui.icon("check", 15, ui.c.ink), host.centered(15));
        } else {
            box.setBackground(ui.rect(0, 6, ui.c.text3, 1.5f));
        }
        LinearLayout.LayoutParams bp = host.square(22);
        bp.topMargin = ui.dp(1);
        row.addView(box, bp);
        LinearLayout.LayoutParams tp = ui.weight1(12, 0);
        row.addView(ui.text(CopyVdHelper.VD_HC_CHECK, PhoneType.DIALOG_BODY, ui.c.text1), tp);
        if (consentWorking) {
            row.setAlpha(.6f);
        } else {
            ui.clickable(row, ui.rect(0, 12), 12, v -> {
                consentChecked = !consentChecked;
                renderConsent(snapshot());
            });
        }
        PhoneUi.checkable(row, android.widget.CheckBox.class, () -> consentChecked, null);
        return row;
    }

    /** 主按钮「不让配对过期」：没勾时不可点（40% 不透明）；确认后转圈「正在设置…」。 */
    private View consentOk() {
        boolean enabled = VdHelperUi.consentOkEnabled(consentChecked, consentWorking);
        LinearLayout b = ui.hbox();
        b.setGravity(Gravity.CENTER);
        b.setMinimumHeight(ui.dp(48));
        if (consentWorking) b.addView(spinner(18, ui.c.ink), host.square(18));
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
        renderConsent(snapshot());
        if (fixture != null && fixture.kind == VdHelperFixture.Case.V54) return;
        consentInFlight = true;
        actions.setNoExpiry(true, r -> {
            consentWorking = false;
            consentInFlight = false;
            boolean success = VdHelperUi.expirySuccess(r);
            consentOutcome = success || r == Result.UNVERIFIED;
            consentBody = null;
            activity.showSnack(VdHelperUi.expirySnack(true, r), success ? "check" : "alert", success ? 3000 : 6000);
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
        VdPages.scheduleTick(main, tick, z, fixture == null && resumed);
        Object key = Arrays.asList(Page.SHIZUKU, z.status, z.phase, denied);
        if (!fresh && Objects.equals(key, drawnKey)) return;
        drawnKey = key;
        LinearLayout content = page(CopyVdHelper.VD_HZ_TITLE, fresh);
        content.addView(host.styledLead(marked(CopyVdHelper.VD_HZ_LEAD)), PhoneUi.fillW());
        if (z.status == ShizukuStatus.NOT_INSTALLED) {
            LinearLayout card = ui.vbox();
            card.setPadding(ui.dp(16), ui.dp(16), ui.dp(16), ui.dp(16));
            card.setBackground(ui.rect(ui.c.surface1, 14, ui.c.line, 1));
            card.addView(ui.text(CopyVdHelper.VD_HZ_NONE, PhoneType.NOTICE_BODY, ui.c.text1), PhoneUi.fillW());
            TextView button = ui.nbtn(CopyVdHelper.VD_HZ_BACK, true, v -> useBuiltin());
            card.addView(button, ui.wrap(12));
            content.addView(card, ui.fillW(16));
        } else {
            int current = z.status.ready() ? 3 : z.status == ShizukuStatus.NEED_PERMISSION || denied ? 2 : 1;
            LinearLayout steps = host.steps();
            // 启动判定只用「等待中 / 确认中」两档，不出 V32 / V33 的重新配对卡（§12.10.9）
            String body1 = z.phase == ShizukuStartWatch.Phase.WAITING ? Copy.VD_START_WAITING
                    : z.phase == ShizukuStartWatch.Phase.CONFIRMING ? Copy.VD_START_CONFIRMING : CopyVdHelper.VD_HZ1_BODY;
            String button1 = z.phase == ShizukuStartWatch.Phase.CONFIRMING ? null : Copy.VD_REACT2_BTN;
            host.step(steps, 1, current, false, CopyVdHelper.VD_HZ1_TITLE, body1, button1, this::startShizuku);
            host.grantStep(steps, 2, current, denied, this::grantShizuku);
            content.addView(steps, ui.fillW(16));
        }
        content.addView(ui.tip("info", CopyVdHelper.VD_HZ_NOTE), ui.fillW(12));
    }

    /** V58 两步完成后关页并提示。若下层是首次设置，由 builtinDone 接着投屏或选 App（m8）。 */
    void shizukuBecameReady() {
        back();
        activity.showSnack(CopyVdHelper.VD_HZ_SNACK_OK, "check", 3000);
        activity.finishBuiltinSetupIfOpen();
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
        if (fixture == null) host.tryStart(this::changed);
    }

    private void grantShizuku() {
        if (fixture == null) shizuku.requestPermission(REQ_SHIZUKU);
    }

    // ---------------- V60 配对通知示意（只给夹具） ----------------

    private void renderNotif(boolean fresh) {
        if (!fresh && drawnKey != null) return;
        VdHelperFixture.Notif n = fixture == null ? VdHelperFixture.Notif.QUIET : fixture.notif();
        drawnKey = n;
        LinearLayout content = page(VdHelperFixture.NOTIF_PAGE_TITLE, fresh);
        LinearLayout shade = host.notificationShade();
        LinearLayout card = host.notificationCard(host.notificationIcon(),
                VdHelperFixture.NOTIF_APP + " · " + VdHelperFixture.NOTIF_NOW, n.title);
        if (n.text != null) card.addView(ui.text(n.text, PhoneType.HELP, ui.c.text2), ui.fillW(2));
        if (n.buttons != VdHelperFixture.Buttons.NONE) {
            boolean code = n.buttons == VdHelperFixture.Buttons.CODE;
            LinearLayout actionsRow = ui.hbox();
            // 二维码 N11 的两个按钮都是次要的：主操作是点正文（我已扫码）
            actionsRow.addView(host.chip(code ? VdHelperFixture.NOTIF_ACTION : VdHelperFixture.NOTIF_QR_TOCODE, code),
                    PhoneUi.wrap());
            LinearLayout.LayoutParams cp = PhoneUi.wrap();
            cp.leftMargin = ui.dp(8);
            actionsRow.addView(host.chip(VdHelperFixture.NOTIF_CANCEL, false), cp);
            card.addView(actionsRow, ui.fillW(10));
        }
        if (n.buttons == VdHelperFixture.Buttons.CODE) {
            card.addView(host.notificationInput(VdHelperFixture.NOTIF_INPUT), ui.fillW(8));
        }
        shade.addView(card, ui.fillW(8));
        content.addView(shade, PhoneUi.fillW());
        content.addView(ui.tip("bell", n.id + " · " + n.behavior), ui.fillW(12));
    }

    // ---------------- 页面骨架和小部件 ----------------

    /** 整页（§12.2 二级页顶栏 + 滚动内容）；同一页重画时保留滚动位置。 */
    private LinearLayout page(String title, boolean fresh) {
        int keepY = !fresh && scroll != null ? scroll.getScrollY() : 0;
        scroll = new ScrollView(activity);
        return host.pageContent(title, scroll, keepY, fresh, true, v -> back());
    }

    /** 小节：13 sp 600 text1 小标题 + 13.5 sp text2 行高 1.6 正文（** 加粗 text1）。 */
    private void section(LinearLayout parent, String title, String body, float top) {
        TextView t = ui.text(title, SUBSEC, ui.c.text1);
        t.setAccessibilityHeading(true);
        parent.addView(t, ui.fillW(top));
        parent.addView(ui.text(marked(body), PhoneType.DIALOG_BODY, ui.c.text2), ui.fillW(4));
    }

    private CharSequence marked(String value) {
        return host.marked(value, ui.c.text1);
    }

    private View spinner(float sizeDp, int color) {
        ProgressBar p = host.spinner(color);
        p.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        p.setLayoutParams(host.square(sizeDp));
        return p;
    }
}
