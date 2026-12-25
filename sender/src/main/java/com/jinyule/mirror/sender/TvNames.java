package com.jinyule.mirror.sender;

import android.content.Context;
import android.content.SharedPreferences;

import com.jinyule.mirror.proto.ProtocolFields;
import com.jinyule.mirror.proto.TvLabel;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 电视在这部手机上显示什么名字。界面、通知、结束说明凡是写电视名的地方都用 {@link #show}：
 * <ul>
 *   <li>用户在这部手机上起过名 → 起的名字；电视原来的名字（带短号）用 {@link #original} 放在小字里，好对照电视。</li>
 *   <li>没起名 → {@link TvLabel#full}（「电视名-短号」，和电视上写的一样）；还不知道名字（手填的地址）时就是地址。</li>
 * </ul>
 * 起的名字只存在这部手机，不发给电视，也不改协议里的 name。按 tvId 记，电视换了地址也认得；没有 tvId 的（老电视）按
 * 「地址:端口」记，等电视应答里带了 tvId 就转成按 tvId 记。
 *
 * <p>{@link Target} 里没有 tvId，这里另记一份「地址 → tvId」：来自历史，和每次搜到、连上时的应答（{@link #learn}）。
 * 会话线程也会来取名字，所以整类同步。用之前要 {@link #load} 一次（{@link DeviceHistory} 的读写都会顺带调）。
 */
final class TvNames {
    private TvNames() {
    }

    /** 起的名字最多几个字。 */
    static final int MAX_CHARS = 12;
    private static final String PREFS = "tv_names";
    /** 按地址记的键前面加这个，和 tvId 分开。 */
    private static final String BY_ADDRESS = "addr/";
    private static final Pattern CODE_SUFFIX = Pattern.compile("-[0-9A-Z_.]{" + TvLabel.CODE_CHARS + "}$");

    /** 不含 U+200D：表情靠它拼在一起。 */
    private static final Pattern BLANK = Pattern.compile("[\\s\\p{Z}\\u200b\\u2060\\ufeff]+");

    private static final Map<String, String> names = new HashMap<>();
    private static final Map<String, String> ids = new HashMap<>();
    private static boolean loaded;

    /** 第一次用时读出起过的名字和历史里的 tvId；之后再调什么都不做。 */
    static synchronized void load(Context ctx) {
        if (loaded) return;
        loaded = true;
        for (Map.Entry<String, ?> e : prefs(ctx).getAll().entrySet()) {
            if (e.getValue() instanceof String) names.put(e.getKey(), (String) e.getValue());
        }
        TvDelete.finishInterrupted(ctx);
        learn(ctx, DeviceHistory.load(ctx));
    }

    /** 知道了这个地址上是哪台电视（搜到、连上、扫码、历史）。 */
    static synchronized void learn(Context ctx, String host, int port, String tvId) {
        if (host == null || !ProtocolFields.isValidTvId(tvId)) return;
        String address = Target.key(host, port);
        ids.put(address, tvId);
        String old = names.remove(BY_ADDRESS + address);
        if (old == null) return;
        // 以前只能按地址记的名字，转到 tvId 上（已经按 tvId 起过名的以那个为准）
        SharedPreferences.Editor edit = prefs(ctx).edit().remove(BY_ADDRESS + address);
        if (!names.containsKey(tvId)) {
            names.put(tvId, old);
            edit.putString(tvId, old);
        }
        edit.apply();
    }

    /** 这个地址上的电视应答了、但没报 tvId：以前登记的那台已经不在这里（换了地址），别把它的名字写到这台上。 */
    static synchronized void forget(String host, int port) {
        ids.remove(Target.key(host, port));
    }

    /** 照记录登记。记录可能过时：已经知道这个地址上是另一台的，或者记录里就有两台写着同一个地址的，不登记。 */
    static synchronized void learn(Context ctx, List<DeviceHistory.Entry> history) {
        for (DeviceHistory.Entry e : history) {
            if (e.tvId == null) continue;
            String at = ids.get(Target.key(e.host, e.port));
            boolean other = at != null && !at.equals(e.tvId);
            for (DeviceHistory.Entry o : history) {
                other |= o.tvId != null && !o.tvId.equals(e.tvId) && Target.key(o.host, o.port).equals(Target.key(e.host, e.port));
            }
            if (!other) learn(ctx, e.host, e.port, e.tvId);
        }
    }

    /** 起名；空名字 = 恢复原名。名字先经 {@link #clean}。 */
    static synchronized void rename(Context ctx, Target t, String tvId, String name) {
        load(ctx);
        String key = keyOf(t, tvId);
        String n = clean(name);
        if (n.isEmpty()) {
            names.remove(key);
            prefs(ctx).edit().remove(key).apply();
        } else {
            names.put(key, n);
            prefs(ctx).edit().putString(key, n).apply();
        }
    }

    /** 这个地址（{@link Target#key}）上是哪台电视，不知道为 null。 */
    static synchronized String idAt(String address) {
        return ids.get(address);
    }

    /**
     * 删掉这几台时名字也删，返回删了的（撤销用）。
     *
     * @param keep 还留在历史里的：这个地址现在登记的是它们中的一台时，不动它的名字
     */
    static synchronized Map<String, String> remove(Context ctx, List<DeviceHistory.Entry> tvs,
            List<DeviceHistory.Entry> keep) {
        Map<String, String> removed = new HashMap<>();
        SharedPreferences.Editor edit = prefs(ctx).edit();
        for (DeviceHistory.Entry e : tvs) {
            String address = Target.key(e.host, e.port);
            String id = e.tvId != null ? e.tvId : ids.get(address);
            for (DeviceHistory.Entry k : keep) if (e.tvId == null && id != null && id.equals(k.tvId)) id = null;
            for (String key : new String[] {id, e.tvId == null ? BY_ADDRESS + address : null}) {
                String name = key == null ? null : names.remove(key);
                if (name == null) continue;
                removed.put(key, name);
                edit.remove(key);
            }
            String gone = id;
            if (gone != null) ids.values().removeIf(gone::equals);
        }
        edit.apply();
        return removed;
    }

    /** 撤销：写回 {@link #remove} 删掉的，这期间另起过名的以新的为准。 */
    static synchronized void restore(Context ctx, Map<String, String> removed) {
        SharedPreferences.Editor edit = prefs(ctx).edit();
        for (Map.Entry<String, String> e : removed.entrySet()) {
            if (names.putIfAbsent(e.getKey(), e.getValue()) == null) edit.putString(e.getKey(), e.getValue());
        }
        edit.apply();
    }

    /** 去掉首尾空白，中间的换行和连续空白（全角空格、看不见的零宽字符也算）并成一个空格，最多 {@link #MAX_CHARS} 个字。 */
    static String clean(String name) {
        if (name == null) return "";
        return clip(BLANK.matcher(name).replaceAll(" ").trim()).trim();
    }

    /** 最多留 {@link #MAX_CHARS} 个字。按字数，不按 UTF-16 单位数：一个表情算一个字，也不会截成半个。 */
    static String clip(String s) {
        return s.codePointCount(0, s.length()) <= MAX_CHARS ? s : s.substring(0, s.offsetByCodePoints(0, MAX_CHARS));
    }

    /** 显示名（见类说明）。 */
    static String show(Target t) {
        return show(t, null);
    }

    static String show(TvList.Item it) {
        return show(it.target, it.tvId);
    }

    static synchronized String show(Target t, String tvId) {
        String given = given(t, tvId);
        return given != null ? given : original(t, tvId);
    }

    /** 在这部手机上起的名字；没起过为 null。 */
    static synchronized String given(Target t, String tvId) {
        return names.get(keyOf(t, tvId));
    }

    /** 电视原来的名字，带短号；还不知道名字（只有地址）时就是地址，不拿短号拼地址。 */
    static synchronized String original(Target t, String tvId) {
        return t.nameIsAddress() ? t.name : TvLabel.full(t.name, idOf(t, tvId));
    }

    /** 名字末尾带短号：放不下时要截中间、留住短号，不然两台同名电视截完一模一样。 */
    static boolean endsWithCode(String shown) {
        return shown != null && CODE_SUFFIX.matcher(shown).find();
    }

    private static String idOf(Target t, String tvId) {
        return ProtocolFields.isValidTvId(tvId) ? tvId : t.tvId != null ? t.tvId : ids.get(t.key());
    }

    private static String keyOf(Target t, String tvId) {
        String id = idOf(t, tvId);
        return id != null ? id : BY_ADDRESS + t.key();
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 单测用：回到进程刚启动的样子（不动存下来的）。 */
    static synchronized void clear() {
        names.clear();
        ids.clear();
        loaded = false;
    }
}
