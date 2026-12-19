package com.local.mirror.sender;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.drawable.Drawable;
import android.text.Layout;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/**
 * 底部主按钮「[图标] 标签 · 电视名」在 360dp 宽的手机上：长名字截短后整行放得进按钮内容区，省略号不被裁
 * （dev-verify-4 §8.3）。按钮和 MainActivity 里的配置一致：CTA 样式、单行、居中、左右内边距 16dp，
 * 底栏左右各 20dp，所以按钮宽 320dp。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, qualifiers = "w360dp-h800dp-560dpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class DockTextTest {
    private static final String[] LONG_NAMES = {
        "Living Room TV 4K Ultra",
        "我家二楼主卧室里那台特别大的智能电视机",
        "客厅 Living Room 智能电视 4K Ultra HD",
        "Bedroom 主卧电视👩‍💻 Android TV Box",
    };

    @Test public void longNamesKeepWholeEllipsis() {
        for (float scale : new float[] {1f, 1.3f}) {
            for (String label : new String[] {Copy.P_CTA_START, Copy.P_CTA_RETRY}) {
                for (String name : LONG_NAMES) {
                    TextView button = render(scaled(scale), label, name, "play");
                    String shown = button.getLayout().getText().toString().replace("\u2060", "");
                    String where = scale + " " + label + " · " + name + " → " + shown;
                    assertTrue(where, shown.startsWith("  " + label + " · "));
                    assertTrue(where, shown.endsWith("…"));
                    assertFits(button, where);
                }
            }
        }
    }

    @Test public void shortNameAndNoNameAreWhole() {
        TextView named = render(RuntimeEnvironment.getApplication(), Copy.P_CTA_START, "客厅电视👩‍💻", "play");
        assertEquals("  开始投屏 · 客厅电视👩‍💻", named.getLayout().getText().toString().replace("\u2060", ""));
        assertFits(named, "短名字");
        TextView stop = render(RuntimeEnvironment.getApplication(), Copy.P_CTA_STOP, null, "stop");
        assertEquals("  停止投屏", stop.getLayout().getText().toString());
        assertFits(stop, "无名字");
    }

    /** 名字截得不过头：省略号后面剩的空间不到一个字宽加余量。 */
    @Test public void namesAreNotOverTrimmed() {
        for (String name : LONG_NAMES) {
            TextView button = render(RuntimeEnvironment.getApplication(), Copy.P_CTA_START, name, "play");
            Layout layout = button.getLayout();
            float slack = contentWidth(button) - layout.getLineWidth(0);
            assertTrue(name + " 剩 " + slack, slack < button.getTextSize() * 1.6f);
        }
    }

    /** 整行（含省略号）在内容区里，系统没再截断；画出来的墨迹没碰到内容区右边（内边距处是裁剪边）。 */
    private void assertFits(TextView button, String where) {
        Layout layout = button.getLayout();
        assertEquals(where, 1, layout.getLineCount());
        assertEquals(where, 0, layout.getEllipsisCount(0));
        int content = contentWidth(button);
        assertTrue(where + " 行宽 " + layout.getLineWidth(0) + " > " + content, layout.getLineWidth(0) <= content);

        // 墨迹位置：把这一行单独画出来量墨迹，再按 TextView 单行居中的横向滚动换算到按钮坐标。
        // （Robolectric 里直接 draw 整个 TextView 画不出单行居中的字，横向滚动值太大。）
        button.onPreDraw();
        int margin = button.getPaddingLeft();
        float lineLeft = layout.getLineLeft(0);
        Bitmap bitmap = Bitmap.createBitmap(Math.round(layout.getLineWidth(0)) + 2 * margin, button.getHeight(),
                Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bitmap);
        canvas.translate(margin - lineLeft, 0);
        layout.draw(canvas);
        int minX = Integer.MAX_VALUE;
        int maxX = -1;
        for (int x = 0; x < bitmap.getWidth(); x++) {
            for (int y = 0; y < bitmap.getHeight(); y++) {
                if (Color.alpha(bitmap.getPixel(x, y)) != 0) {
                    minX = Math.min(minX, x);
                    maxX = Math.max(maxX, x);
                }
            }
        }
        assertTrue(where + " 没画出来", maxX >= 0);
        float shift = button.getCompoundPaddingLeft() + lineLeft - button.getScrollX() - margin;
        float inkLeft = minX + shift;
        float inkRight = maxX + 1 + shift;
        int clipLeft = button.getCompoundPaddingLeft();
        int clipRight = button.getWidth() - button.getCompoundPaddingRight();
        assertTrue(where + " 左边被裁 " + inkLeft + " < " + clipLeft, inkLeft >= clipLeft);
        assertTrue(where + " 右边被裁 " + inkRight + " > " + clipRight, inkRight <= clipRight);
    }

    private static int contentWidth(TextView button) {
        return button.getWidth() - button.getCompoundPaddingLeft() - button.getCompoundPaddingRight();
    }

    /** 按 MainActivity 的主按钮配置建一个按钮、按 renderDock 的方式排文字。 */
    private TextView render(Context ctx, String label, String name, String iconName) {
        PhoneUi ui = new PhoneUi(ctx, PhoneColors.DAY);
        TextView primary = ui.text("", PhoneType.CTA, ui.c.ink);
        primary.setGravity(Gravity.CENTER);
        PhoneType.singleLine(primary);
        primary.setMinHeight(ui.dp(56));
        primary.setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(6));
        primary.setLayoutParams(new ViewGroup.LayoutParams(-1, -2));
        int width = ui.dp(360 - 40);
        float maxWidth = width - primary.getPaddingLeft() - primary.getPaddingRight() - ui.dp(2);
        Drawable icon = ui.iconDrawable(iconName, "stop".equals(iconName) ? 16 : 18, primary.getCurrentTextColor());
        primary.setText(PhoneUi.dockText(primary.getPaint(), label, name, PhoneColors.alpha(ui.c.ink, 0.55f), icon,
                maxWidth, ui.dp(190)));
        primary.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        primary.layout(0, 0, width, primary.getMeasuredHeight());
        return primary;
    }

    private Context scaled(float fontScale) {
        Context base = RuntimeEnvironment.getApplication();
        Configuration config = new Configuration(base.getResources().getConfiguration());
        config.fontScale = fontScale;
        return base.createConfigurationContext(config);
    }
}
