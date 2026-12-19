package com.local.mirror.sender;

import android.graphics.drawable.Drawable;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 首页「电视」区块标题右侧的「搜索 / 扫码」切换（WP-SCAN D-Phone）：默认是搜索（点它重新搜），点「扫码」打开扫码页。
 * 扫码页关掉回来仍是搜索。另有搜不到电视时空态下面的「扫码添加电视」按钮。
 * 只是拼视图，状态和动作由 {@link MainActivity} 传进来（入口钩子最小化，见 WP-SCAN 报告）。
 */
final class ScanToggle {
    private ScanToggle() {
    }

    /**
     * @param searching 正在搜索（「搜索」的图标转圈、不可点）
     * @param canSearch 能不能搜（没网时不能）
     */
    static View header(PhoneUi ui, boolean searching, boolean canSearch, View.OnClickListener onSearch,
            View.OnClickListener onScan) {
        LinearLayout box = ui.hbox();
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(ui.dp(3), ui.dp(3), ui.dp(3), ui.dp(3));
        box.setBackground(ui.rect(ui.c.surface2, 19));
        box.setContentDescription(CopyScan.SC_TOGGLE_DESC);
        TextView search = segment(ui, searching ? Copy.P_SEARCHING : CopyScan.SC_TOGGLE_SEARCH, "refresh", true,
                canSearch && !searching, searching, onSearch);
        TextView scan = segment(ui, CopyScan.SC_TOGGLE_SCAN, "scan", false, true, false, onScan);
        box.addView(search);
        LinearLayout.LayoutParams p = PhoneUi.wrap();
        p.leftMargin = ui.dp(2);
        box.addView(scan, p);
        LinearLayout outer = ui.hbox();
        outer.setGravity(Gravity.CENTER_VERTICAL);
        outer.setMinimumHeight(ui.dp(48));
        outer.addView(box);
        return outer;
    }

    private static TextView segment(PhoneUi ui, String label, String icon, boolean selected, boolean enabled,
            boolean spinning, View.OnClickListener l) {
        TextView tv;
        if (spinning) {
            // 转圈的图标沿用「重新搜索」链接的做法
            tv = ui.link(label, icon, false, true, null);
            tv.setMinHeight(ui.dp(32));
        } else {
            int color = selected ? ui.c.amberText : ui.c.text2;
            tv = ui.text(label, PhoneType.LINK, enabled ? color : ui.c.text3);
            tv.setGravity(Gravity.CENTER_VERTICAL);
            tv.setMinHeight(ui.dp(32));
            Drawable d = ui.iconDrawable(icon, 15, enabled ? color : ui.c.text3);
            tv.setCompoundDrawables(d, null, null, null);
            tv.setCompoundDrawablePadding(ui.dp(4));
        }
        tv.setPadding(ui.dp(10), 0, ui.dp(12), 0);
        tv.setSelected(selected);
        android.graphics.drawable.GradientDrawable bg = ui.rect(selected ? ui.c.surface1 : 0, 16,
                selected ? ui.c.amberLine : 0, selected ? 1 : 0);
        if (enabled && l != null) ui.clickable(tv, bg, 16, l);
        else tv.setBackground(bg);
        return tv;
    }

    /** 搜不到电视时空态下面的「扫码添加电视」按钮。 */
    static View emptyButton(PhoneUi ui, View.OnClickListener onScan) {
        TextView b = ui.nbtn(CopyScan.SC_EMPTY_BTN, onScan);
        Drawable d = ui.iconDrawable("scan", 18, ui.c.amberText);
        b.setCompoundDrawables(d, null, null, null);
        b.setCompoundDrawablePadding(ui.dp(6));
        LinearLayout wrap = ui.hbox();
        wrap.setPadding(ui.dp(16), 0, ui.dp(16), ui.dp(16));
        wrap.addView(b, PhoneUi.wrap());
        return wrap;
    }
}
