package com.jinyule.mirror.sender.a11y;

import java.util.ArrayList;
import java.util.List;

/**
 * 系统设置 {@code enabled_accessibility_services}：冒号分隔的组件名，组件名有「包名/.类名」和「包名/完整类名」两种写法
 * （思路同 Mika 的 AccessibilityList）。纯函数：只加、只删镜投自己这一项，别的服务原样保留、顺序不变。
 */
public final class A11yList {
    private A11yList() {}

    public static final String KEY = "enabled_accessibility_services";
    public static final String ENABLED_KEY = "accessibility_enabled";
    /** 镜投无障碍服务的完整类名（助手进程按包名拼组件名，不收外面传进来的组件）。 */
    public static final String SERVICE_CLASS = "com.jinyule.mirror.sender.a11y.MirrorA11yService";

    /** 镜投自己的组件名（完整写法）。 */
    public static String component(String pkg) {
        return pkg + "/" + SERVICE_CLASS;
    }

    public static List<String> entries(String raw) {
        List<String> out = new ArrayList<>();
        if (raw == null) return out;
        String v = raw.trim();
        // settings get 对没写过的项输出 null
        if (v.isEmpty() || v.equals("null")) return out;
        for (String s : v.split(":")) {
            String t = s.trim();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    public static boolean contains(String raw, String component) {
        for (String e : entries(raw)) if (same(e, component)) return true;
        return false;
    }

    public static String with(String raw, String component) {
        List<String> list = entries(raw);
        boolean has = false;
        for (String e : list) if (same(e, component)) has = true;
        if (!has) list.add(component);
        return String.join(":", list);
    }

    public static String without(String raw, String component) {
        List<String> out = new ArrayList<>();
        for (String e : entries(raw)) if (!same(e, component)) out.add(e);
        return String.join(":", out);
    }

    /** 两种写法算同一个：{@code pkg/.Cls} 展开成 {@code pkg/pkg.Cls} 再比。 */
    static boolean same(String a, String b) {
        String x = expand(a), y = expand(b);
        return x != null && x.equals(y);
    }

    private static String expand(String c) {
        if (c == null) return null;
        int slash = c.indexOf('/');
        if (slash <= 0 || slash == c.length() - 1) return c;
        String pkg = c.substring(0, slash);
        String cls = c.substring(slash + 1);
        return cls.startsWith(".") ? pkg + "/" + pkg + cls : c;
    }
}
