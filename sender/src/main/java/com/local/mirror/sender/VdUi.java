package com.local.mirror.sender;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;

import com.local.mirror.sender.vd.ShizukuStatus;
import com.local.mirror.sender.vd.TouchMapper;
import com.local.mirror.sender.vd.VdAppState.Location;
import com.local.mirror.sender.vd.VdAppState.Playback;
import com.local.mirror.sender.vd.VdParams;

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
        if (!single) return Start.SCREEN;
        if (!supported(sdk)) return Start.SETUP;
        if (status == ShizukuStatus.NOT_RUNNING && wasReady) return Start.REACTIVATE;
        if (!status.ready()) return Start.SETUP;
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

    static String mediaLabel(Playback state, boolean notification) {
        switch (state) {
            case PLAYING: return notification ? Copy.N_ACT_VD_PAUSE : Copy.VD_BAR_PAUSE;
            case PAUSED: return notification ? Copy.N_ACT_VD_PLAY : Copy.VD_BAR_PLAY;
            default: return Copy.VD_BAR_PP;
        }
    }

    static String rowSub(int sdk, boolean ready) {
        return !ready ? Copy.VD_ROW_APP_REACT : lockMayStop(sdk) ? Copy.VD_ROW_APP_SUB_A12 : Copy.VD_ROW_APP_SUB;
    }

    static String dock(int sdk, boolean ready) {
        return !ready ? Copy.VD_DOCK_PRE_REACT : lockMayStop(sdk) ? Copy.VD_DOCK_PRE_A12 : Copy.VD_DOCK_PRE;
    }

    static String optionState(int sdk, ShizukuStatus status, boolean wasReady, App app) {
        if (!supported(sdk)) return Copy.f(Copy.VD_STATE_OLD, androidVersion(sdk));
        switch (status) {
            case READY: return app == null ? Copy.VD_STATE_READY_SHORT : Copy.f(Copy.VD_STATE_READY, app.label);
            case NOT_RUNNING: return wasReady ? Copy.VD_STATE_REACT : Copy.VD_STATE_SETUP;
            case SERVER_TOO_OLD: return Copy.VD_STATE_OLDSHIZUKU;
            case NEED_PERMISSION:
            case PERMISSION_DENIED: return Copy.VD_STATE_UNAUTH;
            default: return Copy.VD_STATE_SETUP;
        }
    }

    static List<SessionUi.InfoRow> infoRows(Live live, boolean compat) {
        List<SessionUi.InfoRow> rows = new ArrayList<>();
        if (live.portrait()) rows.add(new SessionUi.InfoRow(SessionUi.RowKind.PLAIN, "phone",
                Copy.f(Copy.VD_PORT, live.app.label), null));
        if (lockMayStop(live.sdk)) rows.add(new SessionUi.InfoRow(SessionUi.RowKind.PLAIN, "lock",
                Copy.f(Copy.VD_A12_LOCK, androidLockVersion(live.sdk)), null));
        if (live.audioFailed) rows.add(new SessionUi.InfoRow(SessionUi.RowKind.WARN, "micoff",
                Copy.f(Copy.VD_AUDIO_PHONE, live.app.label), null));
        if (compat) rows.add(new SessionUi.InfoRow(SessionUi.RowKind.PLAIN, "info", Copy.P_COMPAT, null));
        return rows;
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

    static App selected(Context context) {
        String pkg = prefs(context).getString(SELECTED, null);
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
