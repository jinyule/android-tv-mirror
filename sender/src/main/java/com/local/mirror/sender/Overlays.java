package com.local.mirror.sender;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.text.TextUtils;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

/** Window insets and the two app-owned modal layouts. */
final class Overlays {
    private Overlays() {}

    static Insets bars(WindowInsets in, boolean withIme) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            int types = WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout();
            if (withIme) types |= WindowInsets.Type.ime();
            return in.getInsets(types);
        }
        return legacyBars(in);
    }

    @SuppressWarnings("deprecation")
    private static Insets legacyBars(WindowInsets in) {
        // API 29: adjustResize includes the IME in the bottom system window inset.
        Insets bars = Insets.of(in.getSystemWindowInsetLeft(), in.getSystemWindowInsetTop(),
                in.getSystemWindowInsetRight(), in.getSystemWindowInsetBottom());
        DisplayCutout cutout = in.getDisplayCutout();
        return cutout == null ? bars : Insets.max(bars, Insets.of(cutout.getSafeInsetLeft(),
                cutout.getSafeInsetTop(), cutout.getSafeInsetRight(), cutout.getSafeInsetBottom()));
    }

    @SuppressWarnings("deprecation")
    static WindowInsets consumed(WindowInsets in) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return WindowInsets.CONSUMED;
        return in.consumeSystemWindowInsets().consumeStableInsets().consumeDisplayCutout();
    }

    @SuppressWarnings("deprecation")
    static void edgeToEdge(Window w, PhoneColors c) {
        w.setStatusBarColor(Color.TRANSPARENT);
        w.setNavigationBarColor(Color.TRANSPARENT);
        w.setNavigationBarContrastEnforced(false);
        w.setStatusBarContrastEnforced(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            w.setDecorFitsSystemWindows(false);
            WindowInsetsController controller = w.getInsetsController();
            if (controller != null) {
                int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                        | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                controller.setSystemBarsAppearance(c.night ? 0 : light, light);
            }
        } else {
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            if (!c.night) flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            w.getDecorView().setSystemUiVisibility(flags);
        }
    }

    @SuppressWarnings("deprecation")
    private static Dialog baseDialog(Activity a, PhoneColors c) {
        Dialog dialog = new Dialog(a, R.style.AppTheme);
        Window w = dialog.getWindow();
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        w.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        w.setWindowAnimations(0);
        w.addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        w.setDimAmount(dim(c));
        w.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                | WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN);
        edgeToEdge(w, c);
        return dialog;
    }

    private static float dim(PhoneColors c) {
        return c.night ? 0.60f : 0.45f;
    }

    static Dialog sheet(Activity a, PhoneUi ui, String title, String desc, View body) {
        PhoneColors c = ui.c;
        Dialog d = baseDialog(a, c);
        FrameLayout root = new FrameLayout(a);
        root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);

        LinearLayout panel = ui.vbox();
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(c.sheetBg);
        float r = ui.dp(24);
        bg.setCornerRadii(new float[] {r, r, r, r, 0, 0, 0, 0});
        if (c.night) bg.setStroke(Math.max(1, ui.dp(1)), c.line);
        panel.setBackground(bg);
        panel.setClickable(true);
        panel.setFocusableInTouchMode(true);
        View grab = new View(a);
        grab.setBackground(ui.rect(c.line2, 2));
        LinearLayout.LayoutParams gp = PhoneUi.lp(ui.dp(36), ui.dp(4));
        gp.gravity = Gravity.CENTER_HORIZONTAL;
        gp.topMargin = ui.dp(10);
        gp.bottomMargin = ui.dp(14);
        panel.addView(grab, gp);

        ScrollView scroll = new ScrollView(a) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                int maxHeight = Math.round(getResources().getDisplayMetrics().heightPixels * 0.86f);
                int maxContent = Math.max(0, maxHeight - ui.dp(28) - panel.getPaddingBottom());
                int room = MeasureSpec.getSize(heightSpec);
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(Math.min(room, maxContent), MeasureSpec.AT_MOST));
            }
        };
        scroll.setEdgeEffectColor(c.amber);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout inner = ui.vbox();
        inner.setPadding(ui.dp(20), 0, ui.dp(20), 0);
        TextView heading = ui.text(title, PhoneType.DIALOG_TITLE, c.text1);
        heading.setAccessibilityHeading(true);
        inner.addView(heading);
        if (desc != null) {
            TextView subtitle = ui.text(desc, PhoneType.SHEET_DESC, c.text2);
            LinearLayout.LayoutParams spacing = ui.topMargin(PhoneUi.fillW(), 4);
            spacing.bottomMargin = ui.dp(14);
            inner.addView(subtitle, spacing);
        }
        inner.addView(body, ui.topMargin(PhoneUi.fillW(), desc == null ? 10 : 0));
        scroll.addView(inner);
        panel.addView(scroll, PhoneUi.fillW());
        root.addView(panel, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        root.setOnClickListener(v -> dismissAnimated(d));
        panel.requestFocus();
        root.setOnApplyWindowInsetsListener((v, in) -> {
            Insets b = bars(in, true);
            root.setPadding(0, b.top, 0, 0);
            panel.setPadding(b.left, 0, b.right, ui.dp(34) + b.bottom);
            return consumed(in);
        });
        d.setContentView(root);
        if (PhoneUi.animationsOn()) {
            d.getWindow().setDimAmount(0);
            panel.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                @Override
                public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                    v.removeOnLayoutChangeListener(this);
                    v.setTranslationY(v.getHeight());
                    v.animate().translationY(0).setDuration(280).setInterpolator(PhoneUi.EASE_OUT).start();
                    animateDim(d, dim(c), 280);
                }
            });
        }
        d.show();
        return d;
    }

    static void dismissAnimated(Dialog d) {
        if (d == null || !d.isShowing()) return;
        ViewGroup content = d.getWindow().findViewById(android.R.id.content);
        if (!PhoneUi.animationsOn() || content == null || content.getChildCount() == 0) {
            d.dismiss();
            return;
        }
        FrameLayout root = (FrameLayout) content.getChildAt(0);
        View panel = root.getChildAt(0);
        animateDim(d, 0, 180);
        panel.animate().translationY(panel.getHeight()).setDuration(180).setInterpolator(PhoneUi.EASE_IN)
                .withEndAction(d::dismiss).start();
    }

    private static void animateDim(Dialog d, float to, int duration) {
        Window w = d.getWindow();
        View decor = w.getDecorView();
        if (decor.getTag() instanceof ValueAnimator) ((ValueAnimator) decor.getTag()).cancel();
        ValueAnimator animator = ValueAnimator.ofFloat(w.getAttributes().dimAmount, to);
        animator.setDuration(duration);
        animator.addUpdateListener(a -> {
            if (d.isShowing()) w.setDimAmount((Float) a.getAnimatedValue());
        });
        decor.setTag(animator);
        animator.start();
    }

    static Dialog confirm(Activity a, PhoneUi ui, String title, String body, String ok, Runnable onOk) {
        PhoneColors c = ui.c;
        Dialog d = baseDialog(a, c);
        FrameLayout root = new FrameLayout(a);
        root.setOnClickListener(v -> d.cancel());
        root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout box = ui.vbox();
        box.setClickable(true);
        box.setBackground(ui.rect(c.dialogBg, 22, c.line, 1));
        box.setPadding(ui.dp(20), ui.dp(22), ui.dp(20), ui.dp(14));
        TextView t = ui.text(title, PhoneType.DIALOG_TITLE, c.text1);
        t.setMaxLines(3);
        t.setEllipsize(TextUtils.TruncateAt.END);
        t.setAccessibilityHeading(true);
        box.addView(t);
        box.addView(ui.text(body, PhoneType.DIALOG_BODY, c.text2), ui.topMargin(PhoneUi.fillW(), 8));

        LinearLayout buttons = ui.hbox();
        buttons.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        TextView cancel = ui.nbtn(Copy.P_ASK_CANCEL, v -> d.cancel());
        ui.clickable(cancel, ui.rect(0, 22), 22, v -> d.cancel());
        TextView confirm = ui.nbtn(ok, v -> {
            d.dismiss();
            onOk.run();
        });
        confirm.setTextColor(c.ink);
        ui.clickable(confirm, ui.rect(c.amber, 22), 22, v -> {
            d.dismiss();
            onOk.run();
        });
        PhoneType.apply(cancel, PhoneType.DIALOG_BTN);
        PhoneType.apply(confirm, PhoneType.DIALOG_BTN);
        buttons.addView(cancel);
        LinearLayout.LayoutParams option = new LinearLayout.LayoutParams(PhoneUi.wrap());
        option.leftMargin = ui.dp(8);
        buttons.addView(confirm, option);
        box.addView(buttons, ui.topMargin(PhoneUi.fillW(), 18));

        ScrollView scroll = new ScrollView(a);
        scroll.setEdgeEffectColor(c.amber);
        scroll.addView(box);
        FrameLayout.LayoutParams bounds = new FrameLayout.LayoutParams(-1, -2, Gravity.CENTER);
        bounds.setMargins(ui.dp(28), ui.dp(8), ui.dp(28), ui.dp(8));
        root.addView(scroll, bounds);
        root.setOnApplyWindowInsetsListener((v, in) -> {
            Insets bars = bars(in, false);
            root.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return consumed(in);
        });
        d.setContentView(root);
        d.show();
        if (PhoneUi.animationsOn()) {
            scroll.setAlpha(0f);
            scroll.animate().alpha(1f).setDuration(200).setInterpolator(PhoneUi.EASE_OUT).start();
        }
        return d;
    }
}
