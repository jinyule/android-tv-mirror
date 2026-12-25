package com.jinyule.mirror.sender;

import android.os.Build;
import android.os.Bundle;
import android.text.TextPaint;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 首页电视列表上和删除有关的界面（BEHAVIOR-SPEC §61）：每行的垃圾桶、往左划（{@link SwipeRow}）、「管理」里多选。
 * 真正删和撤销在 {@link MainActivity#deleteTvs}、{@link TvDelete}。首页只在画列表时调这里。
 */
final class TvManage implements SwipeRow.Owner {
    private final MainActivity activity;
    private final PhoneUi ui;
    /** 多选时代替「开始投屏」的按钮。 */
    final TextView button;

    /** 正在多选。 */
    private boolean on;
    /** 勾上的电视（{@link CastShortcuts.Ref#id}）。 */
    private final Set<String> ticks = new HashSet<>();
    private boolean asking;
    /** 现在画着的多选行（能勾的）。 */
    private final Map<String, Runnable> redrawTick = new LinkedHashMap<>();
    private final List<TvList.Item> tickable = new ArrayList<>();
    private TextView all;

    /** 现在画着的能划的行。 */
    private final Map<String, SwipeRow> rows = new HashMap<>();
    private final Map<String, TvList.Item> rowItems = new HashMap<>();
    private String openId;
    private boolean wasCasting;

    TvManage(MainActivity activity, PhoneUi ui) {
        this.activity = activity;
        this.ui = ui;
        button = ui.text("", PhoneType.CTA, ui.c.text3);
        button.setGravity(Gravity.CENTER);
        button.setMinHeight(ui.dp(56));
        button.setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(6));
        button.setVisibility(View.GONE);
    }

    static String id(TvList.Item it) {
        return CastShortcuts.Ref.of(it).id();
    }

    /** 勾的时候还不知道 tvId、后来搜到了的，按地址认。 */
    private boolean ticked(TvList.Item it) {
        return ticks.contains(id(it)) || ticks.contains("at-" + it.target.key());
    }

    boolean on() {
        return on;
    }

    // ---------------- 每次刷新 ----------------

    /** 画列表之前：开始投屏了、一台记录都没有了就退出多选。 */
    void sync(List<TvList.Item> list, boolean casting) {
        if (on && (casting || !anyRecord(list))) leaveMode();
        if (casting != wasCasting) openId = null; // 开始或结束投屏，列表要重画，划开的不留
        wasCasting = casting;
    }

    static boolean anyRecord(List<TvList.Item> list) {
        for (TvList.Item it : list) if (it.inHistory) return true;
        return false;
    }

    /** 手指正划着、或正在划走：先别重画列表。 */
    boolean busy() {
        for (SwipeRow r : rows.values()) if (r.busy()) return true;
        return false;
    }

    /** 列表要重画了。 */
    void beginList() {
        rows.clear();
        rowItems.clear();
        redrawTick.clear();
        tickable.clear();
        all = null;
    }

    /** 列表画完：原来划开的那一行接着开着。 */
    void endList() {
        SwipeRow open = openId == null ? null : rows.get(openId);
        if (open != null) open.openNow();
        else openId = null;
        if (on) refreshTicks();
    }

    // ---------------- 标题 ----------------

    /** 平时：「电视　管理　　搜索 | 扫码」；放不下时搜索放到下一行。 */
    View header(View search, boolean manageable) {
        if (!manageable) return ui.sectionHeader(Copy.P_SECTION_TV, search);
        TextView manage = ui.link(CopyTvDelete.TD_MANAGE, null, true, false, v -> enter(null));
        LinearLayout h = ui.sectionHeader(Copy.P_SECTION_TV, null);
        h.getChildAt(0).setLayoutParams(PhoneUi.wrap());
        h.addView(manage);
        if (!ui.tight()) {
            h.addView(new View(ui.ctx), PhoneUi.weight1());
            h.addView(search);
            return h;
        }
        LinearLayout box = ui.vbox();
        ((LinearLayout.LayoutParams) h.getLayoutParams()).bottomMargin = 0;
        box.addView(h);
        LinearLayout.LayoutParams p = PhoneUi.wrap();
        p.gravity = Gravity.END;
        p.bottomMargin = ui.dp(8);
        box.addView(search, p);
        return box;
    }

    /** 多选时：「选要删的电视　全选　完成」。 */
    View pickHeader() {
        View h = pickTitle();
        // 列表重画了，读屏原来念着的行没了：念一声换成了什么
        h.setAccessibilityPaneTitle(CopyTvDelete.TD_PICK_TITLE);
        return h;
    }

    private View pickTitle() {
        LinearLayout actions = ui.hbox();
        all = ui.link(CopyTvDelete.TD_ALL, null, true, false, v -> tickAll());
        actions.addView(all);
        actions.addView(ui.link(CopyTvDelete.TD_FINISH, null, true, false, v -> exit()));
        if (!ui.tight()) return ui.sectionHeader(CopyTvDelete.TD_PICK_TITLE, actions);
        LinearLayout box = ui.vbox();
        LinearLayout h = ui.sectionHeader(CopyTvDelete.TD_PICK_TITLE, null);
        ((LinearLayout.LayoutParams) h.getLayoutParams()).bottomMargin = 0;
        box.addView(h);
        LinearLayout.LayoutParams p = PhoneUi.wrap();
        p.gravity = Gravity.END;
        p.bottomMargin = ui.dp(4);
        box.addView(actions, p);
        return box;
    }

    // ---------------- 平时的一行 ----------------

    /**
     * 给一行加上垃圾桶、长按、读屏动作，能划的包一层。没有记录的原样返回。
     *
     * @param shown 这一行写的电视名
     */
    View deletable(LinearLayout row, TvList.Item it, String shown, boolean casting) {
        if (!it.inHistory) return row;
        boolean busy = activity.tvBusy(it);
        FrameLayout bin = new FrameLayout(ui.ctx);
        ImageView icon = ui.icon("trash", 18, ui.c.text3);
        if (busy) icon.setAlpha(.4f);
        FrameLayout.LayoutParams ip = new FrameLayout.LayoutParams(ui.dp(18), ui.dp(18), Gravity.CENTER);
        ip.rightMargin = ui.dp(5);
        bin.addView(icon, ip);
        bin.setContentDescription(Copy.f(busy ? CopyTvDelete.TD_ICON_BUSY : CopyTvDelete.TD_ICON, shown));
        ui.clickable(bin, ui.rect(0, 24), 24, v -> deleteOne(it));
        row.addView(bin, 3, PhoneUi.lp(ui.dp(48), ui.dp(48))); // 图标、文字、笔后面
        // 笔、垃圾桶、圆圈看上去隔得一样远（约 20dp），可点范围挨着、不缩小；省下的宽度给名字
        FrameLayout pen = (FrameLayout) row.getChildAt(2);
        ((LinearLayout.LayoutParams) pen.getLayoutParams()).rightMargin = 0;
        ((FrameLayout.LayoutParams) pen.getChildAt(0).getLayoutParams()).leftMargin = ui.dp(3);
        ((LinearLayout.LayoutParams) row.getChildAt(1).getLayoutParams()).rightMargin = 0;
        if (row.isClickable()) {
            boolean pick = !casting;
            if (pick) {
                row.setOnLongClickListener(v -> {
                    enter(it);
                    return true;
                });
            }
            row.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.addAction(new AccessibilityNodeInfo.AccessibilityAction(R.id.action_delete_tv,
                            CopyTvDelete.TD_DELETE));
                    if (pick) {
                        info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                                AccessibilityNodeInfo.ACTION_LONG_CLICK, CopyTvDelete.TD_LONG_PRESS));
                    }
                }

                @Override public boolean performAccessibilityAction(View host, int action, Bundle args) {
                    if (action != R.id.action_delete_tv) return super.performAccessibilityAction(host, action, args);
                    deleteOne(it);
                    return true;
                }
            });
        }
        if (busy) return row;
        String id = id(it);
        SwipeRow swipe = new SwipeRow(ui, row, id, this);
        rows.put(id, swipe);
        rowItems.put(id, it);
        return swipe;
    }

    private void deleteOne(TvList.Item it) {
        if (activity.tvBusy(it)) {
            activity.showSnack(Copy.f(CopyTvDelete.TD_BUSY, activity.shortName(it)), "info", 3000);
            return;
        }
        SwipeRow row = rows.get(id(it));
        openId = null;
        // 先开始划走，列表这时不重画；东西当场就删，不等动画
        if (row != null) row.leave(activity::redrawList);
        activity.deleteTvs(Collections.singletonList(it));
    }

    @Override public void onSwipeStart(SwipeRow row) {
        openId = row.id; // 别的行在手指按下时已经收回（touchedAt）
    }

    /** 忘掉划开的是它：不然列表一重画，它又自己划开。 */
    @Override public void onSwipeClosed(SwipeRow row) {
        if (row.id.equals(openId)) openId = null;
    }

    @Override public void onSwipeDelete(SwipeRow row) {
        TvList.Item it = rowItems.get(row.id);
        if (it == null) return;
        if (activity.tvBusy(it)) row.close(); // 划的时候开始投它了
        deleteOne(it);
    }

    /** 收回划开的那一行。 */
    void closeOpen() {
        SwipeRow open = openId == null ? null : rows.get(openId);
        if (open != null && open.busy()) return;
        openId = null;
        if (open != null) open.close();
    }

    /** 手指按在页面别的地方：收回去。 */
    void touchedAt(MotionEvent e) {
        SwipeRow open = openId == null ? null : rows.get(openId);
        if (open == null) return;
        int[] at = new int[2];
        open.getLocationOnScreen(at);
        boolean inside = e.getRawY() >= at[1] && e.getRawY() < at[1] + open.getHeight()
                && e.getRawX() >= at[0] && e.getRawX() < at[0] + open.getWidth();
        if (!inside) closeOpen();
    }

    // ---------------- 多选 ----------------

    void enter(TvList.Item first) {
        on = true;
        ticks.clear();
        openId = null;
        if (first != null && !activity.tvBusy(first)) ticks.add(id(first));
        activity.manageChanged();
    }

    void exit() {
        if (!on) return;
        leaveMode();
        activity.manageChanged();
    }

    private void leaveMode() {
        on = false;
        ticks.clear();
    }

    /** 多选时这一行不能勾的原因；能勾为 null。 */
    String blocked(TvList.Item it) {
        return !it.inHistory ? CopyTvDelete.TD_ROW_FOUND : activity.tvBusy(it) ? CopyTvDelete.TD_ROW_BUSY : null;
    }

    /** 多选时一行左边的格子：勾选框，不能勾的还是电视图标。 */
    View box(TvList.Item it) {
        if (blocked(it) != null) {
            View icon = ui.iconBox("tv", false, false);
            icon.setAlpha(.5f);
            return icon;
        }
        FrameLayout slot = new FrameLayout(ui.ctx);
        slot.setLayoutParams(PhoneUi.lp(ui.dp(38), ui.dp(38)));
        return slot;
    }

    private void draw(FrameLayout slot, boolean checked) {
        slot.removeAllViews();
        FrameLayout f = new FrameLayout(ui.ctx);
        f.setBackground(checked ? ui.rect(ui.c.amber, 7) : ui.rect(0, 7, ui.c.text3, 1.5f));
        if (checked) f.addView(ui.icon("check", 17, ui.c.ink), new FrameLayout.LayoutParams(ui.dp(17), ui.dp(17), Gravity.CENTER));
        slot.addView(f, new FrameLayout.LayoutParams(ui.dp(26), ui.dp(26), Gravity.CENTER));
    }

    /** 整行就是一个勾选框。 */
    void pickable(LinearLayout row, TvList.Item it) {
        if (blocked(it) != null) {
            row.setScreenReaderFocusable(true);
            return;
        }
        FrameLayout slot = (FrameLayout) row.getChildAt(0);
        tickable.add(it);
        redrawTick.put(id(it), () -> {
            draw(slot, ticked(it));
            if (Build.VERSION.SDK_INT >= 30) {
                row.setStateDescription(ticked(it) ? CopyTvDelete.TD_CHECKED : CopyTvDelete.TD_UNCHECKED);
            }
        });
        row.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @SuppressWarnings("deprecation") // 新的写法要 API 36
            @Override public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setClassName(android.widget.CheckBox.class.getName());
                info.setCheckable(true);
                info.setChecked(ticked(it));
            }
        });
    }

    void toggle(TvList.Item it) {
        if (ticked(it)) {
            ticks.remove(id(it));
            ticks.remove("at-" + it.target.key());
        } else {
            ticks.add(id(it));
        }
        refreshTicks();
    }

    private void tickAll() {
        boolean every = picked().size() == tickable.size();
        ticks.clear();
        if (!every) for (TvList.Item it : tickable) ticks.add(id(it));
        refreshTicks();
    }

    /** 勾上、而且现在能删的。 */
    private List<TvList.Item> picked() {
        List<TvList.Item> out = new ArrayList<>();
        for (TvList.Item it : tickable) if (ticked(it)) out.add(it);
        return out;
    }

    /** 只改勾、「全选」和按钮上的字，不重画列表：读屏的焦点留在原处。 */
    private void refreshTicks() {
        for (Runnable r : redrawTick.values()) r.run();
        int n = picked().size();
        if (all != null) {
            PhoneUi.updateText(all, n > 0 && n == tickable.size() ? CopyTvDelete.TD_NONE : CopyTvDelete.TD_ALL);
        }
        PhoneUi.updateText(button, n == 0 ? CopyTvDelete.TD_PICK_FIRST : Copy.f(CopyTvDelete.TD_DELETE_N, n));
        button.setTextColor(n == 0 ? ui.c.text3 : ui.c.night ? ui.c.ink : ui.c.surface1);
        ui.clickable(button, ui.rect(n == 0 ? ui.c.surface2 : ui.c.red, 28), 28, v -> ask());
        button.setEnabled(n > 0);
    }

    private void ask() {
        List<TvList.Item> go = picked();
        if (go.isEmpty()) return;
        String first = activity.shortName(go.get(0));
        String title = go.size() == 1 ? Copy.f(CopyTvDelete.TD_ASK_1, first)
                : go.size() == 2 ? Copy.f(CopyTvDelete.TD_ASK_2, first, activity.shortName(go.get(1)))
                : Copy.f(CopyTvDelete.TD_ASK_N, first, activity.shortName(go.get(1)), go.size());
        String body = CopyTvDelete.TD_ASK_BODY;
        for (TvList.Item it : go) {
            if (!CastShortcuts.isPinned(CastShortcuts.Ref.of(it))) continue;
            body += "\n" + CopyTvDelete.TD_ASK_PINNED;
            break;
        }
        asking = true;
        activity.confirmDelete(title, body, () -> {
            // 问的时候可能开始投其中一台了：deleteTvs 里再看一遍
            leaveMode();
            activity.deleteTvs(go);
            activity.manageChanged();
        }, () -> asking = false);
    }

    // ---------------- 页面重建 ----------------

    void save(Bundle out) {
        if (!on) return;
        out.putStringArrayList("manageTicks", new ArrayList<>(ticks));
        out.putBoolean("manageAsking", asking);
    }

    /** 在第一次画列表之前。 */
    void restore(Bundle saved) {
        List<String> t = saved.getStringArrayList("manageTicks");
        if (t == null) return;
        on = true;
        ticks.addAll(t);
    }

    /** 列表画出来以后：重建之前正在问的接着问。 */
    void restoreAsk(Bundle saved) {
        if (on && saved.getBoolean("manageAsking")) ask();
    }

    /** 名字太长时截短（短号留住），好放进一句话里。 */
    static String clip(PhoneUi ui, String name, TextPaint paint) {
        float max = Math.min(ui.dp(190), ui.ctx.getResources().getDisplayMetrics().widthPixels * .42f);
        return PhoneUi.ellipsizeName(name, paint, max).toString();
    }
}
