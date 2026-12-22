package com.local.mirror.sender;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewParent;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * 首页上和快捷图标有关的两处（day4-shortcut）：从图标进来没投成时的提示卡（{@link #card}），和「放到桌面」那一行
 * （{@link #pinRow}）。首页只管摆放和每处一行调用，内容都在这里。
 *
 * <p>提示放在进程里，不经 Intent 传：首页是对外开放的，别的 App 不能借它显示假的「没找到电视」。
 */
final class HomeShortcut {
    enum Kind {
        /** 找了一轮，电视没应答。 */
        NOT_FOUND,
        NO_NETWORK,
        /** 图标指的电视已经不在历史里。 */
        REMOVED,
        /** 一台电视都没投过。 */
        NO_TV,
        /** 点了「放到桌面」没反应，教用户自己拖。 */
        DRAG,
    }

    static final class Notice {
        final Kind kind;
        /** 哪台电视；REMOVED / NO_TV 时可能为 null。 */
        final CastShortcuts.Ref ref;
        final String tvName;
        final long atMs;

        Notice(Kind kind, CastShortcuts.Ref ref, String tvName, long atMs) {
            this.kind = kind;
            this.ref = ref;
            this.tvName = tvName;
            this.atMs = atMs;
        }
    }

    private static final String PREFS = "shortcut";
    private static final String KEY_CAST_ONCE = "castOnce";
    /** 桌面收下请求以后，这么久还没弹询问（窗口焦点还在镜投）就当成没反应，改教用户自己拖。 */
    static final long PIN_SILENT_MS = 1500;
    /** 等用户在桌面的询问里点同意：这段时间里每 2 秒看一次放上去没有。 */
    private static final long PIN_WATCH_MS = 60_000;
    private static final long PIN_POLL_MS = 2000;

    /** 提示放了这么久，回到首页时就不再说了。 */
    static final long NOTICE_MAX_AGE_MS = 5 * 60_000;

    private static Notice notice;
    /** 提示刚放上、首页还没显示过。 */
    private static boolean fresh;
    /** 从图标进来，在第一次提醒里选了「改用只投一个 App」的那台电视；首页回到前台就接着投。 */
    private static TvList.Item single;

    final LinearLayout card;
    final LinearLayout pinRow;
    private final MainActivity activity;
    private final PhoneUi ui;
    private Notice drawnNotice;
    private String drawnRow;
    private CastShortcuts.Ref waitingPin;
    private long waitingUntilMs;
    private long lastPollMs;

    HomeShortcut(MainActivity activity, PhoneUi ui) {
        this.activity = activity;
        this.ui = ui;
        card = ui.vbox();
        pinRow = ui.group();
        pinRow.setVisibility(View.GONE);
        CastShortcuts.watch(activity);
    }

    /** 入口投不了时留下原因，首页回到前台时显示。上一次投屏的结果卡收掉，免得两张卡叠着。 */
    static void post(Kind kind, CastShortcuts.Ref ref, String tvName) {
        notice = new Notice(kind, ref, tvName, SystemClock.elapsedRealtime());
        fresh = true;
        MirrorService.dismissLastEnd();
    }

    static Notice notice() {
        return notice;
    }

    static void clear() {
        notice = null;
        fresh = false;
    }

    /** 首页回到前台后，用只投一个 App 接着投这台电视。和提示一样只在进程里传，不经 Intent。 */
    static void castSingle(TvList.Item tv) {
        single = tv;
    }

    /** 取走 {@link #castSingle} 留下的电视，没有时 null。 */
    static TvList.Item takeSingle() {
        TvList.Item tv = single;
        single = null;
        return tv;
    }

    /**
     * 首页回到前台。有新的提示时滚到最上面让人看到，没找到电视的顺便再搜一轮。
     *
     * @param chosen 首页现在手动选中的电视
     * @return 首页应该选中的电视：新提示指的那台，否则还是 {@code chosen}
     */
    TvList.Item resume(TvList.Item chosen) {
        CastShortcuts.sync(activity);
        if (notice != null && SystemClock.elapsedRealtime() - notice.atMs > NOTICE_MAX_AGE_MS) clear();
        Notice n = notice;
        if (!fresh || n == null) return chosen;
        fresh = false;
        toTop();
        // 首页被选 App 页、设置页盖着时看不到提示卡，用轻提示说一声
        // （冷启动时窗口还没挂上，推到挂上以后再看）
        card.post(() -> {
            if (notice == n && !card.isShown()) activity.showSnack(model(n).title, "alert", 5000);
        });
        if (n.kind == Kind.NOT_FOUND) activity.discoverNow(() -> { });
        List<DeviceHistory.Entry> history = DeviceHistory.load(activity);
        int i = n.ref == null ? -1 : n.ref.indexIn(history);
        if (i < 0) return chosen;
        DeviceHistory.Entry e = history.get(i);
        return new TvList.Item(e.target(), e.tvId, true, false);
    }

    private void toTop() {
        for (ViewParent p = card.getParent(); p != null; p = p.getParent()) {
            if (p instanceof ScrollView) {
                ((ScrollView) p).scrollTo(0, 0);
                return;
            }
        }
    }

    /**
     * 首页每次刷新都调。
     *
     * @param status      正在进行的投屏，没有时 null
     * @param selected    首页选中的电视，没有时 null
     * @param lastFoundMs 首页最近一次搜完的时刻（elapsedRealtime）
     * @param ended       首页正显示上一次投屏的结果卡
     * @param fixture     debug 夹具：两处都不显示
     */
    void bind(SessionStatus status, TvList.Item selected, long lastFoundMs, boolean ended, boolean fixture) {
        // 开始投了，提示就过时了。结果卡也是：放提示时已经收掉旧的，还在就说明后来又投过一次（首页一次只摆一张卡）
        if (status != null || ended && !fixture) clear();
        if (status != null && status.phase == SessionStatus.Phase.CONNECTED && !castOnce()) {
            prefs().edit().putBoolean(KEY_CAST_ONCE, true).apply();
        }
        Notice n = notice;
        if (n != null && n.kind == Kind.NOT_FOUND && selected != null && selected.found && lastFoundMs > n.atMs
                && n.ref.id().equals(CastShortcuts.Ref.of(selected).id())) {
            // 首页后来搜到它了：列表已经写着在线，再说「没找到」就矛盾
            clear();
            n = null;
        }
        if (n != null && n.kind == Kind.NO_NETWORK && !fresh && DeviceDiscovery.hasNetwork(activity)) {
            // 网络回来了。还没让首页看过的先留着：选中图标指的那台要靠它（resume）
            clear();
            n = null;
        }
        if (fixture) n = null;
        if (n != drawnNotice) {
            drawnNotice = n;
            card.removeAllViews();
            if (n != null) card.addView(ui.notice(model(n), null, v -> dismiss(), this::onButton));
        }
        bindPinRow(status == null && !fixture ? selected : null);
    }

    private void dismiss() {
        clear();
        activity.refreshStatus();
    }

    private void onButton(SessionUi.CardAction action) {
        Notice n = notice;
        clear();
        if (action == SessionUi.CardAction.SHORTCUT_SCAN) activity.openScan();
        else activity.startActivity(CastShortcuts.intent(activity, n == null ? null : n.ref));
        activity.refreshStatus();
    }

    static SessionUi.Card model(Notice n) {
        switch (n.kind) {
            case NOT_FOUND:
                return card("alert", SessionUi.CardKind.WARN, Copy.f(CopyShortcut.SH_NOT_FOUND_TITLE, n.tvName),
                        CopyShortcut.SH_NOT_FOUND_BODY, CopyShortcut.SH_RETRY, SessionUi.CardAction.SHORTCUT_RETRY);
            case NO_NETWORK:
                return card("wifi", SessionUi.CardKind.WARN, CopyShortcut.SH_NO_NET_TITLE,
                        CopyShortcut.SH_NO_NET_BODY, CopyShortcut.SH_RETRY, SessionUi.CardAction.SHORTCUT_RETRY);
            case REMOVED:
                return card("info", SessionUi.CardKind.NEUTRAL, CopyShortcut.SH_REMOVED_TITLE,
                        CopyShortcut.SH_REMOVED_BODY, CopyShortcut.SH_SCAN, SessionUi.CardAction.SHORTCUT_SCAN);
            case NO_TV:
                return card("info", SessionUi.CardKind.NEUTRAL, CopyShortcut.SH_NO_TV_TITLE,
                        CopyShortcut.SH_NO_TV_BODY, CopyShortcut.SH_SCAN, SessionUi.CardAction.SHORTCUT_SCAN);
            default:
                return card("info", SessionUi.CardKind.NEUTRAL, CopyShortcut.SH_DRAG_TITLE,
                        Copy.f(CopyShortcut.SH_DRAG_BODY, n.tvName), null, null);
        }
    }

    private static SessionUi.Card card(String icon, SessionUi.CardKind kind, String title, String body, String button,
            SessionUi.CardAction action) {
        List<SessionUi.CardButton> buttons = button == null ? new ArrayList<>()
                : Arrays.asList(new SessionUi.CardButton(button, action));
        return new SessionUi.Card(null, SessionUi.CardTone.NONE, kind, icon, title, body, null, null, buttons, false);
    }

    // ---------------- 放到桌面 ----------------

    private void bindPinRow(TvList.Item selected) {
        watchPin();
        DeviceHistory.Entry e = null;
        if (selected != null && selected.inHistory && CastShortcuts.pinSupported() && castOnce()) {
            List<DeviceHistory.Entry> history = DeviceHistory.load(activity);
            int i = CastShortcuts.Ref.of(selected).indexIn(history);
            if (i >= 0 && !CastShortcuts.isPinned(CastShortcuts.Ref.of(history.get(i)))) e = history.get(i);
        }
        String name = e == null ? null : CastShortcuts.tvName(e);
        String key = e == null ? null : CastShortcuts.Ref.of(e).id() + "\n" + name;
        if (Objects.equals(key, drawnRow)) return;
        drawnRow = key;
        pinRow.removeAllViews();
        pinRow.setVisibility(e == null ? View.GONE : View.VISIBLE);
        if (e == null) return;
        DeviceHistory.Entry tv = e;
        pinRow.addView(ui.row(ui.iconBox("cast", false, false), CopyShortcut.SH_PIN_ROW,
                Copy.f(CopyShortcut.SH_PIN_ROW_SUB, name), ui.chevron(false), false, true, v -> pin(tv)));
    }

    private void pin(DeviceHistory.Entry tv) {
        CastShortcuts.Ref ref = CastShortcuts.Ref.of(tv);
        CastShortcuts.requestPin(activity, tv, asked -> {
            if (activity.isDestroyed()) return;
            if (!asked) {
                teachDrag(ref, tv);
                return;
            }
            waitingPin = ref;
            lastPollMs = SystemClock.elapsedRealtime();
            waitingUntilMs = lastPollMs + PIN_WATCH_MS;
            // 有的手机没给「桌面快捷方式」权限时，桌面收下请求却什么都不弹：焦点一直没离开镜投就算没反应
            pinRow.postDelayed(() -> {
                if (waitingPin == ref && activity.hasWindowFocus() && !CastShortcuts.isPinned(ref)) {
                    CastShortcuts.sync(activity);
                    pinRow.postDelayed(() -> {
                        if (waitingPin == ref && !CastShortcuts.isPinned(ref)) teachDrag(ref, tv);
                    }, 300);
                }
            }, PIN_SILENT_MS);
        });
    }

    private void watchPin() {
        if (waitingPin == null) return;
        long now = SystemClock.elapsedRealtime();
        if (CastShortcuts.isPinned(waitingPin)) {
            waitingPin = null;
            if (notice != null && notice.kind == Kind.DRAG) clear();
            activity.showSnack(CopyShortcut.SH_PINNED, "check", 3000);
        } else if (now > waitingUntilMs) {
            waitingPin = null;
        } else if (now - lastPollMs >= PIN_POLL_MS) {
            lastPollMs = now;
            CastShortcuts.sync(activity);
        }
    }

    private void teachDrag(CastShortcuts.Ref ref, DeviceHistory.Entry tv) {
        post(Kind.DRAG, ref, CastShortcuts.tvName(tv));
        fresh = false; // 首页就在前台，马上画出来
        toTop();
        activity.refreshStatus();
    }

    private boolean castOnce() {
        return prefs().getBoolean(KEY_CAST_ONCE, false);
    }

    private SharedPreferences prefs() {
        return activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
