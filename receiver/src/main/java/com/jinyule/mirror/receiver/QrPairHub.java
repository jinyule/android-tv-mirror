package com.jinyule.mirror.receiver;

import android.util.Log;

import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.PairQr;
import com.jinyule.mirror.proto.Protocol;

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

        /** 当前有投屏会话。 */
        boolean casting();

        /**
         * 当前投屏会话那台手机的 id（HELLO 的 {@code id}，和 {@code PAIR_QR show} 的 {@code id} 是同一个值）；
         * 没有投屏会话返回 null，手机没带 id 返回空串（第 33 轮）。
         */
        String castingPhoneId();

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
        /**
         * 只发给页面、不存进 hub 的「关页」：页面先拉起等待页再关自己（第 34 轮）。作为任务根的播放页在二维码页下面结束过，
         * 二维码页一关任务就空了、会回到系统桌面；没有码时投屏结束都是落到等待页，这里保持一样。
         */
        static final View NONE_THEN_WAITING = new View(Phase.NONE, null, "", null, 0, false);

        final Phase phase;
        final String sid;
        /** 已按 {@link TakeoverPolicy#sanitizeName} 截过，可能为空（用 _noname 文案）。 */
        final String name;
        /** 只有 QR 阶段有。 */
        final QrMatrix matrix;
        /** QR 阶段的到点时刻（{@link Env#nowMs} 时钟），页面每秒算剩余。 */
        final long deadlineMs;
        /**
         * 用投屏版版面（T53 右侧卡片、投屏版 T54 / T55，透明底）。第 33 轮起不等于「在投屏」：同一台手机投屏中配对
         * 用的是不在投屏版（T52 整页大码），这里是 false。
         */
        final boolean casting;

        View(Phase phase, String sid, String name, QrMatrix matrix, long deadlineMs, boolean casting) {
            this.phase = phase;
            this.sid = sid;
            this.name = name == null ? "" : name;
            this.matrix = matrix;
            this.deadlineMs = deadlineMs;
            this.casting = casting;
        }

        /** 关页时要先拉起等待页（{@link #NONE_THEN_WAITING}）。 */
        boolean thenWaiting() {
            return this == NONE_THEN_WAITING;
        }

        boolean isAfterState() {
            return phase == Phase.PAIRED || phase == Phase.EXPIRED || phase == Phase.FAILED;
        }

        /** 同样的内容，换成投屏版 / 不在投屏版（第 32 轮：投屏中叠码时会话中途结束）。 */
        View withCasting(boolean c) {
            return new View(phase, sid, name, matrix, deadlineMs, c);
        }

        @Override
        public String toString() {
            return "View{" + phase + (sid != null ? " " + sid : "") + (casting ? " 投屏版" : "")
                    + (thenWaiting() ? " 再拉起等待页" : "") + "}";
        }
    }

    /**
     * 投屏版二维码页（T53 / 投屏版 T54、T55）下面的投屏会话结束后，连续不在投屏这么久才换成不在投屏版（第 32 轮）。
     * 换手机接管时旧会话关掉、新会话还没建起来有个空档，不能让页面在两版之间闪一下。
     */
    static final long CAST_END_SWITCH_MS = 2000;

    /** 记住最近这么多个已经结束的码（sid → 结束原因），给断线重连的手机一个准话（第 29 轮）。 */
    static final int ENDED_MEMORY = 8;

    /** 当前码。 */
    private static final class Entry {
        /** 管这个码的连接；连接异常断开后为 null（码留着等同一会话的手机重连，第 29 轮 N1）。 */
        Peer owner;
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
    /** 投屏版页面上第一次看到「不在投屏」的时刻（{@link Env#nowMs}）；-1 = 没在数（第 32 轮）。 */
    private long notCastingSinceMs = -1;
    /**
     * 有作为任务根的播放页在二维码页下面结束过（第 34 轮，{@link #onPlayerGone}）：二维码页下面没有等待页，页面在前台
     * （onResume 了、没 onPause）关掉时要先拉起等待页。每次关页清掉。不靠二维码页自己的 isTaskRoot()：4.4 上它不跳过正在结束的页面，
     * 只关掉的播放页这时可能还没销毁。
     */
    private boolean waitingGoneBelow;
    /** 最近结束的码：sid → {id, why}，最多 {@link #ENDED_MEMORY} 个，最老的先丢。 */
    private final java.util.LinkedHashMap<String, String[]> ended = new java.util.LinkedHashMap<String, String[]>();

    QrPairHub(Env env) {
        this.env = env;
    }

    // ---------------- 连接线程 ----------------

    /** 新的二维码连接：同时已有 {@link QrPairPolicy#MAX_CHANNELS} 条时返回 false，调用方直接关（§7.4）。 */
    synchronized boolean openChannel() {
        return policy.openChannel();
    }

    /**
     * 连接线程收到合法的 {@code show}（字段已校验、矩阵已编码）。sid 每次 show 新生成（DESIGN 第 5 节），所以带着
     * <b>当前码的 sid</b>（且 id 对上）来的 show 是断线重连的手机要接着管（第 29 轮 N1，{@link #reattachLocked}）；
     * 带着最近结束过的 sid 来的回 {@code hidden <当时的原因>} 并关；其余按 {@link QrPairPolicy} 判定。
     */
    void onShow(Peer peer, PairQr.Show s, QrMatrix matrix) {
        List<Runnable> out = new ArrayList<Runnable>();
        Entry e = null;
        boolean launch = false;
        synchronized (this) {
            Entry cur = entry;
            String endedWhy = endedWhyLocked(s.sid, s.id);
            if (cur != null && cur.sid.equals(s.sid) && cur.id.equals(s.id)) {
                reattachLocked(cur, peer, out);
            } else if (endedWhy != null) {
                // 这个会话的码已经结束了（断线期间按了返回、切走、到点……）：照实告诉重连上来的手机，不再显示
                String why = endedWhy;
                Log.i(TAG, "重连的手机要接着管 " + s.sid + "，这个码已经结束（" + why + "）");
                out.add(hidden(peer, s.sid, why, true));
            } else {
                e = acceptShowLocked(peer, s, matrix, out);
                launch = e != null && !e.shown;
            }
        }
        run(out);
        if (launch && !env.launchUi()) {
            Log.w(TAG, "二维码页拉不起来");
            onShownTimeout(e);
        }
    }

    /**
     * 同一个会话（sid、id 都对上）的手机重连上来（第 29 轮 N1：镜投被系统冻住时，手机把它的连接重置了）：
     * 换成新连接管这个码，显示期、限频名额都不动；已经显示出来的当场回 {@code shown}（剩下的显示期），
     * 还没显示出来的等页面 onResume 时回给新连接。旧连接还开着（电视还没发现它断了）就悄悄关掉，不回 hidden。
     */
    private void reattachLocked(Entry cur, Peer peer, List<Runnable> out) {
        Peer old = cur.owner;
        cur.owner = peer;
        Log.i(TAG, "同一会话的手机重连上来，接着管 " + cur.sid + (old != null && old != peer ? "（关掉旧连接）" : ""));
        if (old != null && old != peer) out.add(closer(old));
        if (cur.shown) {
            long left = Math.max(0, policy.deadlineMs() - env.nowMs());
            out.add(send(peer, PairQr.state(cur.sid, Protocol.PAIR_QR_SHOWN, null, left)));
        }
    }

    /**
     * 新码用不用投屏版版面（第 33 轮）：没有投屏 → 不在投屏版（T52）；要配对的就是正在投屏的这台手机 → 也用 T52 整页大码
     * （扫码那几分钟手机屏上是系统扫码器的取景画面，投到电视上没什么可看的；二维码页窗口仍是半透明的，播放页只 onPause，
     * 投屏照常跑，撤码后画面回来）；别的手机在投、或判断不了是不是同一台 → 投屏版（T53 右侧卡片，放大过）。
     */
    private boolean castLayoutFor(String phoneId) {
        if (!env.casting()) return false;
        String castId = env.castingPhoneId();
        boolean same = castId != null && !castId.isEmpty() && phoneId != null && castId.equals(phoneId);
        if (same) Log.i(TAG, "要配对的就是正在投屏的这台手机：用整页大码");
        return !same;
    }

    /** 在锁内：按判定接受新码（返回新条目），或回 refused（返回 null）。原来 onShow 的主体。 */
    private Entry acceptShowLocked(Peer peer, PairQr.Show s, QrMatrix matrix, List<Runnable> out) {
        Entry e = null;
        {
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
                    if (old.owner != null) out.add(hidden(old.owner, old.sid, why, old.owner != peer));
                    rememberEndedLocked(old, why);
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
                        castLayoutFor(s.id)));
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
                }
            }
        }
        return e;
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
                hideLocked(after, Protocol.PAIR_QR_WHY_PHONE);
                out.add(hidden(peer, h.sid, Protocol.PAIR_QR_WHY_PHONE, true));
                if (e.owner != null && e.owner != peer) out.add(hidden(e.owner, e.sid, Protocol.PAIR_QR_WHY_PHONE, true));
            } else {
                Log.i(TAG, "hide 对不上当前的码 " + h);
                out.add(hidden(peer, h.sid, Protocol.PAIR_QR_WHY_GONE, true));
            }
        }
        run(out);
    }

    /**
     * 连接断了（EOF、读出错、读超时、被关）。每条连接只调一次。第 29 轮（N1）起<b>不撤码</b>：OriginOS 冻结镜投时
     * 手机系统会把它到电视的连接重置（电视收到 ECONNRESET），用户还没来得及扫码就撤掉不对。码留到原定的显示期到点
     * （或遥控器返回、切走），同一个会话（sid）的手机重连上来就接着管（{@link #onShow}）；手机真的走了的话码挂满
     * 显示期。手机主动撤码一律发 {@code hide}，不靠断连接。
     */
    void onPeerClosed(Peer peer) {
        synchronized (this) {
            policy.closeChannel();
            if (entry != null && entry.owner == peer) {
                Log.i(TAG, "二维码连接断开，码留到到点，等同一会话的手机重连 " + entry.sid);
                entry.owner = null;
            }
        }
    }

    /** 手机在这条连接上发了 {@code BYE}（明说要走，不是异常断开）：它管的码撤掉，不显示 T55。 */
    void onBye(Peer peer) {
        synchronized (this) {
            if (entry != null && entry.owner == peer) {
                Log.i(TAG, "手机发了 BYE，撤码 " + entry.sid);
                hideLocked(View.Phase.NONE, Protocol.PAIR_QR_WHY_PHONE);
            }
        }
    }

    /** 有没有正在显示（或正要显示）的配对码。 */
    synchronized boolean showingCode() {
        return entry != null;
    }

    /** 换手机提示出现（投屏中）：二维码页自己关掉，让用户能用遥控器处理请求（§4.2 T53，{@code hidden busy}）。 */
    void onTakeoverPrompt() {
        List<Runnable> out = new ArrayList<Runnable>();
        synchronized (this) {
            Entry e = entry;
            if (e != null) {
                Log.i(TAG, "换手机提示出现，撤码 " + e.sid);
                hideLocked(View.Phase.NONE, Protocol.PAIR_QR_WHY_BUSY);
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
            hideLocked(View.Phase.EXPIRED, Protocol.PAIR_QR_WHY_TTL);
            out.add(hidden(e.owner, e.sid, Protocol.PAIR_QR_WHY_TTL, true));
        }
        run(out);
    }

    private void onShownTimeout(Entry e) {
        List<Runnable> out = new ArrayList<Runnable>();
        synchronized (this) {
            if (e == null || entry != e || e.shown) return;
            Log.w(TAG, "二维码页 " + SHOWN_WAIT_MS + "ms 内没显示出来 " + e.sid);
            hideLocked(View.Phase.NONE, Protocol.PAIR_QR_WHY_ERROR);
            if (e.owner != null) out.add(refuse(e.owner, e.sid, Protocol.PAIR_QR_WHY_ERROR));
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
                hideLocked(View.Phase.NONE, Protocol.PAIR_QR_WHY_LEFT);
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
                hideLocked(View.Phase.NONE, Protocol.PAIR_QR_WHY_USER);
                out.add(hidden(e.owner, e.sid, Protocol.PAIR_QR_WHY_USER, true));
            } else if (view.isAfterState()) {
                setView(View.NONE);
            }
        }
        run(out);
    }

    /**
     * 页面每秒刷新时调（主线程，第 32 轮）：投屏版的页面发现已经不在投屏、且连续不在投屏 ≥ {@link #CAST_END_SWITCH_MS}，
     * 就换成不在投屏版（T53 → T52，投屏版 T54 / T55 → 不在投屏版），码、来自、显示期都不变。只看每秒的采样：
     * 中间又投上了（换手机接管的空档）就重新数，不换。平常是播放页结束卡到点关页时走 {@link #onPlayerGone} 当场换，
     * 这里兜住播放页没走那条路的情况。
     */
    synchronized void uiTick() {
        if (view.phase == View.Phase.NONE || !view.casting) {
            notCastingSinceMs = -1;
            return;
        }
        if (env.casting()) {
            notCastingSinceMs = -1;
            return;
        }
        long now = env.nowMs();
        if (notCastingSinceMs < 0) {
            notCastingSinceMs = now;
            return;
        }
        if (now - notCastingSinceMs < CAST_END_SWITCH_MS) return;
        Log.i(TAG, "投屏已结束，二维码页换成不在投屏版 " + view);
        setView(view.withCasting(false));
    }

    /**
     * 播放页关掉了、二维码页留着（第 32 轮，{@link LeavePolicy.WaitingHow#FINISH_ONLY}）：投屏已经结束，投屏版的页面当场换成
     * 不在投屏版，不等 {@link #CAST_END_SWITCH_MS}。又有了新的投屏会话（不会走到这里，保险起见）就不换。
     * {@code playerWasTaskRoot}：关掉的播放页是任务的根（第 34 轮：电视停在桌面时投屏，下面没有等待页），记下来，
     * 二维码页关掉时（配好、返回、到时……）让页面先拉起等待页。
     */
    synchronized void onPlayerGone(boolean playerWasTaskRoot) {
        if (view.phase == View.Phase.NONE) return;
        if (playerWasTaskRoot) waitingGoneBelow = true;
        if (!view.casting || env.casting()) return;
        Log.i(TAG, "播放页关了，二维码页换成不在投屏版 " + view);
        setView(view.withCasting(false));
    }

    /** 其余按键：显示二维码时吞掉不做事；T54 / T55 时立即关页（§4.2）。 */
    synchronized void uiOtherKey(Object token) {
        if (view.isAfterState()) setView(View.NONE);
    }

    // ---------------- 内部 ----------------

    /**
     * 在锁内：撤掉当前码，页面换成 after（NONE = 直接关页；PAIRED 2 秒、EXPIRED / FAILED 3 秒后关页）。
     * {@code why} 记进「最近结束的码」，断线重连的手机来问时照实回。
     */
    private void hideLocked(View.Phase after, String why) {
        Entry e = entry;
        if (e == null) return;
        entry = null;
        rememberEndedLocked(e, why);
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
                    // 第 32 轮：投屏结束后换了版（同一阶段、同一个码的新快照）也照样到点关
                    if (view == v || (view.phase == v.phase && v.sid.equals(view.sid))) setView(View.NONE);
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
        if (!up || !v.casting) notCastingSinceMs = -1;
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
        View posted = v;
        if (v.phase == View.Phase.NONE) {
            // 第 34 轮：下面的等待页没了（作为根的播放页结束过）、页面还在前台、也没有新的投屏（新播放页会盖上来）
            // → 让页面先拉起等待页再关。第 35 轮：「在前台」看 uiResumed（已 onPause 还没 onStop 不算：按了主页键、
            // 或系统弹窗盖在上面时到点关页，不从后台把等待页拉出来 / 盖到弹窗上）
            if (wasUp && waitingGoneBelow && uiResumed && !env.casting()) {
                Log.i(TAG, "二维码页关掉，下面没有等待页：先拉起等待页");
                posted = View.NONE_THEN_WAITING;
            }
            waitingGoneBelow = false;
            uiResumed = false;
            uiToken = null;
            cancelAfterTimer();
        }
        final UiListener l = ui;
        if (l == null) return;
        final View fp = posted;
        env.postUi(new Runnable() {
            @Override
            public void run() {
                l.onQrView(fp);
            }
        });
    }

    private void rememberEndedLocked(Entry e, String why) {
        ended.remove(e.sid);
        ended.put(e.sid, new String[] {e.id, why});
        while (ended.size() > ENDED_MEMORY) {
            java.util.Iterator<String> it = ended.keySet().iterator();
            it.next();
            it.remove();
        }
    }

    /** 这个 sid（且是同一个 id）最近结束过：返回结束原因；没有返回 null。 */
    private String endedWhyLocked(String sid, String id) {
        String[] r = ended.get(sid);
        return r != null && r[0].equals(id) ? r[1] : null;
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

    /** 发一条消息；p 为 null（码的连接已断，等重连）时什么都不做。 */
    private static Runnable send(final Peer p, final Message m) {
        return new Runnable() {
            @Override
            public void run() {
                if (p != null) p.send(m);
            }
        };
    }

    private static Runnable closer(final Peer p) {
        return new Runnable() {
            @Override
            public void run() {
                p.close();
            }
        };
    }

    /**
     * 回 {@code hidden why}；close=true 时随后关这条连接（§7.2「电视在 hidden 之后关连接」）。
     * p 为 null（码的连接已断，等重连）时什么都不做：手机重连上来会从「最近结束的码」里拿到 why。
     */
    private static Runnable hidden(final Peer p, String sid, String why, final boolean close) {
        final Message m = PairQr.state(sid, Protocol.PAIR_QR_HIDDEN, why, 0);
        return new Runnable() {
            @Override
            public void run() {
                if (p == null) return;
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
