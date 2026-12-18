package com.local.mirror.sender;

import android.os.Handler;
import android.os.Looper;
import android.text.Layout;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * debug 构建的断行核对（dev-verify-4 R3-4）：{@code --ez break_scan true}。把 {@link Copy} 里的全部文案（占位符填示例值）
 * 用每个带行高的样式、在几种宽度下实际排版，logcat（tag「断行核对」）输出：
 * <ul>
 * <li>{@code SPLIT}：断在词中间（按 {@link PhoneType#ICU_WORDS}）的换行，正常只会出现在极窄的宽度；</li>
 * <li>{@code PAIR}：所有「汉字 / 汉字」换行处前后各两个字（去重），供人工核对分词有没有漏词。</li>
 * </ul>
 * 每条文案一个主线程消息，不会卡住界面。
 */
final class BreakScan {
    private static final String TAG = "断行核对";
    private static final int[] WIDTHS_DP = {88, 110, 140, 180, 220, 264, 296, 312, 328};

    private BreakScan() {
    }

    static void run(PhoneUi ui) {
        List<String[]> texts = new ArrayList<>();
        for (Field f : Copy.class.getDeclaredFields()) {
            if (f.getType() != String.class) continue;
            try {
                f.setAccessible(true);
                String v = (String) f.get(null);
                if (v == null || v.length() < 8) continue;
                v = v.replace("%1$s", "客厅电视").replace("%2$s", "哔哩哔哩").replace("%3$s", "卧室电视")
                        .replace("%1$d", "3").replace("%2$d", "5").replace("%d", "3").replace("%s", "客厅电视");
                texts.add(new String[] {f.getName(), v});
            } catch (ReflectiveOperationException ignored) {
            }
        }
        List<Object[]> styles = new ArrayList<>();
        for (Field f : PhoneType.class.getDeclaredFields()) {
            if (f.getType() != PhoneType.Style.class) continue;
            try {
                f.setAccessible(true);
                PhoneType.Style st = (PhoneType.Style) f.get(null);
                if (st.lineMult > 0) styles.add(new Object[] {f.getName(), st});
            } catch (ReflectiveOperationException ignored) {
            }
        }
        Map<String, String> pairs = new TreeMap<>();
        int[] splits = {0};
        int[] next = {0};
        Handler main = new Handler(Looper.getMainLooper());
        Runnable[] step = new Runnable[1];
        step[0] = () -> {
            if (next[0] >= texts.size()) {
                for (Map.Entry<String, String> e : pairs.entrySet()) Log.i(TAG, "PAIR " + e.getKey() + " ← " + e.getValue());
                Log.i(TAG, "DONE 文案 " + texts.size() + " 条，样式 " + styles.size() + " 个，断在词中间 " + splits[0] + " 处");
                return;
            }
            String[] t = texts.get(next[0]++);
            for (Object[] so : styles) {
                for (int w : WIDTHS_DP) scan(ui, t[0], t[1], (String) so[0], (PhoneType.Style) so[1], w, pairs, splits);
            }
            main.post(step[0]);
        };
        main.post(step[0]);
    }

    private static void scan(PhoneUi ui, String name, String text, String styleName, PhoneType.Style style, int dp,
                             Map<String, String> pairs, int[] splits) {
        TextView tv = ui.text(text, style, 0xff000000);
        tv.setLayoutParams(new ViewGroup.LayoutParams(ui.dp(dp), ViewGroup.LayoutParams.WRAP_CONTENT));
        tv.measure(View.MeasureSpec.makeMeasureSpec(ui.dp(dp), View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        Layout l = tv.getLayout();
        if (l == null) return;
        CharSequence shown = l.getText();
        String src = shown.toString().replace(String.valueOf(PhoneType.JOIN), "");
        int[] bounds = null;
        for (int i = 0; i < l.getLineCount() - 1; i++) {
            int e = l.getLineEnd(i);
            if (e <= 0 || e >= shown.length()) continue;
            if (!han(shown.charAt(e - 1)) || !han(shown.charAt(e))) continue;
            int pos = e;
            for (int k = 0; k < e; k++) if (shown.charAt(k) == PhoneType.JOIN) pos--;
            if (bounds == null) bounds = PhoneType.ICU_WORDS.boundaries(src);
            String around = src.substring(Math.max(0, pos - 2), pos) + "|" + src.substring(pos, Math.min(src.length(), pos + 2));
            if (Arrays.binarySearch(bounds, pos) < 0) {
                splits[0]++;
                Log.i(TAG, "SPLIT " + name + " " + styleName + " " + dp + "dp: " + around);
            }
            pairs.putIfAbsent(around, name);
        }
    }

    private static boolean han(char c) {
        return !Character.isSurrogate(c) && Character.UnicodeScript.of(c) == Character.UnicodeScript.HAN;
    }
}
