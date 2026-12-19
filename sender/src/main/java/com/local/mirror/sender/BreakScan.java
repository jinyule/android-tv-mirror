package com.local.mirror.sender;

import android.os.Handler;
import android.os.Looper;
import android.text.Layout;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * debug 构建的断行核对（dev-verify-4 R3-4，REVIEW-textbreak m3）：{@code --ez break_scan true [--ef break_scale 1.5]}。
 * 把 {@link Copy} 里的全部文案（占位符用 {@link Copy#f} 填示例值，名字用一个长中文名）用每种样式、在几种宽度下实际
 * 排版，先把每个换行处映射回原文，再在 logcat（tag「断行核对」）输出：
 * <ul>
 * <li>{@code SPLIT}：断在词中间（按 {@link PhoneType#ICU_WORDS}），而且不在动态内容里；</li>
 * <li>{@code FORCED}：断在显示层粘住的一串字中间（这串字比一行还宽，系统只能强行断开）；</li>
 * <li>{@code LINES}：P25、P47、V28 三条在 220 / 296 dp 下的实际分行；</li>
 * <li>{@code PAIR}：所有「汉字 / 汉字」换行处前后各两个字（去重），供人工核对分词有没有漏词。</li>
 * </ul>
 * 每条文案一个主线程消息，不会卡住界面。
 */
final class BreakScan {
    private static final String TAG = "断行核对";
    private static final int[] WIDTHS_DP = {140, 180, 220, 264, 296, 312, 328};
    private static final List<String> LINES = Arrays.asList("P_SCREEN_BUSY_TITLE", "P_HINT_REFUSED",
            "VD_APP_ROW_SUB_AUDIO_PHONE");
    private static final String LONG_NAME = "示例电视里那台很大的创维电视机";
    private static final Pattern SPEC = Pattern.compile("%(?:(\\d+)\\$)?[-#+ 0,(]*\\d*(?:\\.\\d+)?([a-zA-Z%])");

    private BreakScan() {
    }

    static void run(PhoneUi ui, float scale) {
        List<String[]> texts = new ArrayList<>();
        for (Field f : Copy.class.getDeclaredFields()) {
            if (f.getType() != String.class) continue;
            try {
                f.setAccessible(true);
                String v = (String) f.get(null);
                if (v == null || v.isEmpty()) continue;
                texts.add(new String[] {f.getName(), v.indexOf('%') >= 0 ? Copy.f(v, sampleArgs(v)) : v});
            } catch (ReflectiveOperationException | RuntimeException ignored) {
            }
        }
        List<Object[]> styles = new ArrayList<>();
        for (Field f : PhoneType.class.getDeclaredFields()) {
            if (f.getType() != PhoneType.Style.class) continue;
            try {
                f.setAccessible(true);
                styles.add(new Object[] {f.getName(), f.get(null)});
            } catch (ReflectiveOperationException ignored) {
            }
        }
        Map<String, String> pairs = new TreeMap<>();
        int[] counts = {0, 0};
        int[] next = {0};
        Handler main = new Handler(Looper.getMainLooper());
        Runnable[] step = new Runnable[1];
        step[0] = () -> {
            if (next[0] >= texts.size()) {
                for (Map.Entry<String, String> e : pairs.entrySet()) Log.i(TAG, "PAIR " + e.getKey() + " ← " + e.getValue());
                Log.i(TAG, "DONE 文案 " + texts.size() + " 条，样式 " + styles.size() + " 个，字号 × " + scale
                        + "，断在词中间 " + counts[0] + " 处，强行断开粘住的字 " + counts[1] + " 处");
                return;
            }
            String[] t = texts.get(next[0]++);
            for (Object[] so : styles) {
                for (int w : WIDTHS_DP) {
                    scan(ui, t[0], t[1], (String) so[0], (PhoneType.Style) so[1], w, scale, pairs, counts);
                }
            }
            main.post(step[0]);
        };
        main.post(step[0]);
    }

    /** 占位符的示例值：数字给 3 / 1.5，文字都给同一个长中文名（测动态内容不被插字符）。 */
    private static Object[] sampleArgs(String fmt) {
        Object[] args = new Object[8];
        Matcher m = SPEC.matcher(fmt);
        int next = 0;
        while (m.find()) {
            char conv = m.group(2).charAt(0);
            if (conv == '%' || conv == 'n') continue;
            int index = m.group(1) != null ? Integer.parseInt(m.group(1)) - 1 : next++;
            args[index] = conv == 'd' ? (Object) 3 : conv == 'f' ? (Object) 1.5 : LONG_NAME;
        }
        return args;
    }

    private static void scan(PhoneUi ui, String name, String text, String styleName, PhoneType.Style style, int dp,
                             float scale, Map<String, String> pairs, int[] counts) {
        PhoneType.Text tv = (PhoneType.Text) ui.text(text, style, 0xff000000);
        if (scale != 1f) {
            tv.setTextSize(TypedValue.COMPLEX_UNIT_PX, tv.getTextSize() * scale);
            tv.setFixedLineHeight(PhoneType.lineHeightPx(tv.getTextSize(), style.lineMult));
        }
        tv.setLayoutParams(new ViewGroup.LayoutParams(ui.dp(dp), ViewGroup.LayoutParams.WRAP_CONTENT));
        tv.measure(View.MeasureSpec.makeMeasureSpec(ui.dp(dp), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        Layout l = tv.getLayout();
        PhoneType.Shown shown = PhoneType.Shown.of(l == null ? null : l.getText());
        if (shown == null) return;
        CharSequence display = l.getText();
        String src = tv.getText().toString();
        int[] dyn = Copy.dynamicRanges(src);
        int[] bounds = null;
        List<String> lines = new ArrayList<>();
        for (int i = 0; i < l.getLineCount(); i++) {
            String line = PhoneType.logical(display, l.getLineStart(i), l.getLineEnd(i));
            int cut = l.getEllipsisCount(i);
            lines.add(cut > 0 ? line + "（省略 " + cut + " 字）" : line);
            if (i == l.getLineCount() - 1) break;
            int e = l.getLineEnd(i);
            int pos = shown.toSource(e);
            String around = src.substring(Math.max(0, pos - 2), pos) + "|" + src.substring(pos, Math.min(src.length(), pos + 2));
            boolean glued = (e > 0 && display.charAt(e - 1) == PhoneType.JOIN && shown.isMark(e - 1))
                    || (e < display.length() && display.charAt(e) == PhoneType.JOIN && shown.isMark(e));
            if (glued) {
                counts[1]++;
                Log.i(TAG, "FORCED " + name + " " + styleName + " " + dp + "dp: " + around);
            }
            if (!PhoneType.hanPair(src, pos) || PhoneType.inDynamic(dyn, pos)) continue;
            if (bounds == null) bounds = PhoneType.ICU_WORDS.boundaries(src);
            if (!glued && Arrays.binarySearch(bounds, pos) < 0) {
                counts[0]++;
                Log.i(TAG, "SPLIT " + name + " " + styleName + " " + dp + "dp: " + around);
            }
            pairs.putIfAbsent(around, name);
        }
        if (LINES.contains(name) && (dp == 220 || dp == 296)) {
            Log.i(TAG, "LINES " + name + " " + styleName + " " + dp + "dp: " + String.join(" / ", lines));
        }
    }
}
