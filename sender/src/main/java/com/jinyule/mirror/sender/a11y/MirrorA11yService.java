package com.jinyule.mirror.sender.a11y;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.accessibilityservice.GestureDescription;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Resources;
import android.graphics.Path;
import android.graphics.Rect;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 镜投的无障碍服务：只替 {@link A11yAssist} 做「看一眼系统设置窗口」和「点、翻」这几件事。
 * 不在帮用户点的时候，收到的事件直接丢掉（{@link A11yAssist#active}）；只把系统设置的窗口抄成 {@link UiNode}，
 * 别的窗口只看属于哪个包、是不是系统弹框；拿不到内容的窗口读一下标题，只用来比对是不是「无线调试」页或镜投自己的详情页；
 * 不截屏、不记屏幕上的文字。关心的包在连上时缩到系统设置、系统界面
 * 和 android（系统确认框所在）。
 */
public final class MirrorA11yService extends AccessibilityService {
    static final int MAX_NODES = 400;
    private static final String SYSTEM_UI = "com.android.systemui";

    /** UNKNOWN：切页面的瞬间拿不到焦点窗口或根节点，等一下再看。 */
    enum FrontKind { SETTINGS, SYSTEM, OTHER, UNKNOWN }

    /** 前台是什么。只有 {@link FrontKind#SETTINGS} 时带页面。 */
    static final class Front {
        final FrontKind kind;
        final SettingsNav.Page page;
        /** 前台 App 窗口在、内容系统不给看（{@link FrontKind#UNKNOWN}）时的窗口标题；别的时候 null。 */
        final String hiddenTitle;
        /** 有 {@link #hiddenTitle} 时：这个窗口有没有输入焦点。没有就是上面还有别的窗口（可能是服务看不到的系统框）。 */
        final boolean focused;

        Front(FrontKind kind, SettingsNav.Page page) {
            this(kind, page, null, false);
        }

        Front(FrontKind kind, SettingsNav.Page page, String hiddenTitle, boolean focused) {
            this.kind = kind;
            this.page = page;
            this.hiddenTitle = hiddenTitle;
            this.focused = focused;
        }
    }

    private String settings;

    @Override
    protected void onServiceConnected() {
        settings = resolveSettings(this);
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info != null && settings != null) {
                info.packageNames = new String[]{settings, SYSTEM_UI, "android"};
                setServiceInfo(info);
            }
        } catch (RuntimeException ignored) {
            // 缩不了就用清单里的
        }
        A11yAssist.get(this).attach(this);
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        A11yAssist a = A11yAssist.get(this);
        if (!a.active()) return;
        a.onEvent();
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(Intent intent) {
        A11yAssist.get(this).detach(this);
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        A11yAssist.get(this).detach(this);
        super.onDestroy();
    }

    String settingsPackage() {
        if (settings == null) settings = resolveSettings(this);
        return settings;
    }

    /** 这台手机的系统设置是哪个包；找不到为 null。手动步骤的叫法（SettingsNames）也用它，两处认的是同一个包。 */
    public static String resolveSettings(Context c) {
        try {
            ResolveInfo r = c.getPackageManager().resolveActivity(new Intent(Settings.ACTION_SETTINGS),
                    PackageManager.MATCH_SYSTEM_ONLY | PackageManager.MATCH_DEFAULT_ONLY);
            return r == null || r.activityInfo == null ? null : r.activityInfo.packageName;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 内置叫法加上系统设置里当前语言的原文。 */
    SettingsNav.Labels labels(String pkg) {
        Resources res;
        try {
            res = getPackageManager().getResourcesForApplication(pkg);
        } catch (PackageManager.NameNotFoundException | RuntimeException e) {
            res = null;
        }
        return SettingsNav.Labels.defaults().plus(
                strings(res, pkg, "about_settings", "device_info_settings", "my_device_info"),
                strings(res, pkg, "build_number"),
                strings(res, pkg, "development_settings_title"),
                strings(res, pkg, "enable_adb_wireless", "adb_wireless_settings"),
                strings(res, pkg, "wireless_debugging_main_switch_title"),
                strings(res, pkg, "adb_pair_method_code_title"));
    }

    @SuppressLint("DiscouragedApi")
    private static List<String> strings(Resources res, String pkg, String... names) {
        List<String> out = new ArrayList<>();
        if (res == null) return out;
        for (String n : names) {
            try {
                int id = res.getIdentifier(n, "string", pkg);
                if (id != 0) out.add(res.getString(id));
            } catch (RuntimeException ignored) {
                // 这个资源名在这台手机上没有
            }
        }
        return out;
    }

    /** 最上层、有焦点的那个窗口是什么。 */
    Front front(String pkg) {
        AccessibilityWindowInfo top = null;
        try {
            for (AccessibilityWindowInfo w : getWindows()) {
                if (!(w.isActive() || w.isFocused()) || ownHint(w)) continue;
                if (top == null || w.getLayer() > top.getLayer()) top = w;
            }
        } catch (RuntimeException e) {
            return new Front(FrontKind.UNKNOWN, null);
        }
        if (top == null) return new Front(FrontKind.UNKNOWN, null);
        if (top.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) return new Front(FrontKind.SYSTEM, null);
        AccessibilityNodeInfo root = top.getRoot();
        if (root == null || root.getPackageName() == null) {
            CharSequence t = top.getTitle();
            return new Front(FrontKind.UNKNOWN, null, t == null ? null : t.toString(), top.isFocused());
        }
        String rootPkg = root.getPackageName().toString();
        if (pkg.equals(rootPkg)) {
            CharSequence title = top.getTitle();
            return new Front(FrontKind.SETTINGS, new SettingsNav.Page(title == null ? null : title.toString(),
                    copy(root, pkg), pkg));
        }
        if (SYSTEM_UI.equals(rootPkg) || "android".equals(rootPkg)) return new Front(FrontKind.SYSTEM, null);
        return new Front(FrontKind.OTHER, null);
    }

    /** 镜投自己的提示浮层（{@link HintOverlay}）：看前台是什么时不算它，别的服务的浮层照旧算系统窗口。 */
    private static boolean ownHint(AccessibilityWindowInfo w) {
        CharSequence t = w.getTitle();
        return w.getType() == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY && t != null
                && HintOverlay.TITLE.contentEquals(t);
    }

    /** 每个系统设置窗口的全部文字（读码用；配对码和端口要在同一个窗口里）。 */
    List<List<String>> settingsTexts(String pkg) {
        List<List<String>> out = new ArrayList<>();
        try {
            AccessibilityWindowInfo top = null;
            for (AccessibilityWindowInfo w : getWindows()) {
                AccessibilityNodeInfo root = w.getRoot();
                if (root == null || root.getPackageName() == null
                        || !isForegroundSettingsWindow(w.isActive(), w.isFocused(), pkg, root.getPackageName().toString())) {
                    continue;
                }
                if (top == null || w.getLayer() > top.getLayer()) top = w;
            }
            if (top != null) {
                AccessibilityNodeInfo root = top.getRoot();
                if (root != null) out.add(new SettingsNav.Page(null, copy(root, pkg), pkg).texts());
            }
        } catch (RuntimeException e) {
            return Collections.emptyList();
        }
        return out;
    }

    static boolean isForegroundSettingsWindow(boolean active, boolean focused, String settingsPkg, String rootPkg) {
        return (active || focused) && settingsPkg != null && settingsPkg.equals(rootPkg);
    }

    /** 把系统设置的节点树抄成 {@link UiNode}（宽度不限、总数最多 {@link #MAX_NODES}）。 */
    private static UiNode copy(AccessibilityNodeInfo root, String pkg) {
        int[] budget = {MAX_NODES};
        return copy(root, pkg, budget, 0);
    }

    private static UiNode copy(AccessibilityNodeInfo n, String pkg, int[] budget, int depth) {
        budget[0]--;
        Rect r = new Rect();
        n.getBoundsInScreen(r);
        boolean scroll = false;
        for (AccessibilityNodeInfo.AccessibilityAction a : n.getActionList()) {
            if (a.getId() == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) scroll = true;
        }
        UiNode.Builder b = UiNode.node()
                .text(str(n.getText())).desc(str(n.getContentDescription())).id(n.getViewIdResourceName())
                .cls(str(n.getClassName())).pkg(str(n.getPackageName()))
                .clickable(n.isClickable()).checkable(n.isCheckable()).checked(n.isChecked())
                .enabled(n.isEnabled()).visible(n.isVisibleToUser()).scrollable(n.isScrollable() && scroll)
                .password(n.isPassword()).bounds(r.left, r.top, r.right, r.bottom).handle(n);
        if (depth < 40) {
            for (int i = 0; i < n.getChildCount() && budget[0] > 0; i++) {
                AccessibilityNodeInfo c = n.getChild(i);
                if (c != null) b.add(copy(c, pkg, budget, depth + 1));
            }
        }
        return b.build();
    }

    private static String str(CharSequence s) {
        return s == null ? null : s.toString();
    }

    /** 系统「返回」（回镜投时从设置里一层层退出来用）。 */
    boolean back() {
        try {
            return performGlobalAction(GLOBAL_ACTION_BACK);
        } catch (RuntimeException e) {
            return false;
        }
    }

    boolean click(UiNode n) {
        AccessibilityNodeInfo h = handle(n);
        try {
            return h != null && h.refresh() && h.isVisibleToUser() && h.isEnabled()
                    && h.performAction(AccessibilityNodeInfo.ACTION_CLICK);
        } catch (RuntimeException e) {
            return false;
        }
    }

    boolean scroll(UiNode n) {
        AccessibilityNodeInfo h = handle(n);
        try {
            return h != null && h.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 在节点中心点一下（先核对它还在、看得见、能用）。 */
    boolean tap(UiNode n) {
        AccessibilityNodeInfo h = handle(n);
        if (h == null) return false;
        Rect r = new Rect();
        try {
            if (!h.refresh() || !h.isVisibleToUser() || !h.isEnabled()) return false;
            h.getBoundsInScreen(r);
        } catch (RuntimeException e) {
            return false;
        }
        if (r.width() < 2 || r.height() < 2) return false;
        Path p = new Path();
        p.moveTo(r.exactCenterX(), r.exactCenterY());
        GestureDescription g = new GestureDescription.Builder()
                .addStroke(new GestureDescription.StrokeDescription(p, 0, 50)).build();
        return dispatchGesture(g, null, null);
    }

    private static AccessibilityNodeInfo handle(UiNode n) {
        return n != null && n.handle instanceof AccessibilityNodeInfo ? (AccessibilityNodeInfo) n.handle : null;
    }
}
