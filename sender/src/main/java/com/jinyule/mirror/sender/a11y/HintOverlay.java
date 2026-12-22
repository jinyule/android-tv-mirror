package com.jinyule.mirror.sender.a11y;

import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.jinyule.mirror.sender.adb.AdbLog;

/**
 * 「请打开开关」这句话的浮层：用户这时在系统设置里，看不到镜投的卡；镜投的通知关着时系统又会拦掉后台的轻提示（荣耀真机上
 * 24 秒一条都没有）。无障碍服务自己的浮层不需要通知权限。只显示文字：不可点（点按穿过去）、不抢输入焦点，放在屏幕下方，
 * 离最上面的开关远；离开「请用户打开」就撤掉（{@link A11yAssist} 的 set）。主线程用。
 */
class HintOverlay {
    /** 窗口标题：服务看窗口时凭它跳过自己的浮层（{@link MirrorA11yService#front}）。 */
    static final String TITLE = "镜投提示";
    private static final String TAG = "镜投.帮你点";

    private WindowManager manager;
    private View view;
    /** 这一次系统不让加：先用轻提示，撤掉后再试。 */
    private boolean refused;

    /** 显示着、或这次加上了返回 true；系统不让加返回 false，调用方改用轻提示。 */
    boolean show(MirrorA11yService s, CharSequence text) {
        if (view != null) return true;
        if (refused) return false;
        try {
            WindowManager wm = s.getSystemService(WindowManager.class);
            View v = build(s, text);
            add(wm, v, params(s));
            manager = wm;
            view = v;
            return true;
        } catch (RuntimeException e) {
            refused = true;
            AdbLog.w(TAG, "加不上提示浮层，改用轻提示：" + e.getClass().getSimpleName());
            return false;
        }
    }

    void hide() {
        refused = false;
        if (view == null) return;
        View v = view;
        view = null;
        try {
            manager.removeViewImmediate(v);
        } catch (RuntimeException ignored) {
            // 服务已经断开，系统替我们撤了
        }
        manager = null;
    }

    /** 单测用：换成加不上。 */
    void add(WindowManager wm, View v, WindowManager.LayoutParams p) { wm.addView(v, p); }

    private static WindowManager.LayoutParams params(MirrorA11yService s) {
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT);
        p.gravity = Gravity.BOTTOM;
        p.y = dp(s, 56);
        p.setTitle(TITLE);
        return p;
    }

    /** 深底白字加亮边：浅色、深色设置页上都看得清，不跟着系统主题变。字号用 sp，跟着系统字体放大。 */
    private static View build(MirrorA11yService s, CharSequence text) {
        TextView t = new TextView(s);
        t.setText(text);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        t.setTextColor(0xFFFFFFFF);
        t.setGravity(Gravity.CENTER);
        t.setPadding(dp(s, 20), dp(s, 14), dp(s, 20), dp(s, 14));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF211D17);
        bg.setCornerRadius(dp(s, 18));
        bg.setStroke(dp(s, 2), 0xFFE0AD4F);
        t.setBackground(bg);
        FrameLayout box = new FrameLayout(s);
        box.setPadding(dp(s, 16), 0, dp(s, 16), 0);
        box.addView(t, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_HORIZONTAL));
        // 一出现就由 TalkBack 念出来
        box.setAccessibilityPaneTitle(text);
        return box;
    }

    private static int dp(MirrorA11yService s, int v) {
        return Math.round(v * s.getResources().getDisplayMetrics().density);
    }
}
