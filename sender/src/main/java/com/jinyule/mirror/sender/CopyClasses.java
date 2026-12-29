package com.jinyule.mirror.sender;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * debug 断行核对和文案单测的共同清单。直接引用类，移除或改名时编译器就会报错。
 */
final class CopyClasses {
    private CopyClasses() {}

    static final List<Class<?>> ADDED = Collections.unmodifiableList(Arrays.asList(
            CopyVdSetup.class, CopyVdHelper.class, CopyPairNotif.class, CopyScan.class,
            CopyA11y.class, CopyHome.class, CopyShortcut.class, CopyTrust.class, CopyTips.class,
            CopyMediaKey.class, CopyTvStuck.class, CopyTvDelete.class));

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

    static List<Class<?>> all() {
        List<Class<?>> out = new ArrayList<>();
        out.add(Copy.class);
        out.addAll(ADDED);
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
