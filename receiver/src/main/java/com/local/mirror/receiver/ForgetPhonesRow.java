package com.local.mirror.receiver;

import android.content.Context;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import static com.local.mirror.receiver.TvTokens.Colors;
import static com.local.mirror.receiver.TvTokens.Fonts;
import static com.local.mirror.receiver.TvTokens.Size;

/**
 * 等待页说明面板的底部（BEHAVIOR-SPEC 第 51 节）：「忘掉记住的手机」和怎么关面板。按 [下] 先问一遍，再按 [确认] 才真的忘掉。
 * 一台都没记住时只剩关面板那一行。只在主线程用。
 */
final class ForgetPhonesRow {
    /** 忘掉的动作和台数，界面不直接碰 {@link MirrorHub}（测试好换）。 */
    interface Phones {
        int count();

        void forget();
    }

    final LinearLayout view;
    private final Phones phones;
    private final TextView title;
    private final TextView sub;
    private LinearLayout keys;
    private boolean asking;

    ForgetPhonesRow(Context c, Phones phones) {
        this.phones = phones;
        view = new LinearLayout(c) {
            @Override
            protected void onVisibilityChanged(View changed, int visibility) {
                super.onVisibilityChanged(changed, visibility);
                // 面板打开（或被暗场收起）：从头来
                if (keys != null) opened();
            }
        };
        view.setOrientation(LinearLayout.VERTICAL);
        title = TvViews.text(c, Size.MENU_ROW, Fonts.REGULAR, Colors.TEXT1);
        view.addView(title, TvViews.lpWrap());
        sub = TvViews.text(c, Size.MENU_SUB, Fonts.REGULAR, Colors.TEXT2);
        sub.setText(TvText.TV_FORGET_ASK_SUB);
        view.addView(sub, TvViews.lpWrap());
        keys = TvViews.row(c);
        view.addView(keys, TvViews.margins(0, 14, 0, 0));
        opened();
    }

    /** 面板打开（或「不忘」）：回到平常的样子，台数重新读。 */
    void opened() {
        asking = false;
        int n = phones.count();
        title.setVisibility(View.GONE);
        sub.setVisibility(View.GONE);
        keys.removeAllViews();
        LinearLayout col = TvViews.column(view.getContext());
        if (n > 0) {
            col.addView(TvViews.keyLine(view.getContext(), TvText.format(TvText.TV_FORGET, n), Size.KEYS, Colors.TEXT2),
                    TvViews.lpWrap());
        }
        col.addView(TvViews.keyLine(view.getContext(), TvText.TV_MENU_CLOSE, Size.KEYS, Colors.TEXT2),
                TvViews.margins(0, n > 0 ? 14 : 0, 0, 0));
        keys.addView(col, TvViews.lpWrap());
    }

    boolean asking() {
        return asking;
    }

    /** 面板开着时的按键（按住不放的重复不算）。返回 true = 这里处理了；false = 照面板原来的规则。 */
    boolean onKey(PlayerKeys.Key k, int repeat, DiscoveryQrRefresh qr) {
        if (repeat != 0) return asking && k != PlayerKeys.Key.OTHER;
        if (!asking) {
            if (k != PlayerKeys.Key.DOWN) return false;
            int n = phones.count();
            if (n > 0) ask(n);
            return n > 0;
        }
        if (k == PlayerKeys.Key.CONFIRM) {
            phones.forget();
            // 显示过的码都作废了，屏幕上这个也马上换新的（等待页下一次刷新时）
            qr.start();
            opened();
            title.setText(TvText.TV_FORGET_DONE);
            title.setVisibility(View.VISIBLE);
        } else if (k == PlayerKeys.Key.BACK || k == PlayerKeys.Key.MENU) {
            opened();
        }
        // 问着的时候别的方向键不算；音量这类归系统
        return k != PlayerKeys.Key.OTHER;
    }

    private void ask(int n) {
        asking = true;
        title.setText(TvText.format(TvText.TV_FORGET_ASK, n));
        title.setVisibility(View.VISIBLE);
        sub.setVisibility(View.VISIBLE);
        keys.removeAllViews();
        keys.addView(TvViews.keyLine(view.getContext(), TvText.TV_FORGET_KEYS, Size.KEYS, Colors.TEXT1), TvViews.lpWrap());
    }
}
