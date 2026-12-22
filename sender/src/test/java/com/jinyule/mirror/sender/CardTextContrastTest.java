package com.jinyule.mirror.sender;

import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.widget.TextView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * 深色补看（DAY2-selftest O41）：卡片 / 按钮上的字和底色的对比度不低于 4.5 : 1（WCAG AA 正文）。
 * 「让镜投帮你点」卡的标题原来用琥珀底上的字色 ink，深色模式下和卡底几乎同色；「使用提示」的「知道了」按钮一并核对。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class CardTextContrastTest {
    private static final double AA = 4.5;

    @Test public void assistCardTitleReadableDayAndNight() {
        for (PhoneColors c : new PhoneColors[] {PhoneColors.DAY, PhoneColors.NIGHT}) {
            TextView t = VdSetupPages.assistTitle(new PhoneUi(ctx(), c));
            double r = contrast(t.getCurrentTextColor(), c.surface1);
            assertTrue((c.night ? "夜间" : "日间") + " 帮你点卡标题对比度 " + r, r >= AA);
        }
    }

    @Test public void secondaryButtonTextReadableDayAndNight() {
        for (PhoneColors c : new PhoneColors[] {PhoneColors.DAY, PhoneColors.NIGHT}) {
            TextView b = new PhoneUi(ctx(), c).btn2(Copy.P_HELP_OK, false, v -> { });
            double r = contrast(b.getCurrentTextColor(), c.surface2);
            assertTrue((c.night ? "夜间" : "日间") + "「知道了」按钮对比度 " + r, r >= AA);
        }
    }

    private static Context ctx() {
        return RuntimeEnvironment.getApplication();
    }

    /** WCAG 2 相对亮度对比度；两色都按不透明算。 */
    static double contrast(int a, int b) {
        double la = luminance(a), lb = luminance(b);
        return (Math.max(la, lb) + 0.05) / (Math.min(la, lb) + 0.05);
    }

    private static double luminance(int argb) {
        return 0.2126 * channel((argb >> 16) & 0xFF) + 0.7152 * channel((argb >> 8) & 0xFF)
                + 0.0722 * channel(argb & 0xFF);
    }

    private static double channel(int v) {
        double s = v / 255.0;
        return s <= 0.03928 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4);
    }
}
