package com.jinyule.mirror.sender.a11y;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 系统设置窗口里一个控件的快照（纯数据，JVM 单测直接造）。无障碍服务把 {@code AccessibilityNodeInfo} 抄成它，
 * {@link SettingsNav} 只看它做决定；{@link #handle} 是抄来的那个节点，只有服务那边用来点。
 *
 * <p>不保存文字以外的屏幕内容；文字也只在这一轮判断里用，不写日志、不落地（DAY-a11y-pairing §3.4）。
 */
public final class UiNode {
    public final String text;
    public final String desc;
    /** viewIdResourceName，如 {@code com.android.settings:id/switch_btn}。 */
    public final String id;
    public final String cls;
    public final String pkg;
    public final boolean clickable, checkable, checked, enabled, visible;
    /** 能向前滚（动作列表里有 ACTION_SCROLL_FORWARD）。 */
    public final boolean scrollable;
    public final boolean password;
    public final int left, top, right, bottom;
    public final List<UiNode> children;
    public final Object handle;
    UiNode parent;

    private UiNode(Builder b, List<UiNode> kids) {
        text = trim(b.text);
        desc = trim(b.desc);
        id = b.id;
        cls = b.cls;
        pkg = b.pkg;
        clickable = b.clickable;
        checkable = b.checkable;
        checked = b.checked;
        enabled = b.enabled;
        visible = b.visible;
        scrollable = b.scrollable;
        password = b.password;
        left = b.left;
        top = b.top;
        right = b.right;
        bottom = b.bottom;
        handle = b.handle;
        children = Collections.unmodifiableList(kids);
        for (UiNode k : kids) k.parent = this;
    }

    private static String trim(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    public UiNode parent() { return parent; }

    public int centerX() { return (left + right) / 2; }

    public int centerY() { return (top + bottom) / 2; }

    public boolean hasArea() { return right - left >= 2 && bottom - top >= 2; }

    /** 自己和往上 {@code levels} 层祖先（自己在最前）。 */
    public List<UiNode> selfAndAncestors(int levels) {
        List<UiNode> out = new ArrayList<>();
        UiNode n = this;
        for (int i = 0; i <= levels && n != null; i++, n = n.parent) out.add(n);
        return out;
    }

    /** 宽度优先，最多 {@code max} 个（含自己）。 */
    public List<UiNode> breadthFirst(int max) {
        List<UiNode> out = new ArrayList<>();
        ArrayDeque<UiNode> q = new ArrayDeque<>();
        q.add(this);
        while (!q.isEmpty() && out.size() < max) {
            UiNode n = q.poll();
            out.add(n);
            q.addAll(n.children);
        }
        return out;
    }

    /** id 去掉包名前缀后的部分（{@code switch_btn}）。 */
    public String shortId() {
        if (id == null) return null;
        int i = id.lastIndexOf('/');
        return i >= 0 ? id.substring(i + 1) : id;
    }

    public static Builder node() { return new Builder(); }

    /** 造节点（服务和单测共用）。 */
    public static final class Builder {
        String text, desc, id, cls = "android.view.View", pkg;
        boolean clickable, checkable, checked, enabled = true, visible = true, scrollable, password;
        int left, top, right = 100, bottom = 40;
        Object handle;
        final List<Builder> kids = new ArrayList<>();
        final List<UiNode> built = new ArrayList<>();

        public Builder text(String v) { text = v; return this; }
        public Builder desc(String v) { desc = v; return this; }
        public Builder id(String v) { id = v; return this; }
        public Builder cls(String v) { cls = v; return this; }
        public Builder pkg(String v) { pkg = v; return this; }
        public Builder clickable(boolean v) { clickable = v; return this; }
        public Builder checkable(boolean v) { checkable = v; return this; }
        public Builder checked(boolean v) { checked = v; return this; }
        public Builder enabled(boolean v) { enabled = v; return this; }
        public Builder visible(boolean v) { visible = v; return this; }
        public Builder scrollable(boolean v) { scrollable = v; return this; }
        public Builder password(boolean v) { password = v; return this; }
        public Builder handle(Object v) { handle = v; return this; }

        public Builder bounds(int l, int t, int r, int b) {
            left = l;
            top = t;
            right = r;
            bottom = b;
            return this;
        }

        public Builder add(Builder child) { kids.add(child); return this; }

        /** 已经造好的子节点（服务那边逐层往上造）。 */
        public Builder add(UiNode child) { built.add(child); return this; }

        public UiNode build() {
            List<UiNode> list = new ArrayList<>(built);
            for (Builder k : kids) {
                if (k.pkg == null) k.pkg = pkg;
                list.add(k.build());
            }
            return new UiNode(this, list);
        }
    }
}
