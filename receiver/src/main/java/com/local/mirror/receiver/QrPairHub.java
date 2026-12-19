package com.local.mirror.receiver;

import android.util.Log;

import com.local.mirror.proto.Message;
import com.local.mirror.proto.PairQr;
import com.local.mirror.proto.Protocol;

import java.util.ArrayList;
import java.util.List;

/**
 * 电视上「当前显示的配对二维码」（DESIGN-qr-pairing §4、§6、§7）。进程内一份（{@link #get}），
 * 连接线程（{@link QrPairChannel}）、二维码页（QrPairActivity）、换手机提示（{@link MirrorHub}）都经它。
 *
 * <p>职责：当前码（sid、id、名字、矩阵、到点）、判定（{@link QrPairPolicy}）、到点计时、「真的显示出来了才回 shown」、
 * 撤码时同一时刻通知页面（{@link View}）和手机（{@code PAIR_QR_STATE hidden}）。
 *
 * <p>线程：状态都在 {@code this} 锁里改；发消息、关连接、拉起页面都在锁外做（{@link #run}）。页面回调经
 * {@link Env#postUi} 回主线程。时间、计时、拉起页面都经 {@link Env}，JVM 单测里换成假的。
 *
 * <p>安全：这里不保存 {@code qr} 字符串，只存编码好的矩阵；撤码时丢掉矩阵引用；日志不打 qr。
 */
final class QrPairHub {
    private static final String TAG = "QrPairHub";

    /** 拉起二维码页后最多等它 onResume 多久，超时回 {@code refused error}（§7.3）。 */
    static final long SHOWN_WAIT_MS = 2000;
    /** 二维码连接的读超时 = 显示期 + 拉起时限 + 这么多（§7.2）；不要求心跳。 */
    static final long READ_SLACK_MS = 5000;

    /** 一条二维码连接（{@link QrPairChannel}）在电视这边能做的事。 */
    interface Peer {
        /** 尽力发一条消息；写不出去就关连接，不抛异常。 */
        void send(Message m);

        /** 关连接（之后连接线程会调 {@link #onPeerClosed}）。 */
        void close();
    }

    interface Cancellable {
        void cancel();
    }

    /** 外部依赖：时钟、换手机提示、是否在投屏、拉起页面、计时、回主线程。 */
    interface Env {
        /** 单调毫秒时钟。 */
        long nowMs();

        boolean takeoverPromptVisible();

        /** 当前有投屏会话（T53 而不是 T52）。 */
        boolean casting();

        /** 拉起二维码页（任意线程调用）；拉不起来返回 false。 */
        boolean launchUi();

        Cancellable schedule(Runnable r, long delayMs);

        void postUi(Runnable r);
    }

    /**
     * 等待页（MainActivity）关心「二维码页在不在」（合并 scan-tv 0269c19 的接缝）：PAIR_QR show 一到就叫醒暗场；
     * 码显示期间（含配好 / 过期 / 失败的后续页）不变暗、不清常亮。只在「没有页面 ↔ 有页面」变化时回调，主线程。
     */
    interface PageWatcher {
        void onQrPage(boolean up);
    }

    /** 二维码页（主线程）。 */
    interface UiListener {
        void onQrView(View v);
    }

    /** 页面该显示什么（不可变快照）。 */
    static final class View {
        enum Phase {
            /** 没有东西：页面关掉。 */
            NONE,
            /** T52 / T53：显示二维码。 */
            QR,
            /** T54：已配好（码已撤）。 */
            PAIRED,
            /** T55 ttl：二维码过期了。 */
            EXPIRED,
            /** T55 failed：这次没配上。 */
            FAILED
        }

        static final View NONE = new View(Phase.NONE, null, "", null, 0, false);

        final Phase phase;
        final String sid;
        /** 已按 {@link TakeoverPolicy#sanitizeName} 截过，可能为空（用 _noname 文案）。 */
        final String name;
        /** 只有 QR 阶段有。 */
        final QrMatrix matrix;
        /** QR 阶段的到点时刻（{@link Env#nowMs} 时钟），页面每秒算剩余。 */
        final long deadlineMs;
        /** 投屏中（T53 卡片 / T54 字幕条位）。 */
        final boolean casting;

        View(Phase phase, String sid, String name, QrMatrix matrix, long deadlineMs, boolean casting) {
            this.phase = phase;
            this.sid = sid;
            this.name = name == null ? "" : name;
            this.matrix = matrix;
            this.deadlineMs = deadlineMs;
            this.casting = casting;
        }

        boolean isAfterState() {
            return phase == Phase.PAIRED || phase == Phase.EXPIRED || phase == Phase.FAILED;
        }

        @Override
        public String toString() {
            return "View{" + phase + (sid != null ? " " + sid : "") + (casting ? " 投屏中" : "") + "}";
        }
    }

    /** 当前码。 */
    private static final class Entry {
        final Peer owner;
        final String sid;
        final String id;
        final String name;
        final long ttlMs;
        QrMatrix matrix;
        boolean shown;
        Cancellable ttlTimer;
        Cancellable shownTimer;

        Entry(Peer owner, PairQr.Show s, QrMatrix matrix, long ttlMs) {
            this.owner = owner;
            this.sid = s.sid;
            this.id = s.id;
            this.name = TakeoverPolicy.sanitizeName(s.name, "");
            this.matrix = matrix;
            this.ttlMs = ttlMs;
        }
    }

    private static volatile QrPairHub instance;

    /** 进程内的那一份；MirrorService 创建时 {@link #install}。没装时返回 null。 */
    static QrPairHub get() {
        return instance;
    }

    static void install(QrPairHub hub) {
        instance = hub;
    }

    private static final Object WATCH_LOCK = new Object();
    private static PageWatcher watcher;

    /** 等待页 onCreate 时登记（hub 可能还没装：服务比页面晚起来，所以挂在类上）。 */
    static void setPageWatcher(PageWatcher w) {
        synchronized (WATCH_LOCK) {
            watcher = w;
        }
    }

    /** 等待页 onDestroy 时撤掉；已经换成新页面实例的不动。 */
    static void clearPageWatcher(PageWatcher w) {
        synchronized (WATCH_LOCK) {
            if (watcher == w) watcher = null;
        }
    }

    private static PageWatcher pageWatcher() {
        synchronized (WATCH_LOCK) {
            return watcher;
        }
    }

    /** 装着的 hub 现在有没有二维码页（等待页新建时对齐一次）。 */
    static boolean pageUp() {
        QrPairHub h = instance;
        return h != null && h.view().phase != View.Phase.NONE;
    }

    private final Env env;
    private final QrPairPolicy policy = new QrPairPolicy();
    private Entry entry;
    private View view = View.NONE;
    private UiListener ui;
    /** 最近一次 onResume 的页面实例；它 onStop 才算「被切走」（旧实例晚到的 onStop 不算）。 */
    private Object uiToken;
    private boolean uiResumed;
    private Cancellable afterTimer;

    QrPairHub(Env env) {
        this.env = env;
    }

    // ---------------- 连接线程 ----------------

    /** 新的二维码连接：同时已有 {@link QrPairPolicy#MAX_CHANNELS} 条时返回 false，调用方直接关（§7.4）。 */
    synchronized boolean openChannel() {
        return policy.openChannel();
    }

    /** 连接线程收到合法的 {@code show}（字段已校验、矩阵已编码）。 */
    void onShow(Peer peer, PairQr.Show s, QrMatrix matrix) {
        List<Runnable> out = new ArrayList<Runnable>();
        Entry e = null;
        boolean launch = false;
        synchronized (this) {
            QrPairPolicy.Decision d = policy.onShow(s, env.nowMs(), env.takeoverPromptVisible());
            Log.i(TAG, "show " + s + " → " + d);
            if (!d.accepted()) {
                out.add(refuse(peer, s.sid, d.why));
            } else {
                Entry old = entry;
                if (old != null) {
                    cancelTimers(old);
                    // REPLACE：同一台手机的新码；SHOW 而 old 还在：旧码已过显示期、计时还没走到
                    String why = d.kind == QrPairPolicy.Kind.REPLACE ? Protocol.PAIR_QR_WHY_REPLACED : Protocol.PAIR_QR_WHY_TTL;
                    out.add(hidden(old.owner, old.sid, why, old.owner != peer));
                    old.matrix = null;
                }
                e = new Entry(peer, s, matrix, d.ttlMs);
                entry = e;
                cancelAfterTimer();
                final Entry fe = e;
                // 显示出来之前先按「收到 + 拉起时限 + 显示期」计；显示出来时从那一刻重新起算
                e.ttlTimer = env.schedule(new Runnable() {
                    @Override
                    public void run() {
                        onTtl(fe);
                    }
                }, d.ttlMs + SHOWN_WAIT_MS);
                setView(new View(View.Phase.QR, e.sid, e.name, matrix, env.nowMs() + d.ttlMs + SHOWN_WAIT_MS,
                        env.casting()));
                if (uiResumed) {
                    // 页面已经在前台（同一台手机「再显示一次」）：同一个页面直接换码
                    markShownLocked(e, out);
                } else {
                    e.shownTimer = env.schedule(new Runnable() {
                        @Override
                        public void run() {
                            onShownTimeout(fe);
                        }
                    }, SHOWN_WAIT_MS);
                    launch = true;
                }
            }
        }
        run(out);
        if (launch && !env.launchUi()) {
            Log.w(TAG, "二维码页拉不起来");
            onShownTimeout(e);
        }
    }

    /** 连接线程收到合法的 {@code hide}（新连接首条也可以是它，§7.2）。按 sid + id 匹配，对不上回 {@code hidden gone}。 */
    void onHide(Peer peer, PairQr.Hide h) {
        List<Runnable> out = new ArrayList<Runnable>();
        synchronized (this) {
            Entry e = entry;
            if (e != null && policy.matches(h.sid, h.id)) {
                Log.i(TAG, "手机撤码 " + h);
                View.Phase after = Protocol.PAIR_QR_WHY_PAIRED.equals(h.why) ? View.Phase.PAIRED
                        : Protocol.PAIR_QR_WHY_FAILED.equals(h.why) ? View.Phase.FAILED : View.Phase.NONE;
                hideLocked(after);
                out.add(hidden(peer, h.sid, Protocol.PAIR_QR_WHY_PHONE, true));
                if (e.owner != peer) out.add(hidden(e.owner, e.sid, Protocol.PAIR_QR_WHY_PHONE, true));
            } else {
                Log.i(TAG, "hide 对不上当前的码 " + h);
                out.add(hidden(peer, h.sid, Protocol.PAIR_QR_WHY_GONE, true));
            }
        }
        run(out);
    }

    /** 连接断了（EOF、读出错、读超时、被关）：它的码立即撤掉，不显示 T55（§7.4）。每条连接只调一次。 */
    void onPeerClosed(Peer peer) {
        synchronized (this) {
            policy.closeChannel();
            if (entry != null && entry.owner == peer) {
                Log.i(TAG, "二维码连接断开，撤码 " + entry.sid);
                hideLocked(View.Phase.NONE);
            }
        }
    }

    /** 换手机提示出现（投屏中）：二维码页自己关掉，让用户能用遥控器处理请求（§4.2 T53，{@code hidden busy}）。 */
    void onTakeoverPrompt() {
        List<Runnable> out = new ArrayList<Runnable>();
        synchronized (this) {
            Entry e = entry;
            if (e != null) {
                Log.i(TAG, "换手机提示出现，撤码 " + e.sid);
                hideLocked(View.Phase.NONE);
                out.add(hidden(e.owner, e.sid, Protocol.PAIR_QR_WHY_BUSY, true));
            } else if (view.isAfterState()) {
                setView(View.NONE);
            }
        }
        run(out);
    }

    private void onTtl(Entry e) {
        List<Runnable> out = new ArrayList<Runnable>();
        synchronized (this) {
            if (entry != e) return;
            Log.i(TAG, "显示期到点，撤码 " + e.sid);
            hideLocked(View.Phase.EXPIRED);
            out.add(hidden(e.owner, e.sid, Protocol.PAIR_QR_WHY_TTL, true));
        }
        run(out);
    }

    private void onShownTimeout(Entry e) {
        List<Runnable> out = new ArrayList<Runnable>();
        synchronized (this) {
            if (e == null || entry != e || e.shown) return;
            Log.w(TAG, "二维码页 " + SHOWN_WAIT_MS + "ms 内没显示出来 " + e.sid);
            hideLocked(View.Phase.NONE);
            out.add(refuse(e.owner, e.sid, Protocol.PAIR_QR_WHY_ERROR));
        }
        run(out);
    }

    // ---------------- 二维码页（主线程） ----------------

    synchronized void setUiListener(UiListener l) {
        ui = l;
    }

    /** 页面销毁时调用；已经换成新页面实例的监听不动。 */
    synchronized void clearUiListener(UiListener l) {
        if (ui == l) ui = null;
    }

    /** 当前该显示什么。 */
    synchronized View view() {
        return view;
    }

    /** 页面 onResume：显示出来了才回 {@code shown}（§7.3）。返回当前该显示的内容（NONE 时页面关掉）。 */
    View uiResumed(Object token) {
        List<Runnable> out = new ArrayList<Runnable>();
        View v;
        synchronized (this) {
            uiToken = token;
            uiResumed = true;
            if (entry != null && !entry.shown && view.phase == View.Phase.QR) markShownLocked(entry, out);
            v = view;
        }
        run(out);
        return v;
    }

    synchronized void uiPaused(Object token) {
        if (token == uiToken) uiResumed = false;
    }

    /** 页面 onStop（主页键、别的 App、播放页盖上来、屏保等）：撤码、关页、{@code hidden left}（§6）。 */
    void uiStopped(Object token) {
        List<Runnable> out = new ArrayList<Runnable>();
        synchronized (this) {
            if (token != uiToken) return;
            uiResumed = false;
            uiToken = null;
            Entry e = entry;
            if (e != null) {
                Log.i(TAG, "二维码页被切走，撤码 " + e.sid);
                hideLocked(View.Phase.NONE);
                out.add(hidden(e.owner, e.sid, Protocol.PAIR_QR_WHY_LEFT, true));
            } else if (view.isAfterState()) {
                setView(View.NONE);
            }
        }
        run(out);
    }

    /** 遥控器返回键：显示二维码时 = 关掉二维码（{@code hidden user}）；T54 / T55 时立即关页。 */
    void uiBack(Object token) {
        List<Runnable> out = new ArrayList<Runnable>();
        synchronized (this) {
            Entry e = entry;
            if (e != null && view.phase == View.Phase.QR) {
                Log.i(TAG, "遥控器关掉二维码 " + e.sid);
                hideLocked(View.Phase.NONE);
                out.add(hidden(e.owner, e.sid, Protocol.PAIR_QR_WHY_USER, true));
            } else if (view.isAfterState()) {
                setView(View.NONE);
            }
        }
        run(out);
    }

    /** 其余按键：显示二维码时吞掉不做事；T54 / T55 时立即关页（§4.2）。 */
    synchronized void uiOtherKey(Object token) {
        if (view.isAfterState()) setView(View.NONE);
    }

    // ---------------- 内部 ----------------

    /** 在锁内：撤掉当前码，页面换成 after（NONE = 直接关页；PAIRED 2 秒、EXPIRED / FAILED 3 秒后关页）。 */
    private void hideLocked(View.Phase after) {
        Entry e = entry;
        if (e == null) return;
        entry = null;
        policy.clear(e.sid);
        cancelTimers(e);
        e.matrix = null;
        boolean casting = view.casting;
        cancelAfterTimer();
        if (after == View.Phase.NONE) {
            setView(View.NONE);
            return;
        }
        final View v = new View(after, e.sid, e.name, null, 0, casting);
        setView(v);
        afterTimer = env.schedule(new Runnable() {
            @Override
            public void run() {
                synchronized (QrPairHub.this) {
                    if (view == v) setView(View.NONE);
                }
            }
        }, after == View.Phase.PAIRED ? TvTokens.Motion.QR_DONE_MS : TvTokens.Motion.QR_GONE_MS);
    }

    /** 在锁内：真的显示出来了。显示期从现在起算，回 {@code shown ttlMs}。 */
    private void markShownLocked(Entry e, List<Runnable> out) {
        e.shown = true;
        if (e.shownTimer != null) e.shownTimer.cancel();
        e.shownTimer = null;
        long now = env.nowMs();
        policy.restartTtl(e.sid, e.ttlMs, now);
        if (e.ttlTimer != null) e.ttlTimer.cancel();
        final Entry fe = e;
        e.ttlTimer = env.schedule(new Runnable() {
            @Override
            public void run() {
                onTtl(fe);
            }
        }, e.ttlMs);
        if (view.phase == View.Phase.QR && e.sid.equals(view.sid)) {
            setView(new View(View.Phase.QR, e.sid, e.name, e.matrix, now + e.ttlMs, view.casting));
        }
        Log.i(TAG, "二维码已显示 " + e.sid + " ttl=" + e.ttlMs);
        out.add(send(e.owner, PairQr.state(e.sid, Protocol.PAIR_QR_SHOWN, null, e.ttlMs)));
    }

    /** 在锁内：换页面内容并通知页面。NONE 时页面会关掉，之后它的回调不再算数。 */
    private void setView(final View v) {
        final boolean wasUp = view.phase != View.Phase.NONE;
        final boolean up = v.phase != View.Phase.NONE;
        view = v;
        if (wasUp != up) {
            final PageWatcher w = pageWatcher();
            if (w != null) {
                env.postUi(new Runnable() {
                    @Override
                    public void run() {
                        w.onQrPage(up);
                    }
                });
            }
        }
        if (v.phase == View.Phase.NONE) {
            uiResumed = false;
            uiToken = null;
            cancelAfterTimer();
        }
        final UiListener l = ui;
        if (l == null) return;
        env.postUi(new Runnable() {
            @Override
            public void run() {
                l.onQrView(v);
            }
        });
    }

    private void cancelAfterTimer() {
        if (afterTimer != null) afterTimer.cancel();
        afterTimer = null;
    }

    private static void cancelTimers(Entry e) {
        if (e.ttlTimer != null) e.ttlTimer.cancel();
        if (e.shownTimer != null) e.shownTimer.cancel();
        e.ttlTimer = null;
        e.shownTimer = null;
    }

    private static Runnable send(final Peer p, final Message m) {
        return new Runnable() {
            @Override
            public void run() {
                p.send(m);
            }
        };
    }

    /** 回 {@code hidden why}；close=true 时随后关这条连接（§7.2「电视在 hidden 之后关连接」）。 */
    private static Runnable hidden(final Peer p, String sid, String why, final boolean close) {
        final Message m = PairQr.state(sid, Protocol.PAIR_QR_HIDDEN, why, 0);
        return new Runnable() {
            @Override
            public void run() {
                p.send(m);
                if (close) p.close();
            }
        };
    }

    /** 回 {@code refused why} 并关连接。 */
    static Runnable refuse(final Peer p, String sid, String why) {
        final Message m = PairQr.state(sid, Protocol.PAIR_QR_REFUSED, why, 0);
        return new Runnable() {
            @Override
            public void run() {
                p.send(m);
                p.close();
            }
        };
    }

    private static void run(List<Runnable> out) {
        for (Runnable r : out) r.run();
    }
}
