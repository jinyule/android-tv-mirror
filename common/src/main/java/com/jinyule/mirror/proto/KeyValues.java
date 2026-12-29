package com.jinyule.mirror.proto;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * KV 负载：UTF-8 文本，每行 key=value，\n 分隔。
 * key 不能含 '=' 或换行；value 不能含换行（含换行时会被替换成空格）。未知 key 由使用方忽略。
 */
public final class KeyValues {
    private final LinkedHashMap<String, String> map = new LinkedHashMap<String, String>();

    public KeyValues put(String key, String value) {
        if (key == null || key.isEmpty() || key.indexOf('=') >= 0 || key.indexOf('\n') >= 0) {
            throw new IllegalArgumentException("非法 key: " + key);
        }
        if (value == null) value = "";
        map.put(key, value.replace('\n', ' ').replace('\r', ' '));
        return this;
    }

    public KeyValues put(String key, long value) {
        return put(key, Long.toString(value));
    }

    public KeyValues put(String key, double value) {
        return put(key, Double.toString(value));
    }

    public boolean has(String key) {
        return map.containsKey(key);
    }

    public String get(String key, String def) {
        String v = map.get(key);
        return v == null ? def : v;
    }

    public long getLong(String key, long def) {
        String v = map.get(key);
        if (v == null) return def;
        try {
            return Long.parseLong(v.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    public int getInt(String key, int def) {
        long v = getLong(key, def);
        return (v > Integer.MAX_VALUE || v < Integer.MIN_VALUE) ? def : (int) v;
    }

    public double getDouble(String key, double def) {
        String v = map.get(key);
        if (v == null) return def;
        try {
            return Double.parseDouble(v.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    public Map<String, String> asMap() {
        return new LinkedHashMap<String, String>(map);
    }

    public byte[] encode() {
        StringBuilder sb = new StringBuilder();
        for (Map.Entry<String, String> e : map.entrySet()) {
            sb.append(e.getKey()).append('=').append(e.getValue()).append('\n');
        }
        return sb.toString().getBytes(Protocol.UTF8);
    }

    public static KeyValues decode(byte[] data, int offset, int length) {
        KeyValues kv = new KeyValues();
        String s = new String(data, offset, length, Protocol.UTF8);
        int start = 0;
        while (start < s.length()) {
            int end = s.indexOf('\n', start);
            if (end < 0) end = s.length();
            // 与 Swift 一致，去掉全部行尾 CR，保留行内 CR。只截取一次，避免长串 CR 反复复制。
            int stop = end;
            while (stop > start && s.charAt(stop - 1) == '\r') stop--;
            String line = s.substring(start, stop);
            int eq = line.indexOf('=');
            if (eq > 0) {
                kv.map.put(line.substring(0, eq), line.substring(eq + 1));
            }
            start = end + 1;
        }
        return kv;
    }

    public static KeyValues decode(byte[] data) {
        return decode(data, 0, data.length);
    }

    @Override
    public String toString() {
        return map.toString();
    }
}
