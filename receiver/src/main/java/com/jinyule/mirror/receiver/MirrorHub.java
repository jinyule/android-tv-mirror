package com.jinyule.mirror.receiver;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.TrustProof;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/**
 * 进程内的共享状态：当前连接、播放页的 Surface、界面监听者。
 * 同一时刻只服务一个手机：换手机要在电视上确认（{@link TakeoverPolicy}），被接受的新连接替换旧连接
 * （旧连接发 BYE reason=replaced，等它的管线停完再把 current 换成新连接并启动，避免两条管线同时绑同一个 Surface）。
 * 监听回调一律在主线程执行。
 */
final class MirrorHub {
    private static final String TAG = "MirrorHub";

    interface Listener {
        /** 有新连接（或替换了旧连接）。 */
        void onSessionStarted(Session s);

        /** 当前连接结束且没有新连接接替。 */
        void onSessionEnded(Session s, EndReason reason);

        /** 当前会话第一次真正显示出画面（A11）。 */
        void onFirstFrame(Session s);

        /** 手机回了 MODE（遥控器请求的确认，或手机端主动切换，A9）。 */
        void onModeConfirmed(String mode);

        void onVideoSize(int width, int height);

        /** 视频层起了新播放器：画面区域再排一次版，把位置告诉它。 */
        void onNewPlayer();

        /** 模式等状态变化，界面刷新即可。 */
        void onChanged();

        /** 播放页需要换一个新的 Surface（视频管线切换时）。 */
        void onRecreateSurface();

        /** 手机确认了画面填充方式（遥控器左右键请求的结果，或手机端主动修改）。 */
        void onViewConfirmed(String fit);

        /** 另一台手机请求投屏，需要在电视上确认（name 为对方设备名）。 */
        void onTakeoverPrompt(String name);
    }

    /** 替换旧会话时最多等它的管线停多久。 */
    static final long REPLACE_WAIT_MS = 2000;
    /** 新连接等待"待接管"槽位最多多久（略长于 {@link #REPLACE_WAIT_MS}）。 */
    static final long ADMIT_WAIT_MS = 3000;

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final ArrayList<Listener> listeners = new ArrayList<Listener>();
    private static Session current;
    /** 已被 admit 接受、正在接管（还没 activate 完）的新会话；同一时刻最多一个。 */
    private static Session pending;
    private static Surface surface;
    private static final TakeoverPolicy takeover = new TakeoverPolicy();
    /** 需要换 SurfaceView 的会话（播放页不在前台时先记下，回到前台再做）。 */
    private static Session recreatePending;
    /** 上一个结束的会话（A10 / A11「断线重连」判定）：id、结束时刻、结束原因。 */
    private static String lastEndId;
    private static long lastEndUs;
    private static EndReason lastEnd;
    private static String lastEndIp;
    /** 忘过几次手机（一台一台忘的、全部忘掉的都算）。这三个都在 MirrorHub 锁内读写。 */
    private static int forgetGen;
    /** 最近一次「全部忘掉」是第几次。 */
    private static int forgetAllGen;
    /** 单独忘掉的手机 id → 最近一次忘它是第几次。 */
    private static final HashMap<String, Integer> forgotAt = new HashMap<String, Integer>();
    /** 记住的手机（第 51 节）。服务启动时换成存盘的。 */
    private static volatile TrustStore trust = new TrustStore(new TextStorage.Memory(), "");
    private static final SecureRandom random = new SecureRandom();
    /** 可见的播放页（onStart 到 onStop，主线程）→ 第几个出来的。背靠背的两个会话会有新旧两个，两页的 onStop 谁先到不一定。 */
    private static final HashMap<Object, Long> visiblePlayers = new HashMap<Object, Long>();
    /** 最后出来的那个播放页是第几个（主线程）。 */
    private static long lastPlayer;
    private static volatile java.io.File filesDir;

    private MirrorHub() {}

    /** 播放页可见了，返回它是第几个出来的（每次 onStart 都往后排）。 */
    static long onPlayerStarted(Object page) {
        visiblePlayers.put(page, ++lastPlayer);
        return lastPlayer;
    }

    static void onPlayerStopped(Object page) {
        visiblePlayers.remove(page);
    }

    /** 有没有比第 order 个更晚出来、现在可见的播放页：有就说明第 order 个是被换下来的。更早的不算，它可能只是还没来得及停下。 */
    static boolean newerPlayerVisible(long order) {
        for (Long o : visiblePlayers.values()) {
            if (o > order) return true;
        }
        return false;
    }

    /** 是不是最后出来的那个播放页（它停下了也算）：画面在它上面，投屏结束以后回不回等待页也由它管。 */
    static boolean lastPlayer(long order) {
        return order == lastPlayer;
    }

    /** 播放页可见：这时不弹第一次来访的确认页，免得把结束卡当成「离开播放页」。 */
    static boolean playerVisible() {
        return !visiblePlayers.isEmpty();
    }

    static synchronized Session current() {
        return current;
    }

    /** 旧会话清理时若有接管者，会先清空 current 并暂缓通知页面。离开时仍要管这次接管。 */
    static synchronized boolean hasSessionForExit(Session shown) {
        return current != null || (shown != null && pending != null && pending.replacing == shown);
    }

    /** 应用的 files/ 目录（服务创建时设置），调试录制等用。 */
    static void setFilesDir(java.io.File dir) {
        filesDir = dir;
    }

    static java.io.File filesDir() {
        return filesDir;
    }

    /** 最近一次通知界面的结束原因（没有时为 null）。 */
    static synchronized EndReason lastEnd() {
        return lastEnd;
    }

    /** 主线程调用。 */
    static void addListener(Listener l) {
        if (!listeners.contains(l)) listeners.add(l);
    }

    static void removeListener(Listener l) {
        listeners.remove(l);
    }

    /**
     * 读完 HELLO 后判定是否接受（握手线程调用）。接受时只占住"待接管"槽位（同一时刻只有一个新连接在接管），
     * {@link #current} 仍是旧会话，等 {@link #activate} 把旧会话停完再换（Fable 复检 N1：以前这里就把 current
     * 换成还没启动的新会话，接管期间遥控器的返回/离开、Surface 回调都落在新会话上，旧会话的结束通知也被吞掉）。
     * 返回 null 表示接受，之后同一线程必须调 {@link #activate} 或 {@link #cancelAdmit}；
     * 不接受时返回的结果里带 HELLO_ACK 的 reason（denied 时另带 denyScope / retryAfterMs，A26）。
     * 槽位被占超过 {@link #ADMIT_WAIT_MS} 抛 IOException（只关这条连接，手机会重试）。
     */
    static TakeoverPolicy.Decision admit(Session s) throws IOException {
        TakeoverPolicy.Decision d;
        TrustStore.Verdict v = trust.check(s.deviceId, s.trustProof, System.currentTimeMillis());
        // 正在显示配对码时先不问，免得把别人的码挤掉。在锁外取：二维码那边持锁时会来拿 MirrorHub 的锁
        QrPairHub pairing = QrPairHub.get();
        boolean hold = pairing != null && pairing.showingCode();
        synchronized (MirrorHub.class) {
            long deadline = System.currentTimeMillis() + ADMIT_WAIT_MS;
            while (pending != null) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) throw new IOException("另一个连接正在接管，稍后重试");
                try {
                    MirrorHub.class.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("等待接管被中断");
                }
            }
            Session cur = current;
            boolean closing = cur != null && cur.isClosed();
            String curId = cur == null || closing || takeover.exited(cur.admission) ? null : cur.deviceId;
            // close 到清理回调之间可能隔几秒：同样按已经断开判定，仍由清理线程收尾和通知界面。
            if (closing) finishApproval(cur, cur.endReason(), null);
            // 读完 HELLO、等槽位的这段时间里电视上可能按了「忘掉记住的手机」：在锁里再看一眼
            if (v == TrustStore.Verdict.KNOWN && !trust.has(s.deviceId)) v = TrustStore.Verdict.UNKNOWN;
            boolean known = v == TrustStore.Verdict.KNOWN || s.scannedCodeStillValid() || resumesWithoutId(s, closing ? cur : null, Protocol.nowUs());
            d = takeover.decide(s.takeoverRequest().trusted(known).disputed(v == TrustStore.Verdict.DISPUTED).hold(hold),
                    curId, Protocol.nowUs());
            if (d.accepted()) {
                s.admission = d;
                // 正投着的那台刚被忘掉、又断线接回来：照样投，但不能借这次又记回去（重新扫过码的算同意过）
                boolean stillForgotten = !known && cur != null && s.deviceId.equals(curId) && forgotten(cur);
                s.forgetGen = stillForgotten ? cur.forgetGen : forgetGen;
                prepareTrust(s, v);
                s.replacing = cur;
                pending = s;
            }
        }
        if (Protocol.REASON_NEED_CONFIRM.equals(d.reason) && takeover.promptVisible(Protocol.nowUs())) {
            // 二维码配对：换手机提示出现时二维码页自己关掉（hidden busy），让用户能用遥控器处理请求（DESIGN-qr-pairing §4.2）
            QrPairHub qr = QrPairHub.get();
            if (qr != null) qr.onTakeoverPrompt();
            final String name = takeover.promptName();
            main.post(new Runnable() {
                @Override
                public void run() {
                    for (Listener l : new ArrayList<Listener>(listeners)) l.onTakeoverPrompt(name);
                }
            });
        }
        return d;
    }

    /** 不带 id 的设备（如 testsender）记不住：同一个 IP 断线 30 秒内接回来的不再问。 */
    private static boolean resumesWithoutId(Session s, Session closing, long nowUs) {
        if (TrustStore.usableId(s.deviceId)) return false;
        if (closing != null) {
            EndReason reason = closing.endReason();
            return !forgotten(closing) && !takeover.exited(closing.admission) && reason != null && reason.isDisconnect()
                    && s.deviceId.equals(closing.deviceId) && s.remoteIp().equals(closing.remoteIp());
        }
        return lastEndIp != null && s.deviceId.equals(lastEndId)
                && lastEnd != null && lastEnd.isDisconnect() && nowUs - lastEndUs < EndReason.RECONNECT_WINDOW_US
                && lastEndIp.equals(s.remoteIp());
    }

    /**
     * 接受了：定好要不要记住它、发不发新密钥。这时还不写记录，等收到手机的下一条消息（{@link #onPhoneHeard}）——
     * 手机没收到 HELLO_ACK 时手里没有密钥，先写了反而会把它当成冒名的。
     */
    private static void prepareTrust(Session s, TrustStore.Verdict v) {
        if (!TrustStore.usableId(s.deviceId)) return;
        s.trustNew = v != TrustStore.Verdict.KNOWN || trust.needsKey(s.deviceId, s.trustProof);
        s.firstTrusted = v != TrustStore.Verdict.KNOWN;
        s.trustKey = s.trustNew && s.trustProof.version >= 1 ? TrustProof.newKey(random) : null;
    }

    /**
     * 收到手机握手之后的第一条消息（读线程）：它读到了 HELLO_ACK，把它记下来。接受以后电视上又按了「忘掉」的不记；
     * 判断和写记录在同一把锁里，不会忘完又写回去。
     */
    static void onPhoneHeard(Session s) {
        if (s.admission == null) return;
        long wall = System.currentTimeMillis();
        synchronized (MirrorHub.class) {
            takeover.heard(s.admission);
            if (forgotten(s)) {
                s.firstTrusted = false;
                Log.i(TAG, "#" + s.id + " 接受以后被忘掉了，这次不记");
            } else if (s.trustNew) {
                trust.remember(s.deviceId, s.senderName, s.trustKey == null ? "" : s.trustKey, wall);
                Log.i(TAG, "#" + s.id + " 记住这台手机" + (s.trustKey == null ? "（老手机，只按 id 认）" : ""));
            } else {
                trust.touch(s.deviceId, s.senderName, wall);
            }
        }
    }

    static void useTrustStore(TrustStore store) {
        trust = store;
    }

    /** 等待页面板用。 */
    static final PhonesPage.Phones PHONES = new PhonesPage.Phones() {
        @Override
        public List<TrustStore.Item> list() {
            return trust.list();
        }

        @Override
        public void forget(String id) {
            forgetPhone(id);
        }

        @Override
        public void forgetAll() {
            forgetPhones();
        }
    };

    static int rememberedPhones() {
        return trust.count();
    }

    /** 接受这个会话以后，它那台手机被忘掉了（单独忘的，或全部忘掉）。在 MirrorHub 锁内调用。 */
    private static boolean forgotten(Session s) {
        if (s.forgetGen < forgetAllGen) return true;
        Integer at = forgotAt.get(s.deviceId);
        return at != null && s.forgetGen < at;
    }

    /**
     * 等待页「记住的手机」里忘掉一台：它的记录、没用上的批准作废，已经接受还没记的也不再记。以前显示过的码也全部作废
     * （不知道它拍过哪一张，留着它就能不问直接投）；别的记住的手机凭密钥认，不受影响。调用方随后要换新码。
     */
    static void forgetPhone(String id) {
        Log.i(TAG, "忘掉一台记住的手机");
        synchronized (MirrorHub.class) {
            forgotAt.put(id, ++forgetGen);
            trust.forget(id);
            DiscoveryScans.get().forgetTokens();
            takeover.forgetApprovals(id);
        }
    }

    /** 「全部忘掉」：记录、以前显示过的码、没用上的批准、断线宽限一起清，已经接受还没记的也不再记。 */
    static void forgetPhones() {
        Log.i(TAG, "忘掉全部记住的手机");
        synchronized (MirrorHub.class) {
            forgetAllGen = ++forgetGen;
            forgotAt.clear();
            trust.clear();
            DiscoveryScans.get().forgetTokens();
            takeover.forgetApprovals();
            lastEndIp = null;
        }
    }

    /**
     * P8「取消请求」：请求中的手机发来 BYE（新连接的第一条，或在等 HELLO_ACK 的同一条连接上）。
     * 是正在提示 / 在请求周期里的那台就立即收起提示、结束它的请求周期（不记拒绝），界面跟着刷新。
     */
    static void cancelRequest(Session s) {
        if (s.invalidWaitId) return;
        boolean changed = takeover.cancel(s.deviceId, s.remoteIp(), s.waitId, Protocol.nowUs());
        Log.i(TAG, "#" + s.id + " 手机取消了请求"
                + (changed ? "：收起提示，结束它的请求周期" : "：不是请求中的手机，忽略"));
        if (!changed) return;
        main.post(new Runnable() {
            @Override
            public void run() {
                // 取消排队者时，或回调晚于新一轮提示时，不要收掉仍在显示的提示。
                TakeoverPolicy.Prompt p = takeover.prompt(Protocol.nowUs());
                for (Listener l : new ArrayList<Listener>(listeners)) l.onTakeoverPrompt(p.visible ? p.name : null);
            }
        });
    }

    /** A15：给这台手机成功送达了一次 denied（写出没有异常）。 */
    static void onDenyDelivered(TakeoverPolicy.Decision d) {
        if (d != null && d.denied()) takeover.onDenyDelivered(d.key);
    }

    /** admit 之后 HELLO_ACK 没发出去：让出待接管槽位，退还这次用掉的电视端批准（Fable 复检 N5）。 */
    static void cancelAdmit(Session s) {
        Session old;
        boolean oldEndedSilently;
        synchronized (MirrorHub.class) {
            if (pending != s) return;
            old = s.replacing;
            // 旧会话已断开但清理回调还在等锁：趁 refund 还没清掉接管关系，先按本次握手结算。
            // transferApproval 即使发现接管已撤回也会摘掉旧批准，迟到的回调不能再退一次。
            if (old != null && current == old && old.isClosed()) finishApproval(old, old.endReason(), s);
            takeover.refund(s.admission.key, Protocol.nowUs());
            s.replacing = null;
            pending = null;
            MirrorHub.class.notifyAll();
            oldEndedSilently = old != null && current == null;
        }
        if (oldEndedSilently) {
            // 旧会话在这期间自己结束了，它的结束通知因为正在被接管而没发给界面，这里补上
            notifyEnded(old, old.endReason());
        }
    }

    /**
     * admit 接受并发出 HELLO_ACK 之后（握手线程调用）：关掉被替换的旧会话并等它的管线停完（最多
     * {@link #REPLACE_WAIT_MS}），再把 current 换成新会话并用当前 Surface 启动。无论成败都让出待接管槽位。
     */
    static void activate(final Session s) {
        final Session old = s.replacing;
        boolean started = false;
        try {
            // A15 / n7：新会话在接管前已被关掉（主页键离开）就不再动旧会话，旧会话按离开自己结束
            if (old != null && !s.isClosed() && !takeover.exited(s.admission)) {
                Log.i(TAG, "新连接 #" + s.id + " 替换旧连接 #" + old.id);
                old.close(Protocol.BYE_REPLACED, true);
                if (!old.awaitStopped(REPLACE_WAIT_MS)) {
                    Log.w(TAG, "旧连接 #" + old.id + " 的管线 " + REPLACE_WAIT_MS + "ms 内没停完，继续启动新连接");
                }
            }
            synchronized (MirrorHub.class) {
                if (s.isClosed() || takeover.exited(s.admission)) {
                    Log.i(TAG, "新连接 #" + s.id + " 在启动前已断开");
                } else {
                    s.reconnect = isReconnect(s, old, Protocol.nowUs());
                    if (old != null) finishApproval(old, old.endReason(), s);
                    current = s;
                    started = s.start(surface);
                    if (started) takeover.settle(s.admission.key);
                    else if (current == s) current = null;
                }
            }
        } finally {
            boolean oldEndedSilently;
            synchronized (MirrorHub.class) {
                s.replacing = null;
                if (pending == s) {
                    pending = null;
                    MirrorHub.class.notifyAll();
                }
                oldEndedSilently = !started && old != null && current == null;
            }
            if (oldEndedSilently) {
                // 旧会话是被这次替换关掉的：按「切换失败」；它自己先结束了（含主页键离开）就用它自己的原因
                EndReason r = old.endReason();
                notifyEnded(old, r == null || r.kind == EndReason.Kind.REPLACED ? EndReason.switchFailed() : r);
            }
        }
        if (!started) return;
        main.post(new Runnable() {
            @Override
            public void run() {
                // activate 先拿到锁、启动通知却排在主页退出之后时，也不能再拉起播放页。
                if (takeover.exited(s.admission)) return;
                for (Listener l : new ArrayList<Listener>(listeners)) l.onSessionStarted(s);
            }
        });
    }

    /**
     * A10「断线重连」：替换的是同 id 的旧会话时，旧会话被这次替换关掉（replaced）或自己断线结束都算；
     * 没有旧会话时看上一个结束的会话（同 id、30 秒内、断线类结束）。在 MirrorHub 锁内调用。
     */
    private static boolean isReconnect(Session s, Session old, long nowUs) {
        if (old != null) {
            EndReason r = old.endReason();
            return EndReason.isReconnect(s.deviceId, old.deviceId,
                    r == null ? EndReason.Kind.REPLACED : r.kind, nowUs, nowUs);
        }
        return EndReason.isReconnect(s.deviceId, lastEndId, lastEnd == null ? null : lastEnd.kind, lastEndUs, nowUs);
    }

    /**
     * A15：播放页因离开而结束（所有 tv_exit）。必须在 {@link #disconnectCurrent} 之前调用（先记拒绝，再断开）：
     * 正在提示的、排队中（busy）的、已批准还没连上的手机都记为拒绝；正在接管中的会话（pending）当场按
     * BYE tv_exit 关掉，不再 activate（复检 n7）。主线程调用。
     */
    static void onTvExit() {
        Session p;
        java.util.Set<String> keys;
        synchronized (MirrorHub.class) {
            long now = Protocol.nowUs();
            p = pending;
            Session cur = current;
            TakeoverPolicy.Current c = null;
            if (cur != null && !cur.isClosed()) {
                // 观察 1：链路看起来断着（手机每秒发 PING，2 秒没收到任何消息）时 BYE tv_exit 大概率送不到，
                // 手机会在重连预算内连回来——把它也记一次「空闲时也拒绝」。链路正常时 BYE 一定送到，不记（否则
                // 用户回到手机上马上重新投会被拒一次）
                boolean stalled = now - cur.lastRecvUs() >= CURRENT_STALL_MARK_US;
                String key = cur.admission != null ? cur.admission.key : TakeoverPolicy.key(cur.deviceId, cur.remoteIp());
                c = new TakeoverPolicy.Current(key, cur.hasWaitFields(), stalled);
            } else if (cur != null && p != null && p.replacing == cur) {
                // 清理回调还在等锁：退出会清掉等待首包的批准，先把仍有效的那份交给接管中的握手。
                finishApproval(cur, cur.endReason(), p);
            }
            keys = takeover.onTvExit(now, c);
            lastEndIp = null;
        }
        // keys 里是手机 id，不进日志
        if (!keys.isEmpty()) Log.i(TAG, "离开播放页：记为拒绝 " + keys.size() + " 台");
        if (p != null) {
            Log.i(TAG, "离开播放页：关掉正在接管的连接 #" + p.id);
            p.close(Protocol.BYE_TV_EXIT, true);
            // m2：它已经过了握手、链路正常，BYE tv_exit 写出就会终止这一轮，不会再来取那一次 denied，标记按已送达清掉
            // （60 秒拒绝照留）
            if (p.byeWritten()) takeover.onDenyDelivered(p.admission.key);
        }
    }

    /** 观察 1：主页键离开时当前会话多久没收到消息就认为链路断着。 */
    static final long CURRENT_STALL_MARK_US = 2000000L;

    /**
     * 按判定结果回 HELLO_ACK accepted=0（握手线程调用，调用方随后关 socket）。写出没有异常才算送达：
     * denied 送达后清掉 A15 的「空闲时也拒绝」标记；写出失败抛 IOException，标记保留。
     */
    static void reject(Session s, TvIdentity tv, long maxBitrate, TakeoverPolicy.Decision d) throws IOException {
        s.rejectHello(tv, maxBitrate, d);
        onDenyDelivered(d);
    }

    /** 单元测试用：这台手机是否还有 A15「空闲时也拒绝」标记。 */
    static boolean hasExitDeniedForTest(String id, String remoteIp) {
        return takeover.hasExitDenied(id, remoteIp);
    }

    /** 换手机提示的界面快照（A6 / A7），播放页用。第一次来访的不在这里。 */
    static TakeoverPolicy.Prompt takeoverPrompt() {
        TakeoverPolicy.Prompt p = takeover.prompt(Protocol.nowUs());
        return p.firstVisit ? TakeoverPolicy.Prompt.NONE : p;
    }

    /** 第一次来访提示的快照，{@link FirstVisitActivity} 用。 */
    static TakeoverPolicy.Prompt firstVisitPrompt() {
        TakeoverPolicy.Prompt p = takeover.prompt(Protocol.nowUs());
        return p.firstVisit ? p : TakeoverPolicy.Prompt.NONE;
    }

    /** 确认页上按确认：只批准画面上画着的第 cycle 个。 */
    static boolean approveFirstVisit(int cycle) {
        boolean ok = takeover.approve(cycle, Protocol.nowUs());
        if (ok) Log.i(TAG, "电视上同意了第一次来访的手机");
        return ok;
    }

    /** 确认页上按返回，或离开了确认页。 */
    static boolean denyFirstVisit(int cycle) {
        boolean ok = takeover.deny(cycle, Protocol.nowUs());
        if (ok) Log.i(TAG, "电视上没有同意第一次来访的手机");
        return ok;
    }

    /** 单元测试用：清掉换手机的提示/批准/拒绝/限频状态（测试都从 127.0.0.1 连，会互相触发同 IP 限频）。 */
    static void resetTakeoverForTest() {
        takeover.reset();
        trust = new TrustStore(new TextStorage.Memory(), "tv-test-1");
        visiblePlayers.clear();
        synchronized (MirrorHub.class) {
            lastEndIp = null;
            lastEndId = null;
            lastEndUs = 0;
            lastEnd = null;
        }
    }

    /** 有没有确认提示在显示，换手机和第一次来访都算（二维码配对据此回 refused prompt，只读）。 */
    static boolean takeoverPromptVisible() {
        return takeover.promptVisible(Protocol.nowUs());
    }

    static String takeoverPromptName() {
        return takeover.promptName();
    }

    /** 确认键：批准提示里的手机 60 秒。没有提示时返回 false。 */
    static boolean approveTakeover() {
        TakeoverPolicy.Prompt p = takeoverPrompt();
        boolean ok = p.visible && takeover.approve(p.cycle, Protocol.nowUs());
        if (ok) Log.i(TAG, "电视上批准了换手机");
        return ok;
    }

    /** 返回键：拒绝提示里的手机 60 秒。没有提示时返回 false。 */
    static boolean denyTakeover() {
        TakeoverPolicy.Prompt p = takeoverPrompt();
        boolean ok = p.visible && takeover.deny(p.cycle, Protocol.nowUs());
        if (ok) Log.i(TAG, "电视上拒绝了换手机");
        return ok;
    }

    /** 只在 Hub 锁内调用。旧 ACK 未确认的同机重连仍要等新握手成功才能用掉批准。 */
    private static void finishApproval(Session s, EndReason reason, Session next) {
        if (s.admission == null || s.phoneHeard || reason == null || !reason.isDisconnect() || forgotten(s)) return;
        if (next != null && next.admission != null && s.deviceId.equals(next.deviceId) && s.admission.key.equals(next.admission.key)) {
            takeover.transferApproval(s.admission, next.admission, Protocol.nowUs());
        } else {
            takeover.restoreApproval(s.admission, Protocol.nowUs());
        }
    }

    static void onSessionEnded(final Session s, final EndReason reason) {
        synchronized (MirrorHub.class) {
            if (current != s) return; // 已被替换，不通知界面也不再退批准
            boolean forgotten = forgotten(s);
            finishApproval(s, reason, pending);
            current = null;
            lastEndId = s.deviceId;
            lastEndIp = forgotten || takeover.exited(s.admission) ? null : s.remoteIp();
            lastEndUs = Protocol.nowUs();
            lastEnd = reason;
            // 正在被新连接接管：不通知界面（避免播放页闪回等待页再回来），由 activate/cancelAdmit 收尾
            if (pending != null && pending.replacing == s) return;
        }
        notifyEnded(s, reason);
    }

    private static void notifyEnded(final Session s, final EndReason reason) {
        synchronized (MirrorHub.class) {
            lastEnd = reason;
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                for (Listener l : new ArrayList<Listener>(listeners)) l.onSessionEnded(s, reason);
            }
        });
    }

    /** 用户按返回（BYE reason=user）或离开播放页（reason=tv_exit）：断开当前连接。 */
    static void disconnectCurrent(String reason) {
        Session s = current();
        if (s != null) s.close(reason, true);
    }

    /**
     * 播放页 Surface 销毁：只有销毁的正是当前 Surface 时才清掉。
     * 背靠背的两个会话会有新旧两个播放页：旧页的 surfaceDestroyed 可能晚于新页的 surfaceCreated，
     * 以前无条件置 null，会让新会话整场拿不到 Surface（第四轮偶发的"整场全部丢帧"）。
     */
    static void clearSurface(Surface sf) {
        synchronized (MirrorHub.class) {
            if (surface != sf) {
                Log.i(TAG, "旧播放页的 Surface 销毁，当前 Surface 不变");
                return;
            }
        }
        setSurface(null);
    }

    /** 播放页 Surface 创建/销毁时在主线程调用；销毁时会等解码器释放。 */
    static void setSurface(Surface sf) {
        Session s;
        synchronized (MirrorHub.class) {
            surface = sf;
            s = current;
        }
        if (s != null) s.video.setSurface(sf);
    }

    static void onVideoSize(final Session s, final int w, final int h) {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (current() != s) return;
                for (Listener l : new ArrayList<Listener>(listeners)) l.onVideoSize(w, h);
            }
        });
    }

    /**
     * 视频层起了新播放器（播放器线程调用），转到主线程：和 {@link #onVideoSize} 同一个队列，排的一定是最后到的尺寸。
     * 轮到时这个播放器已经开始释放（会话结束、又换了一个）就不通知：再换的那个自己会来通知。
     */
    static void onNewPlayer(final Session s) {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (current() != s || !s.videoLayerInUse()) return;
                for (Listener l : new ArrayList<Listener>(listeners)) l.onNewPlayer();
            }
        });
    }

    /** A11：首帧已显示（管线线程调用），转到主线程。 */
    static void onFirstFrame(final Session s) {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (current() != s) return;
                for (Listener l : new ArrayList<Listener>(listeners)) l.onFirstFrame(s);
            }
        });
    }

    static void onModeConfirmed(final Session s, final String mode) {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (current() != s) return;
                for (Listener l : new ArrayList<Listener>(listeners)) l.onModeConfirmed(mode);
            }
        });
    }

    static void onViewConfirmed(final Session s, final String fit) {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (current() != s) return;
                for (Listener l : new ArrayList<Listener>(listeners)) l.onViewConfirmed(fit);
            }
        });
    }

    /**
     * 视频管线换了（视频层退回 MediaCodec），播放页需要换一个新的 SurfaceView。
     * 先记成待办：播放页不在前台（已 pause、没在监听）时，回到前台再做（{@link #takeRecreatePending}）。
     */
    static void recreateSurface(final Session s) {
        synchronized (MirrorHub.class) {
            if (current != s) return;
            recreatePending = s;
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                if (current() != s) return;
                for (Listener l : new ArrayList<Listener>(listeners)) l.onRecreateSurface();
            }
        });
    }

    /** 播放页取走"换 SurfaceView"的待办：当前会话有待办时返回 true 并清掉。 */
    static synchronized boolean takeRecreatePending() {
        boolean pending = recreatePending != null && recreatePending == current;
        recreatePending = null;
        return pending;
    }

    static void notifyChanged() {
        main.post(new Runnable() {
            @Override
            public void run() {
                for (Listener l : new ArrayList<Listener>(listeners)) l.onChanged();
            }
        });
    }
}
