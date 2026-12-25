package com.jinyule.mirror.sender;

import android.content.Context;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

/**
 * 单测里的假发现源（test-hermetic）：不碰真网络，默认谁都搜不到。
 * {@link HermeticTestApp} 在每个测试开始前装一个新的；测试用 {@link #answer} 设定这次能搜到哪些电视。
 * <p>
 * 调用时立刻把结果交回（还在主线程上），MainActivity 照常 post 回主线程，下一次 idle 时生效——时序确定，不和后台线程赛跑。
 * {@link #hold} 时先压着，{@link #release} 才交回（测「正在找」）。
 */
final class FakeLan implements MainActivity.Discoverer {
    private static volatile FakeLan current = new FakeLan();

    private final List<DeviceDiscovery.Found> answers = new ArrayList<>();
    private final List<List<String>> asked = new ArrayList<>();
    private final List<Consumer<List<DeviceDiscovery.Found>>> pending = new ArrayList<>();
    private final List<String> open = new ArrayList<>();
    private final List<String> knocked = new ArrayList<>();
    private final List<List<String>> looks = new ArrayList<>();
    private final List<Consumer<List<DeviceDiscovery.Found>>> pendingLooks = new ArrayList<>();
    private boolean holdLooks;
    private boolean cannotSend;
    private final List<List<String>> sought = new ArrayList<>();
    private boolean hold;

    /** 换一个新的假发现源装进 MainActivity（每个测试开始前）。 */
    static FakeLan install() {
        FakeLan f = new FakeLan();
        current = f;
        MainActivity.discoverer = f;
        MainActivity.asker = f::ask;
        MainActivity.knocks = Runnable::run;
        TvPresence.knocker = (ctx, host, port, timeoutMs) -> f.knock(Target.key(host, port));
        TvPresence.seeker = (ctx, timeoutMs, hosts, enough) -> {
            synchronized (f) {
                f.sought.add(new ArrayList<>(hosts));
                return new ArrayList<>(f.answers);
            }
        };
        // 和真的一样：应答一个一个来，听到要找的那台就停，后面的不要了
        CastShortcutActivity.finder = (app, timeoutMs, hosts, enough, done) -> f.discover(app, timeoutMs, hosts, one -> { }, all -> {
            List<DeviceDiscovery.Found> heard = new ArrayList<>();
            for (DeviceDiscovery.Found one : all) {
                heard.add(one);
                if (enough.test(one)) break;
            }
            done.accept(heard);
        });
        return f;
    }

    /** 这个测试用的那个。 */
    static FakeLan get() {
        return current;
    }

    /** 设定之后每次搜索的应答（替换掉原来的）。 */
    synchronized FakeLan answer(DeviceDiscovery.Found... found) {
        answers.clear();
        answers.addAll(Arrays.asList(found));
        return this;
    }

    /** 不答搜索、端口却连得上的（host:port），替换掉原来的。 */
    synchronized FakeLan open(String... keys) {
        open.clear();
        open.addAll(Arrays.asList(keys));
        return this;
    }

    private synchronized boolean knock(String key) {
        knocked.add(key);
        return open.contains(key);
    }

    /** 自动更新单独问：每一次问了哪些地址。按 {@link #answer} 里地址对得上的答。 */
    private void ask(Context app, int timeoutMs, List<String> hosts, Consumer<List<DeviceDiscovery.Found>> done) {
        List<DeviceDiscovery.Found> result = new ArrayList<>();
        synchronized (this) {
            looks.add(new ArrayList<>(hosts));
            if (holdLooks) {
                pendingLooks.add(done);
                return;
            }
            for (DeviceDiscovery.Found f : answers) if (hosts.contains(f.host)) result.add(f);
            if (cannotSend) result = null;
        }
        done.accept(result);
    }

    synchronized List<List<String>> looks() {
        return new ArrayList<>(looks);
    }

    /** 单独问的包发不出去。 */
    synchronized FakeLan cannotSend(boolean on) {
        cannotSend = on;
        return this;
    }

    synchronized FakeLan holdLooks() {
        holdLooks = true;
        return this;
    }

    /** 把压着的那一次按 {@code found} 交回。 */
    void releaseLook(DeviceDiscovery.Found... found) {
        Consumer<List<DeviceDiscovery.Found>> d;
        synchronized (this) {
            holdLooks = false;
            d = pendingLooks.remove(0);
        }
        d.accept(Arrays.asList(found));
    }

    /** 要连的时候地址归了别的电视，按编号另找过：每一轮问了哪些地址。 */
    synchronized List<List<String>> sought() {
        return new ArrayList<>(sought);
    }

    /** 连过哪些端口，一次一条。 */
    synchronized List<String> knocked() {
        return new ArrayList<>(knocked);
    }

    /** 之后的搜索先压着不交回。 */
    synchronized FakeLan hold() {
        hold = true;
        return this;
    }

    /** 把压着的搜索按当前的应答交回，之后的搜索立刻交回。 */
    void release() {
        List<Consumer<List<DeviceDiscovery.Found>>> out;
        List<DeviceDiscovery.Found> result;
        synchronized (this) {
            hold = false;
            out = new ArrayList<>(pending);
            pending.clear();
            result = new ArrayList<>(answers);
        }
        for (Consumer<List<DeviceDiscovery.Found>> d : out) d.accept(result);
    }

    /** 搜过几轮。 */
    synchronized int searches() {
        return asked.size();
    }

    /** 每一轮的单播目标。 */
    synchronized List<List<String>> asked() {
        return new ArrayList<>(asked);
    }

    @Override
    public void discover(Context app, int timeoutMs, List<String> unicastHosts,
                         Consumer<DeviceDiscovery.Found> heard,
                         Consumer<List<DeviceDiscovery.Found>> done) {
        List<DeviceDiscovery.Found> result;
        synchronized (this) {
            asked.add(new ArrayList<>(unicastHosts));
            if (hold) {
                pending.add(done);
                return;
            }
            result = new ArrayList<>(answers);
        }
        done.accept(result);
    }
}
