package com.jinyule.mirror.sender;

import static org.junit.Assert.*;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.text.Layout;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.view.View;
import android.view.ViewGroup;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowApplicationPackageManager;

/** REVIEW-textbreak 附带的框架级回归测试（Robolectric，Android 36 原生排版），修复后作为契约保留。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TextBreakAndroidTest {
    private Context context() {
        return RuntimeEnvironment.getApplication();
    }

    /** M3：读屏节点和获得焦点事件拿到的都是原文，不带显示层插入的字符。 */
    @Test public void hidesDisplayMarksFromNodeAndEvent() {
        for (String raw : new String[] {Copy.P_SCREEN_BUSY_TITLE, Copy.P_HINT_REFUSED}) {
            PhoneType.Text text = newText(context(), raw);
            measure(text, 220);
            assertNotEquals("显示层应当插了字符", raw, text.getLayout().getText().toString());
            AccessibilityNodeInfo node = AccessibilityNodeInfo.obtain();
            text.onInitializeAccessibilityNodeInfo(node);
            assertEquals(raw, node.getText().toString());
            AccessibilityEvent event = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_FOCUSED);
            text.onPopulateAccessibilityEvent(event);
            assertEquals(1, event.getText().size());
            assertEquals(raw, event.getText().get(0).toString());
        }
    }

    /** M3：选区事件的下标换成原文下标；逐字移动事件保留显示文字，和平台随后填的显示下标对得上。 */
    @Test public void eventIndicesMatchEventText() {
        PhoneType.Text text = newText(context(), Copy.P_HINT_REFUSED);
        measure(text, 220);
        CharSequence shown = text.getLayout().getText();
        PhoneType.Shown marks = PhoneType.Shown.of(shown);
        assertTrue(marks.marks.length > 0);
        AccessibilityEvent traverse = AccessibilityEvent.obtain(
                AccessibilityEvent.TYPE_VIEW_TEXT_TRAVERSED_AT_MOVEMENT_GRANULARITY);
        text.onInitializeAccessibilityEvent(traverse);
        text.onPopulateAccessibilityEvent(traverse);
        assertEquals(shown.toString(), traverse.getText().get(0).toString());
        // 原文下标 ↔ 显示下标互相映射
        for (int i = 0; i < Copy.P_HINT_REFUSED.length(); i++) {
            int d = marks.toDisplay(i);
            assertEquals(Copy.P_HINT_REFUSED.charAt(i), shown.charAt(d));
            assertEquals(i, marks.toSource(d));
        }
    }

    /** M2：调用方给的 U+2060 留在逻辑文本里；同样的文字再设一次判为没变。 */
    @Test public void preservesNameAndAllowsRefreshToSkipIt() {
        PhoneType.Text text = new PhoneType.Text(context());
        String label = Copy.f(Copy.VD_PREV_ONPHONE, "示例电视\u2060投屏");
        text.setText(label);
        assertEquals(label, text.getText().toString());
        assertTrue(android.text.TextUtils.equals(text.getText(), Copy.f(Copy.VD_PREV_ONPHONE, "示例电视\u2060投屏")));
        // 显示层也原样保留名字（名字里不再插别的字符）
        String shown = text.getLayout() == null ? null : text.getLayout().getText().toString();
        if (shown != null) assertTrue(shown.contains("示例电视\u2060投屏"));
    }

    /** 加粗、高亮等原文 Span 跟着字走，插了字符以后仍然盖住同样的字。 */
    @Test public void preservesSpansAcrossInsertedJoiners() {
        String raw = "打开「无线调试」之后重试一次再来一次";
        String marked = "线调试";
        SpannableString src = new SpannableString(raw);
        int start = raw.indexOf(marked);
        StyleSpan bold = new StyleSpan(Typeface.BOLD);
        ForegroundColorSpan color = new ForegroundColorSpan(0xffb96100);
        for (Object span : new Object[] {bold, color}) {
            src.setSpan(span, start, start + marked.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        Spanned display = PhoneType.display(src, 23);
        assertNotEquals(raw, display.toString());
        for (Object span : new Object[] {bold, color}) {
            int from = display.getSpanStart(span), to = display.getSpanEnd(span);
            assertEquals(marked, PhoneType.logical(display, from, to));
            assertEquals(start, PhoneType.logical(display, 0, from).length());
        }
        assertEquals(raw, PhoneType.logical(display, 0, display.length()));
    }

    /** m1：宽度变了从基础规则重算，和直接按新宽度排的一样。 */
    @Test public void resizeUsesCurrentWidthForGlue() {
        Context large = scaled(1.5f);
        String raw = "请检查电视是否开着，然后再试一次。电视已开机，但接收端一直没启动。在电视上打开一次「镜投接收端」再试。";
        for (int first : new int[] {180, 220, 264, 296, 328}) {
            for (int next : new int[] {220, 264, 296, 328}) {
                PhoneType.Text reused = newText(large, raw);
                PhoneType.Text direct = newText(large, raw);
                measure(reused, first);
                measure(reused, next);
                measure(direct, next);
                assertEquals(first + " -> " + next, lines(direct), lines(reused));
                assertEquals(first + " -> " + next, direct.getLayout().getText().toString(),
                        reused.getLayout().getText().toString());
            }
        }
    }

    /** m4：换主题的过渡实例还没建界面时收到联调 Intent，不执行（原来在 vdCast.closeFull() 空指针）。 */
    @Test public void queuesFixtureUntilThemeTransitionHasUi() throws Exception {
        Intent night = new Intent().putExtra("theme", "night");
        var controller = Robolectric.buildActivity(MainActivity.class, night);
        controller.get().getApplicationInfo().flags |= ApplicationInfo.FLAG_DEBUGGABLE;
        controller.create();
        var uiField = MainActivity.class.getDeclaredField("ui");
        uiField.setAccessible(true);
        assertNull(uiField.get(controller.get()));
        try {
            controller.newIntent(new Intent().putExtra(TestExtras.EXTRA_VD_STATE, "V06"));
            controller.newIntent(new Intent().putExtra("break_scan", true));
            var replay = MainActivity.class.getDeclaredField("pendingReplay");
            replay.setAccessible(true);
            Intent pending = (Intent) replay.get(null);
            assertNotNull(pending);
            assertTrue("最后到的那条联调指令留给新实例", pending.getBooleanExtra("break_scan", false));
        } finally {
            controller.get().finish();
            controller.destroy();
        }
    }

    /** 补检视 m5：空串和末尾换行也按固定行高。 */
    @Test public void emptyAndTrailingLfMeetFixedLineHeight() {
        for (String raw : new String[] {"", "甲", "\n", "甲\n"}) {
            PhoneType.Text text = newText(context(), raw);
            measure(text, 220);
            assertEquals(raw, text.fixedLineHeight() * (raw.endsWith("\n") ? 2 : 1), text.getMeasuredHeight());
        }
    }

    /** m3：P25 在 220 dp、1.5 倍字号下先在词组之间换行，第二个词组放不下再在它里面照常断。 */
    @Test public void p25KeepsItsPreferredBreakBeforeFallingBack() {
        PhoneType.Text text = newText(scaled(1.5f), Copy.P_SCREEN_BUSY_TITLE);
        PhoneType.apply(text, PhoneType.SCREEN_NAME);
        measure(text, 220);
        List<String> laidOut = lines(text);
        assertEquals(Copy.P_SCREEN_BUSY_TITLE, String.join("", laidOut));
        assertEquals("电视正在处理", laidOut.get(0));
        // 正常字号、够宽时还是一行
        PhoneType.Text wide = newText(context(), Copy.P_SCREEN_BUSY_TITLE);
        PhoneType.apply(wide, PhoneType.SCREEN_NAME);
        measure(wide, 700);
        assertEquals(1, wide.getLayout().getLineCount());
    }

    /** m3：P47、V28 在 220 dp、1.5 倍字号下不拆「启动」，逻辑文本不变。 */
    @Test public void p47AndV28AtLargeFontKeepWords() {
        PhoneType.Text p47 = newText(scaled(1.5f), Copy.P_HINT_REFUSED);
        measure(p47, 220);
        List<String> lines = lines(p47);
        assertEquals(Copy.P_HINT_REFUSED, String.join("", lines));
        for (int i = 0; i + 1 < lines.size(); i++) {
            assertFalse(lines.get(i) + " / " + lines.get(i + 1),
                    lines.get(i).endsWith("启") && lines.get(i + 1).startsWith("动"));
        }
        PhoneType.Text v28 = newText(scaled(1.5f), Copy.VD_APP_ROW_SUB_AUDIO_PHONE);
        measure(v28, 220);
        assertEquals(Copy.VD_APP_ROW_SUB_AUDIO_PHONE, String.join("", lines(v28)));
    }

    /**
     * 检视 WP-S-5 m4：「3 分钟」「2 分钟」这类数字 + 空格 + 单位不在数字后面换行（320 / 360 / 384 dp 屏宽下的正文宽度，
     * 正常和大字号），逻辑文本不变。
     */
    @Test public void numbersStayWithTheirUnits() throws Exception {
        java.util.regex.Pattern unit = java.util.regex.Pattern.compile("\\d [\\u4e00-\\u9fff]");
        List<String> samples = new ArrayList<>();
        for (CopyClasses.Entry f : CopyClasses.all("VD_")) {
            String raw = VdUi.marked(f.value).text.toString();
            if (unit.matcher(raw).find()) samples.add(raw);
        }
        assertTrue("应当有带数字单位的文案", samples.size() >= 3);
        for (float scale : new float[] {1f, 1.3f, 1.5f}) {
            Context ctx = scaled(scale);
            // 屏宽 320 / 360 / 384 dp，减去页面左右边距和步骤序号列以后的正文宽度大约落在这个区间
            for (int dp = 180; dp <= 352; dp += 4) {
                for (String raw : samples) {
                    PhoneType.Text text = newText(ctx, raw);
                    PhoneType.apply(text, PhoneType.VD_STEP_BODY);
                    measure(text, dp);
                    List<String> laidOut = lines(text);
                    assertEquals(raw.replace("\n", ""), String.join("", laidOut));
                    for (int i = 0; i + 1 < laidOut.size(); i++) {
                        String end = laidOut.get(i).replaceAll(" +$", "");
                        boolean split = !end.isEmpty() && Character.isDigit(end.charAt(end.length() - 1))
                                && laidOut.get(i).endsWith(" ")
                                && Character.UnicodeScript.of(laidOut.get(i + 1).codePointAt(0))
                                        == Character.UnicodeScript.HAN;
                        assertFalse(scale + "x " + dp + "dp: " + laidOut.get(i) + " / " + laidOut.get(i + 1), split);
                    }
                }
            }
        }
    }

    /**
     * DESIGN-qr-pairing §3.8：倒计时「还剩 5:00」「还剩 2:41」整段不拆开（数字是 {@link Copy#f} 登记的动态内容），
     * 正常和 1.5 倍字号、180–352 dp 正文宽度下都不在「还剩」和时间之间、时间中间换行（协调者 12-19 裁定 3）。
     */
    @Test public void countdownStaysTogether() throws Exception {
        for (float scale : new float[] {1f, 1.5f}) {
            Context ctx = scaled(scale);
            for (String left : new String[] {"5:00", "2:41"}) {
                String raw = Copy.f(CopyVdSetup.VD_HQ_WAITING, "示例电视", left);
                for (int dp = 180; dp <= 352; dp += 4) {
                    PhoneType.Text text = newText(ctx, raw);
                    PhoneType.apply(text, PhoneType.VD_STATE);
                    measure(text, dp);
                    List<String> laidOut = lines(text);
                    assertEquals(raw, String.join("", laidOut));
                    boolean together = false;
                    for (String line : laidOut) if (line.contains(left)) together = true;
                    assertTrue(scale + "x " + dp + "dp: " + laidOut, together);
                    for (String line : laidOut) assertFalse(scale + "x " + dp + "dp: " + laidOut, line.endsWith("还剩 ")
                            || line.endsWith("还剩"));
                }
            }
        }
    }

    /** 补检视 m5（REVIEW-textbreak m5）：清缓存时还在读的旧任务，读完不能把已清掉的图标写回缓存。 */
    @Test
    @Config(shadows = DelayedPackageManager.class)
    public void oldIconTaskDoesNotRepopulateClearedCache() throws Exception {
        String pkg = "com.jinyule.mirror.review.icon";
        DelayedPackageManager.started = new CountDownLatch(1);
        DelayedPackageManager.release = new CountDownLatch(1);
        var load = VdPages.class.getDeclaredMethod("loadIcon", Context.class, String.class);
        var loader = VdPages.class.getDeclaredField("ICON_LOADER");
        var icons = VdPages.class.getDeclaredField("ICONS");
        load.setAccessible(true);
        loader.setAccessible(true);
        icons.setAccessible(true);
        ExecutorService executor = (ExecutorService) loader.get(null);
        VdPages.clearIconCache();
        load.invoke(null, context(), pkg);
        try {
            assertTrue("PackageManager lookup started", DelayedPackageManager.started.await(5, TimeUnit.SECONDS));
            VdPages.clearIconCache();
            DelayedPackageManager.release.countDown();
            executor.submit(() -> {}).get(5, TimeUnit.SECONDS);
            assertFalse(((Map<?, ?>) icons.get(null)).containsKey(pkg));
        } finally {
            DelayedPackageManager.release.countDown();
            VdPages.clearIconCache();
        }
    }

    @Implements(className = "android.app.ApplicationPackageManager", isInAndroidSdk = false)
    public static class DelayedPackageManager extends ShadowApplicationPackageManager {
        static CountDownLatch started;
        static CountDownLatch release;

        @Implementation
        protected Drawable getApplicationIcon(String pkg) {
            started.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("lookup timed out");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            return new ColorDrawable(Color.RED);
        }
    }

    private Context scaled(float fontScale) {
        Context base = context();
        Configuration config = new Configuration(base.getResources().getConfiguration());
        config.fontScale = fontScale;
        return base.createConfigurationContext(config);
    }

    private List<String> lines(TextView text) {
        Layout layout = text.getLayout();
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < layout.getLineCount(); i++) {
            String line = PhoneType.logical(layout.getText(), layout.getLineStart(i), layout.getLineEnd(i));
            lines.add(line.endsWith("\n") ? line.substring(0, line.length() - 1) : line);
        }
        return lines;
    }

    private PhoneType.Text newText(Context context, String raw) {
        PhoneType.Text text = new PhoneType.Text(context);
        PhoneType.apply(text, PhoneType.DIALOG_BODY);
        text.setText(raw);
        text.setLayoutParams(new ViewGroup.LayoutParams(-1, -2));
        return text;
    }

    private void measure(TextView text, int dp) {
        int width = Math.round(dp * text.getResources().getDisplayMetrics().density);
        text.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
    }
}
