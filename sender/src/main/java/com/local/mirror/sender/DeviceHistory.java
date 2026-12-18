package com.local.mirror.sender;

import android.content.Context;
import android.content.SharedPreferences;

import com.local.mirror.proto.Protocol;
import com.local.mirror.proto.ProtocolFields;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 最近使用的设备（最多 8 个，最近的在前），存在 SharedPreferences 里。 */
final class DeviceHistory {
    private static final String PREFS = "mirror";
    private static final String KEY = "history";
    private static final int MAX = 8;

    static final class Entry {
        /** 显示名（已去「镜投-」前缀，A33）。 */
        final String name;
        final String host;
        final int port;
        /** 电视的持久标识（P6，可选），老数据 / 老电视为 null。 */
        final String tvId;

        Entry(String name, String host, int port) {
            this(name, host, port, null);
        }

        Entry(String name, String host, int port, String tvId) {
            this.name = name;
            this.host = host;
            this.port = port;
            this.tvId = tvId;
        }

        String address() {
            return host + ":" + port;
        }

        Target target() {
            return Target.of(name, host, port);
        }
    }

    /** 老电视的电视名前缀（A33：新电视不再加，手机仍去一次）。 */
    static final String LEGACY_NAME_PREFIX = "镜投-";

    /** A33：去掉「镜投-」前缀和首尾空白；结果为空返回 null（调用方用地址代替）。 */
    static String displayName(String name) {
        if (name == null) return null;
        String n = name.trim();
        if (n.startsWith(LEGACY_NAME_PREFIX)) n = n.substring(LEGACY_NAME_PREFIX.length()).trim();
        n = n.replace('\t', ' ').replace('\n', ' ');
        return n.isEmpty() ? null : n;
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

    /** 读时规范化（A33）：名字去前缀，去掉后为空用 host。第 4 列是可选的 tvId（老数据没有）。 */
    static List<Entry> parse(String raw) {
        List<Entry> out = new ArrayList<>();
        if (raw == null) return out;
        for (String line : raw.split("\n")) {
            String[] p = line.split("\t");
            if (p.length < 3) continue;
            try {
                String host = p[1];
                String name = displayName(p[0]);
                String tvId = p.length >= 4 && ProtocolFields.isValidTvId(p[3]) ? p[3] : null;
                out.add(new Entry(name == null ? host : name, host, Integer.parseInt(p[2]), tvId));
            } catch (NumberFormatException ignored) {
            }
        }
        return out;
    }

    private static String format(List<Entry> list) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < list.size() && i < MAX; i++) {
            Entry e = list.get(i);
            sb.append(e.name).append('\t').append(e.host).append('\t').append(e.port);
            if (e.tvId != null) sb.append('\t').append(e.tvId);
            sb.append('\n');
        }
        return sb.toString();
    }

    static void remember(Context ctx, String name, String host, int port) {
        remember(ctx, name, host, port, null);
    }

    static void remember(Context ctx, String name, String host, int port, String tvId) {
        synchronized (DeviceHistory.class) {
            String raw = prefs(ctx).getString(KEY, "");
            prefs(ctx).edit().putString(KEY, merge(raw, name, host, port, tvId)).apply();
        }
    }

    /** 用电视回的名字更新这一条的名字（不改顺序；A22 / D14 回填）。 */
    static void rename(Context ctx, String host, int port, String name) {
        synchronized (DeviceHistory.class) {
            String raw = prefs(ctx).getString(KEY, "");
            prefs(ctx).edit().putString(KEY, renamed(raw, host, port, name)).apply();
        }
    }

    /** 搜索到一台带 tvId 的电视：按 A19 冲突规则更新历史（见 {@link #applyDiscovery}）。 */
    static void onDiscovered(Context ctx, String host, String tvId, String name) {
        synchronized (DeviceHistory.class) {
            String raw = prefs(ctx).getString(KEY, "");
            String next = applyDiscovery(raw, host, tvId, name);
            if (!next.equals(raw)) prefs(ctx).edit().putString(KEY, next).apply();
        }
    }

    static String merge(String raw, String name, String host, int port) {
        return merge(raw, name, host, port, null);
    }

    /**
     * 把一次投屏目标合并进历史（纯函数，便于单测）：同地址（或同 tvId）去重、放到最前、名字为空时沿用旧名字，
     * 名字去前缀（A33）。
     */
    static String merge(String raw, String name, String host, int port, String tvId) {
        // 没有有效目标（例如授权期间界面被回收、目标丢失）就不改历史
        if (host == null || host.isEmpty() || port <= 0 || port > 65535) return raw;
        if (!ProtocolFields.isValidTvId(tvId)) tvId = null;
        List<Entry> list = parse(raw);
        String keepName = displayName(name);
        String keepTvId = tvId;
        for (int i = list.size() - 1; i >= 0; i--) {
            Entry e = list.get(i);
            boolean sameAddr = e.host.equalsIgnoreCase(host) && e.port == port;
            boolean sameTv = tvId != null && tvId.equals(e.tvId);
            if (sameAddr || sameTv) {
                if (keepName == null && !e.name.equals(e.host)) keepName = e.name;
                if (keepTvId == null && sameAddr) keepTvId = e.tvId;
                list.remove(i);
            }
        }
        if (keepName == null) keepName = host;
        list.add(0, new Entry(keepName, host, port, keepTvId));
        return format(list);
    }

    /** 按地址改名（纯函数）；名字为空或没有这一条时不变。 */
    static String renamed(String raw, String host, int port, String name) {
        String n = displayName(name);
        if (n == null || host == null) return raw;
        List<Entry> list = parse(raw);
        boolean changed = false;
        for (int i = 0; i < list.size(); i++) {
            Entry e = list.get(i);
            if (e.host.equalsIgnoreCase(host) && e.port == port && !e.name.equals(n)) {
                list.set(i, new Entry(n, e.host, e.port, e.tvId));
                changed = true;
            }
        }
        return changed ? format(list) : raw;
    }

    /**
     * A19 tvId 规则（纯函数）：搜索时 host 处的电视回了 tvId。
     * <ul>
     *   <li>历史里同 host 的条目没有 tvId → 补上（并更新名字）；</li>
     *   <li>同 host 条目的 tvId 和应答不同（DHCP 把地址给了另一台电视）→ 以应答为准：别的条目有这个 tvId 就把地址合并到那一条
     *       （删掉旧地址条目），否则把这个地址条目的 tvId 和名字换成应答里的；</li>
     *   <li>没有同 host 条目、但有同 tvId 的条目（电视换了 IP）→ 地址跟着更新。</li>
     * </ul>
     */
    static String applyDiscovery(String raw, String host, String tvId, String name) {
        if (host == null || !ProtocolFields.isValidTvId(tvId)) return raw;
        String n = displayName(name);
        List<Entry> list = parse(raw);
        int byHost = -1;
        int byId = -1;
        for (int i = 0; i < list.size(); i++) {
            Entry e = list.get(i);
            if (byHost < 0 && e.host.equalsIgnoreCase(host)) byHost = i;
            if (byId < 0 && tvId.equals(e.tvId)) byId = i;
        }
        if (byHost >= 0 && byHost == byId) {
            Entry e = list.get(byHost);
            if (n == null || n.equals(e.name)) return raw;
            list.set(byHost, new Entry(n, e.host, e.port, tvId));
        } else if (byId >= 0) {
            // 这台电视（tvId）换到了 host：地址合并到它那一条，旧的同地址条目（另一台电视的旧记录）删掉
            Entry e = list.get(byId);
            list.set(byId, new Entry(n == null ? e.name : n, host, e.port, tvId));
            if (byHost >= 0) list.remove(byHost);
        } else if (byHost >= 0) {
            Entry e = list.get(byHost);
            list.set(byHost, new Entry(n == null ? e.name : n, e.host, e.port, tvId));
        } else {
            return raw;
        }
        return format(list);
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

    /** A22：上次手填的地址（面板预填）。 */
    static String loadManualAddress(Context ctx) {
        return prefs(ctx).getString("manualAddress", "");
    }

    static void saveManualAddress(Context ctx, String text) {
        prefs(ctx).edit().putString("manualAddress", text == null ? "" : text).apply();
    }

    /** A28 b：录音权限是否在 App 里申请过（区分「从没问过」和「已被永久拒绝」）。 */
    static boolean audioPermissionAsked(Context ctx) {
        return prefs(ctx).getBoolean("audioAsked", false);
    }

    static void setAudioPermissionAsked(Context ctx) {
        prefs(ctx).edit().putBoolean("audioAsked", true).apply();
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }
}
