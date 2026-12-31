package com.jinyule.mirror.sender;

import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.TypefaceSpan;
import android.graphics.drawable.Drawable;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.jinyule.mirror.proto.Protocol;

import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** Contents of the address, picture settings and help sheets. */
final class PhonePanels {
    private PhonePanels() {}

    /** 输入框的样子（字号、颜色、光标和选择柄）；边框随状态变，各面板自己画。 */
    static void dress(PhoneUi ui, EditText field, PhoneType.Style style) {
        PhoneType.apply(field, style);
        field.setTextColor(ui.c.text1);
        field.setHighlightColor(ui.c.amberSoft);
        field.setHintTextColor(ui.c.text3);
        field.setMinHeight(ui.dp(56));
        ui.pad(field, 14, 6);
        field.setTextCursorDrawable(tint(field.getTextCursorDrawable(), ui.c.amber));
        field.setTextSelectHandle(tint(field.getTextSelectHandle(), ui.c.amber));
        field.setTextSelectHandleLeft(tint(field.getTextSelectHandleLeft(), ui.c.amber));
        field.setTextSelectHandleRight(tint(field.getTextSelectHandleRight(), ui.c.amber));
    }

    private static Drawable tint(Drawable drawable, int color) {
        if (drawable == null) return null;
        drawable = drawable.mutate();
        drawable.setTintList(ColorStateList.valueOf(color));
        return drawable;
    }

    /** 软键盘的完成动作和实体回车只提交一次。 */
    static void submitOnEnter(EditText field, int imeAction, Runnable submit) {
        field.setOnEditorActionListener((v, action, event) -> {
            boolean enter = event != null && event.getKeyCode() == KeyEvent.KEYCODE_ENTER
                    && event.getAction() == KeyEvent.ACTION_DOWN;
            if (action != imeAction && !enter) return false;
            submit.run();
            return true;
        });
    }

    static void border(PhoneUi ui, EditText field, boolean invalid) {
        int color = invalid ? ui.c.red : field.hasFocus() ? ui.c.amberLine : ui.c.text3;
        field.setBackground(ui.rect(ui.c.bg, 14, color, 1.5f));
    }

    static final class Address {
        final LinearLayout view;
        final EditText field;
        private boolean invalid;

        Address(PhoneUi ui, String value, int selectionStart, int selectionEnd, boolean showError,
                Consumer<AddressParser.Result> onConnect, Runnable onCancel) {
            view = ui.vbox();
            field = new EditText(ui.ctx);
            // 电视的局域网地址由应用自己记住，无需系统自动填充。
            field.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
            field.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
            field.setSingleLine(true);
            field.setImeOptions(EditorInfo.IME_ACTION_GO);
            dress(ui, field, PhoneType.FIELD);
            SpannableString hintText = new SpannableString(Copy.P_MANUAL_HINT);
            TextView hintStyle = ui.text("", PhoneType.FIELD_HINT, ui.c.text3);
            hintText.setSpan(new AbsoluteSizeSpan(Math.round(hintStyle.getTextSize())), 0, hintText.length(),
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            hintText.setSpan(new TypefaceSpan(PhoneType.REGULAR), 0, hintText.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            field.setHint(hintText);
            field.setContentDescription(Copy.P_MANUAL_TITLE);
            field.setText(value);
            int length = field.length();
            field.setSelection(selectionStart < 0 ? length : Math.min(length, selectionStart),
                    selectionEnd < 0 ? length : Math.min(length, selectionEnd));
            view.addView(field, PhoneUi.fillW());

            TextView hint = ui.text(Copy.P_MANUAL_HELP, PhoneType.HELP, ui.c.text2);
            hint.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            view.addView(hint, ui.fillW(8));
            Consumer<String> showMessage = error -> {
                invalid = error != null;
                hint.setText(invalid ? error : Copy.P_MANUAL_HELP);
                hint.setTextColor(invalid ? ui.c.red : ui.c.text2);
                border(ui, field, invalid);
            };
            Runnable submit = () -> {
                AddressParser.Result result = AddressParser.parse(field.getText().toString());
                if (result.ok()) onConnect.accept(result);
                else showMessage.accept(result.error);
            };
            field.setOnFocusChangeListener((v, focused) -> border(ui, field, invalid));
            field.addTextChangedListener(new TextWatcher() {
                @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
                @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                    if (invalid) showMessage.accept(null);
                }
                @Override public void afterTextChanged(Editable text) {}
            });
            submitOnEnter(field, EditorInfo.IME_ACTION_GO, submit);
            showMessage.accept(showError ? AddressParser.parse(value).error : null);
            view.addView(ui.btn2(Copy.P_MANUAL_GO, true, v -> submit.run()));
            view.addView(ui.btn2(Copy.P_MANUAL_CANCEL, false, v -> onCancel.run()));
        }

        boolean hasError() {
            return invalid;
        }
    }

    static final class Picture {
        private static final String[] FITS = {Protocol.FIT_CONTAIN, Protocol.FIT_COVER, Protocol.FIT_STRETCH};
        final LinearLayout view;
        private final PhoneUi ui;
        private final TextView description;
        private final LinearLayout[] resolutions;
        private final LinearLayout[] fills;
        private final LinearLayout crop;
        private int lastResolution;
        private String lastFit;
        private Boolean lastCrop;

        Picture(PhoneUi ui, IntConsumer onResolution, Consumer<String> onFit, Runnable onCrop,
                Runnable onDone) {
            this.ui = ui;
            view = ui.vbox();
            description = ui.text("", PhoneType.SHEET_DESC, ui.c.text2);
            view.addView(description);
            ui.add(view, ui.heading(Copy.P_SETTINGS_RES, PhoneType.SUB_HEAD, ui.c.text1), 14);
            resolutions = new LinearLayout[] {
                    option("1080p", Copy.P_RES_1080_DESC, () -> onResolution.accept(1080), null),
                    option("720p", Copy.P_RES_720_DESC, () -> onResolution.accept(720), null)};
            addOptions(resolutions);
            ui.add(view, ui.heading(Copy.P_SETTINGS_FIT, PhoneType.SUB_HEAD, ui.c.text1), 14);
            fills = new LinearLayout[FITS.length];
            for (int i = 0; i < FITS.length; i++) {
                String fit = FITS[i];
                fills[i] = option(SessionUi.fitText(fit), SessionUi.fitDesc(fit), () -> onFit.accept(fit), fit);
            }
            addOptions(fills);
            ui.add(view, ui.text(Copy.P_SETTINGS_FIT_HELP, PhoneType.HELP, ui.c.text2), 8);
            crop = toggleRow(Copy.P_SETTINGS_CROP, Copy.P_SETTINGS_CROP_DESC, onCrop);
            PhoneUi.checkable(crop, android.widget.Switch.class, () -> Boolean.TRUE.equals(lastCrop), null);
            view.addView(crop, ui.fillW(14));
            view.addView(ui.btn2(Copy.P_SETTINGS_DONE, true, v -> onDone.run()));
        }

        void bind(boolean running, int resolution, String fit, boolean autoCrop) {
            PhoneUi.updateText(description, running ? Copy.P_SETTINGS_DESC_LIVE : Copy.P_SETTINGS_DESC_IDLE);
            if (lastResolution != resolution) {
                lastResolution = resolution;
                select(resolutions[0], resolution == 1080);
                select(resolutions[1], resolution == 720);
            }
            if (!fit.equals(lastFit)) {
                lastFit = fit;
                for (int i = 0; i < FITS.length; i++) select(fills[i], FITS[i].equals(fit));
            }
            if (lastCrop == null || lastCrop != autoCrop) {
                if (lastCrop != null) crop.removeViewAt(1);
                lastCrop = autoCrop;
                crop.addView(ui.toggle(autoCrop));
                crop.setSelected(autoCrop);
            }
        }

        private LinearLayout option(String title, String subtitle, Runnable onClick, String fit) {
            LinearLayout item = ui.vbox();
            item.setMinimumHeight(ui.dp(62));
            ui.pad(item, 8, 9);
            TextView label = ui.text(title, PhoneType.SEG_TITLE, ui.c.text1);
            TextView detail = ui.text(subtitle, PhoneType.SEG_SUB, ui.c.text2);
            if (fit != null) {
                item.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
                LinearLayout.LayoutParams preview = PhoneUi.lp(ui.dp(64), ui.dp(42));
                preview.bottomMargin = ui.dp(5);
                item.addView(fitPreview(fit), preview);
                label.setGravity(Gravity.CENTER);
                detail.setGravity(Gravity.CENTER);
            }
            item.addView(label);
            item.addView(detail, ui.fillW(4));
            ui.clickable(item, ui.rect(ui.c.bg, 12, ui.c.line2, 1), 12, v -> onClick.run());
            return item;
        }

        private void addOptions(LinearLayout[] choices) {
            LinearLayout row = ui.topRow();
            android.content.res.Configuration config = ui.ctx.getResources().getConfiguration();
            boolean stack = config.fontScale >= 1.5f || config.screenWidthDp < 340;
            if (stack) row.setOrientation(LinearLayout.VERTICAL);
            for (int i = 0; i < choices.length; i++) {
                int gap = i == 0 ? 0 : 8;
                LinearLayout.LayoutParams bounds = stack ? ui.fillW(gap) : ui.weight1(gap, 0);
                if (!stack) bounds.height = android.view.ViewGroup.LayoutParams.MATCH_PARENT;
                row.addView(choices[i], bounds);
            }
            view.addView(row, ui.fillW(8));
        }

        private void select(View item, boolean selected) {
            item.setBackground(ui.ripple(ui.rect(selected ? ui.c.amberSoft : ui.c.bg, 12,
                    selected ? ui.c.amber : ui.c.line2, selected ? 2 : 1), 12));
            item.setSelected(selected);
        }

        private View fitPreview(String fit) {
            boolean contain = Protocol.FIT_CONTAIN.equals(fit);
            boolean stretch = Protocol.FIT_STRETCH.equals(fit);
            return new View(ui.ctx) {
                private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
                private final RectF shape = new RectF();

                @Override
                protected void onDraw(Canvas canvas) {
                    float x = getWidth() / 2f;
                    float y = getHeight() / 2f;
                    float inset = ui.dp(1);
                    float halfHeight = Math.min(y - inset, x * 9 / 16);
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(ui.c.surface3);
                    canvas.drawRoundRect(inset, y - halfHeight, getWidth() - inset, y + halfHeight,
                            ui.dp(3), ui.dp(3), paint);
                    float picture = contain ? halfHeight * 0.72f : halfHeight - inset;
                    paint.setColor(ui.c.amberSoft);
                    canvas.drawRect(inset * 2, y - picture, getWidth() - inset * 2, y + picture, paint);
                    float circle = picture * (contain ? 0.52f : 0.61f);
                    float radiusX = stretch ? circle * 0.75f : circle;
                    shape.set(x - radiusX, y - circle, x + radiusX, y + circle);
                    paint.setColor(ui.c.amber);
                    canvas.drawOval(shape, paint);
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(inset);
                    paint.setColor(ui.c.text3);
                    canvas.drawRoundRect(inset, y - halfHeight, getWidth() - inset, y + halfHeight,
                            ui.dp(3), ui.dp(3), paint);
                }
            };
        }

        private LinearLayout toggleRow(String title, String desc, Runnable action) {
            LinearLayout row = ui.hbox();
            ui.pad(row, 12, 10);
            LinearLayout labels = ui.vbox();
            labels.addView(ui.text(title, PhoneType.SEG_TITLE, ui.c.text1));
            labels.addView(ui.text(desc, PhoneType.SEG_SUB, ui.c.text2), ui.fillW(3));
            row.addView(labels, ui.weight1(0, 10));
            ui.clickable(row, ui.rect(ui.c.bg, 12, ui.c.line2, 1), 12, v -> action.run());
            return row;
        }
    }

    /** @param vdTip 「只投一个 App」的说明。传 null 时整条提示和入口都不显示。 */
    static View help(PhoneUi ui, String vdTip, Runnable done, Runnable openVdOptions, Runnable openFind) {
        LinearLayout items = ui.vbox();
        helpItem(ui, items, "lock", Copy.P_HELP_LOCK, Copy.P_HELP_LOCK_SUB);
        if (vdTip != null) {
            View vd = helpItem(ui, items, "vd", Copy.VD_HELP_TIP_TITLE, vdTip);
            ui.clickable(vd, ui.rect(0, 12), 12, v -> openVdOptions.run());
        }
        helpItem(ui, items, "bell", Copy.P_HELP_NOTIF, Copy.P_HELP_NOTIF_SUB);
        helpItem(ui, items, "shield", Copy.P_HELP_PROTECTED, Copy.P_HELP_PROTECTED_SUB);
        helpItem(ui, items, "tv", Copy.P_HELP_BOOT, Copy.P_HELP_BOOT_SUB);
        View find = helpItem(ui, items, "wifi", Copy.P_HELP_SEARCH, Copy.P_HELP_SEARCH_SUB);
        ui.clickable(find, ui.rect(0, 12), 12, v -> openFind.run());
        if (!CastShortcuts.pinSupported()) helpItem(ui, items, "cast", CopyShortcut.SH_HELP_TITLE, CopyShortcut.SH_HELP_BODY);
        items.addView(ui.btn2(Copy.P_HELP_OK, false, v -> done.run()));
        return items;
    }

    private static View helpItem(PhoneUi ui, LinearLayout parent, String icon, String title, String body) {
        LinearLayout row = ui.topRow();
        row.addView(ui.icon(icon, 18, ui.c.amberText));
        LinearLayout labels = ui.vbox();
        labels.addView(ui.text(title, PhoneType.NOTICE_TITLE, ui.c.text1));
        labels.addView(ui.text(body, PhoneType.TIPS_ITEM, ui.c.text2), ui.fillW(2));
        row.addView(labels, ui.weight1(10, 0));
        parent.addView(row, ui.fillW(10));
        return row;
    }
}
