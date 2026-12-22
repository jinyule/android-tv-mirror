package com.jinyule.mirror.sender;

import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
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

import java.util.Objects;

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

    /** 不含输入法的底部安全区（API 29 的旧 inset 把 IME 算进系统栏，改用 stable inset）。 */
    @SuppressWarnings("deprecation")
    private static int navBarBottom(WindowInsets in) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout()).bottom;
        }
        return in.getStableInsetBottom();
    }

    /**
     * 底部面板滚动区的最大高度（像素）。86% 屏高的上限（IMPL-SPEC §3.1.11）只按无键盘时算：
     * 扣掉拖把、固定留底和手势条，不扣输入法。输入法高度已经由父容器给的 {@code room} 扣过，
     * 再扣一次会白白浪费约 14% 屏高（检视 M3）。
     */
    static int sheetContentMax(int screenHeight, int room, int chrome, int navBottom) {
        return sheetContentMax(screenHeight, room, chrome, navBottom, 0.86f);
    }

    static int sheetContentMax(int screenHeight, int room, int chrome, int navBottom, float fraction) {
        int cap = Math.max(0, Math.round(screenHeight * fraction) - chrome - navBottom);
        return Math.max(0, Math.min(room, cap));
    }

    /** 窗口高度（dp）不到这个数算矮窗口：分屏上下各半、小窗。竖屏手机全屏都在 640 dp 以上。 */
    static final int SHORT_WINDOW_DP = 600;

    static boolean shortWindow(int screenHeightDp) {
        return screenHeightDp > 0 && screenHeightDp < SHORT_WINDOW_DP;
    }

    /**
     * 底部面板最多占窗口高的比例：平时 86%（IMPL-SPEC §3.1.11）；矮窗口（分屏半屏约 380 dp）里 86% 只剩约 240 dp
     * 能滚动的内容，V47 手动填码的输入框、数字键盘和「配对」放不下，放宽到 94%（上面仍露一条遮罩，点它照样关面板）。
     */
    static float sheetCapFraction(int screenHeightDp) {
        return shortWindow(screenHeightDp) ? 0.94f : 0.86f;
    }

    @SuppressWarnings("deprecation")
    static WindowInsets consumed(WindowInsets in) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) return WindowInsets.CONSUMED;
        return in.consumeSystemWindowInsets().consumeStableInsets().consumeDisplayCutout();
    }

    /** 供无 Robolectric 的 JVM 单测验证 API 29 / 30+ 分支与「先有 decor 再调 InsetsController」顺序。 */
    interface BarTarget {
        boolean hasDecor();
        void setBarColorsTransparent();
        void setDecorFitsSystemWindows(boolean fits);
        void setSystemBarsAppearance(int appearance, int mask);
        void setSystemUiVisibility(int flags);
    }

    @SuppressLint("InlinedApi")
    @SuppressWarnings("deprecation")
    static void applyEdgeToEdge(BarTarget target, int sdkInt, boolean night) {
        if (!target.hasDecor()) {
            throw new IllegalStateException("DecorView must exist before applying edgeToEdge");
        }
        target.setBarColorsTransparent();
        if (sdkInt >= Build.VERSION_CODES.R) {
            target.setDecorFitsSystemWindows(false);
            int light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
            target.setSystemBarsAppearance(night ? 0 : light, light);
        } else {
            int flags = View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                    | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
            if (!night) flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            target.setSystemUiVisibility(flags);
        }
    }

    /**
     * 打开 edge-to-edge 并按日夜设置系统栏图标深浅（IMPL-SPEC §2.1.1、§4.1，检视 PH-B1）。
     * 必须在 {@code setContentView} 创建 DecorView 之后调用，并显式传入 {@code w.getDecorView()}：
     * Android 16 上 {@code PhoneWindow.getInsetsController()} 直接解引用 {@code mDecor}，早于 DecorView 创建会 NPE
     * （dev-verify-3 问题 1）。
     */
    @SuppressWarnings("deprecation")
    static void edgeToEdge(Window w, View decorView, PhoneColors c) {
        Objects.requireNonNull(w, "window");
        Objects.requireNonNull(decorView, "decorView");
        Objects.requireNonNull(c, "colors");
        applyEdgeToEdge(new BarTarget() {
            @Override
            public boolean hasDecor() {
                return true;
            }

            @Override
            public void setBarColorsTransparent() {
                w.setStatusBarColor(Color.TRANSPARENT);
                w.setNavigationBarColor(Color.TRANSPARENT);
                w.setNavigationBarContrastEnforced(false);
                w.setStatusBarContrastEnforced(false);
            }

            @Override
            public void setDecorFitsSystemWindows(boolean fits) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    w.setDecorFitsSystemWindows(fits);
                }
            }

            @Override
            public void setSystemBarsAppearance(int appearance, int mask) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    WindowInsetsController controller = decorView.getWindowInsetsController();
                    if (controller == null) {
                        w.getDecorView();
                        controller = w.getInsetsController();
                    }
                    if (controller != null) {
                        controller.setSystemBarsAppearance(appearance, mask);
                    }
                }
            }

            @Override
            public void setSystemUiVisibility(int flags) {
                decorView.setSystemUiVisibility(flags);
            }
        }, Build.VERSION.SDK_INT, c.night);
    }

    /** 全屏预览只改变栏的可见性，退出时恢复本页 edge-to-edge 的系统栏配置。 */
    @SuppressWarnings("deprecation")
    static void immersive(Window w, View decor, boolean hide) {
        if (Build.VERSION.SDK_INT >= 30) {
            WindowInsetsController ctl = w.getInsetsController();
            if (ctl == null) return;
            if (hide) {
                ctl.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                ctl.hide(WindowInsets.Type.systemBars());
            } else {
                ctl.show(WindowInsets.Type.systemBars());
            }
        } else if (hide) {
            decor.setSystemUiVisibility(decor.getSystemUiVisibility() | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_FULLSCREEN);
        } else {
            decor.setSystemUiVisibility(decor.getSystemUiVisibility() & ~(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_FULLSCREEN));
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
        return dialog;
    }

    private static void setDialogContent(Dialog dialog, View root, PhoneColors c) {
        dialog.setContentView(root);
        Window w = dialog.getWindow();
        if (w != null) edgeToEdge(w, w.getDecorView(), c);
    }

    private static float dim(PhoneColors c) {
        return c.night ? 0.60f : 0.45f;
    }

    static Dialog sheet(Activity a, PhoneUi ui, String title, String desc, View body) {
        return sheet(a, ui, title, null, desc, body);
    }

    /** @param titleIcon 标题前的图标（20 dp amberText，例如 V54 / V61 的 shield），null 表示没有（WP-P1-UI-B） */
    static Dialog sheet(Activity a, PhoneUi ui, String title, String titleIcon, String desc, View body) {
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

        // 不含输入法的底部系统栏高度（手势条 / 导航栏），由 inset 回调写入
        int[] navBottom = new int[1];
        ScrollView scroll = new ScrollView(a) {
            @Override
            protected void onMeasure(int widthSpec, int heightSpec) {
                int room = MeasureSpec.getSize(heightSpec);
                int max = sheetContentMax(getResources().getDisplayMetrics().heightPixels, room,
                        ui.dp(28) + ui.dp(34), navBottom[0],
                        sheetCapFraction(getResources().getConfiguration().screenHeightDp));
                super.onMeasure(widthSpec, MeasureSpec.makeMeasureSpec(max, MeasureSpec.AT_MOST));
            }
        };
        scroll.setEdgeEffectColor(c.amber);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout inner = ui.vbox();
        inner.setPadding(ui.dp(20), 0, ui.dp(20), 0);
        TextView heading = ui.text(title, PhoneType.DIALOG_TITLE, c.text1);
        heading.setAccessibilityHeading(true);
        if (titleIcon != null) {
            heading.setCompoundDrawables(ui.iconDrawable(titleIcon, 20, c.amberText), null, null, null);
            heading.setCompoundDrawablePadding(ui.dp(8));
        }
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
            navBottom[0] = navBarBottom(in);
            root.setPadding(0, b.top, 0, 0);
            panel.setPadding(b.left, 0, b.right, ui.dp(34) + b.bottom);
            return consumed(in);
        });
        setDialogContent(d, root, c);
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

    /** 面板正在走 180 ms 退出动画的标记（挂在 panel 的 tag 上）。 */
    private static final Object DISMISSING = new Object();

    /** 底部面板的 panel（root 的第一个子 View），取不到时为 null。 */
    private static View sheetPanel(Dialog d) {
        if (d == null || d.getWindow() == null) return null;
        ViewGroup content = d.getWindow().findViewById(android.R.id.content);
        if (content == null || content.getChildCount() == 0) return null;
        View root = content.getChildAt(0);
        if (!(root instanceof ViewGroup) || ((ViewGroup) root).getChildCount() == 0) return null;
        return ((ViewGroup) root).getChildAt(0);
    }

    /** 面板已经开始退出动画（检视 m2：保存状态时跳过，重建后不要再弹出来）。 */
    static boolean isDismissing(Dialog d) {
        View panel = sheetPanel(d);
        return panel != null && panel.getTag() == DISMISSING;
    }

    static void dismissAnimated(Dialog d) {
        if (d == null || !d.isShowing()) return;
        View panel = sheetPanel(d);
        if (!PhoneUi.animationsOn() || panel == null) {
            d.dismiss();
            return;
        }
        // 检视 m2：退出动画期间再点遮罩 / 按钮不重启动画
        if (panel.getTag() == DISMISSING) return;
        panel.setTag(DISMISSING);
        animateDim(d, 0, 180);
        panel.animate().translationY(panel.getHeight()).setDuration(180).setInterpolator(PhoneUi.EASE_IN)
                .withEndAction(d::dismiss).start();
    }

    /** 立即关闭（Activity 销毁时）：先取消遮罩和面板上挂着的动画，再 dismiss（检视 m2）。 */
    static void dismissNow(Dialog d) {
        if (d == null) return;
        Window w = d.getWindow();
        if (w != null) {
            View decor = w.getDecorView();
            if (decor.getTag() instanceof ValueAnimator) ((ValueAnimator) decor.getTag()).cancel();
            decor.setTag(null);
        }
        View panel = sheetPanel(d);
        if (panel != null) panel.animate().cancel();
        d.dismiss();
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
        return confirm(a, ui, title, body, ok, Copy.P_ASK_CANCEL, false, onOk);
    }

    /**
     * @param danger 确认按钮用红色（V56 停止镜投助手、V57 解除配对：§3.1.10 的 red 样式，redSoft 底 + red 字；
     *               WP-P1-UI-B）
     */
    static Dialog confirm(Activity a, PhoneUi ui, String title, String body, String ok, String cancelLabel,
            boolean danger, Runnable onOk) {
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
        TextView cancel = ui.nbtn(cancelLabel, v -> d.cancel());
        ui.clickable(cancel, ui.rect(0, 22), 22, v -> d.cancel());
        TextView confirm = ui.nbtn(ok, v -> {
            d.dismiss();
            onOk.run();
        });
        confirm.setTextColor(danger ? c.red : c.ink);
        ui.clickable(confirm, ui.rect(danger ? c.redSoft : c.amber, 22), 22, v -> {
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
        setDialogContent(d, root, c);
        d.show();
        if (PhoneUi.animationsOn()) {
            scroll.setAlpha(0f);
            scroll.animate().alpha(1f).setDuration(200).setInterpolator(PhoneUi.EASE_OUT).start();
        }
        return d;
    }
}
