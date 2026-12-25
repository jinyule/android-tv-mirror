package com.jinyule.mirror.sender;

import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * 电视在不在，搜索之外的两条根据（BEHAVIOR-SPEC 第 65 节）：刚扫了它的码、刚投上过它；以及搜索没听到时，端口还连得上。
 * 有的路由器挡搜索用的 UDP，只看应答会把开着的电视说成「没找到」。
 */
final class TvPresence {
    /** 连端口最多等这么久。 */
    static final int KNOCK_MS = 800;
    /** 搜索开始这么久还没应答的就去连。搜索在第 0、500 毫秒各发一轮，加上 {@link #KNOCK_MS} 正好是首页一轮的 1.5 秒。 */
    static final int KNOCK_AFTER_MS = 700;

    interface Knocker {
        boolean connects(Context ctx, String host, int port, int timeoutMs);
    }

    interface Binder {
        void bind(Network network, Socket socket) throws IOException;
    }

    /** 测试接缝：单测换成假的，不碰真网络。 */
    static Knocker knocker = TvPresence::connects;

    private TvPresence() {
    }

    /**
     * 连上马上关，一个字节都不发：电视当成一次没说话的连接，不弹提示、不影响正在投的。
     * 只从 Wi-Fi 那张网连：开着代理、VPN 时走默认网络，连哪个地址都马上「成功」，关着的电视也会写成在线。
     * 没有 Wi-Fi、绑不上（有的 VPN 不让绕过）都算没连上，不退回默认网络。
     */
    static boolean connects(Context ctx, String host, int port, int timeoutMs) {
        return connects(ctx, host, port, timeoutMs, Network::bindSocket);
    }

    static boolean connects(Context ctx, String host, int port, int timeoutMs, Binder binder) {
        Network wifi = DeviceDiscovery.findWifi(ctx.getSystemService(ConnectivityManager.class));
        if (wifi == null) return false;
        try (Socket s = new Socket()) {
            binder.bind(wifi, s);
            // 主机名也问 Wi-Fi 那张网：代理的域名解析可能给假地址
            InetAddress at = AddressParser.isIpv4Literal(host) ? InetAddress.getByName(host) : wifi.getByName(host);
            s.connect(new InetSocketAddress(at, port), timeoutMs);
            return true;
        } catch (IOException | RuntimeException e) {
            return false;
        }
    }

    /** 找电视：听到 {@code enough} 的那台就提前结束。会阻塞。 */
    interface Seeker {
        List<DeviceDiscovery.Found> seek(Context ctx, int timeoutMs, List<String> hosts,
                java.util.function.Predicate<DeviceDiscovery.Found> enough);
    }

    /** 测试接缝，同 {@link #knocker}。 */
    static Seeker seeker = DeviceDiscovery::discover;
    /** 没找到过约 2 秒还会再连一次、再搜一轮；搜的时候停不下来，所以不搜久。 */
    private static final int SEEK_MS = 800;

    /**
     * 这个地址记着（或刚答过话的是）记录里的另一台，不能当成 {@code tvId} 这台。最近就是它自己在这里的则不算
     * （{@link DeviceHistory#likelyAt}）。
     */
    static boolean taken(Context ctx, String host, int port, String tvId) {
        String key = Target.key(host, port);
        String here = DeviceHistory.likelyAt(ctx, host, port);
        if (tvId == null || tvId.equals(here)) return false;
        for (DeviceHistory.Entry e : DeviceHistory.load(ctx)) {
            if (e.tvId != null && !e.tvId.equals(tvId) && (e.tvId.equals(here) || Target.key(e.host, e.port).equals(key))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 要连 {@code t} 了（第 70 节）：记着的地址可能归了记录里的另一台时，按编号搜一轮，在新地址上听到它就给新地址；
     * 那个地址上答话的是别的电视，返回 null，不连。谁都没答，可能只是搜索包被挡了：照原来的地址连，握手时再看编号。
     * 别的情况原样返回，不搜。会阻塞，在后台线程调。
     *
     * @param misled 这一场投屏里已经在那个地址上连到过另一台：不再连它，只搜
     */
    static Target locate(Context ctx, Target t, boolean misled) {
        if (!misled && !taken(ctx, t.host, t.port, t.tvId)) return t;
        List<DeviceHistory.Entry> history = DeviceHistory.load(ctx);
        List<String> hosts = new ArrayList<>();
        for (DeviceHistory.Entry e : history) if (!hosts.contains(e.host)) hosts.add(e.host);
        for (String h : TvTrust.vacated(ctx, history)) if (!hosts.contains(h)) hosts.add(h);
        List<DeviceDiscovery.Found> found = seeker.seek(ctx, SEEK_MS, hosts, f -> t.tvId.equals(f.tvId));
        DeviceHistory.onFound(ctx, found);
        for (DeviceDiscovery.Found f : found) {
            if (t.tvId.equals(f.tvId)) return Target.of(t.nameIsAddress() ? f.name : t.name, f.host, f.port).withId(t.tvId);
        }
        for (DeviceDiscovery.Found f : found) misled |= Target.key(f.host, f.port).equals(t.key());
        return misled ? null : t;
    }

    /**
     * 记着的电视里，这一轮没应答、但端口还连得上的。会阻塞（最多 {@link #KNOCK_MS}），在后台线程调。
     * 那个地址上已经有别的电视应答的、或者归了记录里另一台的不连：地址换了主人。自己这会儿正投着、正在连的那台也不连，在不在看那边的结果。
     */
    static List<DeviceDiscovery.Found> stillOpen(Context ctx, List<DeviceHistory.Entry> known,
            List<DeviceDiscovery.Found> answered) {
        List<DeviceHistory.Entry> quiet = new ArrayList<>();
        for (DeviceHistory.Entry e : known) {
            boolean skip = answered(e.host, e.tvId, answered) || castingTo(e) || taken(ctx, e.host, e.port, e.tvId);
            for (DeviceHistory.Entry q : quiet) skip |= TvDelete.same(q, e.host, e.port, e.tvId);
            if (!skip) quiet.add(e);
        }
        boolean[] open = new boolean[quiet.size()];
        List<Thread> threads = new ArrayList<>();
        final Knocker k = knocker;
        for (int i = 0; i < open.length; i++) {
            final int at = i;
            Thread t = new Thread(() -> {
                boolean ok = k.connects(ctx, quiet.get(at).host, quiet.get(at).port, KNOCK_MS);
                synchronized (open) {
                    open[at] = ok;
                }
            }, "镜投-看端口");
            t.setDaemon(true);
            t.start();
            threads.add(t);
        }
        // 主机名解析不受连接超时管，到点就不等了
        long deadline = System.nanoTime() + KNOCK_MS * 1_000_000L;
        try {
            for (Thread t : threads) t.join(Math.max(1, (deadline - System.nanoTime()) / 1_000_000));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        List<DeviceDiscovery.Found> out = new ArrayList<>();
        synchronized (open) {
            for (int i = 0; i < open.length; i++) if (open[i]) out.add(found(quiet.get(i).target(), quiet.get(i).tvId));
        }
        return out;
    }

    private static boolean castingTo(DeviceHistory.Entry e) {
        MirrorSession s = MirrorService.session();
        SessionStatus st = s == null ? null : s.status();
        if (st != null && st.running()) return TvDelete.same(e, st.target.host, st.target.port, s.targetTvId());
        Target soon = MirrorService.starting();
        return soon != null && TvDelete.same(e, soon.host, soon.port, soon.tvId);
    }

    /** 和一轮搜索并行的连端口：过了 {@link #KNOCK_AFTER_MS} 还没应答的各连一次，不拖长搜索。 */
    static final class Round {
        private final List<DeviceDiscovery.Found> heard = new ArrayList<>();
        private final CountDownLatch go = new CountDownLatch(1);
        private final CountDownLatch done = new CountDownLatch(1);
        private boolean cancelled;
        private List<DeviceDiscovery.Found> open = new ArrayList<>();

        /**
         * @param known  记着的、要确认的几台
         * @param opened 有连得上的就马上告诉它（后台线程）；不需要时 null
         */
        Round(Context ctx, List<DeviceHistory.Entry> known, Consumer<List<DeviceDiscovery.Found>> opened) {
            if (known.isEmpty()) {
                done.countDown();
                return;
            }
            Thread t = new Thread(() -> {
                run(ctx, known, opened);
                done.countDown();
            }, "镜投-等着看端口");
            t.setDaemon(true);
            t.start();
        }

        private void run(Context ctx, List<DeviceHistory.Entry> known, Consumer<List<DeviceDiscovery.Found>> opened) {
            try {
                go.await(KNOCK_AFTER_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                return;
            }
            List<DeviceDiscovery.Found> answered;
            synchronized (this) {
                if (cancelled) return;
                answered = new ArrayList<>(heard);
            }
            List<DeviceDiscovery.Found> found = stillOpen(ctx, known, answered);
            synchronized (this) {
                if (cancelled) return;
                open = found;
            }
            if (opened != null && !found.isEmpty()) opened.accept(found);
        }

        /** 又听到一台应答：还没开始连的话就不连它了。 */
        synchronized void heard(DeviceDiscovery.Found f) {
            heard.add(f);
        }

        /** 不用连了（已经听到要找的那台）。 */
        void cancel() {
            synchronized (this) {
                cancelled = true;
            }
            go.countDown();
        }

        /** 搜完了，一共听到 {@code answered}：给出没应答、但端口连得上的。还没连完的等它连完。 */
        List<DeviceDiscovery.Found> finish(List<DeviceDiscovery.Found> answered) {
            synchronized (this) {
                heard.addAll(answered);
            }
            go.countDown();
            try {
                done.await(KNOCK_MS + 200, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            List<DeviceDiscovery.Found> out = new ArrayList<>();
            synchronized (this) {
                // 连的时候又应答了的，以应答为准
                for (DeviceDiscovery.Found o : open) if (!answered(o.host, o.tvId, answered)) out.add(o);
            }
            return out;
        }
    }

    /** 这台应答了，或者它的地址上有别的电视应答。 */
    private static boolean answered(String host, String tvId, List<DeviceDiscovery.Found> answered) {
        for (DeviceDiscovery.Found f : answered) {
            if (tvId != null && tvId.equals(f.tvId) || host.equalsIgnoreCase(f.host)) return true;
        }
        return false;
    }

    static DeviceDiscovery.Found found(Target t, String tvId) {
        return new DeviceDiscovery.Found(t.nameIsAddress() ? null : t.name, t.host, t.port, tvId);
    }

    /** {@code found} 里是 {@code tv} 的那一台换上它现在的名字；tv 只有地址、没有名字时不动。 */
    static List<DeviceDiscovery.Found> renamed(List<DeviceDiscovery.Found> found, Target tv, String tvId) {
        if (tv.nameIsAddress()) return found;
        List<DeviceDiscovery.Found> out = new ArrayList<>(found);
        for (int i = 0; i < out.size(); i++) {
            DeviceDiscovery.Found f = out.get(i);
            boolean same = tvId != null && f.tvId != null ? tvId.equals(f.tvId) : tv.key().equals(Target.key(f.host, f.port));
            if (same) out.set(i, new DeviceDiscovery.Found(tv.name, f.host, f.port, f.tvId, f.pairQr));
        }
        return out;
    }

    /** 看不见的字：空白、控制字符、零宽字符、半个表情。 */
    private static final Pattern INVISIBLE = Pattern.compile("[\\s\\p{Z}\\p{Cc}\\p{Cf}\\p{Cs}]*");

    /** 单独问的时候，编号对得上、又是从记录里那个地址答的，才算是它；没有为 null（第 69 节）。 */
    static DeviceDiscovery.Found answerOf(DeviceHistory.Entry e, List<DeviceDiscovery.Found> answers) {
        if (e.tvId == null) return null;
        for (DeviceDiscovery.Found f : answers) {
            if (e.tvId.equals(f.tvId) && e.host.equalsIgnoreCase(f.host)) return f;
        }
        return null;
    }

    /** 问 {@code e}，算不算答了（第 71 节）。没有编号的，那个地址上答话的不是列表里另一台就算。 */
    static boolean answered(DeviceHistory.Entry e, List<DeviceDiscovery.Found> answers, List<TvList.Item> list) {
        if (e.tvId != null) return answerOf(e, answers) != null;
        for (DeviceDiscovery.Found f : answers) {
            if (e.host.equalsIgnoreCase(f.host)
                    && (f.tvId == null || list.stream().noneMatch(it -> f.tvId.equals(it.tvId)))) return true;
        }
        return false;
    }

    /** 应答里电视自己的名字；没带、或者全是看不见的字为 null。 */
    static String nameIn(DeviceDiscovery.Found f) {
        boolean none = Target.of(f.name, f.host, f.port).nameIsAddress() || INVISIBLE.matcher(f.name).matches();
        return none ? null : f.name;
    }

    /**
     * {@code found} 里是 {@code now} 的那一台换上 {@code now} 的名字，地址、端口、能不能显示二维码都留着；没有就加上。
     *
     * @return 真的变了
     */
    static boolean put(List<DeviceDiscovery.Found> found, DeviceDiscovery.Found now) {
        for (int i = 0; i < found.size(); i++) {
            DeviceDiscovery.Found f = found.get(i);
            boolean same = f.tvId != null ? f.tvId.equals(now.tvId)
                    : Target.key(f.host, f.port).equals(Target.key(now.host, now.port));
            if (!same) continue;
            if (f.name.equals(now.name)) return false;
            found.set(i, new DeviceDiscovery.Found(now.name, f.host, f.port, f.tvId, f.pairQr));
            return true;
        }
        found.add(now);
        return true;
    }

    /** {@code found} 加上另外确认过在的（已经在里面的不重复）。 */
    static List<DeviceDiscovery.Found> with(List<DeviceDiscovery.Found> found, List<ScanAdded.Entry> confirmed) {
        List<DeviceDiscovery.Found> out = new ArrayList<>(found);
        for (ScanAdded.Entry c : confirmed) {
            boolean has = false;
            for (DeviceDiscovery.Found f : out) {
                has |= c.tvId != null && f.tvId != null ? c.tvId.equals(f.tvId)
                        : c.target.key().equals(Target.key(f.host, f.port));
            }
            if (!has) out.add(found(c.target, c.tvId));
        }
        return out;
    }
}
