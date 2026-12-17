package com.local.mirror.sender;

import android.content.Context;
import android.content.SharedPreferences;

import com.local.mirror.proto.Protocol;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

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

    private static final String KEY_DEVICE_ID = "deviceId";

    /** 本机的持久随机标识（UUID，首次调用时生成并保存），放在 HELLO.id 里。卸载重装后会变。 */
    static synchronized String deviceId(Context ctx) {
        SharedPreferences p = prefs(ctx);
        String id = p.getString(KEY_DEVICE_ID, null);
        if (!isDeviceId(id)) {
            id = UUID.randomUUID().toString();
            p.edit().putString(KEY_DEVICE_ID, id).apply();
        }
        return id;
    }

    /** 存储的标识是否可用（防止空值或被写坏）。 */
    static boolean isDeviceId(String id) {
        if (id == null) return false;
        try {
            return UUID.fromString(id).toString().equals(id);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    static List<Entry> load(Context ctx) {
        return parse(prefs(ctx).getString(KEY, ""));
    }

    static List<Entry> parse(String raw) {
        List<Entry> out = new ArrayList<>();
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
        String raw = prefs(ctx).getString(KEY, "");
        prefs(ctx).edit().putString(KEY, merge(raw, name, host, port)).apply();
    }

    /** 把一次成功的投屏目标合并进历史（纯函数，便于单测）：同地址去重、放到最前、名字为空时沿用旧名字。 */
    static String merge(String raw, String name, String host, int port) {
        // 没有有效目标（例如授权期间界面被回收、目标丢失）就不改历史
        if (host == null || host.isEmpty() || port <= 0 || port > 65535) return raw;
        List<Entry> list = parse(raw);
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
        return sb.toString();
    }

    static String loadMode(Context ctx, String def) {
        return prefs(ctx).getString("mode", def);
    }

    static void saveMode(Context ctx, String mode) {
        prefs(ctx).edit().putString("mode", mode).apply();
    }

    /** 画面填充方式（Protocol.FIT_*），默认 contain。 */
    static String loadFit(Context ctx) {
        return normalizeFit(prefs(ctx).getString("fit", Protocol.FIT_CONTAIN));
    }

    static void saveFit(Context ctx, String fit) {
        prefs(ctx).edit().putString("fit", normalizeFit(fit)).apply();
    }

    static String normalizeFit(String fit) {
        return Protocol.FIT_COVER.equals(fit) || Protocol.FIT_STRETCH.equals(fit) ? fit : Protocol.FIT_CONTAIN;
    }

    static boolean isFit(String fit) {
        return Protocol.FIT_CONTAIN.equals(fit) || Protocol.FIT_COVER.equals(fit) || Protocol.FIT_STRETCH.equals(fit);
    }

    /** 界面上的"清晰度"：1080（默认）或 720。 */
    static int loadResolution(Context ctx) {
        return prefs(ctx).getInt("res", 1080) == 720 ? 720 : 1080;
    }

    static void saveResolution(Context ctx, int res) {
        prefs(ctx).edit().putInt("res", res == 720 ? 720 : 1080).apply();
    }

    /** 界面开关"自动裁掉黑边"，默认开启。 */
    static boolean loadAutoCrop(Context ctx) {
        return prefs(ctx).getBoolean("autoCrop", true);
    }

    static void saveAutoCrop(Context ctx, boolean on) {
        prefs(ctx).edit().putBoolean("autoCrop", on).apply();
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
