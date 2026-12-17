package com.local.mirror.sender;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.ArrayList;
import java.util.List;

/** 最近使用的设备（最多 8 个，最近的在前），存在 SharedPreferences 里。 */
final class DeviceHistory {
    private static final String PREFS = "mirror";
    private static final String KEY = "history";
    private static final int MAX = 8;

    static final class Entry {
        final String name;
        final String host;
        final int port;

        Entry(String name, String host, int port) {
            this.name = name;
            this.host = host;
            this.port = port;
        }

        String address() {
            return host + ":" + port;
        }
    }

    static List<Entry> load(Context ctx) {
        List<Entry> out = new ArrayList<>();
        String raw = prefs(ctx).getString(KEY, "");
        for (String line : raw.split("\n")) {
            String[] p = line.split("\t");
            if (p.length < 3) continue;
            try {
                out.add(new Entry(p[0], p[1], Integer.parseInt(p[2])));
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    static void remember(Context ctx, String name, String host, int port) {
        List<Entry> list = load(ctx);
        String keepName = name;
        for (int i = list.size() - 1; i >= 0; i--) {
            Entry e = list.get(i);
            if (e.host.equals(host) && e.port == port) {
                if (keepName == null || keepName.isEmpty()) keepName = e.name;
                list.remove(i);
            }
        }
        if (keepName == null || keepName.isEmpty()) keepName = host;
        list.add(0, new Entry(keepName.replace('\t', ' ').replace('\n', ' '), host, port));
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size() && i < MAX; i++) {
            Entry e = list.get(i);
            sb.append(e.name).append('\t').append(e.host).append('\t').append(e.port).append('\n');
        }
        prefs(ctx).edit().putString(KEY, sb.toString()).apply();
    }

    static String loadMode(Context ctx, String def) {
        return prefs(ctx).getString("mode", def);
    }

    static void saveMode(Context ctx, String mode) {
        prefs(ctx).edit().putString("mode", mode).apply();
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
