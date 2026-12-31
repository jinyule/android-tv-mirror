package com.jinyule.mirror.sender;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import com.jinyule.mirror.sender.vd.ShizukuClient;
import com.jinyule.mirror.sender.vd.ShizukuStartWatch.Phase;
import com.jinyule.mirror.sender.vd.ShizukuStatus;
import com.jinyule.mirror.sender.vd.TouchMapper;
import com.jinyule.mirror.sender.vd.VdAppState.Location;
import com.jinyule.mirror.sender.vd.VdAppState.Playback;
import com.jinyule.mirror.sender.vd.VdParams;
import com.jinyule.mirror.sender.vd.VdRoute.Route;

import java.text.Collator;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

final class VdUi {
    private static final String PREFS = "virtual_display";
    private static final String ENABLED = "single_app";
    private static final String SELECTED = "selected";
    private static final String READY = "shizuku_was_ready";
    private static final String RECENT_PREFIX = "recent:";

    private static final Set<String> VIDEO = new HashSet<>(Arrays.asList(
            "tv.danmaku.bili", "com.bilibili.app.in", "com.tencent.qqlive", "com.qiyi.video",
            "com.youku.phone", "com.hunantv.imgo.activity", "com.ss.android.article.video",
            "com.ss.android.ugc.aweme", "com.smile.gifmaker", "com.kuaishou.nebula",
            "com.ss.android.ugc.aweme.lite", "com.google.android.youtube",
            "com.netflix.mediaclient", "org.videolan.vlc"));

    enum Start { SCREEN, SETUP, REACTIVATE, PICK_APP, APP }
    enum Mask { NONE, NO_PREVIEW, PROTECTED, EXITED, PHONE }

    static final class App {
        final String pkg, label;

        App(String pkg, String label) {
            this.pkg = pkg;
            this.label = label;
        }

        boolean video() { return VIDEO.contains(pkg); }

        /** 包名和名字都相同就算同一个（后台重新读的 App 列表和缓存的比，没变就不重画）。 */
        @Override public boolean equals(Object o) {
            return o instanceof App other && pkg.equals(other.pkg) && label.equals(other.label);
        }

        @Override public int hashCode() { return pkg.hashCode() * 31 + label.hashCode(); }
    }

    static final class Live {
        final App app;
        final TouchMapper touch;
        final Location location;
        final Playback playback;
        final boolean secure, audioFailed, hint, previewFailed;
        final int sdk;

        Live(App app, TouchMapper touch, Location location, Playback playback, boolean secure,
                boolean audioFailed, boolean hint, boolean previewFailed, int sdk) {
            this.app = app;
            this.touch = touch;
            this.location = location;
            this.playback = playback;
            this.secure = secure;
            this.audioFailed = audioFailed;
            this.hint = hint;
            this.previewFailed = previewFailed;
            this.sdk = sdk;
        }

        boolean portrait() { return touch != null && touch.logicalH > touch.logicalW; }

        boolean controls() { return location != Location.EXITED && location != Location.PHONE; }

        Mask mask() {
            if (location == Location.EXITED) return Mask.EXITED;
            if (location == Location.PHONE) return Mask.PHONE;
            if (secure) return Mask.PROTECTED;
            return hasPreview(sdk) && !previewFailed ? Mask.NONE : Mask.NO_PREVIEW;
        }
    }

    private VdUi() {}

    static boolean supported(int sdk) { return sdk >= ShizukuStatus.MIN_SDK; }
    static boolean hasPreview(int sdk) { return sdk >= 34; }
    static boolean lockMayStop(int sdk) { return supported(sdk) && !VdParams.trusted(sdk); }

    static int androidVersion(int sdk) { return sdk - 19; } // 29–32: 10, 11, 12, 12L
    static int androidLockVersion(int sdk) { return Math.min(12, androidVersion(sdk)); }

    static Start start(boolean single, int sdk, ShizukuStatus status, boolean wasReady, boolean hasApp) {
        return start(single, sdk, status, wasReady, hasApp, Phase.STABLE);
    }

    /** M3：确认期间先暂存目标，稳定后自动继续。用过的进重新激活，新用户进设置，过旧版本除外。 */
    static Start start(boolean single, int sdk, ShizukuStatus status, boolean wasReady, boolean hasApp, Phase phase) {
        if (!single) return Start.SCREEN;
        if (!supported(sdk)) return Start.SETUP;
        boolean confirming = phase == Phase.CONFIRMING;
        if (wasReady && (status == ShizukuStatus.NOT_RUNNING || status == ShizukuStatus.CONNECTING || confirming)
                && status != ShizukuStatus.SERVER_TOO_OLD) return Start.REACTIVATE;
        if (!status.ready() || confirming) return Start.SETUP;
        return hasApp ? Start.APP : Start.PICK_APP;
    }

    static int setupStep(ShizukuStatus status, boolean developer, boolean paired) {
        return setupStep(status, developer, paired, Phase.STABLE);
    }

    /** 确认期间停在启动步骤；本轮收到过 Binder 又停了也证明配对已通，只需重试启动（B7、M5）。 */
    static int setupStep(ShizukuStatus status, boolean developer, boolean paired, Phase phase) {
        if (confirming(status, phase)) return 4;
        return switch (status) {
            case READY -> 6;
            case PERMISSION_DENIED, NEED_PERMISSION -> 5;
            case NOT_INSTALLED -> 1;
            case NOT_RUNNING, CONNECTING -> !developer ? 2 : paired || phase == Phase.STOPPED_AGAIN ? 4 : 3;
            default -> 0;
        };
    }

    private static boolean confirming(ShizukuStatus status, Phase phase) {
        return phase == Phase.CONFIRMING && status != ShizukuStatus.SERVER_TOO_OLD;
    }

    /** 重新激活顺序，0 表示版本过旧；撤销过授权才显示 GRANT。 */
    static final int REACT_DEVELOPER = 1, REACT_WIRELESS = 2, REACT_START = 3, REACT_GRANT = 4, REACT_DONE = 5;

    static int reactStep(ShizukuStatus status, boolean developer, boolean wireless, Phase phase) {
        if (status == ShizukuStatus.SERVER_TOO_OLD) return 0;
        if (phase == Phase.CONFIRMING) return REACT_START;
        switch (status) {
            case READY: return REACT_DONE;
            case NEED_PERMISSION, PERMISSION_DENIED: return REACT_GRANT;
            case CONNECTING: return REACT_START;
            default: return !developer ? REACT_DEVELOPER : wireless ? REACT_START : REACT_WIRELESS;
        }
    }

    /** 阶段 → 页面上的步骤序号：开发者选项开着时不显示「打开开发者选项」那一步，后面的序号前移一位。 */
    static int reactDisplay(int stage, boolean developer) {
        if (stage == 0) return 0;
        return developer ? stage - 1 : stage;
    }

    /** Shizuku 真的激活好了：就绪，而且收到 binder 后稳定了 {@link com.jinyule.mirror.sender.vd.ShizukuStartWatch#CONFIRM_MS}。 */
    static boolean activated(ShizukuStatus status, Phase phase) {
        return status.ready() && phase == Phase.STABLE;
    }

    static boolean settled(ShizukuClient.Snapshot s) {
        return s.status.ready() && s.phase != Phase.CONFIRMING;
    }

    /** 「启动 Shizuku」那一步的说明（第一次设置第 4 步、重新激活第 2 步共用，B7 改进方案 C）。 */
    static String startBody(Phase phase) {
        switch (phase) {
            case WAITING: return Copy.VD_START_WAITING;
            case CONFIRMING: return Copy.VD_START_CONFIRMING;
            case STOPPED_AGAIN: return Copy.VD_START_STOPPED;
            case NOT_STARTED: return Copy.VD_START_NOT_STARTED;
            default: return Copy.VD_STEP4_BODY;
        }
    }

    /** 「启动」那一步用出错样式：刚启动又停了、点了启动还没起来。 */
    static boolean startFailed(Phase phase) {
        return phase == Phase.STOPPED_AGAIN || phase == Phase.NOT_STARTED;
    }

    /** 「启动」那一步的按钮；确认中不给按钮（等 3 秒就有结论）。 */
    static String startButton(Phase phase) {
        if (phase == Phase.CONFIRMING) return null;
        return phase == Phase.STOPPED_AGAIN ? Copy.VD_START_STOPPED_BTN : Copy.VD_STEP4_BTN;
    }

    /** 没收到 Binder 不足以判定失效，至少两次主动启动都没成功才强调重新配对。 */
    static boolean repairEmphasized(Phase phase, int tries) {
        return phase == Phase.NOT_STARTED && tries >= 2;
    }

    /** 收到 binder 后（确认中 / 已稳定）不显示「重新配对」卡，免得刚起来就把人带走。 */
    static boolean showRepair(Phase phase) {
        return phase != Phase.CONFIRMING && phase != Phase.STABLE;
    }

    /** 配对页开着时又收到过 binder：Shizuku 这期间起来过（哪怕马上又停了），回到进来的那一页（检视 M5）。 */
    static boolean leavePair(int receivedNow, int receivedAtOpen) {
        return receivedNow > receivedAtOpen;
    }

    static String mediaLabel(Playback state, boolean notification) {
        switch (state) {
            case PLAYING: return notification ? Copy.N_ACT_VD_PAUSE : Copy.VD_BAR_PAUSE;
            case PAUSED: return notification ? Copy.N_ACT_VD_PLAY : Copy.VD_BAR_PLAY;
            default: return Copy.VD_BAR_PP;
        }
    }

    /** 首页「投什么」行和操作坞要不要提示先处理 Shizuku（连接中是一瞬间的状态，不提示）。 */
    static boolean needsShizuku(ShizukuStatus status) {
        return !status.ready() && status != ShizukuStatus.CONNECTING;
    }

    /** 检视 m4 定论：未就绪的提示按 Shizuku 状态区分（点开始时进的页面和提示一致，见 {@link #start}）。 */
    static String rowSub(int sdk, ShizukuStatus status, boolean wasReady) {
        return shizukuHint(sdk, status, wasReady, false);
    }

    static String dock(int sdk, ShizukuStatus status, boolean wasReady) {
        return shizukuHint(sdk, status, wasReady, true);
    }

    private static String shizukuHint(int sdk, ShizukuStatus status, boolean wasReady, boolean dock) {
        if (!needsShizuku(status)) {
            if (dock) return lockMayStop(sdk) ? Copy.VD_DOCK_PRE_A12 : Copy.VD_DOCK_PRE;
            return lockMayStop(sdk) ? Copy.VD_ROW_APP_SUB_A12 : Copy.VD_ROW_APP_SUB;
        }
        if (status == ShizukuStatus.NOT_RUNNING && wasReady) {
            return dock ? Copy.VD_DOCK_PRE_REACT : Copy.VD_ROW_APP_REACT;
        }
        return switch (status) {
            case NEED_PERMISSION, PERMISSION_DENIED -> dock ? Copy.VD_DOCK_PRE_UNAUTH : Copy.VD_ROW_APP_UNAUTH;
            case SERVER_TOO_OLD -> dock ? Copy.VD_DOCK_PRE_OLDSHIZUKU : Copy.VD_ROW_APP_OLDSHIZUKU;
            default -> dock ? Copy.VD_DOCK_PRE_SETUP : Copy.VD_ROW_APP_SETUP;
        };
    }

    /** 检视 m3：文案里用 **…** 标加粗（文案改了加粗不会悄悄消失）。返回去掉标记的文字和加粗区间。 */
    static final class Marked {
        final String text;
        /** 成对的 [开始, 结束)。 */
        final int[] bold;

        Marked(String text, int[] bold) {
            this.text = text;
            this.bold = bold;
        }
    }

    static Marked marked(String value) {
        int open = value.indexOf("**");
        if (open < 0) return new Marked(value, new int[0]);
        StringBuilder text = new StringBuilder(value.length());
        int[] ranges = new int[value.length() / 2];
        int start = 0, count = 0;
        while (open >= 0) {
            int close = value.indexOf("**", open + 2);
            if (close < 0) break; // 未闭合的标记照原文显示
            ranges[count++] = text.append(value, start, open).length();
            ranges[count++] = text.append(value, open + 2, close).length();
            start = close + 2;
            open = value.indexOf("**", start);
        }
        return new Marked(text.append(value, start, value.length()).toString(), Arrays.copyOf(ranges, count));
    }

    static String optionState(int sdk, ShizukuStatus status, boolean wasReady, App app) {
        return optionState(sdk, status, Phase.STABLE, wasReady, app);
    }

    /** 复检 M3：收到 binder 还在确认（{@link Phase#CONFIRMING}）时说「正在确认」，不说「已设置好」。 */
    static String optionState(int sdk, ShizukuStatus status, Phase phase, boolean wasReady, App app) {
        if (!supported(sdk)) return Copy.f(Copy.VD_STATE_OLD, androidVersion(sdk));
        if (confirming(status, phase)) return Copy.VD_STATE_CONFIRMING;
        switch (status) {
            case READY: return readyLabel(app);
            case NOT_RUNNING: return wasReady ? Copy.VD_STATE_REACT : Copy.VD_STATE_SETUP;
            case SERVER_TOO_OLD: return Copy.VD_STATE_OLDSHIZUKU;
            case NEED_PERMISSION, PERMISSION_DENIED: return Copy.VD_STATE_UNAUTH;
            default: return Copy.VD_STATE_SETUP;
        }
    }

    static String readyLabel(App app) {
        return app == null ? Copy.VD_STATE_READY_SHORT : Copy.f(Copy.VD_STATE_READY, app.label);
    }

    /** 首次选 App 直接点单独投，有选择且可用时才另给更换入口。 */
    static boolean changeAppLink(Route r, App app) {
        return app != null && !r.disabled();
    }

    static List<SessionUi.InfoRow> infoRows(Live live, boolean compat) {
        List<SessionUi.InfoRow> rows = new ArrayList<>();
        if (live.portrait()) rows.add(new SessionUi.InfoRow(SessionUi.RowKind.PLAIN, "info",
                Copy.f(Copy.VD_PORT, live.app.label), null));
        if (lockMayStop(live.sdk)) rows.add(new SessionUi.InfoRow(SessionUi.RowKind.PLAIN, "lock",
                Copy.f(Copy.VD_A12_LOCK, androidLockVersion(live.sdk)), null));
        if (live.audioFailed) rows.add(new SessionUi.InfoRow(SessionUi.RowKind.WARN, "micoff",
                Copy.f(Copy.VD_AUDIO_PHONE, live.app.label), null));
        if (compat) rows.add(new SessionUi.InfoRow(SessionUi.RowKind.PLAIN, "info", Copy.P_COMPAT, null));
        return rows;
    }

    /** 首次点按后隐藏提示。竖屏提示适用于全部 App，「点视频」仅适用于视频 App。 */
    static String previewHint(Live live) {
        if (!live.hint) return null;
        if (live.portrait()) return Copy.VD_PREV_HINT_PORT;
        return live.app.video() ? Copy.VD_PREV_HINT : null;
    }

    /** 路径小标签的各段：按「›」切开、去掉两边空白和空段（dev-verify-4 A4）。 */
    static List<String> crumbs(String path) {
        List<String> out = new ArrayList<>();
        if (path == null) return out;
        for (String part : path.split("›")) {
            String t = part.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    /** 移除全屏层前须走关闭流程恢复系统栏。 */
    static boolean closesFull(boolean fullOpen, boolean incomingIsFull) {
        return fullOpen && !incomingIsFull;
    }

    enum Back { HIDE_IME, CLOSE_FULL, CLOSE_PAGE, NONE }

    /** 返回依次收起输入法、全屏、二级页；无覆盖层交给系统。 */
    static Back back(boolean imeShown, boolean full, boolean pageOpen) {
        if (!full && !pageOpen) return Back.NONE;
        if (imeShown) return Back.HIDE_IME;
        return full ? Back.CLOSE_FULL : Back.CLOSE_PAGE;
    }

    /** App 回到手机或音频转移失败时，不能再说声音只从电视出。 */
    static String appRowSub(Live live) {
        if (live != null && live.location == Location.PHONE) return Copy.VD_APP_ROW_SUB_ONPHONE;
        if (live != null && live.audioFailed) return Copy.VD_APP_ROW_SUB_AUDIO_PHONE;
        return Copy.VD_APP_ROW_SUB;
    }

    /** 预览遮罩图标（dev-verify-4 C6，按原型）：受保护 = 盾牌，App 在手机上 = 移回手机，其余 = 后台屏。 */
    static String maskIcon(Mask mask) {
        switch (mask) {
            case PROTECTED: return "shield";
            case PHONE: return "tophone";
            default: return "vd";
        }
    }

    /** 预览和全屏始终黑底，只有日间卡片描边要适应外面的浅色页面。 */
    static final class PreviewColors {
        private static final PhoneColors DARK = PhoneColors.NIGHT;
        final int eyebrow = DARK.amber, timer = DARK.text1;
        final int maskText = DARK.text2, maskIcon = DARK.text3;
        final int fullLabel = DARK.text3, fullIcon = DARK.text1, fullButton = DARK.surface2;
        final int ripple = PhoneColors.alpha(DARK.amber, .55f);
        final int border;

        PreviewColors(PhoneColors c) { border = c.night ? ripple : c.amberLine; }
    }

    static CharSequence overlay(Live live) {
        switch (live.mask()) {
            case NO_PREVIEW: return live.previewFailed ? Copy.VD_PREV_ERROR : Copy.VD_PREV_NONE;
            case PROTECTED: return Copy.VD_PREV_BLACK;
            case EXITED: return Copy.f(Copy.VD_PREV_EXITED, live.app.label);
            case PHONE: return Copy.f(Copy.VD_PREV_ONPHONE, live.app.label);
            default: return null;
        }
    }

    /** 旋转容器的子 View 收到的是本地坐标，整张预览和竖屏裁剪共用这个变换。 */
    static float[] touchTransform(TouchMapper touch, int viewW, int viewH, boolean cropped) {
        int width = cropped ? touch.rectW : touch.surfaceW;
        int height = cropped ? touch.rectH : touch.surfaceH;
        return new float[] {width / (float) viewW, height / (float) viewH,
                cropped ? touch.left : 0, cropped ? touch.top : 0};
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    static boolean single(Context context) { return prefs(context).getBoolean(ENABLED, false); }
    static void setSingle(Context context, boolean single) { prefs(context).edit().putBoolean(ENABLED, single).apply(); }
    static boolean wasReady(Context context) { return prefs(context).getBoolean(READY, false); }
    static void markReady(Context context) {
        if (!wasReady(context)) prefs(context).edit().putBoolean(READY, true).apply();
    }

    static void chooseApp(Context context, App app) {
        prefs(context).edit().putString(SELECTED, app.pkg).putBoolean(ENABLED, true).apply();
    }

    static void rememberSelection(Context context, String pkg) {
        prefs(context).edit().putString(SELECTED, pkg).apply();
    }

    static String selectedPackage(Context context) { return prefs(context).getString(SELECTED, null); }

    static App selected(Context context) {
        String pkg = selectedPackage(context);
        if (pkg == null) return null;
        PackageManager pm = context.getPackageManager();
        if (pm.getLaunchIntentForPackage(pkg) == null) return null;
        try {
            return new App(pkg, pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString());
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        }
    }

    static void rememberApp(Context context, String pkg) {
        prefs(context).edit().putLong(RECENT_PREFIX + pkg, System.currentTimeMillis()).apply();
    }

    static long lastUsed(Context context, App app) { return prefs(context).getLong(RECENT_PREFIX + app.pkg, 0); }

    static List<App> apps(Context context) {
        PackageManager pm = context.getPackageManager();
        Map<String, App> unique = new LinkedHashMap<>();
        Intent query = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        for (ResolveInfo r : pm.queryIntentActivities(query, 0)) {
            if (r.activityInfo == null) continue;
            String pkg = r.activityInfo.packageName;
            if (pkg.equals(context.getPackageName())) continue;
            unique.putIfAbsent(pkg, new App(pkg, r.activityInfo.applicationInfo.loadLabel(pm).toString()));
        }
        List<App> apps = new ArrayList<>(unique.values());
        Collator sort = Collator.getInstance(Locale.SIMPLIFIED_CHINESE);
        Collections.sort(apps, (a, b) -> sort.compare(a.label, b.label));
        return apps;
    }
}
