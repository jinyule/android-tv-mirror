package com.jinyule.mirror.sender;

import static org.junit.Assert.*;

import android.icu.text.BreakIterator;
import android.icu.util.ULocale;
import com.jinyule.mirror.proto.testing.Prop;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.*;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class PhoneWordsTest {
    // 76d8dff7 的独立参照：每次新建迭代器，按每个词的所有出现位置过滤。
    private static int[] original(String s) {
        BreakIterator it = BreakIterator.getWordInstance(ULocale.SIMPLIFIED_CHINESE);
        it.setText(s);
        List<Integer> out = new ArrayList<>();
        for (int b = it.first(); b != BreakIterator.DONE; b = it.next()) out.add(b);
        int[] a = new int[out.size()];
        for (int i = 0; i < a.length; i++) a[i] = out.get(i);
        boolean[] inner = new boolean[s.length() + 1];
        for (String w : PhoneType.GLOSSARY) {
            for (int at = s.indexOf(w); at >= 0; at = s.indexOf(w, at + 1)) {
                for (int i = at + 1; i < at + w.length(); i++) inner[i] = true;
            }
        }
        int n = 0;
        int[] filtered = new int[a.length];
        for (int x : a) if (!inner[x]) filtered[n++] = x;
        return Arrays.copyOf(filtered, n);
    }

    private static List<String> corpus() throws Exception {
        List<String> texts = new ArrayList<>();
        for (Class<?> c : CopyClasses.all()) {
            for (Field f : c.getDeclaredFields()) {
                if (!Modifier.isStatic(f.getModifiers())) continue;
                f.setAccessible(true);
                if (f.getType() == String.class) texts.add((String) f.get(null));
                if (f.getType() == String[].class) texts.addAll(Arrays.asList((String[]) f.get(null)));
            }
        }
        assertFalse(texts.isEmpty());
        return texts;
    }

    @Test public void everyCopyBoundary() throws Exception {
        List<String> texts = corpus();
        int positions = 0;
        for (String text : texts) {
            int[] expected = original(text);
            int[] actual = PhoneType.ICU_WORDS.boundaries(text);
            assertArrayEquals(text, expected, actual);
            actual[0] = -1;
            assertArrayEquals(text, expected, PhoneType.ICU_WORDS.boundaries(text));
            for (int at = 1; at < text.length(); at++) {
                int[] ends = {at};
                int[] dyn = {};
                assertEquals(text + " @" + at, PhoneType.wordSplits(text, ends, s -> expected, dyn),
                        PhoneType.wordSplits(text, ends, PhoneType.ICU_WORDS, dyn));
                positions++;
            }
        }
        System.out.println("Copy strings=" + texts.size() + " positions=" + positions);
    }

    @Test public void overlappingGlossaryProperty() {
        Prop.forAll("ICU", 200, r -> {
            String word = r.pick(PhoneType.GLOSSARY);
            String s = word + word + r.noisyString(24) + "镜投屏幕" + r.pick(PhoneType.GLOSSARY);
            assertArrayEquals(original(s), PhoneType.ICU_WORDS.boundaries(s));
        });
    }

    @Test public void concurrentAndLocaleChanges() throws Exception {
        Locale before = Locale.getDefault();
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            List<String> texts = corpus();
            for (Locale locale : new Locale[] {Locale.CHINA, Locale.JAPAN, Locale.US}) {
                Locale.setDefault(locale);
                List<Future<?>> checks = new ArrayList<>();
                for (int i = 0; i < 4; ++i) {
                    int thread = i;
                    checks.add(pool.submit(() -> {
                        for (int j = 0; j < 300; ++j) {
                            String text = texts.get(j % texts.size()) + j + thread;
                            assertArrayEquals(original(text), PhoneType.ICU_WORDS.boundaries(text));
                        }
                    }));
                }
                for (Future<?> check : checks) check.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
            Locale.setDefault(before);
        }
    }

    private static volatile int[] sink;

    private static void measure(String tag, PhoneType.Words words, List<String> texts, int cycles) {
        long bytes = ScanBench.allocatedBytes();
        long start = System.nanoTime();
        for (int i = 0; i < cycles; i++) for (String text : texts) sink = words.boundaries(text);
        long ns = System.nanoTime() - start;
        bytes = ScanBench.allocatedBytes() - bytes;
        int n = texts.size() * cycles;
        System.out.println(tag + " " + ns / n + "ns " + bytes / n + "B per string");
    }

    @Test public void benchmark() throws Exception {
        List<String> texts = corpus();
        // 两条路径先加载 ICU，再测相同语料。仅记录，不设机器相关的时间断言。
        original("预热");
        measure("original first", PhoneWordsTest::original, texts, 1);
        measure("current first", PhoneType.ICU_WORDS, texts, 1);
        for (int i = 0; i < 5; i++) {
            measure("original repeated", PhoneWordsTest::original, texts, 30);
            measure("current repeated", PhoneType.ICU_WORDS, texts, 30);
        }
    }
}
