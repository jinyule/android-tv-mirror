package com.jinyule.mirror.sender;

import android.content.Context;
import android.content.SharedPreferences;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.ProtocolFields;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 最近使用的设备（最多 8 个，最近的在前），存在 SharedPreferences 里。 */
final class DeviceHistory {
    static final String PREFS = "mirror";
    static final String KEY = "history";
    private static final String KEY_MANUAL = "manualAddress";
    private static final String KEY_DELETING = "deleting";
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
            String next = merge(prefs(ctx).getString(KEY, ""), name, host, port, tvId);
            prefs(ctx).edit().putString(KEY, next).apply();
            TvNames.load(ctx);
            TvNames.learn(ctx, host, port, tvId);
            TvNames.learn(ctx, parse(next));
        }
    }

    /**
     * 投屏会话在后台记的：连接开始以后（{@code since}，见 {@link TvDelete#seq}）用户把这台删了，就不写回来。
     */
    static void rememberUnlessDeleted(Context ctx, String name, String host, int port, String tvId, int since) {
        synchronized (DeviceHistory.class) {
            if (TvDelete.deletedSince(since, host, port, tvId)) return;
            List<Entry> before = load(ctx);
            remember(ctx, name, host, port, tvId);
            // 另一台排到了最前：刚才删的再插回原位，次序就错了，不能再撤销（开始连在前、删在中间、连上在后）
            if (before.isEmpty() || !TvDelete.same(before.get(0), host, port, tvId)) TvDelete.settle();
        }
    }

    /**
     * {@link TvDelete} 用：一次写好这几样，前两样 null = 不动。
     *
     * @param deleting 正在删哪几台（中途进程没了，下次启动接着删完）；null = 没有在删的
     * @param now      写到存储上才返回
     */
    @android.annotation.SuppressLint("ApplySharedPref")
    static void write(Context ctx, List<Entry> history, String manualAddress, List<Entry> deleting, boolean now) {
        SharedPreferences.Editor e = prefs(ctx).edit();
        if (history != null) e.putString(KEY, format(history));
        if (manualAddress != null) e.putString(KEY_MANUAL, manualAddress);
        if (deleting != null) e.putString(KEY_DELETING, format(deleting));
        else e.remove(KEY_DELETING);
        if (now) e.commit();
        else e.apply();
    }

    static List<Entry> deleting(Context ctx) {
        return parse(prefs(ctx).getString(KEY_DELETING, ""));
    }

    /** 用电视回的名字更新这一条的名字（不改顺序；A22 / D14 回填）。 */
    static void rename(Context ctx, String host, int port, String name) {
        synchronized (DeviceHistory.class) {
            String raw = prefs(ctx).getString(KEY, "");
            prefs(ctx).edit().putString(KEY, renamed(raw, host, port, name)).apply();
        }
    }

    /**
     * 首页单独问到了电视现在的名字（第 69 节）：只换「编号和地址都对得上」的那一条的名字，别的一个字不动；没有这一条
     * （刚删了）就什么都不做。名字没变时不写。
     *
     * @return 真的换了
     */
    static boolean renameHeard(Context ctx, String host, String tvId, String name) {
        synchronized (DeviceHistory.class) {
            String raw = prefs(ctx).getString(KEY, "");
            String next = renamedHeard(raw, host, tvId, name);
            if (next.equals(raw)) return false;
            prefs(ctx).edit().putString(KEY, next).apply();
            return true;
        }
    }

    /** {@link #renameHeard} 的纯函数。 */
    static String renamedHeard(String raw, String host, String tvId, String name) {
        String n = displayName(name);
        if (n == null || host == null || tvId == null) return raw;
        List<Entry> list = parse(raw);
        boolean changed = false;
        for (int i = 0; i < list.size(); i++) {
            Entry e = list.get(i);
            if (!tvId.equals(e.tvId) || !e.host.equalsIgnoreCase(host) || e.name.equals(n)) continue;
            list.set(i, new Entry(n, e.host, e.port, e.tvId));
            changed = true;
        }
        return changed ? format(list) : raw;
    }

    /** 搜索到一台带 tvId 的电视：按 A19 冲突规则更新历史（见 {@link #applyDiscovery}）。 */
    static void onDiscovered(Context ctx, String host, int port, String tvId, String name) {
        synchronized (DeviceHistory.class) {
            String raw = prefs(ctx).getString(KEY, "");
            String next = applyDiscovery(raw, host, port, tvId, name, manualKey(ctx));
            if (!next.equals(raw)) prefs(ctx).edit().putString(KEY, next).apply();
            // 应答的地址要记；历史里这一条可能留着手填的另一个地址，也要认得
            TvNames.load(ctx);
            TvNames.learn(ctx, host, port, tvId);
            TvNames.learn(ctx, parse(next));
        }
    }

    /**
     * 搜到的每一台都交给这里：带 tvId 的按 {@link #onDiscovered} 更新历史；不带的只清掉这个地址以前登记的 tvId
     * （历史里这个地址还记着 tvId 的不动：列表把它们当成同一台，见 {@link TvList#merge}）。
     */
    static void onFound(Context ctx, List<DeviceDiscovery.Found> found) {
        for (DeviceDiscovery.Found f : found) {
            if (f.tvId != null) onDiscovered(ctx, f.host, f.port, f.tvId, f.name);
            else TvNames.forget(f.host, f.port);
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

    static String applyDiscovery(String raw, String host, int port, String tvId, String name) {
        return applyDiscovery(raw, host, port, tvId, name, null);
    }

    /**
     * P6 / A19「端口跟随电视应答」（检视 m1 定论）：电视应答（发现应答或 HELLO_ACK）里带 tvId 时更新历史。
     * <ul>
     *   <li>有 tvId 的条目按 tvId 匹配；没有时按精确 host:port；都没有、而同 host 的历史只有一条且它没有 tvId →
     *       按 host 匹配并补上 tvId（老历史用的是别的端口时不再出两条）。</li>
     *   <li>匹配上后地址和端口改为应答里电视自报的。中转 / 端口转发只是开发场景，不为它保留历史端口。</li>
     *   <li>例外：用户手填的地址（pinnedKey = 上次手填的 host:port）不被改写，只补 tvId 和名字。</li>
     *   <li>同端点出现新 tvId 时以应答为准；按 tvId 匹配到别的条目时，原来占着这个端点的条目删掉。</li>
     * </ul>
     */
    static String applyDiscovery(String raw, String host, int port, String tvId, String name, String pinnedKey) {
        if (host == null || port <= 0 || port > 65535 || !ProtocolFields.isValidTvId(tvId)) return raw;
        String n = displayName(name);
        List<Entry> list = parse(raw);
        int byAddress = -1;
        int byId = -1;
        int sameHost = -1;
        int sameHostCount = 0;
        for (int i = 0; i < list.size(); i++) {
            Entry e = list.get(i);
            boolean hostMatch = e.host.equalsIgnoreCase(host);
            if (hostMatch) {
                sameHostCount++;
                sameHost = i;
            }
            if (byAddress < 0 && hostMatch && e.port == port) byAddress = i;
            if (byId < 0 && tvId.equals(e.tvId)) byId = i;
        }
        int legacy = sameHostCount == 1 && list.get(sameHost).tvId == null ? sameHost : -1;
        int match = byId >= 0 ? byId : byAddress >= 0 ? byAddress : legacy;
        if (match < 0) return raw;
        Entry e = list.get(match);
        boolean pinned = pinnedKey != null && pinnedKey.equals(Target.key(e.host, e.port));
        Entry next = new Entry(n == null ? e.name : n, pinned ? e.host : host, pinned ? e.port : port, tvId);
        boolean dropOther = byId >= 0 && byAddress >= 0 && byId != byAddress;
        if (!dropOther && same(e, next)) return raw;
        list.set(match, next);
        if (dropOther) list.remove(byAddress);
        return format(list);
    }

    private static boolean same(Entry a, Entry b) {
        return a.name.equals(b.name) && a.host.equals(b.host) && a.port == b.port
                && (a.tvId == null ? b.tvId == null : a.tvId.equals(b.tvId));
    }

    /** 检视 m1：上次手填的地址（host:port 键），发现结果不改写它；没有手填过或解析不了时为 null。 */
    static String manualKey(Context ctx) {
        String text = loadManualAddress(ctx);
        if (text == null || text.isEmpty()) return null;
        AddressParser.Result r = AddressParser.parse(text);
        return r.ok() ? Target.key(r.host, r.port) : null;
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
        return prefs(ctx).getString(KEY_MANUAL, "");
    }

    static void saveManualAddress(Context ctx, String text) {
        prefs(ctx).edit().putString(KEY_MANUAL, text == null ? "" : text).apply();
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
