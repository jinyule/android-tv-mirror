package com.jinyule.mirror.sender;

import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 首页「电视」区块标题右侧的「搜索 / 扫码」切换（WP-SCAN D-Phone）：默认是搜索（点它重新搜），点「扫码」打开扫码页。
 * 扫码页关掉回来仍是搜索。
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
        ui.pad(box, 3, 3);
        box.setBackground(ui.rect(ui.c.surface2, 19));
        box.setContentDescription(CopyScan.SC_TOGGLE_DESC);
        TextView search = segment(ui, searching ? Copy.P_SEARCHING : CopyScan.SC_TOGGLE_SEARCH, "refresh", true,
                canSearch && !searching, searching, onSearch);
        TextView scan = segment(ui, CopyScan.SC_TOGGLE_SCAN, "scan", false, true, false, onScan);
        box.addView(search);
        box.addView(scan, ui.after(2));
        LinearLayout outer = ui.hbox();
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
        } else {
            int color = !enabled ? ui.c.text3 : selected ? ui.c.amberText : ui.c.text2;
            tv = ui.text(label, PhoneType.LINK, color);
            tv.setGravity(Gravity.CENTER_VERTICAL);
            ui.leadingIcon(tv, icon, 15, color, 4);
        }
        tv.setMinHeight(ui.dp(32));
        tv.setPadding(ui.dp(10), 0, ui.dp(12), 0);
        tv.setSelected(selected);
        android.graphics.drawable.GradientDrawable bg = ui.rect(selected ? ui.c.surface1 : 0, 16,
                selected ? ui.c.amberLine : 0, selected ? 1 : 0);
        if (enabled && l != null) ui.clickable(tv, bg, 16, l);
        else tv.setBackground(bg);
        return tv;
    }
}
