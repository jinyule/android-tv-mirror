package com.jinyule.mirror.sender;

import android.text.InputFilter;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** 首页「投什么」的两张卡、给电视起名的面板、找不到电视的说明。只拼视图，状态和动作由调用方传进来。 */
final class HomePanels {
    private HomePanels() {
    }

    // ---------------- 投什么 ----------------

    /** 一种投法的卡。 */
    static final class Choice {
        String title;
        View icon;
        boolean selected;
        /** 不能选（这台手机不支持）：置灰，只写原因，不写好处。 */
        boolean disabled;
        /** 好处，前面打勾。 */
        String[] good = {};
        /** 普通说明。 */
        String[] plain = {};
        /** 现在选的 / 上次选的 App，可能为 null。 */
        String picked;
        /** 状态行（要用户做的事、不支持的原因），可能为 null。 */
        String state;
        boolean stateAmber;
    }

    static View choice(PhoneUi ui, Choice c, View.OnClickListener onClick) {
        LinearLayout card = ui.hbox();
        card.setGravity(Gravity.TOP);
        card.setPadding(ui.dp(14), ui.dp(12), ui.dp(12), ui.dp(12));
        card.addView(c.icon);
        LinearLayout texts = ui.vbox();
        texts.addView(ui.text(c.title, PhoneType.ROW_TITLE, ui.c.text1));
        for (String s : c.plain) texts.addView(ui.text(s, PhoneType.HELP, ui.c.text2), ui.topMargin(PhoneUi.fillW(), 2));
        if (c.good.length > 0) {
            PhoneUi.Flow row = new PhoneUi.Flow(ui.ctx, ui.dp(12), ui.dp(2));
            for (String s : c.good) {
                TextView t = ui.text(s, PhoneType.HELP, ui.c.text1);
                t.setCompoundDrawables(ui.iconDrawable("check", 15, ui.c.amberText), null, null, null);
                t.setCompoundDrawablePadding(ui.dp(4));
                row.addView(t);
            }
            texts.addView(row, ui.topMargin(PhoneUi.fillW(), 3));
        }
        if (c.picked != null) {
            texts.addView(ui.text(c.picked, PhoneType.HELP, ui.c.text2), ui.topMargin(PhoneUi.fillW(), 3));
        }
        if (c.state != null) {
            texts.addView(ui.text(c.state.replace("Android ", "Android\u00a0"), c.disabled ? PhoneType.VD_STATE_MUTE : PhoneType.VD_STATE,
                    c.stateAmber ? ui.c.amberText : ui.c.text2), ui.topMargin(PhoneUi.fillW(), 4));
        }
        LinearLayout.LayoutParams tp = PhoneUi.weight1();
        tp.leftMargin = ui.dp(12);
        tp.rightMargin = ui.dp(8);
        card.addView(texts, tp);
        if (!c.disabled) card.addView(ui.radio(c.selected));
        card.setSelected(c.selected);
        card.setEnabled(!c.disabled);
        if (c.disabled) {
            card.setAlpha(.62f);
            card.setBackground(ui.rect(ui.c.surface1, 14, ui.c.line, 1));
        } else {
            ui.clickable(card, ui.rect(c.selected ? ui.c.amberSoft : ui.c.surface1, 14,
                    c.selected ? ui.c.amberLine : ui.c.line, 1), 14, onClick);
        }
        return card;
    }

    // ---------------- 给电视起名 ----------------

    static final class Rename {
        final LinearLayout view;
        final EditText field;

        /**
         * @param value     输入框里先填什么（现在起的名字，没有为空）
         * @param restorable 起过名，给「恢复原名」
         * @param taken     另一台电视已经用了这个名字
         * @param onSave    存这个名字；空串 = 恢复原名
         */
        Rename(PhoneUi ui, String value, boolean restorable, Predicate<String> taken, Consumer<String> onSave,
                Runnable onCancel) {
            view = ui.vbox();
            TextView message = ui.text(CopyHome.HM_NAME_HINT, PhoneType.HELP, ui.c.text2);
            message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            Consumer<String> save = raw -> {
                String name = TvNames.clean(raw);
                String error = name.isEmpty() ? CopyHome.HM_NAME_EMPTY
                        : taken.test(name) ? CopyHome.HM_NAME_TAKEN : null;
                if (error == null) {
                    onSave.accept(name);
                } else {
                    message.setText(error);
                    message.setTextColor(ui.c.red);
                }
            };
            heading(ui, CopyHome.HM_NAME_PRESETS, 0);
            PhoneUi.Flow presets = new PhoneUi.Flow(ui.ctx, ui.dp(8), ui.dp(8));
            for (String p : CopyHome.HM_NAME_PRESET) {
                TextView chip = ui.nbtn(p, v -> save.accept(p));
                chip.setSelected(p.equals(value));
                presets.addView(chip);
            }
            view.addView(presets, ui.topMargin(PhoneUi.fillW(), 8));
            heading(ui, CopyHome.HM_NAME_OWN, 16);
            field = new EditText(ui.ctx);
            PhonePanels.dress(ui, field, PhoneType.ROW_TITLE);
            field.setInputType(InputType.TYPE_CLASS_TEXT);
            field.setSingleLine(true);
            field.setImeOptions(EditorInfo.IME_ACTION_DONE);
            field.setFilters(new InputFilter[] {Rename::limit});
            field.setContentDescription(CopyHome.HM_NAME_TITLE);
            field.setText(value);
            field.setSelection(field.length());
            field.setOnFocusChangeListener((v, focused) -> border(ui, field));
            border(ui, field);
            field.setOnEditorActionListener((v, action, event) -> {
                boolean enter = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                        && event.getAction() == KeyEvent.ACTION_DOWN;
                if (action != EditorInfo.IME_ACTION_DONE && !enter) return false;
                save.accept(field.getText().toString());
                return true;
            });
            view.addView(field, ui.topMargin(PhoneUi.fillW(), 8));
            view.addView(message, ui.topMargin(PhoneUi.fillW(), 6));
            view.addView(ui.btn2(CopyHome.HM_NAME_OK, true, v -> save.accept(field.getText().toString())));
            if (restorable) view.addView(ui.btn2(CopyHome.HM_NAME_RESTORE, false, v -> onSave.accept("")));
            view.addView(ui.btn2(CopyHome.HM_NAME_CANCEL, false, v -> onCancel.run()));
        }

        /** 只放得进剩下的字数（同 {@link TvNames#clip}，表情算一个字）；放得下返回 null = 照原样。 */
        private static CharSequence limit(CharSequence add, int start, int end, android.text.Spanned now, int from, int to) {
            int kept = Character.codePointCount(now, 0, from) + Character.codePointCount(now, to, now.length());
            int room = Math.max(0, TvNames.MAX_CHARS - kept);
            if (Character.codePointCount(add, start, end) <= room) return null;
            return add.subSequence(start, Character.offsetByCodePoints(add, start, room));
        }

        private void heading(PhoneUi ui, String s, int top) {
            TextView t = ui.text(s, PhoneType.SUB_HEAD, ui.c.text1);
            t.setAccessibilityHeading(true);
            view.addView(t, ui.topMargin(PhoneUi.fillW(), top));
        }

        private static void border(PhoneUi ui, EditText field) {
            field.setBackground(ui.rect(ui.c.bg, 14, field.hasFocus() ? ui.c.amberLine : ui.c.text3, 1.5f));
        }
    }

    // ---------------- 找不到电视 ----------------

    /** 首推扫码；扫不了再对网络名字。首页空态直接放在列表里，平时从「找不到电视？」打开面板。 */
    static View findTv(PhoneUi ui, View.OnClickListener onScan, View.OnClickListener onWifi) {
        LinearLayout v = ui.vbox();
        v.setPadding(ui.dp(14), ui.dp(14), ui.dp(14), ui.dp(14));
        v.setBackground(ui.rect(ui.c.surface1, 14, ui.c.line, 1));
        v.addView(title(ui, CopyHome.HM_FIND_SCAN_T));
        v.addView(ui.text(CopyHome.HM_FIND_SCAN_B, PhoneType.NOTICE_BODY, ui.c.text2), ui.topMargin(PhoneUi.fillW(), 3));
        TextView scan = ui.btn2(CopyHome.HM_FIND_SCAN_BTN, true, onScan);
        v.addView(scan);

        View line = new View(ui.ctx);
        line.setBackgroundColor(ui.c.line);
        LinearLayout.LayoutParams lp = PhoneUi.lp(-1, Math.max(1, ui.dp(1)));
        lp.topMargin = ui.dp(16);
        lp.bottomMargin = ui.dp(14);
        v.addView(line, lp);

        v.addView(title(ui, CopyHome.HM_FIND_NET_T));
        v.addView(step(ui, "1", CopyHome.HM_FIND_STEP1), ui.topMargin(PhoneUi.fillW(), 8));
        v.addView(step(ui, "2", CopyHome.HM_FIND_STEP2), ui.topMargin(PhoneUi.fillW(), 8));
        v.addView(ui.btn2(CopyHome.HM_FIND_WIFI_BTN, false, onWifi));
        for (String s : new String[] {CopyHome.HM_FIND_DIFF, CopyHome.HM_FIND_CABLE, CopyHome.HM_FIND_GUEST,
                CopyHome.HM_FIND_UNKNOWN}) {
            v.addView(ui.text(ui.marked(s), PhoneType.NOTICE_BODY, ui.c.text2), ui.topMargin(PhoneUi.fillW(), 10));
        }
        return v;
    }

    private static TextView title(PhoneUi ui, String s) {
        TextView t = ui.text(s, PhoneType.NOTICE_TITLE, ui.c.text1);
        t.setAccessibilityHeading(true);
        return t;
    }

    private static View step(PhoneUi ui, String n, String s) {
        LinearLayout row = ui.hbox();
        row.setGravity(Gravity.TOP);
        TextView num = ui.text(n, PhoneType.VD_TIMER_NUM, ui.c.ink);
        num.setGravity(Gravity.CENTER);
        num.setBackground(ui.rect(ui.c.amber, 11));
        num.setMinWidth(ui.dp(22));
        num.setMinHeight(ui.dp(22));
        row.addView(num);
        LinearLayout.LayoutParams tp = PhoneUi.weight1();
        tp.leftMargin = ui.dp(10);
        row.addView(ui.text(s, PhoneType.NOTICE_BODY, ui.c.text1), tp);
        return row;
    }

    /** 列表行右边的笔：48 dp 高的触摸区。 */
    static View pen(PhoneUi ui, String shownName, View.OnClickListener onClick) {
        FrameLayout pen = new FrameLayout(ui.ctx);
        pen.addView(ui.icon("pen", 18, ui.c.amberText), new FrameLayout.LayoutParams(ui.dp(18), ui.dp(18), Gravity.CENTER));
        pen.setContentDescription(Copy.f(CopyHome.HM_NAME_PEN, shownName));
        ui.clickable(pen, ui.rect(0, 22), 22, onClick);
        LinearLayout.LayoutParams p = PhoneUi.lp(ui.dp(44), ui.dp(48));
        p.rightMargin = ui.dp(4);
        pen.setLayoutParams(p);
        return pen;
    }

    /** 名字和别的电视重复（起名时用）。 */
    static boolean taken(List<TvList.Item> items, Target self, String selfId, String name) {
        for (TvList.Item it : items) {
            boolean same = it.target.sameAddress(self) || selfId != null && selfId.equals(it.tvId);
            if (!same && name.equals(TvNames.show(it))) return true;
        }
        return false;
    }
}
