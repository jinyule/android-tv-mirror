package com.jinyule.mirror.sender;

import android.text.Editable;
import android.text.Selection;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.function.Supplier;

/**
 * 面板里自带的数字小键盘（V47 手动填码，产品决定 12-21）。分屏时一弹系统输入法，系统就会把另一半屏（「设置」的配对码弹框）
 * 压扁或盖住，6 位数字看不见；用自带键盘就不弹系统输入法。两行六列：1–6 / 7 8 9 0 删除（占两格），半屏也放得下。
 * 输入框照常能长按粘贴、接实体键盘；键本身不抢焦点，输进 {@code target} 给的那个框。
 */
final class PhoneNumPad {
    private PhoneNumPad() {}

    static final int KEY_DP = 48;
    static final int GAP_DP = 6;

    static LinearLayout build(PhoneUi ui, Supplier<EditText> target) {
        LinearLayout pad = ui.vbox();
        LinearLayout row1 = ui.hbox();
        for (char d = '1'; d <= '6'; d++) addKey(ui, row1, digit(ui, d, target), 1, d != '1');
        int gap = ui.dp(GAP_DP);
        View del = delete(ui, target);
        LinearLayout row2 = new LinearLayout(ui.ctx) {
            @Override protected void onMeasure(int widthSpec, int heightSpec) {
                // 删除键占两格再加中间那道缝，和第一行的 5、6 两键对齐：第一行余宽 W-5g 分 6 份，这一行余宽 W-4g
                int w = MeasureSpec.getSize(widthSpec) - getPaddingLeft() - getPaddingRight();
                if (w > 5 * gap) ((LayoutParams) del.getLayoutParams()).weight = delWeight(w, gap);
                super.onMeasure(widthSpec, heightSpec);
            }
        };
        row2.setOrientation(LinearLayout.HORIZONTAL);
        for (char d : new char[] {'7', '8', '9', '0'}) addKey(ui, row2, digit(ui, d, target), 1, d != '7');
        addKey(ui, row2, del, 2, true);
        pad.addView(row1, PhoneUi.fillW());
        pad.addView(row2, ui.topMargin(PhoneUi.fillW(), GAP_DP));
        return pad;
    }

    private static void addKey(PhoneUi ui, LinearLayout row, View key, int span, boolean gapBefore) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ui.dp(KEY_DP), span);
        if (gapBefore) lp.leftMargin = ui.dp(GAP_DP);
        row.addView(key, lp);
    }

    /** 改键高（V47 半屏排法用 44 dp）。 */
    static void keyHeight(LinearLayout pad, int px) {
        for (int i = 0; i < pad.getChildCount(); i++) {
            LinearLayout row = (LinearLayout) pad.getChildAt(i);
            for (int j = 0; j < row.getChildCount(); j++) {
                View key = row.getChildAt(j);
                LinearLayout.LayoutParams lp = (LinearLayout.LayoutParams) key.getLayoutParams();
                if (lp.height != px) {
                    lp.height = px;
                    key.setLayoutParams(lp);
                }
            }
        }
    }

    /** 第二行四个数字键权重 1 时删除键的权重：让它的宽 = 两键 + 一道缝（w 为行宽，g 为缝宽）。 */
    static float delWeight(int w, int g) {
        float key = (w - 5f * g) / 6f;
        return (w - 4f * g) / key - 4f;
    }

    private static TextView digit(PhoneUi ui, char d, Supplier<EditText> target) {
        TextView key = ui.text(String.valueOf(d), PhoneType.FIELD, ui.c.text1);
        key.setGravity(Gravity.CENTER);
        key.setContentDescription(String.valueOf(d));
        style(ui, key, v -> type(target.get(), d));
        return key;
    }

    private static View delete(PhoneUi ui, Supplier<EditText> target) {
        FrameLayout key = new FrameLayout(ui.ctx);
        key.addView(ui.icon("del", 22, ui.c.text2), new FrameLayout.LayoutParams(ui.dp(22), ui.dp(22), Gravity.CENTER));
        key.setContentDescription(CopyVdSetup.VD_HP_MANUAL_DEL);
        style(ui, key, v -> backspace(target.get()));
        // 长按删除 = 清空这个框
        key.setOnLongClickListener(v -> {
            EditText f = target.get();
            if (f == null || f.length() == 0) return false;
            f.getText().clear();
            v.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            return true;
        });
        return key;
    }

    private static void style(PhoneUi ui, View key, View.OnClickListener l) {
        ui.clickable(key, ui.rect(ui.c.surface1, 12, ui.c.line, 1), 12, v -> {
            v.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP);
            l.onClick(v);
        });
        // 点键不把焦点从输入框拿走（焦点样式和光标留在正在填的框上）
        key.setFocusable(false);
    }

    /** 在光标处插入一位数字（有选中就替换选中）；长度上限由输入框自己的 LengthFilter 管。 */
    static void type(EditText f, char d) {
        if (f == null) return;
        Editable e = f.getText();
        int[] sel = selection(e);
        e.replace(sel[0], sel[1], String.valueOf(d));
    }

    /** 删光标前一位（有选中就删选中）。 */
    static void backspace(EditText f) {
        if (f == null) return;
        Editable e = f.getText();
        int[] sel = selection(e);
        if (sel[0] != sel[1]) e.delete(sel[0], sel[1]);
        else if (sel[0] > 0) e.delete(sel[0] - 1, sel[0]);
    }

    private static int[] selection(Editable e) {
        int a = Selection.getSelectionStart(e);
        int b = Selection.getSelectionEnd(e);
        if (a < 0 || b < 0) return new int[] {e.length(), e.length()};
        return new int[] {Math.min(a, b), Math.max(a, b)};
    }
}
