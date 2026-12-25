package com.jinyule.mirror.sender;

import android.content.Context;

import com.jinyule.mirror.proto.ProtocolFields;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 删掉用过的电视，和几秒内的撤销（BEHAVIOR-SPEC §61）。
 * <ul>
 *   <li>删是当场生效的：历史、起的名字、信任凭证、指着它的手填地址一起删，长按图标的菜单跟着历史走。撤销只是写回去。</li>
 *   <li>这些存在三个文件里。先在历史那个文件里一次写好「历史里没有它了 + 正在删它」，再删另外两个，最后擦掉「正在删」；
 *       中途进程被杀，下次启动照这一笔删完（{@link #finishInterrupted}），不会半删不删。撤销反过来走，中途被杀算没撤销。</li>
 *   <li>删掉的电视多半还开着，马上又会被搜到：先不显示（{@link #visible}），直到用户自己点搜索、扫它的码、手动输入，或重新打开镜投。</li>
 *   <li>删之前就在进行的连接可能晚一步才有结果，不能把它写回来（{@link #deletedSince}）。</li>
 * </ul>
 * 「不显示」和「晚到的不算」只在进程里记：进程没了，那些连接和搜索结果也没了。
 */
final class TvDelete {
    /** 撤销条停多久（系统设了延长操作时间的更久）。 */
    static final int UNDO_MS = 6000;
    /** 镜投退到后台这么久再回来，算重新打开。 */
    static final long REOPEN_MS = 5 * 60_000;

    private static final class Gone {
        /** 带上删的时候已经知道的 tvId。 */
        final DeviceHistory.Entry tv;
        final int seq;
        boolean hidden = true;

        Gone(DeviceHistory.Entry tv, int seq) {
            this.tv = tv;
            this.seq = seq;
        }
    }

    /** 撤销要写回去的东西。 */
    static final class Undo {
        /** 删掉的几条，按原来的次序；{@link #at} 是各自原来排第几。 */
        final List<DeviceHistory.Entry> tvs = new ArrayList<>();
        final List<Integer> at = new ArrayList<>();
        /** 同 {@link #tvs}，带上删的时候已经知道的 tvId。 */
        List<DeviceHistory.Entry> known = Collections.emptyList();
        int seq;
        Map<String, String> names = Collections.emptyMap();
        List<TvTrust.Removed> trust = Collections.emptyList();
        /** 指着其中一台的手填地址；没有为 null。 */
        String manualAddress;
        List<ScanAdded.Entry> scanned = Collections.emptyList();
        /** 首页当时搜到的应答、手动选中的那台（{@link MainActivity} 填、{@link MainActivity} 用）。 */
        List<DeviceDiscovery.Found> found = Collections.emptyList();
        TvList.Item picked;
        Target extra;
        /** 撤销条上的字；到什么时候为止（elapsedRealtime）。 */
        String text;
        long untilMs;
    }

    private static final List<Gone> gone = new ArrayList<>();
    private static int seq;
    private static Undo undo;
    private static long leftAtMs;

    private TvDelete() {
    }

    // ---------------- 认电视 ----------------

    /** 两边都知道 tvId 就只看 tvId，否则看地址。 */
    static boolean same(DeviceHistory.Entry e, String host, int port, String tvId) {
        return e.tvId != null && tvId != null ? e.tvId.equals(tvId)
                : Target.key(e.host, e.port).equals(Target.key(host, port));
    }

    static boolean anySame(List<DeviceHistory.Entry> tvs, Target t, String tvId) {
        for (DeviceHistory.Entry e : tvs) if (same(e, t.host, t.port, tvId)) return true;
        return false;
    }

    static boolean anySame(List<DeviceHistory.Entry> tvs, TvList.Item it) {
        return anySame(tvs, it.target, it.tvId);
    }

    // ---------------- 删 ----------------

    /** 删掉这几台的记录。一台都不在历史里时什么都不做，返回 null。 */
    static Undo delete(Context ctx, List<TvList.Item> items) {
        Undo u = new Undo();
        synchronized (DeviceHistory.class) {
            TvNames.load(ctx);
            List<DeviceHistory.Entry> history = DeviceHistory.load(ctx);
            List<DeviceHistory.Entry> keep = new ArrayList<>();
            List<DeviceHistory.Entry> known = new ArrayList<>();
            for (int i = 0; i < history.size(); i++) {
                DeviceHistory.Entry e = history.get(i);
                TvList.Item match = null;
                for (TvList.Item it : items) if (same(e, it.target.host, it.target.port, it.tvId)) match = it;
                if (match == null) {
                    keep.add(e);
                    continue;
                }
                u.tvs.add(e);
                u.at.add(i);
                known.add(e.tvId != null ? e : new DeviceHistory.Entry(e.name, e.host, e.port, match.tvId));
            }
            if (known.isEmpty()) return null;
            u.known = known;
            // 先记下「删过」再删：别的线程上晚到的写回要么在这之前写完、一起删掉，要么看得到这一笔
            synchronized (TvDelete.class) {
                u.seq = ++seq;
                gone.removeIf(g -> anySame(known, g.tv.target(), g.tv.tvId));
                for (DeviceHistory.Entry e : known) gone.add(new Gone(e, seq));
            }
            String manualKey = DeviceHistory.manualKey(ctx);
            int port = manualKey == null ? 0 : Integer.parseInt(manualKey.substring(manualKey.lastIndexOf(':') + 1));
            String host = manualKey == null ? null : manualKey.substring(0, manualKey.lastIndexOf(':'));
            String manualId = manualKey == null ? null : DeviceHistory.likelyAt(ctx, host, port);
            boolean kept = manualKey != null && DeviceHistory.countAt(keep, host, port) > 0;
            for (DeviceHistory.Entry e : known) {
                if (manualKey != null && (e.tvId != null && manualId != null ? e.tvId.equals(manualId)
                        : !kept && manualKey.equals(Target.key(e.host, e.port)))) {
                    u.manualAddress = DeviceHistory.loadManualAddress(ctx);
                }
            }
            DeviceHistory.write(ctx, keep, u.manualAddress == null ? null : "", known, true);
            u.names = TvNames.remove(ctx, known, keep);
            u.trust = TvTrust.forget(ctx, known);
            DeviceHistory.write(ctx, null, null, null, false);
            u.scanned = ScanAdded.remove(known);
        }
        return u;
    }

    /** 上次删到一半进程没了：把剩下的删完。{@link TvNames#load} 第一次读的时候调。 */
    static void finishInterrupted(Context ctx) {
        List<DeviceHistory.Entry> tvs = DeviceHistory.deleting(ctx);
        if (tvs.isEmpty()) return;
        List<DeviceHistory.Entry> keep = DeviceHistory.load(ctx);
        tvs.removeIf(e -> anySame(keep, e.target(), e.tvId)); // 又加回来了的不动
        TvNames.remove(ctx, tvs, keep);
        TvTrust.forget(ctx, tvs);
        DeviceHistory.write(ctx, null, null, null, false);
    }

    /** 撤销还没过时间、没定下来的那一次；不能撤销了为 null。和会话线程上记历史用同一把锁，次序不会在中间变。 */
    static Undo undoNow(Context ctx, long nowMs) {
        synchronized (DeviceHistory.class) {
            Undo u = undo(nowMs);
            settle();
            if (u != null) restore(ctx, u);
            return u;
        }
    }

    /** 写回去。这几秒里又加回来的（扫码后投了）以新的为准。 */
    static void restore(Context ctx, Undo u) {
        synchronized (DeviceHistory.class) {
            List<DeviceHistory.Entry> now = DeviceHistory.load(ctx);
            List<DeviceHistory.Entry> back = new ArrayList<>(now);
            for (int i = 0; i < u.tvs.size(); i++) {
                DeviceHistory.Entry e = u.tvs.get(i);
                if (!anySame(now, e.target(), e.tvId)) back.add(Math.min(u.at.get(i), back.size()), e);
            }
            DeviceHistory.write(ctx, null, null, u.known, true);
            TvNames.restore(ctx, u.names);
            TvTrust.restore(ctx, u.trust);
            boolean typedNew = !DeviceHistory.loadManualAddress(ctx).isEmpty();
            DeviceHistory.write(ctx, back, u.manualAddress == null || typedNew ? null : u.manualAddress, null, false);
            TvNames.learn(ctx, back);
            ScanAdded.restore(u.scanned);
        }
        synchronized (TvDelete.class) {
            gone.removeIf(g -> g.seq == u.seq);
        }
    }

    // ---------------- 撤销条 ----------------

    static synchronized void offerUndo(Undo u, long untilMs) {
        u.untilMs = untilMs;
        undo = u;
    }

    /** 还能撤销的那一次；没有或过了时间为 null。 */
    static synchronized Undo undo(long nowMs) {
        if (undo != null && nowMs >= undo.untilMs) undo = null;
        return undo;
    }

    /** 定了，不能再撤销：又删了一次、撤销过了，或开始投屏了（历史的次序要变）。 */
    static synchronized void settle() {
        undo = null;
    }

    // ---------------- 先不显示 ----------------

    /** 去掉刚删掉、还不该显示的。 */
    static List<DeviceDiscovery.Found> visible(Context ctx, List<DeviceDiscovery.Found> found) {
        List<DeviceHistory.Entry> hidden = new ArrayList<>();
        synchronized (TvDelete.class) {
            for (Gone g : gone) if (g.hidden) hidden.add(g.tv);
        }
        return hidden.isEmpty() ? found : TvList.without(hidden, DeviceHistory.load(ctx), found);
    }

    /** 用户自己要搜、或重新打开了镜投：都可以再显示。返回原来有没有藏着的。 */
    static synchronized boolean showAgain() {
        boolean any = false;
        for (Gone g : gone) {
            any |= g.hidden;
            g.hidden = false;
        }
        return any;
    }

    /** 扫了它的码、手动输入了它的地址。 */
    static synchronized void showAgain(List<String> hosts, int port, String tvId) {
        String id = ProtocolFields.isValidTvId(tvId) ? tvId : null;
        for (Gone g : gone) for (String h : hosts) if (same(g.tv, h, port, id)) g.hidden = false;
    }

    /** 删掉、又可以显示的：搜的时候单独问一声它们原来的地址。 */
    static synchronized List<String> hosts() {
        List<String> out = new ArrayList<>();
        for (Gone g : gone) if (!g.hidden && !out.contains(g.tv.host)) out.add(g.tv.host);
        return out;
    }

    static synchronized void left(long nowMs) {
        leftAtMs = nowMs;
    }

    /** 回到前台；离开得够久就算重新打开，返回 {@link #showAgain()} 的结果。 */
    static synchronized boolean returned(long nowMs) {
        boolean reopened = leftAtMs > 0 && nowMs - leftAtMs >= REOPEN_MS;
        leftAtMs = 0;
        return reopened && showAgain();
    }

    // ---------------- 晚到的不算 ----------------

    /** 现在删到第几次了；连接开始时记下，有结果时交给 {@link #deletedSince}。 */
    static synchronized int seq() {
        return seq;
    }

    /** 这台电视在 {@code since} 之后被删过。 */
    static synchronized boolean deletedSince(int since, String host, int port, String tvId) {
        for (Gone g : gone) if (g.seq > since && same(g.tv, host, port, tvId)) return true;
        return false;
    }

    /** 单测用：回到进程刚启动的样子。 */
    static synchronized void clear() {
        gone.clear();
        undo = null;
        leftAtMs = 0;
    }
}
