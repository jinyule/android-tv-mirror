package com.local.mirror.sender;

import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.text.Editable;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.local.mirror.sender.vd.ShizukuClient;
import com.local.mirror.sender.vd.ShizukuStatus;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;

/** 选投屏内容、设置 Shizuku 和选 App。 */
final class VdPages {
    private static final int REQ_PAIR = 41;
    private static final int REQ_SHIZUKU = 42;
    private static final String SHIZUKU_SITE = "https://shizuku.rikka.app/download/";
    private static final String PAIRED = "visited_pairing";
    private enum Page { NONE, SETUP, REACTIVATE, APPS, LIVE_APPS }

    private final MainActivity activity;
    private final PhoneUi ui;
    private final ShizukuClient shizuku;
    private final ShizukuClient.Listener listener = state -> statusChanged();
    private Page page = Page.NONE;
    private Target next;
    private boolean fromOptions;
    private boolean resumed;
    private Object drawnState;
    private TestExtras.VdCase test;
    private EditText search;

    VdPages(MainActivity activity, PhoneUi ui) {
        this.activity = activity;
        this.ui = ui;
        shizuku = ShizukuClient.get(activity);
    }

    int sdk() { return test == null ? Build.VERSION.SDK_INT : test.sdk(); }
    ShizukuStatus status() { return test == null ? shizuku.status() : test.shizuku(); }
    boolean wasReady() { return test == null ? VdUi.wasReady(activity) : test == TestExtras.VdCase.V04 || test == TestExtras.VdCase.V11; }
    boolean single() { return test == null ? VdUi.single(activity) : test.single(); }
    /**
     * 检视 m6：已选 App 的名字缓存起来（首页每 500 ms 刷新一次，不能每次都查 PackageManager）；
     * 选择变了或回到前台（可能卸载 / 改名过）时重新读。
     */
    VdUi.App selected() {
        if (test != null) return test.single() ? TestExtras.APP : null;
        String pkg = VdUi.selectedPackage(activity);
        if (!selectedLoaded || !java.util.Objects.equals(pkg, selectedPkg)) {
            selectedPkg = pkg;
            selectedApp = VdUi.selected(activity);
            selectedLoaded = true;
        }
        return selectedApp;
    }

    private String selectedPkg;
    private VdUi.App selectedApp;
    private boolean selectedLoaded;
    /** 检视 m6：App 图标按包名缓存（选 App 页每输入一个字就重画整个列表），回到前台时清空。 */
    private final java.util.Map<String, android.graphics.drawable.Drawable.ConstantState> icons = new java.util.HashMap<>();

    private android.graphics.drawable.Drawable appIcon(String pkg)
            throws android.content.pm.PackageManager.NameNotFoundException {
        android.graphics.drawable.Drawable.ConstantState cached = icons.get(pkg);
        if (cached != null) return cached.newDrawable(activity.getResources());
        android.graphics.drawable.Drawable d = activity.getPackageManager().getApplicationIcon(pkg);
        android.graphics.drawable.Drawable.ConstantState state = d.getConstantState();
        if (state != null) icons.put(pkg, state);
        return d;
    }
    boolean open() { return page != Page.NONE; }

    void resume() {
        resumed = true;
        selectedLoaded = false;
        icons.clear();
        shizuku.addListener(listener);
        if (test == null) shizuku.refreshPermission();
        statusChanged();
    }

    void pause() {
        resumed = false;
        shizuku.removeListener(listener);
    }

    void save(Bundle out) {
        out.putString("vdPage", page.name());
        out.putBoolean("vdFromOptions", fromOptions);
        if (next != null) {
            out.putString("vdHost", next.host);
            out.putString("vdName", next.name);
            out.putInt("vdPort", next.port);
        }
        if (search != null) out.putString("vdSearch", search.getText().toString());
    }

    void restore(Bundle state) {
        String host = state.getString("vdHost");
        if (host != null) next = Target.of(state.getString("vdName"), host, state.getInt("vdPort"));
        fromOptions = state.getBoolean("vdFromOptions");
        page = Page.valueOf(state.getString("vdPage", Page.NONE.name()));
        if (page == Page.APPS || page == Page.LIVE_APPS) renderApps(state.getString("vdSearch", ""));
        else renderSetup();
    }

    void test(TestExtras.VdCase sample) {
        back();
        test = sample;
        if (sample == null) return;
        switch (sample) {
            case V01:
            case V02:
                activity.showVdOptions();
                break;
            case V05: case V06: case V07: case V08: case V09: case V10: case V31:
                setup(false, false, null);
                if (sample == TestExtras.VdCase.V08) {
                    new AlertDialog.Builder(activity).setTitle(Copy.VD_TEST_GRANT_TITLE)
                            .setMessage(Copy.VD_TEST_GRANT_BODY)
                            .setPositiveButton(Copy.VD_TEST_ALLOW, null)
                            .setNegativeButton(Copy.VD_TEST_DENY, null).show();
                }
                break;
            case V11:
                setup(true, false, null);
                break;
            case V12: case V13: case V14:
                openApps(false, null, sample == TestExtras.VdCase.V13 ? Copy.VD_TEST_QUERY
                        : sample == TestExtras.VdCase.V14 ? Copy.VD_TEST_NO_QUERY : "");
                break;
            default:
                break;
        }
    }

    boolean back() {
        if (page == Page.NONE) return false;
        close();
        activity.refreshStatus();
        return true;
    }

    private void close() {
        if (search != null) {
            activity.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(search.getWindowToken(), 0);
            search = null;
        }
        page = Page.NONE;
        next = null;
        fromOptions = false;
        drawnState = null;
        activity.showVdOverlay(null);
    }

    void start(Target target) {
        VdUi.App app = selected();
        switch (VdUi.start(single(), sdk(), status(), wasReady(), app != null)) {
            case SCREEN: activity.beginStart(target, null); break;
            case APP: activity.beginStart(target, app); break;
            case PICK_APP: openApps(false, target, ""); break;
            case REACTIVATE: setup(true, false, target); break;
            case SETUP: setup(false, false, target); break;
        }
    }

    void reactivate() { setup(status() == ShizukuStatus.NOT_RUNNING, false, null); }

    void selectScreen() {
        if (test == null) VdUi.setSingle(activity, false);
        activity.refreshStatus();
    }

    private void selectSingle() {
        if (test != null || !VdUi.supported(sdk())) return;
        VdUi.App app = selected();
        switch (VdUi.start(true, sdk(), status(), wasReady(), app != null)) {
            case APP:
                VdUi.setSingle(activity, true);
                activity.refreshStatus();
                break;
            case PICK_APP:
                activity.closeVdOptionsNow();
                openApps(false, null, "");
                break;
            case SETUP:
            case REACTIVATE:
                activity.closeVdOptionsNow();
                setup(status() == ShizukuStatus.NOT_RUNNING && wasReady(), true, null);
                break;
            default: break;
        }
    }

    View options(Runnable refresh, Runnable done) {
        LinearLayout body = ui.vbox();
        boolean single = single();
        body.addView(option(false, !single, null, () -> { selectScreen(); refresh.run(); }), PhoneUi.fillW());
        VdUi.App app = selected();
        String state = VdUi.optionState(sdk(), status(), wasReady(), app);
        body.addView(option(true, single, state, () -> { selectSingle(); refresh.run(); }),
                ui.topMargin(PhoneUi.fillW(), 10));
        body.addView(ui.btn2(Copy.VD_DONE, false, v -> done.run()), ui.topMargin(PhoneUi.fillW(), 14));
        return body;
    }

    private View option(boolean app, boolean selected, String state, Runnable click) {
        boolean enabled = !app || VdUi.supported(sdk());
        LinearLayout row = ui.hbox();
        row.setGravity(Gravity.TOP);
        row.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14));
        row.addView(ui.iconBox(app ? "vd" : "phone", selected, false));
        LinearLayout texts = ui.vbox();
        texts.addView(ui.text(app ? Copy.VD_OPT_APP : Copy.VD_OPT_SCREEN, PhoneType.ROW_TITLE, ui.c.text1));
        String desc = app ? VdUi.lockMayStop(sdk()) ? Copy.VD_OPT_APP_DESC_A12 : Copy.VD_OPT_APP_DESC
                : Copy.VD_OPT_SCREEN_DESC;
        texts.addView(ui.text(desc, PhoneType.HELP, ui.c.text2), ui.topMargin(PhoneUi.fillW(), 2));
        if (state != null) {
            String icon = status().ready() ? "check" : Copy.VD_STATE_REACT.equals(state) ? "power" : "info";
            TextView label = ui.text(state, PhoneType.HELP, enabled ? ui.c.amberText : ui.c.text3);
            label.setTypeface(PhoneType.SEMIBOLD);
            label.setCompoundDrawables(ui.iconDrawable(icon, 14, label.getCurrentTextColor()), null, null, null);
            label.setCompoundDrawablePadding(ui.dp(6));
            texts.addView(label, ui.topMargin(PhoneUi.fillW(), 8));
        }
        LinearLayout.LayoutParams textBounds = PhoneUi.weight1();
        textBounds.leftMargin = ui.dp(12);
        textBounds.rightMargin = ui.dp(8);
        row.addView(texts, textBounds);
        row.addView(ui.radio(selected));
        row.setSelected(selected);
        row.setEnabled(enabled);
        row.setAlpha(enabled ? 1f : .62f);
        if (enabled) ui.clickable(row, ui.rect(selected ? ui.c.amberSoft : ui.c.bg, 14,
                selected ? ui.c.amber : ui.c.line2, selected ? 2 : 1), 14, v -> click.run());
        else row.setBackground(ui.rect(ui.c.bg, 14, ui.c.line2, 1));
        return row;
    }

    View icon(VdUi.App app, boolean selected) {
        FrameLayout box = ui.iconBox(app == null ? "phone" : "vd", selected, false);
        if (app == null) return box;
        try {
            ImageView image = new ImageView(activity);
            image.setImageDrawable(appIcon(app.pkg));
            image.setScaleType(ImageView.ScaleType.FIT_CENTER);
            box.removeAllViews();
            box.setClipToOutline(true);
            box.addView(image, new FrameLayout.LayoutParams(-1, -1));
        } catch (android.content.pm.PackageManager.NameNotFoundException e) {
            if (test != null) {
                TextView letter = ui.text(app.label.substring(0, 1), PhoneType.ROW_TITLE, ui.c.text1);
                letter.setGravity(Gravity.CENTER);
                box.removeAllViews();
                box.addView(letter, new FrameLayout.LayoutParams(-1, -1));
            }
        }
        return box;
    }

    private void statusChanged() {
        if (test == null && status().ready()) VdUi.markReady(activity);
        if (!resumed) return;
        if (page == Page.SETUP || page == Page.REACTIVATE) {
            if (test == null && status().ready() && (next != null || page == Page.REACTIVATE)) {
                Target continuation = next;
                boolean react = page == Page.REACTIVATE;
                boolean pick = fromOptions && selected() == null;
                if (fromOptions && selected() != null) VdUi.setSingle(activity, true);
                close();
                if (react) activity.showSnack(Copy.VD_SNACK_REACTIVATED, "check", 3000);
                if (continuation != null) {
                    VdUi.App app = selected();
                    if (app == null) openApps(false, continuation, "");
                    else activity.beginStart(continuation, app);
                } else if (pick) openApps(false, null, "");
            } else {
                renderSetup();
            }
        }
        activity.refreshStatus();
    }

    private void setup(boolean react, boolean fromOptions, Target continuation) {
        page = react ? Page.REACTIVATE : Page.SETUP;
        this.fromOptions = fromOptions;
        next = continuation;
        drawnState = null;
        renderSetup();
    }

    private boolean flag(String name) { return Settings.Global.getInt(activity.getContentResolver(), name, 0) == 1; }

    private void renderSetup() {
        if (page != Page.SETUP && page != Page.REACTIVATE) return;
        int current;
        boolean react = page == Page.REACTIVATE;
        boolean wireless = flag("adb_wifi_enabled");
        boolean denied = status() == ShizukuStatus.PERMISSION_DENIED || test == null && shizuku.lastPermissionDenied();
        if (test != null) current = test.setupStep();
        else if (react) current = wireless ? 2 : 1;
        else current = VdUi.setupStep(status(), flag(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED),
                    activity.getPreferences(0).getBoolean(PAIRED, false));
        Object state = java.util.Arrays.asList(page, current, denied, status());
        if (Objects.equals(state, drawnState)) return;
        drawnState = state;

        LinearLayout content = page(react ? Copy.VD_REACT_TITLE : Copy.VD_SETUP_TITLE);
        if (current == 0) {
            content.addView(lead(VdUi.supported(sdk()) ? Copy.VD_OLD_LEAD
                    : VdUi.optionState(sdk(), status(), false, null)), PhoneUi.fillW());
            if (VdUi.supported(sdk())) {
                LinearLayout group = ui.group();
                group.addView(step(1, 1, false, Copy.VD_OLD_STEP_TITLE, Copy.VD_OLD_STEP_BODY,
                        null, null, Copy.VD_OLD_STEP_BTN, this::download));
                content.addView(group, ui.topMargin(PhoneUi.fillW(), 16));
            }
            return;
        }
        if (react) {
            content.addView(lead(Copy.VD_REACT_LEAD), PhoneUi.fillW());
            LinearLayout steps = ui.group();
            steps.addView(step(1, current, false, Copy.VD_REACT1_TITLE, Copy.VD_REACT1_BODY, Copy.VD_REACT1_PATH,
                    null, Copy.VD_REACT1_BTN, () -> developerSettings(false)));
            steps.addView(step(2, current, false, Copy.VD_REACT2_TITLE, Copy.VD_REACT2_BODY,
                    null, null, Copy.VD_REACT2_BTN, this::openShizuku));
            content.addView(steps, ui.topMargin(PhoneUi.fillW(), 16));
            content.addView(ui.tip("info", Copy.VD_REACT_TIP), ui.topMargin(PhoneUi.fillW(), 12));
            return;
        }
        if (current == 6) {
            LinearLayout success = ui.group();
            success.setBackground(ui.rect(ui.c.surface1, 14, ui.c.amberLine, 1));
            View row = ui.row(ui.iconBox("check", true, false), Copy.VD_OK_TITLE, Copy.VD_OK_BODY, null, false, null);
            LinearLayout labels = (LinearLayout) ((LinearLayout) row).getChildAt(1);
            TextView body = (TextView) labels.getChildAt(1);
            body.setSingleLine(false);
            success.addView(row);
            content.addView(success, PhoneUi.fillW());
            content.addView(ui.tip("shield", Copy.VD_OK_SCOPE), ui.topMargin(PhoneUi.fillW(), 12));
            return;
        }
        content.addView(lead(Copy.VD_SETUP_LEAD), PhoneUi.fillW());
        LinearLayout steps = ui.group();
        steps.addView(step(1, current, false, Copy.VD_STEP1_TITLE, Copy.VD_STEP1_BODY,
                null, null, Copy.VD_STEP1_BTN, this::download));
        steps.addView(step(2, current, false, Copy.VD_STEP2_TITLE, Copy.VD_STEP2_BODY, Copy.VD_STEP2_PATH,
                Copy.VD_STEP2_NOTE, Copy.VD_STEP2_BTN, () -> open(new Intent(Settings.ACTION_DEVICE_INFO_SETTINGS))));
        steps.addView(step(3, current, false, Copy.VD_STEP3_TITLE, Copy.VD_STEP3_BODY,
                null, null, Copy.VD_STEP3_BTN, () -> developerSettings(true)));
        steps.addView(step(4, current, false, Copy.VD_STEP4_TITLE, Copy.VD_STEP4_BODY, null, null,
                Copy.VD_STEP4_BTN, this::openShizuku));
        if (current == 4) {
            TextView pairAgain = ui.link(Copy.VD_STEP4_NOTE, null, true, false, v -> developerSettings(true));
            steps.addView(pairAgain, PhoneUi.fillW());
        }
        steps.addView(step(5, current, denied, Copy.VD_STEP5_TITLE, denied ? Copy.VD_STEP5_DENIED : Copy.VD_STEP5_BODY,
                null, null, denied ? Copy.VD_STEP5_RETRY : Copy.VD_STEP5_BTN,
                () -> { if (test == null) shizuku.requestPermission(REQ_SHIZUKU); }));
        content.addView(steps, ui.topMargin(PhoneUi.fillW(), 16));
        content.addView(ui.tip("info", Copy.VD_SETUP_WHY), ui.topMargin(PhoneUi.fillW(), 12));
        content.addView(ui.tip("shield", Copy.VD_SETUP_SCOPE), ui.topMargin(PhoneUi.fillW(), 10));
    }

    /** 引导段：文案里 **…** 的部分加粗、用 text1（检视 m3）。 */
    private TextView lead(String value) {
        VdUi.Marked marked = VdUi.marked(value);
        SpannableString text = new SpannableString(marked.text);
        for (int i = 0; i + 1 < marked.bold.length; i += 2) {
            int from = marked.bold[i];
            int to = marked.bold[i + 1];
            text.setSpan(new StyleSpan(Typeface.BOLD), from, to, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
            text.setSpan(new ForegroundColorSpan(ui.c.text1), from, to, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return ui.text(text, PhoneType.TIPS_ITEM, ui.c.text2);
    }

    private View step(int index, int current, boolean error, String title, String body, String path, String note,
            String label, Runnable action) {
        boolean active = index == current;
        boolean complete = index < current;
        LinearLayout row = ui.hbox();
        row.setGravity(Gravity.TOP);
        row.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14));
        TextView number = ui.text(complete ? "✓" : Integer.toString(index), PhoneType.ROW_ADDR,
                complete ? ui.c.amberText : active ? error ? ui.c.red : ui.c.ink : ui.c.text2);
        number.setGravity(Gravity.CENTER);
        number.setBackground(ui.rect(complete ? ui.c.surface2 : active && !error ? ui.c.amber : 0, 13,
                active && error ? ui.c.red : ui.c.line2, active && !error || complete ? 0 : 1.5f));
        row.addView(number, PhoneUi.lp(ui.dp(26), ui.dp(26)));
        LinearLayout words = ui.vbox();
        words.addView(ui.text(title, active ? PhoneType.ROW_TITLE : PhoneType.ROW_TITLE_SMALL,
                active ? ui.c.text1 : ui.c.text2));
        if (active) {
            if (path != null) words.addView(breadcrumb(path), ui.topMargin(PhoneUi.fillW(), 5));
            words.addView(ui.text(body, PhoneType.NOTICE_BODY, error ? ui.c.red : ui.c.text2),
                    ui.topMargin(PhoneUi.fillW(), 4));
            if (note != null) words.addView(ui.text(note, PhoneType.HELP, ui.c.text3));
            TextView button = ui.nbtn(label, v -> action.run());
            button.setTextColor(ui.c.ink);
            ui.clickable(button, ui.rect(ui.c.amber, 22), 22, v -> action.run());
            words.addView(button, ui.topMargin(PhoneUi.wrap(), 8));
        }
        LinearLayout.LayoutParams p = PhoneUi.weight1();
        p.leftMargin = ui.dp(10);
        row.addView(words, p);
        return row;
    }

    private View breadcrumb(String value) {
        SpannableString styled = new SpannableString(value);
        java.util.regex.Matcher words = java.util.regex.Pattern.compile("[^›]+").matcher(value);
        while (words.find()) {
            styled.setSpan(new android.text.style.BackgroundColorSpan(ui.c.surface2),
                    words.start(), words.end(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return ui.text(styled, PhoneType.HELP, ui.c.text1);
    }

    private void developerSettings(boolean pairing) {
        if (test != null) return;
        Intent intent = new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS);
        if (pairing) {
            try { activity.startActivityForResult(intent, REQ_PAIR); }
            catch (ActivityNotFoundException e) {
                try { activity.startActivityForResult(new Intent(Settings.ACTION_SETTINGS), REQ_PAIR); }
                catch (ActivityNotFoundException ignored) {}
            }
        } else open(intent);
    }

    boolean result(int request) {
        if (request != REQ_PAIR) return false;
        activity.getPreferences(0).edit().putBoolean(PAIRED, true).apply();
        statusChanged();
        return true;
    }

    private void download() {
        if (!open(new Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=" + ShizukuClient.MANAGER_PACKAGE)))) {
            open(new Intent(Intent.ACTION_VIEW, Uri.parse(SHIZUKU_SITE)));
        }
    }

    private void openShizuku() {
        Intent intent = activity.getPackageManager().getLaunchIntentForPackage(ShizukuClient.MANAGER_PACKAGE);
        if (intent != null) open(intent);
    }

    private boolean open(Intent intent) {
        if (test != null) return false;
        try {
            activity.startActivity(intent);
            return true;
        } catch (ActivityNotFoundException | SecurityException e) {
            if (Settings.ACTION_DEVICE_INFO_SETTINGS.equals(intent.getAction())
                    || Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS.equals(intent.getAction())) {
                return open(new Intent(Settings.ACTION_SETTINGS));
            }
            return false;
        }
    }

    void openApps(boolean live, Target continuation, String query) {
        page = live ? Page.LIVE_APPS : Page.APPS;
        next = continuation;
        renderApps(query);
    }

    private LinearLayout page(String title) {
        LinearLayout root = ui.vbox();
        root.setFocusableInTouchMode(true);
        root.setBackgroundColor(ui.c.bg);
        LinearLayout top = ui.hbox();
        FrameLayout back = new FrameLayout(activity);
        back.setContentDescription(Copy.VD_PAGE_BACK);
        back.addView(ui.icon("arrowl", 22, ui.c.text1), new FrameLayout.LayoutParams(ui.dp(22), ui.dp(22), Gravity.CENTER));
        ui.clickable(back, ui.rect(0, 24), 24, v -> back());
        top.addView(back, PhoneUi.lp(ui.dp(48), ui.dp(48)));
        TextView name = ui.text(title, PhoneType.DIALOG_TITLE, ui.c.text1);
        PhoneType.singleLine(name);
        top.addView(name, PhoneUi.weight1());
        top.setPadding(ui.dp(8), 0, ui.dp(20), 0);
        root.addView(top, PhoneUi.lp(-1, ui.dp(56)));
        ScrollView scroll = new ScrollView(activity);
        scroll.setEdgeEffectColor(ui.c.amber);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout content = ui.vbox();
        content.setPadding(ui.dp(20), ui.dp(8), ui.dp(20), ui.dp(24));
        scroll.addView(content);
        root.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        activity.showVdOverlay(root);
        root.requestFocus();
        return content;
    }

    private void renderApps(String query) {
        boolean live = page == Page.LIVE_APPS;
        LinearLayout content = page(live ? Copy.VD_APPS_TITLE_LIVE : Copy.VD_APPS_TITLE);
        search = new EditText(activity);
        search.setSingleLine();
        search.setHint(Copy.VD_APPS_SEARCH);
        search.setTextColor(ui.c.text1);
        search.setHintTextColor(ui.c.text3);
        search.setBackground(null);
        search.setTextSize(PhoneType.FIELD_HINT.sp);
        search.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        search.setPadding(ui.dp(6), 0, 0, 0);
        LinearLayout field = ui.hbox();
        field.setPadding(ui.dp(14), 0, ui.dp(4), 0);
        field.setBackground(ui.rect(ui.c.surface1, 24, ui.c.text3, 1.5f));
        field.addView(ui.icon("search", 18, ui.c.text3));
        field.addView(search, new LinearLayout.LayoutParams(0, -1, 1));
        FrameLayout clear = new FrameLayout(activity);
        clear.setContentDescription(Copy.VD_APPS_CLEAR);
        clear.addView(ui.icon("x", 18, ui.c.text2), new FrameLayout.LayoutParams(ui.dp(18), ui.dp(18), Gravity.CENTER));
        ui.clickable(clear, ui.rect(0, 20), 20, v -> search.setText(""));
        field.addView(clear, PhoneUi.lp(ui.dp(40), ui.dp(40)));
        search.setOnFocusChangeListener((v, focused) -> field.setBackground(ui.rect(ui.c.surface1, 24,
                focused ? ui.c.amberLine : ui.c.text3, 1.5f)));
        search.setOnEditorActionListener((v, action, event) -> {
            if (action != EditorInfo.IME_ACTION_SEARCH) return false;
            activity.getSystemService(InputMethodManager.class).hideSoftInputFromWindow(v.getWindowToken(), 0);
            return true;
        });
        content.addView(field, PhoneUi.lp(-1, ui.dp(48)));
        LinearLayout result = ui.vbox();
        content.addView(result, PhoneUi.fillW());
        List<VdUi.App> apps = test == null ? VdUi.apps(activity) : TestExtras.apps();
        boolean[] expanded = {false};
        Runnable[] redraw = new Runnable[1];
        Runnable draw = () -> {
            String needle = search.getText().toString().trim();
            clear.setVisibility(search.length() == 0 ? View.INVISIBLE : View.VISIBLE);
            result.removeAllViews();
            // 真机走查 §6.3 第 4 条：展开 / 收起直接重画（搜索框为空时 replace(0, 0, "") 不会触发 TextWatcher）
            drawApps(result, apps, needle, live, expanded, () -> redraw[0].run());
        };
        redraw[0] = draw;
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) { draw.run(); }
            @Override public void afterTextChanged(Editable s) {}
        });
        search.setText(query);
        draw.run();
        content.addView(ui.tip("info", live ? Copy.VD_APPS_TIP_LIVE : Copy.VD_APPS_TIP),
                ui.topMargin(PhoneUi.fillW(), 12));
    }

    private void drawApps(LinearLayout out, List<VdUi.App> apps, String needle, boolean live,
            boolean[] expanded, Runnable redraw) {
        VdUi.Live active = activity.vdLive();
        VdUi.App selected = live && active != null ? active.app : selected();
        if (!needle.isEmpty()) {
            List<VdUi.App> matches = new ArrayList<>();
            for (VdUi.App app : apps) if (contains(app.label, needle) >= 0) matches.add(app);
            if (matches.isEmpty()) {
                out.addView(ui.text(Copy.f(Copy.VD_APPS_EMPTY, needle), PhoneType.EMPTY, ui.c.text2),
                        ui.topMargin(PhoneUi.fillW(), 18));
            } else {
                appGroup(out, Copy.VD_APPS_RESULTS, Copy.f(Copy.VD_APPS_RESULTS_COUNT, matches.size()),
                        matches, selected, needle, false);
            }
            return;
        }
        List<VdUi.App> recent = new ArrayList<>();
        for (VdUi.App app : apps) if (lastUsed(app) > 0) recent.add(app);
        recent.sort(Comparator.comparingLong(this::lastUsed).reversed());
        if (recent.size() > 3) recent.subList(3, recent.size()).clear();
        List<VdUi.App> video = new ArrayList<>(), other = new ArrayList<>();
        for (VdUi.App app : apps) if (!recent.contains(app)) (app.video() ? video : other).add(app);
        if (!recent.isEmpty()) appGroup(out, Copy.VD_APPS_RECENT, Copy.VD_APPS_RECENT_NOTE, recent, selected, "", true);
        if (!video.isEmpty()) appGroup(out, Copy.VD_APPS_VIDEO, null, video, selected, "", false);
        if (!other.isEmpty()) {
            if (expanded[0]) out.addView(ui.sectionHeader(Copy.VD_APPS_OTHER, null));
            LinearLayout group = ui.group();
            group.addView(ui.row(ui.iconBox("apps", false, false), expanded[0] ? Copy.VD_APPS_LESS : Copy.VD_APPS_MORE,
                    expanded[0] ? null : Copy.f(Copy.VD_APPS_MORE_SUB, other.size()), ui.chevron(!expanded[0]),
                    false, v -> { expanded[0] = !expanded[0]; redraw.run(); }));
            if (expanded[0]) for (VdUi.App app : other) group.addView(appRow(app, selected, "", false));
            out.addView(group, ui.topMargin(PhoneUi.fillW(), expanded[0] ? 0 : 12));
        }
    }

    private long lastUsed(VdUi.App app) {
        return test == null ? VdUi.lastUsed(activity, app) : TestExtras.lastUsed(app);
    }

    private void appGroup(LinearLayout out, String title, String note, List<VdUi.App> apps, VdUi.App selected,
            String needle, boolean recent) {
        out.addView(ui.sectionHeader(title, note == null ? null : ui.sectionNote(note)));
        LinearLayout group = ui.group();
        for (VdUi.App app : apps) group.addView(appRow(app, selected, needle, recent));
        out.addView(group, PhoneUi.fillW());
    }

    private View appRow(VdUi.App app, VdUi.App selected, String needle, boolean recent) {
        boolean isSelected = selected != null && app.pkg.equals(selected.pkg);
        SpannableString title = new SpannableString(app.label);
        int at = contains(app.label, needle);
        if (at >= 0 && !needle.isEmpty()) {
            title.setSpan(new ForegroundColorSpan(ui.c.amberText), at, at + needle.length(), Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        String desc = recent ? Copy.f(Copy.VD_APPS_RECENT_SUB, date(lastUsed(app)))
                : app.video() ? Copy.VD_APPS_TAG_VIDEO : Copy.VD_APPS_TAG_OTHER;
        LinearLayout row = ui.row(icon(app, isSelected), title, desc, ui.radio(isSelected), false, null);
        ui.clickable(row, ui.rect(isSelected ? ui.c.amberSoft : 0, 0), 0, v -> pick(app));
        row.setSelected(isSelected);
        return row;
    }

    private static String date(long ms) {
        ZoneId zone = ZoneId.systemDefault();
        java.time.ZonedDateTime when = Instant.ofEpochMilli(ms).atZone(zone);
        LocalDate today = LocalDate.now(zone);
        if (when.toLocalDate().equals(today)) return Copy.f(Copy.VD_APPS_RECENT_TODAY,
                when.format(DateTimeFormatter.ofPattern("HH:mm")));
        if (when.toLocalDate().equals(today.minusDays(1))) return Copy.VD_APPS_RECENT_YESTERDAY;
        return Copy.f(Copy.VD_APPS_RECENT_DATE, when.getMonthValue(), when.getDayOfMonth());
    }

    private static int contains(String value, String needle) {
        for (int i = 0; i <= value.length() - needle.length(); i++) {
            if (value.regionMatches(true, i, needle, 0, needle.length())) return i;
        }
        return -1;
    }

    private void pick(VdUi.App app) {
        Target continuation = next;
        boolean live = page == Page.LIVE_APPS;
        close();
        if (test == null) {
            VdCaptureSources source = activity.vdSource();
            if (live) {
                if (source != null) source.select(app, false);
            } else {
                VdUi.chooseApp(activity, app);
                activity.showSnack(Copy.f(Copy.VD_SNACK_PICKED, app.label), "check", 3000);
                if (continuation != null) activity.beginStart(continuation, app);
            }
        }
        activity.refreshStatus();
    }
}
