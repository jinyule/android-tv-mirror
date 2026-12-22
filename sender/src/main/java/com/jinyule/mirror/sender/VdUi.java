package com.jinyule.mirror.sender;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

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
        final String pkg;
        final String label;

        App(String pkg, String label) {
            this.pkg = pkg;
            this.label = label;
        }

        boolean video() { return VIDEO.contains(pkg); }

        /** 包名和名字都相同就算同一个（后台重新读的 App 列表和缓存的比，没变就不重画）。 */
        @Override public boolean equals(Object o) {
            if (!(o instanceof App)) return false;
            App other = (App) o;
            return pkg.equals(other.pkg) && label.equals(other.label);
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

    /**
     * 点「开始投屏」/ 在「投什么」里选单独投时去哪（检视 M3）：Shizuku 刚收到 binder、还在确认（{@link Phase#CONFIRMING}）
     * 时不直接开始，进重新激活页（曾经就绪过）或设置页，由那一页暂存目标、稳定后自动继续、又停了给重试。
     * 已经稳定且已授权的照旧直接开始。
     */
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
        switch (status) {
            case READY: return 6;
            case PERMISSION_DENIED:
            case NEED_PERMISSION: return 5;
            case SERVER_TOO_OLD: return 0;
            case NOT_INSTALLED: return 1;
            case NOT_RUNNING:
            case CONNECTING:
                return !developer ? 2 : !paired ? 3 : 4;
            default: return 0;
        }
    }

    /**
     * 第一次设置当前在第几步，带上启动判定（dev-verify-5-user B7）：刚收到 Shizuku binder、还在确认它没有马上断开时
     * 停在第 4 步「启动 Shizuku」，确认稳定后才往下走（授权 / 设置好了）。
     */
    static int setupStep(ShizukuStatus status, boolean developer, boolean paired, Phase phase) {
        if (phase == Phase.CONFIRMING && status != ShizukuStatus.SERVER_TOO_OLD) return 4;
        // 检视 M5：这一轮收到过 binder 又马上停了 = 配对是通的，停在第 4 步给重试，不退回「看配对步骤」
        if (phase == Phase.STOPPED_AGAIN && developer
                && (status == ShizukuStatus.NOT_RUNNING || status == ShizukuStatus.CONNECTING)) return 4;
        return setupStep(status, developer, paired);
    }

    /**
     * 重新激活页走到哪一阶段（B7；检视 m2）：{@link #REACT_DEVELOPER} 先打开开发者选项（用过以后又关掉了）、
     * {@link #REACT_WIRELESS} 打开无线调试、{@link #REACT_START} 在 Shizuku 里点启动、{@link #REACT_GRANT} 允许镜投使用
     * （授权被撤销过时才出现）、{@link #REACT_DONE} 激活好了（页面随即关掉）；0 = Shizuku 版本太旧。
     */
    static final int REACT_DEVELOPER = 1, REACT_WIRELESS = 2, REACT_START = 3, REACT_GRANT = 4, REACT_DONE = 5;

    static int reactStep(ShizukuStatus status, boolean developer, boolean wireless, Phase phase) {
        if (status == ShizukuStatus.SERVER_TOO_OLD) return 0;
        if (phase == Phase.CONFIRMING) return REACT_START;
        switch (status) {
            case READY: return REACT_DONE;
            case NEED_PERMISSION:
            case PERMISSION_DENIED: return REACT_GRANT;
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

    /**
     * 「重新配对」卡要不要强调（检视 M6）：先重试启动，从镜投去点了两次以上还没收到启动成功的消息才强调；
     * 没有 binder 本身说明不了是配对失效。
     */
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
        switch (notReady(status, wasReady)) {
            case REACTIVATE: return Copy.VD_ROW_APP_REACT;
            case UNAUTH: return Copy.VD_ROW_APP_UNAUTH;
            case OLD_SHIZUKU: return Copy.VD_ROW_APP_OLDSHIZUKU;
            case SETUP: return Copy.VD_ROW_APP_SETUP;
            default: return lockMayStop(sdk) ? Copy.VD_ROW_APP_SUB_A12 : Copy.VD_ROW_APP_SUB;
        }
    }

    static String dock(int sdk, ShizukuStatus status, boolean wasReady) {
        switch (notReady(status, wasReady)) {
            case REACTIVATE: return Copy.VD_DOCK_PRE_REACT;
            case UNAUTH: return Copy.VD_DOCK_PRE_UNAUTH;
            case OLD_SHIZUKU: return Copy.VD_DOCK_PRE_OLDSHIZUKU;
            case SETUP: return Copy.VD_DOCK_PRE_SETUP;
            default: return lockMayStop(sdk) ? Copy.VD_DOCK_PRE_A12 : Copy.VD_DOCK_PRE;
        }
    }

    private enum NotReady { NONE, SETUP, REACTIVATE, UNAUTH, OLD_SHIZUKU }

    private static NotReady notReady(ShizukuStatus status, boolean wasReady) {
        if (!needsShizuku(status)) return NotReady.NONE;
        switch (status) {
            case NOT_RUNNING: return wasReady ? NotReady.REACTIVATE : NotReady.SETUP;
            case NEED_PERMISSION:
            case PERMISSION_DENIED: return NotReady.UNAUTH;
            case SERVER_TOO_OLD: return NotReady.OLD_SHIZUKU;
            default: return NotReady.SETUP;
        }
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
        StringBuilder sb = new StringBuilder();
        List<Integer> ranges = new ArrayList<>();
        int i = 0;
        while (true) {
            int open = value.indexOf("**", i);
            int close = open < 0 ? -1 : value.indexOf("**", open + 2);
            if (close < 0) {
                sb.append(value, i, value.length());
                break;
            }
            sb.append(value, i, open);
            ranges.add(sb.length());
            sb.append(value, open + 2, close);
            ranges.add(sb.length());
            i = close + 2;
        }
        int[] bold = new int[ranges.size()];
        for (int k = 0; k < bold.length; k++) bold[k] = ranges.get(k);
        return new Marked(sb.toString(), bold);
    }

    static String optionState(int sdk, ShizukuStatus status, boolean wasReady, App app) {
        return optionState(sdk, status, Phase.STABLE, wasReady, app);
    }

    /** 复检 M3：收到 binder 还在确认（{@link Phase#CONFIRMING}）时说「正在确认」，不说「已设置好」。 */
    static String optionState(int sdk, ShizukuStatus status, Phase phase, boolean wasReady, App app) {
        if (!supported(sdk)) return Copy.f(Copy.VD_STATE_OLD, androidVersion(sdk));
        if (phase == Phase.CONFIRMING && status != ShizukuStatus.SERVER_TOO_OLD) return Copy.VD_STATE_CONFIRMING;
        switch (status) {
            case READY: return app == null ? Copy.VD_STATE_READY_SHORT : Copy.f(Copy.VD_STATE_READY, app.label);
            case NOT_RUNNING: return wasReady ? Copy.VD_STATE_REACT : Copy.VD_STATE_SETUP;
            case SERVER_TOO_OLD: return Copy.VD_STATE_OLDSHIZUKU;
            case NEED_PERMISSION:
            case PERMISSION_DENIED: return Copy.VD_STATE_UNAUTH;
            default: return Copy.VD_STATE_SETUP;
        }
    }

    /**
     * 「投什么」面板里单独投选项下面要不要给「换一个 App」：选过 App、这台手机能单独投（{@code r} 不是置灰的那两种）。
     * 没选过 App 时点单独投本来就进选 App 页，不用给（用户 12-19 夜：选过一次后面板里换不了 App）。
     */
    static boolean changeAppLink(Route r, App app) {
        return app != null && !r.disabled();
    }

    static List<SessionUi.InfoRow> infoRows(Live live, boolean compat) {
        List<SessionUi.InfoRow> rows = new ArrayList<>();
        // dev-verify-4 C5：原型用 info 图标
        if (live.portrait()) rows.add(new SessionUi.InfoRow(SessionUi.RowKind.PLAIN, "info",
                Copy.f(Copy.VD_PORT, live.app.label), null));
        if (lockMayStop(live.sdk)) rows.add(new SessionUi.InfoRow(SessionUi.RowKind.PLAIN, "lock",
                Copy.f(Copy.VD_A12_LOCK, androidLockVersion(live.sdk)), null));
        if (live.audioFailed) rows.add(new SessionUi.InfoRow(SessionUi.RowKind.WARN, "micoff",
                Copy.f(Copy.VD_AUDIO_PHONE, live.app.label), null));
        if (compat) rows.add(new SessionUi.InfoRow(SessionUi.RowKind.PLAIN, "info", Copy.P_COMPAT, null));
        return rows;
    }

    /**
     * 预览卡底部的小提示（IMPL-SPEC §12.3 投屏页第 1 条）；用户第一次点按后不再显示。「在这里点一个视频」只对
     * 视频 App 显示（真机走查 §6.3 第 6 条：Gmail 也显示了）；竖屏提示对所有 App 都适用。
     */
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

    /**
     * dev-verify-4 R3-1：要换上的覆盖层不是全屏层本身、而全屏层还开着时，先走关闭全屏（恢复系统栏），
     * 不能只把全屏层的 View 拿掉。
     */
    static boolean closesFull(boolean fullOpen, boolean incomingIsFull) {
        return fullOpen && !incomingIsFull;
    }

    enum Back { HIDE_IME, CLOSE_FULL, CLOSE_PAGE, NONE }

    /**
     * 返回键 / 返回手势先关哪一层（WP-V-verify §7.3 第 1 条）：选 App 页输入法弹着时，第一次只收起输入法，
     * 再按才关页；然后是全屏操作层、二级页。什么都没开时交给系统（{@link Back#NONE}）。
     */
    static Back back(boolean imeShown, boolean full, boolean pageOpen) {
        if (!full && !pageOpen) return Back.NONE;
        if (imeShown) return Back.HIDE_IME;
        return full ? Back.CLOSE_FULL : Back.CLOSE_PAGE;
    }

    /**
     * 「电视上：X」行的副文（WP-V-verify §7.3 第 3 条）：App 在手机上时声音已回到手机，声音转不到电视时从手机外放，
     * 这两种都不能再写「声音只从电视出」。
     */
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

    /**
     * 预览卡和全屏操作层的颜色（dev-verify-4 A1）。这两块的底永远是黑的，所以日间也用夜间 / 固定的值，
     * 不能用日间的银幕令牌（日间 screenAmber、screenText 是给浅色纸面用的深色）。只有卡片描边在日间用
     * 日间琥珀描边（原型日间 rgba(176,116,20,.55)，描边外面是浅色页面）。
     */
    static final class PreviewColors {
        /** 左上「● 正在投屏」的点和字：#F3B54A。 */
        final int eyebrow;
        /** 右上计时：#EFEAE2。 */
        final int timer;
        /** 卡片 1 dp 描边：琥珀 55%。 */
        final int border;
        /** 遮罩两行字 #A8A29A、图标 #8C877E。 */
        final int maskText, maskIcon;
        /** 全屏层按钮下的说明、竖屏标题：#8C877E；按钮图标 #EFEAE2、按钮底 #1E1D21。 */
        final int fullLabel, fullIcon, fullButton;
        /** 触点涟漪：琥珀 55%（再乘动画透明度）。 */
        final int ripple;

        PreviewColors(PhoneColors c) {
            PhoneColors n = PhoneColors.NIGHT;
            eyebrow = n.amber;
            timer = n.text1;
            border = c.night ? PhoneColors.alpha(n.amber, .55f) : c.amberLine;
            maskText = n.text2;
            maskIcon = n.text3;
            fullLabel = n.text3;
            fullIcon = n.text1;
            fullButton = n.surface2;
            ripple = PhoneColors.alpha(n.amber, .55f);
        }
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
