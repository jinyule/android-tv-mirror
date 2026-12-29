package com.jinyule.mirror.sender;

import static org.junit.Assert.*;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.Test;

/** {@link Copy#f} 自己拼格式串（为了记下参数区间），结果必须和 String.format 一字不差。 */
public class CopyFormatTest {
    private static final Pattern SPEC = Pattern.compile("%(?:(\\d+)\\$)?[-#+ 0,(]*\\d*(?:\\.\\d+)?([a-zA-Z%])");

    @Test public void sameAsStringFormatForEveryTemplate() throws IllegalAccessException {
        int checked = 0;
        for (CopyClasses.Entry f : CopyClasses.entries(CopyClasses.all())) {
            String fmt = f.value;
            if (fmt.indexOf('%') < 0) continue;
            Object[] args = new Object[8];
            Matcher m = SPEC.matcher(fmt);
            int next = 0;
            while (m.find()) {
                char conv = m.group(2).charAt(0);
                if (conv == '%' || conv == 'n') continue;
                int index = m.group(1) != null ? Integer.parseInt(m.group(1)) - 1 : next++;
                args[index] = conv == 'd' ? (Object) (7 + index) : conv == 'f' ? (Object) (2.25 + index)
                        : "名字" + index + "👩‍💻";
            }
            String ours = Copy.f(fmt, args);
            assertEquals(f.toString(), String.format(Locale.ROOT, fmt, args), ours);
            // 每个字符串参数都落在某个动态区间里
            int[] dyn = Copy.dynamicRanges(ours);
            for (Object a : args) {
                if (!(a instanceof String)) continue;
                int at = ours.indexOf((String) a);
                if (at < 0) continue;
                boolean covered = false;
                for (int k = 0; k + 1 < dyn.length; k += 2) {
                    if (dyn[k] <= at && at + ((String) a).length() <= dyn[k + 1]) covered = true;
                }
                assertTrue(f + " " + a, covered);
            }
            checked++;
        }
        assertTrue(checked > 50);
    }

    /** 集成后：同一个常量名只在一个 Copy* 类里定义（各包各写一份会对不上，例如 V59 的原因句）；全部文案类都在。 */
    @Test public void noDuplicateNamesAcrossCopyClasses() {
        java.util.Map<String, String> seen = new java.util.HashMap<>();
        for (CopyClasses.Entry e : CopyClasses.entries(CopyClasses.all())) {
            String prev = seen.put(e.name, e.owner.getSimpleName());
            if (prev != null && !prev.equals(e.owner.getSimpleName())) {
                org.junit.Assert.fail(e.name + " 在 " + prev + " 和 " + e.owner.getSimpleName() + " 里各有一份");
            }
        }
        java.util.Set<String> loaded = new java.util.HashSet<>();
        for (Class<?> c : CopyClasses.all()) assertTrue(c.getName(), loaded.add(c.getSimpleName()));
        java.io.File dir = new java.io.File("src/main/java/com/jinyule/mirror/sender");
        if (!dir.isDirectory()) dir = new java.io.File("sender", dir.getPath());
        String[] files = dir.list((d, n) -> n.startsWith("Copy") && n.endsWith(".java") && !n.equals("CopyClasses.java"));
        assertNotNull(dir.getAbsolutePath(), files);
        for (String file : files) assertTrue(file, loaded.contains(file.substring(0, file.length() - 5)));
        for (String name : new String[] {"Copy", "CopyVdSetup", "CopyVdHelper", "CopyPairNotif"}) {
            org.junit.Assert.assertTrue(name + " 要纳入文案和断行扫描", loaded.contains(name));
        }
    }

    @Test public void literalPercentAndPositional() {
        assertEquals("50% · 乙甲", Copy.f("%1$d%% · %3$s%2$s", 50, "甲", "乙"));
        assertArrayEquals(new int[] {0, 2, 6, 7, 7, 8}, Copy.dynamicRanges("50% · 乙甲"));
        assertEquals(0, Copy.dynamicRanges("没登记过的字").length);
    }
}
