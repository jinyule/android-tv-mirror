package com.jinyule.mirror.sender;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 手机端文案分在几个类里（P1 各包各一个，避免合并冲突；协调者定的放法）：{@link Copy} 是原有的，后面几个是
 * Android 12+ 内置配对新加的。断行核对（{@link BreakScan}）和文案单测都从这里拿全部文案，还没合进来的类自动跳过。
 */
final class CopyClasses {
    private CopyClasses() {}

    /** 原有文案之外，P1 新加的文案类（UI-A / UI-B / ENG-B / ENG-A）。 */
    static final String[] ADDED = {"CopyVdSetup", "CopyVdHelper", "CopyPairNotif", "CopyVdEngine",
            // WP-SCAN：扫码添加电视
            "CopyScan",
            // DAY-a11y-pairing：让镜投帮你点
            "CopyA11y",
            // 首页两种投法、起名、找不到电视
            "CopyHome",
            // day4-shortcut：一点就投到上次的电视
            "CopyShortcut",
            // 第 51 节：第一次投到一台电视
            "CopyTrust",
            // 第 53 节：投屏中的两种提示；第 57 节：单独投的播放按钮
            "CopyTips", "CopyMediaKey",
            // 第 58 节：电视的播放功能卡住了
            "CopyTvStuck",
            // 第 61 节：删除用过的电视
            "CopyTvDelete"};

    /** 一条文案：所在的类、常量名、内容。 */
    static final class Entry {
        final Class<?> owner;
        final String name;
        final String value;

        Entry(Class<?> owner, String name, String value) {
            this.owner = owner;
            this.name = name;
            this.value = value;
        }

        @Override public String toString() { return owner.getSimpleName() + "." + name; }
    }

    /** P1 新加的、已经在这个构建里的文案类。 */
    static List<Class<?>> added() {
        List<Class<?>> out = new ArrayList<>();
        for (String name : ADDED) {
            try {
                out.add(Class.forName(CopyClasses.class.getPackage().getName() + "." + name));
            } catch (ClassNotFoundException ignored) {
                // 那个包还没合进来
            }
        }
        return out;
    }

    static List<Class<?>> all() {
        List<Class<?>> out = new ArrayList<>();
        out.add(Copy.class);
        out.addAll(added());
        return out;
    }

    /** 这些类里全部静态字符串常量。 */
    static List<Entry> entries(List<Class<?>> classes) {
        List<Entry> out = new ArrayList<>();
        for (Class<?> c : classes) {
            for (Field f : c.getDeclaredFields()) {
                if (f.getType() != String.class || !Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    String v = (String) f.get(null);
                    if (v != null) out.add(new Entry(c, f.getName(), v));
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                }
            }
        }
        return Collections.unmodifiableList(out);
    }

    static List<Entry> all(String prefix) {
        List<Entry> out = new ArrayList<>();
        for (Entry e : entries(all())) if (prefix == null || e.name.startsWith(prefix)) out.add(e);
        return out;
    }
}
