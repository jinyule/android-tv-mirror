package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import android.os.Build;
import android.text.Layout;
import android.view.View;
import android.widget.TextView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.util.ReflectionHelpers;

/**
 * 不在投屏版二维码页（T52 / T54 / T55）左栏每一行字都放得下：没有省略号，每行（不算行尾换行和空白）宽度不超过控件（第 34 轮，DAY2-review4 m3）。
 * 必须用原生渲染（sdk 33、真实字体）：{@code @Config(sdk = {19, 21})} 的旧式渲染每个字只算 1 px 宽，怎么写都放得下，
 * 第 33 轮放在 ApiLevelCompatTest 里的同一个断言永远通过。21+ 和 SDK_INT = 19（4.4 兼容分支）各一遍。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, qualifiers = "w1920dp-h1080dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class QrPairTextFitRenderTest {
    static QrPairHub.View qr() {
        return new QrPairHub.View(QrPairHub.View.Phase.QR, "sid0000a", "iQOO 12",
                QrMatrix.encode(QrPairRenderTest.QR, 10), 161_000, false);
    }

    static QrPairHub.View after(QrPairHub.View.Phase p) {
        return new QrPairHub.View(p, "sid0000a", "iQOO 12", null, 0, false);
    }

    static void layout(QrPairView qv) {
        View v = qv.content;
        v.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY));
        v.layout(0, 0, 1920, 1080);
    }

    /** 每个看得见的字：有排版、没有省略、每行宽度不超过控件内宽；返回检查过的行数。 */
    static int assertFits(String what, TextView[] ts) {
        int lines = 0;
        for (TextView t : ts) {
            if (t.getVisibility() != View.VISIBLE || t.getText().length() == 0) continue;
            Layout l = t.getLayout();
            String s = "「" + t.getText().toString().replace("\n", "⏎") + "」";
            assertNotNull(what + s, l);
            int inner = t.getWidth() - t.getTotalPaddingLeft() - t.getTotalPaddingRight();
            for (int i = 0; i < l.getLineCount(); i++) {
                assertEquals(what + s + "第 " + i + " 行没有省略", 0, l.getEllipsisCount(i));
                // getLineMax 不算行尾的换行符和空白（getLineWidth 会把手动折行的「\n」也算进去）
                assertTrue(what + s + "第 " + i + " 行宽 " + l.getLineMax(i) + " ≤ " + inner,
                        l.getLineMax(i) <= inner + 0.5f);
                lines++;
            }
        }
        return lines;
    }

    static void check(String sdk) {
        QrPairView qv = new QrPairView(RuntimeEnvironment.getApplication());
        Object[][] cases = {
                {"T52", qr()},
                {"T54", after(QrPairHub.View.Phase.PAIRED)},
                {"T55", after(QrPairHub.View.Phase.EXPIRED)},
                {"T55-failed", after(QrPairHub.View.Phase.FAILED)},
        };
        for (Object[] c : cases) {
            qv.bind((QrPairHub.View) c[1], 0);
            layout(qv);
            String what = c[0] + "（" + sdk + "）";
            assertTrue(what + "：确实量到了字", assertFits(what, qv.idleTexts()) >= 3);
        }
        // 大字真的有好几百像素宽（对照：不是旧式渲染那种每字 1 px）
        qv.bind(qr(), 0);
        layout(qv);
        assertTrue("原生渲染：大字宽 " + qv.idleTexts()[1].getLayout().getLineWidth(0),
                qv.idleTexts()[1].getLayout().getLineWidth(0) > 400);
    }

    @Test
    public void leftColumnFits21() {
        check("21+");
    }

    @Test
    public void leftColumnFits19Path() {
        new QrPairView(RuntimeEnvironment.getApplication()); // 先按 sdk 33 初始化字体等框架类
        int old = Build.VERSION.SDK_INT;
        ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", 19);
        try {
            check("19");
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION.class, "SDK_INT", old);
        }
    }
}
