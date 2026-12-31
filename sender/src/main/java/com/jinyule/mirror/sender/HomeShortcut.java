package com.jinyule.mirror.sender;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewParent;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import com.jinyule.mirror.sender.SessionUi.CardAction;
import com.jinyule.mirror.sender.SessionUi.CardButton;
import com.jinyule.mirror.sender.SessionUi.CardKind;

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
        NOT_FOUND, NO_NETWORK, REMOVED, NO_TV,
        BLOCKED, STILL_BLOCKED // 安静失败，去设置后再试仍失败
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
    /** 桌面收下请求以后，这么久还没弹询问、图标也没放上，就当成手机没让放。 */
    static final long PIN_SILENT_MS = 1500;
    /** 失焦超过阈值才算真的弹过询问，忽略权限不足时桌面一闪即关的确认页（iQOO 12 为 43ms）。 */
    static final long PROMPT_MIN_MS = 500;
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
    /** 点过「去打开」，图标还没放上。 */
    private static boolean wentToSettings;

    final LinearLayout card;
    final LinearLayout pinRow;
    private final MainActivity activity;
    private final PhoneUi ui;
    private Notice drawnNotice;
    private record PinRow(String id, String name) {}
    private PinRow drawnRow;
    /** 第几次点「放到桌面」：前一次的判断晚到时不算数。 */
    private int pinRequest;
    /** 这次点了以后桌面弹过询问，用户已经答完了（见 {@link #PROMPT_MIN_MS}）。 */
    private boolean pinPrompted;
    /** 窗口焦点从什么时候起不在镜投，在的时候是 0。 */
    private long unfocusedAtMs;
    private CastShortcuts.Ref waitingPin;
    private long waitingUntilMs;
    private long lastPollMs;

    HomeShortcut(MainActivity activity, PhoneUi ui) {
        this.activity = activity;
        this.ui = ui;
        card = ui.vbox();
        pinRow = ui.group();
        pinRow.setVisibility(View.GONE);
        pinRow.getViewTreeObserver().addOnWindowFocusChangeListener(has -> {
            long now = SystemClock.elapsedRealtime();
            if (has && unfocusedAtMs > 0 && now - unfocusedAtMs >= PROMPT_MIN_MS) pinPrompted = true;
            unfocusedAtMs = has ? 0 : now;
        });
        CastShortcuts.watch(activity);
    }

    /** 入口投不了时留下原因，首页回到前台时显示。上一次投屏的结果卡收掉，免得两张卡叠着。 */
    static void post(Kind kind, CastShortcuts.Ref ref, String tvName) {
        notice = new Notice(kind, ref, tvName, SystemClock.elapsedRealtime());
        fresh = true;
        MirrorService.dismissLastEnd();
    }

    static Notice notice() { return notice; }

    static void clear() {
        notice = null;
        fresh = false;
    }

    /** 用户删了这几台电视：说的是它们的提示收掉。 */
    static void forget(List<DeviceHistory.Entry> gone) {
        if (notice != null && notice.ref != null && notice.ref.indexIn(gone) >= 0) clear();
    }

    private static boolean blocked(Notice n) {
        return n != null && (n.kind == Kind.BLOCKED || n.kind == Kind.STILL_BLOCKED);
    }

    /** 首页回到前台后，用只投一个 App 接着投这台电视。和提示一样只在进程里传，不经 Intent。 */
    static void castSingle(TvList.Item tv) { single = tv; }

    /** 取走 {@link #castSingle} 留下的电视，没有时 null。 */
    static TvList.Item takeSingle() {
        TvList.Item tv = single;
        single = null;
        return tv;
    }

    /** 新提示滚到顶端；没找到电视时再搜一轮。优先选提示指向的历史项，找不到则保留手选项。 */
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
        DeviceHistory.Entry e = n.ref == null ? null : n.ref.find(DeviceHistory.load(activity));
        return e == null ? chosen : new TvList.Item(e.target(), e.tvId, true, false);
    }

    private void toTop() {
        for (ViewParent p = card.getParent(); p != null; p = p.getParent()) {
            if (p instanceof ScrollView scroll) {
                scroll.scrollTo(0, 0);
                return;
            }
        }
    }

    /** 每次刷新使用最近搜完的 elapsedRealtime。debug 夹具隐藏提示和图标入口。 */
    void bind(SessionStatus status, TvList.Item selected, long lastFoundMs, boolean ended, boolean fixture) {
        watchPin();
        // 开始投了，提示就过时了。结果卡也是：放提示时已经收掉旧的，还在就说明后来又投过一次（首页一次只摆一张卡）
        if (status != null || ended && !fixture) clear();
        if (status != null && status.phase == SessionStatus.Phase.CONNECTED && !castOnce()) {
            prefs().edit().putBoolean(KEY_CAST_ONCE, true).apply();
        }
        Notice n = notice;
        // 只清掉提示之后才搜到的电视。网络恢复时先让 resume 消费新提示，才能选中图标指向的电视。
        if (n != null && switch (n.kind) {
            case NOT_FOUND -> selected != null && selected.found && lastFoundMs > n.atMs
                    && n.ref.id().equals(CastShortcuts.Ref.of(selected).id());
            case NO_NETWORK -> !fresh && DeviceDiscovery.hasNetwork(activity);
            default -> false;
        }) clear();
        n = fixture ? null : notice;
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

    private void onButton(CardAction action) {
        Notice n = notice;
        if (action == CardAction.SHORTCUT_ALLOW) {
            openSettings(n);
            return;
        }
        clear();
        if (action == CardAction.SHORTCUT_SCAN) activity.openScan();
        else activity.startActivity(CastShortcuts.intent(activity, n == null ? null : n.ref));
        activity.refreshStatus();
    }

    static SessionUi.Card model(Notice n) {
        return switch (n.kind) {
            case NOT_FOUND -> SessionUi.notice(CardKind.WARN, "alert", Copy.f(CopyShortcut.SH_NOT_FOUND_TITLE, n.tvName),
                    CopyShortcut.SH_NOT_FOUND_BODY, new CardButton(CopyShortcut.SH_RETRY, CardAction.SHORTCUT_RETRY));
            case NO_NETWORK -> SessionUi.notice(CardKind.WARN, "wifi", CopyShortcut.SH_NO_NET_TITLE,
                    CopyShortcut.SH_NO_NET_BODY, new CardButton(CopyShortcut.SH_RETRY, CardAction.SHORTCUT_RETRY));
            case REMOVED, NO_TV -> SessionUi.notice(CardKind.NEUTRAL, "info",
                    n.kind == Kind.REMOVED ? CopyShortcut.SH_REMOVED_TITLE : CopyShortcut.SH_NO_TV_TITLE,
                    n.kind == Kind.REMOVED ? CopyShortcut.SH_REMOVED_BODY : CopyShortcut.SH_NO_TV_BODY,
                    new CardButton(CopyShortcut.SH_SCAN, CardAction.SHORTCUT_SCAN));
            case BLOCKED, STILL_BLOCKED -> SessionUi.notice(CardKind.NEUTRAL, "info", CopyShortcut.SH_BLOCKED_TITLE,
                    n.kind == Kind.BLOCKED ? CopyShortcut.SH_BLOCKED_BODY : CopyShortcut.SH_STILL_BLOCKED_BODY,
                    new CardButton(CopyShortcut.SH_ALLOW, CardAction.SHORTCUT_ALLOW));
        };
    }

    // ---------------- 放到桌面 ----------------

    private void bindPinRow(TvList.Item selected) {
        DeviceHistory.Entry tv = selected != null && selected.inHistory && CastShortcuts.pinSupported() && castOnce()
                ? CastShortcuts.Ref.of(selected).find(DeviceHistory.load(activity)) : null;
        CastShortcuts.Ref ref = tv == null ? null : CastShortcuts.Ref.of(tv);
        String name = ref == null || CastShortcuts.isPinned(ref) ? null : CastShortcuts.tvName(tv);
        PinRow key = name == null ? null : new PinRow(ref.id(), name);
        if (Objects.equals(key, drawnRow)) return;
        drawnRow = key;
        pinRow.removeAllViews();
        pinRow.setVisibility(key == null ? View.GONE : View.VISIBLE);
        if (key != null) pinRow.addView(ui.row(ui.iconBox("cast", false, false), CopyShortcut.SH_PIN_ROW,
                Copy.f(CopyShortcut.SH_PIN_ROW_SUB, name), ui.chevron(false), false, true, v -> pin(tv)));
    }

    private void pin(DeviceHistory.Entry tv) {
        CastShortcuts.Ref ref = CastShortcuts.Ref.of(tv);
        int request = ++pinRequest;
        pinPrompted = false;
        unfocusedAtMs = 0;
        if (blocked(notice)) dismiss(); // 又试一次：先收掉上次的说明，还是不行再出
        CastShortcuts.requestPin(activity, tv, asked -> {
            if (activity.isDestroyed() || request != pinRequest) return;
            waitingPin = ref;
            lastPollMs = SystemClock.elapsedRealtime();
            waitingUntilMs = lastPollMs + PIN_WATCH_MS;
            // 没给「桌面快捷方式」权限时，有的桌面收下请求却什么都不做；给了权限，有的桌面不问、直接放上。
            // 所以没弹询问还不能算没放上，要向系统重新读过才知道
            pinRow.postDelayed(() -> {
                if (asked && prompted()) return;
                CastShortcuts.sync(activity, () -> {
                    if (request == pinRequest && !(asked && prompted()) && !activity.isDestroyed()
                            && !CastShortcuts.isPinned(ref)) sayBlocked(ref, tv);
                });
            }, asked ? PIN_SILENT_MS : 0);
        });
    }

    /** 桌面的询问正开着，或者弹过、用户答完了：等结果就行，点了取消也不用再说什么。 */
    private boolean prompted() {
        return pinPrompted || unfocusedAtMs > 0;
    }

    /** 放上了就说一声、收掉「没让放」的提示。从设置回来时也靠这里：回到首页会重新读一次。 */
    private void watchPin() {
        CastShortcuts.Ref ref = waitingPin != null ? waitingPin : blocked(notice) ? notice.ref : null;
        if (ref == null) return;
        long now = SystemClock.elapsedRealtime();
        if (CastShortcuts.isPinned(ref)) {
            waitingPin = null;
            wentToSettings = false;
            if (blocked(notice)) clear();
            activity.showSnack(CopyShortcut.SH_PINNED, "check", 3000);
        } else if (waitingPin != null && now > waitingUntilMs) {
            waitingPin = null;
        } else if (waitingPin != null && now - lastPollMs >= PIN_POLL_MS) {
            lastPollMs = now;
            CastShortcuts.sync(activity);
        }
    }

    private void sayBlocked(CastShortcuts.Ref ref, DeviceHistory.Entry tv) {
        post(wentToSettings ? Kind.STILL_BLOCKED : Kind.BLOCKED, ref, CastShortcuts.tvName(tv));
        fresh = false; // 首页就在前台，马上画出来
        toTop();
        activity.refreshStatus();
    }

    /** 「去打开」。提示留着，回来还能照着看；第二次点说明直达的那一页没帮上忙，改去系统的应用信息页。 */
    private void openSettings(Notice n) {
        if (!ShortcutSettings.open(activity, !wentToSettings)) {
            activity.showSnack(Copy.P_SETTINGS_UNAVAILABLE, "info", 3000);
            return;
        }
        wentToSettings = true;
        // 从现在起重新算 5 分钟，在设置里找得久一点，回来提示也还在
        if (n != null) notice = new Notice(n.kind, n.ref, n.tvName, SystemClock.elapsedRealtime());
    }

    private boolean castOnce() { return prefs().getBoolean(KEY_CAST_ONCE, false); }

    private SharedPreferences prefs() {
        return activity.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
