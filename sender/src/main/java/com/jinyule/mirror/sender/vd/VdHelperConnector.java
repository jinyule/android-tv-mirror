/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）app/src/main/java/com/wangzan101/mika/cap/phone/setup/BuiltinShellManager.kt（launchOver）
 * 和 core/src/main/kotlin/com/wangzan101/mika/core/device/shell/BuiltinShellEngine.kt（Backoff、attempt、看门狗）@c1d5ff108，Kotlin→Java。
 * 删去/改动：协程/StateFlow 换成单线程 ScheduledExecutorService；删去 Shizuku、root、本机 tcpip 端口、USB 启动、配对发现、
 * Wi-Fi 判断；状态机抽成纯类 HelperRound（一轮 5 次，退避 2、4、8、16 秒；交接后流开着盯 2.5 秒 → 关连接 → 再盯 1 秒，
 * 每段到点 ping 同一代 Binder；确认前断开一律算「起来又停了」）；P1 新增：进程内唯一的 adbd 闸门（单飞握手、握手失败全局退避、
 * 没配对不握手、只在不会被冻的窗口里连）、镜投刚起来时给助手的重新交接留宽限、看门狗按「投屏中 / 前台 / 后台」分别处理并限次、
 * 停止时作废交接口令、助手 adbd 是 root 时直接报环境不支持。
 *
 * Mika
 * Copyright 2026 wangzan101
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.jinyule.mirror.sender.vd;

import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.RemoteException;
import android.os.SystemClock;

import com.jinyule.mirror.sender.adb.AdbConnection;
import com.jinyule.mirror.sender.adb.AdbConnectPort;
import com.jinyule.mirror.sender.adb.AdbTls;
import com.jinyule.mirror.sender.adb.AdbConnectionException;
import com.jinyule.mirror.sender.adb.AdbKeyUnreadableException;
import com.jinyule.mirror.sender.adb.AdbLog;
import com.jinyule.mirror.sender.adb.AndroidAdb;
import com.jinyule.mirror.sender.adb.NsdAdbServiceFinder;
import com.jinyule.mirror.sender.vd.builtin.AdbdGate;
import com.jinyule.mirror.sender.vd.builtin.HelperRound;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.FailCause;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 进程内唯一的助手连接器，状态机见 {@link HelperRound}。先给重新交接留宽限，再过闸门、串行握手、启动。
 * 交接后保留流 2.5 秒，关闭后再等 1 秒，两次到点均 ping 同代 Binder，均通过才 READY。
 */
public final class VdHelperConnector implements VdHelperHub.Sink {
    private static final String TAG = "镜投.助手连接";
    public static final long HANDOFF_WAIT_MS = 15_000;
    public static final long RESUME_GRACE_MS = 2_000;
    static final int CONNECT_TIMEOUT_MS = 5_000;
    static final long LAUNCH_IO_MS = 5_000;

    // 调试页状态，正式界面只读 VdBuiltinSnapshot。
    public enum State { IDLE, CONNECTING, LAUNCHING, WAITING_HANDOFF, VERIFYING, READY, RETRY_WAIT, FAILED, STOPPED }
    public interface Listener { void onHelperState(State state, String detail); } // 主线程

    /** 任意线程。onChanged 可能持有连接器锁，不能反向获取 PrepareGate。 */
    public interface Events {
        void onChanged();
        void onAdbdConnected(long wallNow);
        HelperRound.AfterLost onLost(long upMs, int shortLives);
    }

    /** 各候选 TCP 连接后、握手前问 Guard，失败立即回报。确认身份后才缓存端口并返回，全部受 deadline 约束。 */
    interface Adbd {
        Link connect(Guard guard) throws AdbConnectionException, AdbKeyUnreadableException, InterruptedException;
    }

    interface Guard {
        long deadline(); // elapsedRealtime，前台或投屏时为 Long.MAX_VALUE
        boolean later(int port); // 最近握手失败的端口放到最后
        void beforeHandshake(int port, AdbConnectPort.Source source) throws AdbConnectionException;
        void onFailure(int port, AdbConnectPort.Source source, AdbConnectionException e);
        /** false 时 link 已关闭，预算不足则抛 ABORTED。 */
        boolean accept(Link link) throws AdbConnectionException, InterruptedException;
    }

    interface Link {
        String run(String command, long timeoutMs) throws IOException, InterruptedException;
        /** exec 启动、写一行口令，超时关闭连接。 */
        void launch(String command, byte[] stdinLine, long timeoutMs) throws IOException;
        void close();
        AdbConnectPort.Source source();
        String peerKey(); // TLS 证书 SHA-256，拿不到为 null
    }

    interface Peer {
        boolean ping(); // 实际发事务
        boolean linkToDeath(Runnable onDeath); // 对方已死返回 false
        void unlink();
        void destroy() throws RemoteException;
        /** 只核对已摘下的对象，不能回查新一代。真实实现需要明确死亡证据。 */
        default boolean exited() { return !ping(); }
        IVdService service();
    }

    interface Peers { Peer wrap(IVdService service); }

    interface Env {
        boolean supported();
        boolean paired();
        boolean foreground();
        long elapsed();
        long wall();
        long processAge(); // 毫秒
        String launchCommand();
        String issueNonce();
        boolean mayResume();
        void forgetNonces();
        String pinnedPeer();
        void pinPeer(String sha256);
        String issueChallenge(); // 发不出时为 null
        String challengeCommand(String token);
        boolean challengeAnswered(String token); // 查到即消费
        void cancelChallenge(String token); // 放弃时清掉待答和已答记录
        boolean debuggable();
    }

    @SuppressLint("StaticFieldLeak")
    private static VdHelperConnector instance;

    public static synchronized VdHelperConnector get(Context context) {
        if (instance == null) instance = new VdHelperConnector(context);
        return instance;
    }

    private final Handler main;
    private final ScheduledExecutorService worker, confirmer;
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final HelperRound round;
    private final AdbdGate gate;
    private final ReentrantLock handshake;
    private final Adbd adbd;
    private final Peers peers;
    private final Env env;
    private final long handoffWaitMs;
    private volatile Events events;
    private volatile VdHelperHandoff.Variant variant = VdHelperHandoff.DEFAULT_VARIANT;
    private volatile Integer manualPort;
    /** 有没有单独投会话在用助手（= {@link #castLeases} > 0；闸门等不拿锁读）。只在本对象的锁里改。 */
    private volatile boolean inCast;

    // 以下字段由 this 的锁保护
    /** 停止投屏先减这里的租约。看门狗立即重启前在锁内复核，防止误开乐观恢复。 */
    private int castLeases;
    private String detail = "";
    private boolean userStopped;
    /** 未确认的目标跨准备轮次保留，与是否允许再准备无关。只有手动停止的当代向 V55 展示。 */
    private StopResult lastStop;
    private int manualStopGeneration = -1;
    private java.util.concurrent.Future<?> pending;
    /** 交接到手就记下归属，让 stop 和登记期间的死亡通知都能找到它。 */
    private Peer peer;
    /** 只有死亡监听登记成功且仍是当前助手，才发布给投屏。 */
    private boolean peerLinked;
    private int peerGen = -1, helperPid = -1;
    /** 发出启动口令的那一代（没有时 -1）和它等到的交接（集成检视 A4、A6）。 */
    private int launchGen = -1;
    /** 发出启动口令那一代的遍历（收不收启动口令来的交接按它的剩余时间，二维码刚配好的那一轮不限；夜间复检 Major 2）。 */
    private Traversal launchTr;
    /** 正在开启动流、写口令的连接（撤票后剩下的不够就当场关掉，夜间复检 Major 1）；没有时 null。 */
    private Link launchLink;
    private long launchHandoffUntil;
    private Handoff launchHandoff;
    /** 准备中收到、等正在跑的尝试认领的 resume 交接（集成检视 A4）。 */
    private Handoff pendingResume;
    /** pendingResume 记下时的代次（复检 F7：认领和结算只认同一代）。 */
    private int pendingResumeGen = -1;
    /** 这一代签发的启动口令（复检 M2：启动口令来的交接只收这一枚）。 */
    private String launchNonce;
    private boolean rootChecked;
    /** 窗口不够时推迟的启动：下次 {@link #request} 补做。 */
    private boolean deferred;
    private int deferCount;

    private VdHelperConnector(Context context) {
        this(new AndroidEnv(context), new RealAdbd(context), RealPeer::new, new HelperRound(),
                com.jinyule.mirror.sender.vd.builtin.VdBuiltinLocks.GATE,
                com.jinyule.mirror.sender.vd.builtin.VdBuiltinLocks.HANDSHAKE, HANDOFF_WAIT_MS,
                new Handler(Looper.getMainLooper()));
    }

    /** 单测用。main 为 null 时 Listener 直接在调用线程上回调。 */
    VdHelperConnector(Env env, Adbd adbd, Peers peers, HelperRound round, AdbdGate gate, ReentrantLock handshake,
            long handoffWaitMs, Handler main) {
        this.env = env;
        this.adbd = adbd;
        this.peers = peers;
        this.round = round;
        this.gate = gate;
        this.handshake = handshake;
        this.handoffWaitMs = handoffWaitMs;
        this.main = main;
        worker = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "镜投-助手连接"));
        confirmer = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "镜投-助手确认"));
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    public void addListener(Listener l) { listeners.add(l); }
    public void removeListener(Listener l) { listeners.remove(l); }
    public void setEvents(Events e) { events = e; }
    public HelperRound round() { return round; }
    public AdbdGate gate() { return gate; }

    /** 投屏那边告诉连接器：有单独投会话在用助手（看门狗、闸门都要知道）。on 为假时清掉所有租约（单测、兜底）。 */
    public synchronized void setInCast(boolean on) {
        castLeases = on ? Math.max(1, castLeases) : 0;
        inCast = on;
    }

    /** 单独投会话开始用助手（引擎 acquireCast 调）。 */
    public synchronized void castLeaseAcquired() {
        castLeases++;
        inCast = true;
    }

    /** 单独投会话不用助手了（引擎 releaseCast 先调这个、再减自己的计数）。 */
    public synchronized void castLeaseReleased() {
        castLeases = Math.max(0, castLeases - 1);
        inCast = castLeases > 0;
    }

    public synchronized boolean userStopped() { return userStopped; }

    /** 进程重启后恢复「用户停了助手」（持久化在引擎的 prefs 里，检视 M3）。 */
    public synchronized void restoreUserStopped() { userStopped = true; }

    public synchronized State state() {
        if (userStopped && round.phase() == HelperRound.Phase.IDLE) return State.STOPPED;
        return switch (round.phase()) {
            case CONNECTING -> State.CONNECTING;
            case LAUNCHING -> State.LAUNCHING;
            case WAITING_HANDOFF -> State.WAITING_HANDOFF;
            case HOLDING, CONFIRMING -> State.VERIFYING;
            case RETRY_WAIT -> State.RETRY_WAIT;
            case READY -> State.READY;
            case FAILED -> State.FAILED;
            case IDLE -> State.IDLE;
        };
    }

    /** READY 时非空。 */
    public synchronized IVdService service() {
        return peerLinked && round.phase() == HelperRound.Phase.READY && peerGen == round.generation() ? peer.service() : null;
    }

    /** 投屏用的助手：哪一代、是不是还在确认中的暂用（见 {@link #castHelper()}）。 */
    public static final class CastHelper {
        public final IVdService service;
        public final int generation;
        /** 乐观恢复中暂用（还没确认）。 */
        public final boolean provisional;

        CastHelper(IVdService service, int generation, boolean provisional) {
            this.service = service;
            this.generation = generation;
            this.provisional = provisional;
        }
    }

    /** 投屏中丢失后乐观恢复，可在交接后暂用，确认仍在后台进行。其余情况只返回 READY。 */
    public synchronized CastHelper castHelper() {
        if (!peerLinked || peerGen != round.generation()) return null;
        boolean provisional = round.phase() != HelperRound.Phase.READY;
        if (provisional && !round.provisional(peerGen)) return null;
        return new CastHelper(peer.service(), peerGen, provisional);
    }

    /** 这一代助手确认过（走到过 READY）。暂用的 Binder 断开时用来判断是不是「确认前又死了」。 */
    public boolean confirmed(int generation) { return round.reachedReady(generation); }
    public synchronized int helperPid() { return round.phase() == HelperRound.Phase.READY ? helperPid : -1; }

    public synchronized boolean deferred() { return deferred; }
    /** 只增不减，填码广播据此判断是否推迟。 */
    public synchronized int deferCount() { return deferCount; }

    public void setManualPort(Integer port) {
        manualPort = port;
        AdbLog.i(TAG, "手填端口：" + (port == null ? "无" : port));
    }

    Integer manualPort() { return manualPort; }

    /** 换启动命令变体（下一次启动起生效）。只在 debug 构建里生效（检视 m11）。 */
    public void setVariant(VdHelperHandoff.Variant v) {
        if (v == null || !env.debuggable()) return;
        variant = v;
        AdbLog.i(TAG, "启动命令变体改为 " + v);
    }

    public VdHelperHandoff.Variant variant() { return variant; }

    /** 兼容入口（配对成功后 ENG-B 的协调器调）：等同用户要求准备，清掉这一轮失败。 */
    public void start() { request(true, true); }

    /** 幂等。clearFailed 允许重试失败轮次；user 清短命计数和停止意图。 */
    public void request(boolean clearFailed, boolean user) { request(clearFailed, user, false); }

    /** 二维码配对刚成功：用户正在设置，第一次尝试按前台预算处理。 */
    public void requestAfterQrPairing() { request(true, true, true); }

    private void request(boolean clearFailed, boolean user, boolean qrPaired) {
        if (!env.supported()) {
            synchronized (this) {
                round.stop();
                int g = round.begin(true, env.elapsed());
                round.fail(g, FailCause.UNSUPPORTED);
                changed("需要 Android 12");
            }
            return;
        }
        synchronized (this) {
            if (user) {
                userStopped = false;
                round.resetShortLives();
            } else if (userStopped) {
                AdbLog.i(TAG, "request：用户停过助手，非用户触发不起");
                return;
            }
            int g = round.begin(clearFailed || deferred, env.elapsed());
            if (g < 0) {
                AdbLog.i(TAG, "request：当前 " + round.phase() + "，不重复起");
                return;
            }
            deferred = false;
            cancelPending();
            AdbLog.i(TAG, "request：开始新一轮（" + (user ? "用户" : "自动") + "，变体 " + variant + "）");
            changed("第 1 次：准备");
            pending = worker.submit(() -> runAttempt(g, qrPaired));
        }
    }

    /** 停止时持锁作废交接口令并记下用户意图，异步销毁已接手的助手，非用户触发不再启动。 */
    public void stop() { stopAsync(); }

    private enum ExitAction { DESTROY, RETRY, RECHECK }

    /** 一次对单个已摘下助手的核对。确认死亡立即释放引用，未确认才保留供下次复查。 */
    private static final class ExitCheck {
        volatile Peer target;
        final ExitAction action;
        final CompletableFuture<Void> finished = new CompletableFuture<>();

        ExitCheck(Peer target, ExitAction action) {
            this.target = target;
            this.action = action;
        }

        void finish(boolean exited) {
            if (exited) target = null;
            finished.complete(null);
        }
    }

    public static final class StopResult {
        private final List<ExitCheck> checks;
        private final CompletableFuture<Void> finished;
        private volatile boolean nonceFailed;
        private volatile boolean timedOut;
        private final AtomicBoolean refreshPending = new AtomicBoolean();

        private StopResult(List<ExitCheck> checks) {
            this.checks = checks;
            finished = CompletableFuture.allOf(checks.stream().map(c -> c.finished).toArray(CompletableFuture[]::new));
        }

        public boolean confirmed() {
            if (!finished.isDone() || nonceFailed) return false;
            for (ExitCheck check : checks) if (check.target != null) return false;
            return true;
        }

        public boolean verifying() { return !finished.isDone() && !timedOut; }

        /** 一个阻塞中的批次即使多次等待超时，也只挂一次迟到刷新。 */
        public void refreshAfterTimeout(Runnable refresh) {
            if (timedOut && refreshPending.compareAndSet(false, true)) finished.thenRun(refresh);
        }

        /** 仅后台线程在所有锁外调用。新旧目标共享一次预算，涵盖正常收尾的两次 300ms 暂停。 */
        public boolean awaitConfirmed() {
            try {
                finished.get(1_500, TimeUnit.MILLISECONDS);
                return confirmed();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException | TimeoutException ignored) {
            }
            timedOut = true;
            return false;
        }
    }

    /** 同一代的运行状态、停止意图与退出核对。新一轮准备只取代展示，不丢掉待核对目标。 */
    public record Status(HelperRound.View round, boolean userStopped, StopResult manualStop) {}

    public synchronized Status status() {
        HelperRound.View view = round.view();
        return new Status(view, userStopped, view.generation == manualStopGeneration ? lastStop : null);
    }

    public StopResult stopAsync() { return stopAsync(false); }

    /** 解除与手动停止可能同时发生。已发过销毁的只复查死亡，不重复发命令。 */
    public StopResult stopForUnpair() { return stopAsync(true); }

    /** 立即作废本轮，异步销毁。摘下时就发布结果句柄，避免并发 stop 看到空槽误报完成。 */
    private StopResult stopAsync(boolean unpair) {
        Set<Peer> targets = Collections.newSetFromMap(new IdentityHashMap<>());
        List<ExitCheck> start = new ArrayList<>();
        try {
            synchronized (this) {
                if (peer != null) targets.add(peer);
                if (pendingResume != null) targets.add(pendingResume.peer);
                if (launchHandoff != null) targets.add(launchHandoff.peer);
                StopResult result = stopBatchLocked(targets, start, unpair);
                lastStop = result;
                userStopped = true;
                deferred = false;
                round.stop();
                manualStopGeneration = unpair ? -1 : round.generation();
                cancelPending();
                dropPeerLocked();
                pendingResume = null;
                clearLaunchLocked();
                // 集成检视 A6：在锁里作废口令，和尝试在锁里签发口令互斥
                try {
                    env.forgetNonces();
                } catch (RuntimeException e) {
                    result.nonceFailed = true;
                    AdbLog.w(TAG, "作废交接口令失败，仍尝试让助手退出", e);
                }
                notifyAll();
                changed(result.checks.isEmpty() ? "已停止（手里没有助手）" : "正在核对助手退出");
                return result;
            }
        } finally {
            // 监听器抛出也不能跳过销毁。锁外只用已摘下的对象。
            for (ExitCheck check : start) destroyAsync(check.target, "stop()", check);
        }
    }

    /** 进行中的一批由所有调用方共享。只有已结束且仍未确认的目标才发起复查。 */
    private StopResult stopBatchLocked(Set<Peer> targets, List<ExitCheck> start, boolean unpair) {
        List<ExitCheck> checks = new ArrayList<>();
        if (lastStop != null) {
            boolean running = !lastStop.finished.isDone();
            if (running && targets.isEmpty()) return lastStop;
            for (ExitCheck old : lastStop.checks) {
                Peer p = old.target;
                if (p == null) continue;
                if (running) {
                    checks.add(old);
                    targets.remove(p);
                } else if (!targets.contains(p)) {
                    start.add(new ExitCheck(p, unpair ? ExitAction.RECHECK : ExitAction.RETRY));
                }
            }
        }
        for (Peer p : targets) start.add(new ExitCheck(p, ExitAction.DESTROY));
        checks.addAll(start);
        StopResult result = new StopResult(checks);
        if (lastStop != null && userStopped) result.nonceFailed = lastStop.nonceFailed;
        return result;
    }

    /** 每次广播或定时任务各有一份凭据，按绝对时间截止，可独立撤销。 */
    public AdbdGate.Ticket openWindow(String who, long untilElapsed) { return gate.open(who, untilElapsed); }

    /** 撤销这一份凭据（广播结束、onStopJob）：排着的等待和后续候选不再开始，已开始的握手让它做完。 */
    public void closeWindow(AdbdGate.Ticket t) {
        Link l;
        Traversal tr;
        synchronized (this) {
            // 撤票、接收交接和等待在同一把锁内判定，不能用旧预算。
            gate.close(t);
            notifyAll();
            l = launchLink;
            tr = launchTr;
        }
        // 夜间复检 Major 1：正在开启动流、写口令时撤票，剩下的不够盯完确认就当场关流（不等启动时定的计时器）
        if (l != null && tr != null && tr.budget() < AdbdGate.CONFIRM_NEED_MS) {
            synchronized (this) {
                if (launchLink != l) return;
            }
            AdbLog.i(TAG, "起助手时凭据被撤销、剩余时间不够了：关掉启动流");
            l.close();
        }
    }

    /** 剩余可用时间（前台、投屏中不限）。 */
    long budget() { return gate.budget(env.elapsed(), env.foreground(), inCast); }

    /** 多行状态文本（调试页）。 */
    public synchronized String describe() {
        return "状态：" + state() + (detail.isEmpty() ? "" : "（" + detail + "）") + "\n"
                + round + "\n助手 pid：" + helperPid() + "\n闸门：握手连续失败 " + gate.handshakeFailures()
                + " 次，退避还剩 " + gate.backoffLeft(env.elapsed()) + " ms\n投屏中：" + inCast
                + "；用户停了：" + userStopped + "；推迟中：" + deferred + "\n手填端口："
                + (manualPort == null ? "无" : manualPort) + "；命令变体：" + variant;
    }

    /** SKIPPED 未连接，不按失败节流。PREPARING 由引擎等本轮结算再判断。 */
    public enum Touch { CONNECTED, FAILED, SKIPPED, PREPARING }

    /** 续期共用闸门和握手锁，阻塞调用。 */
    public Touch touchAdbd() throws InterruptedException {
        if (!env.supported() || !env.paired()) return Touch.SKIPPED;
        if (round.preparing()) return Touch.PREPARING;
        Link link;
        try {
            link = connectLocked(AdbdGate.TOUCH_NEED_MS);
        } catch (AdbConnectionException | AdbKeyUnreadableException e) {
            if (e instanceof AdbConnectionException c && c.reason == AdbConnectionException.Reason.ABORTED) {
                AdbLog.i(TAG, "静默续期没去连：" + e.getMessage());
                return Touch.SKIPPED;
            }
            AdbLog.w(TAG, "静默续期没连上：" + e.getMessage());
            return Touch.FAILED;
        }
        // 集成检视 A1 / 复检 F2：connectLocked 只返回确认过身份的对端（假冒的端口连上了不算）
        link.close();
        return Touch.CONNECTED;
    }

    /** 仅 debug 的固定只读命令，阻塞调用。 */
    public String debugRead(String which, long timeoutMs) throws IOException, InterruptedException {
        String cmd = switch (which) {
            case "read_timeout" -> "settings get global adb_allowed_connection_time";
            case "dumpsys_adb" -> "dumpsys adb";
            case "id" -> "id";
            default -> throw new IOException("不认识的命令：" + which);
        };
        if (!env.debuggable()) throw new IOException("只在 debug 构建可用");
        if (!env.paired()) throw new IOException("还没配对");
        Link link;
        try {
            link = connectLocked(AdbdGate.TOUCH_NEED_MS);
        } catch (AdbKeyUnreadableException e) {
            throw new IOException("配对钥匙读不出来", e);
        }
        // connectLocked 已确认对端身份（复检 F2）
        try {
            return link.run(cmd, timeoutMs);
        } finally {
            link.close();
        }
    }

    // ---- hub 回调 ----

    private record Handoff(Peer peer, int pid) {}

    /**
     * provider 的 Binder 线程。启动口令仅限本轮等待中的尝试；resume 在准备中暂存，空闲、退避或失败时立即认领。
     * 确认中或就绪时只允许同一助手续领口令。返回 false 时 hub 拒绝交接，助手自行退出。
     */
    @Override
    public boolean onHandoff(IVdService service, int pid, int uid, boolean resumed, String nonce,
            VdHelperHub.Commit commit) {
        return handoff(service, pid, resumed, nonce, true, commit);
    }

    /** 单测用：不经 hub、不核对是哪一枚启动口令（口令照常算用掉）。 */
    boolean onHandoff(IVdService service, int pid, int uid, boolean resumed) {
        return handoff(service, pid, resumed, null, false, () -> "test-next");
    }

    /** 持锁核对本轮 launchNonce，commit 消费并换发 resume 成功后才改状态。 */
    private boolean handoff(IVdService service, int pid, boolean resumed, String nonce, boolean checkNonce,
            VdHelperHub.Commit commit) {
        Peer p = peers.wrap(service);
        // 前台状态是跨进程问的，不拿着本对象的锁问；凭据的有效性在锁里看（和撤票互斥的判定在锁里做）
        boolean fg = env.foreground();
        synchronized (this) {
            notifyAll();
            if (userStopped) {
                AdbLog.i(TAG, "用户停了助手时有助手来交接（pid " + pid + "），不收");
                return false;
            }
            HelperRound.Phase ph = round.phase();
            if (!resumed) {
                boolean waiting = launchGen >= 0 && round.current(launchGen) && launchHandoff == null
                        && (ph == HelperRound.Phase.LAUNCHING
                        || ph == HelperRound.Phase.WAITING_HANDOFF && env.elapsed() < launchHandoffUntil);
                if (!waiting) {
                    AdbLog.i(TAG, "启动口令来的交接不是当前这一代等的（pid " + pid + "），不收");
                    return false;
                }
                if (pendingResume != null && pendingResumeGen == launchGen) {
                    // 复检 F7：这一代已经收了旧助手的重新交接，等它被认领；新起的这个不收（它收到拒绝自己退出），两边只成一个
                    AdbLog.i(TAG, "这一代已收到重新交接，启动口令来的交接（pid " + pid + "）不收");
                    return false;
                }
                if (checkNonce && (nonce == null || !nonce.equals(launchNonce))) {
                    AdbLog.i(TAG, "启动口令不是这一代签发的那枚（pid " + pid + "），不收");
                    return false;
                }
                // 剩余预算不够确认就拒绝，不消费口令。扫码成功的第一轮不限。
                if (launchTr != null && launchTr.budgetAt(fg) < confirmNeedMs()) {
                    AdbLog.i(TAG, "剩余时间不够盯完确认（凭据到期或被撤销），启动口令来的交接（pid " + pid + "）不收");
                    return false;
                }
                if (!consumed(commit, pid)) return false;
                launchHandoff = new Handoff(p, pid);
                return true;
            }
            switch (ph) {
                case CONNECTING, LAUNCHING, WAITING_HANDOFF:
                    if (round.adoptedGeneration(round.generation())) break;
                    if (launchHandoff != null && launchGen >= 0 && round.current(launchGen)) {
                        // 复检 F7：这一代新起的助手已经交接成功，旧助手的 resume 不收，免得两次交接都回成功
                        AdbLog.i(TAG, "这一代已收到新助手的交接，重新交接（pid " + pid + "）不收");
                        return false;
                    }
                    if (!consumed(commit, pid)) return false;
                    AdbLog.i(TAG, "准备中收到助手的重新交接（pid " + pid + "），交给正在跑的尝试认领");
                    pendingResume = new Handoff(p, pid);
                    pendingResumeGen = round.generation();
                    return true;
                case HOLDING, CONFIRMING, READY:
                    if (peer != null && pid == helperPid) {
                        // 同一个助手又来一次（它以为镜投重启了）：回成功让它拿到新 resume 口令，别的不动
                        AdbLog.i(TAG, "当前助手又来交接（pid " + pid + "），照旧");
                        return consumed(commit, pid);
                    }
                    AdbLog.i(TAG, "已有助手（" + ph + "）时又有别的助手来重新交接（pid " + pid + "），不收");
                    return false;
                default:
                    break;
            }
            if (round.confirming() || ph == HelperRound.Phase.READY) return false;
            if (!consumed(commit, pid)) return false;
            AdbLog.i(TAG, "助手主动来交接（pid " + pid + "，镜投重启后重新交接？）");
            adoptLocked(new Handoff(p, pid), "助手主动交接（pid " + pid + "），确认中");
            return true;
        }
    }

    /** 持锁调用：用掉口令；口令已失效（被别的交接用掉、被 forget）就不收。 */
    private boolean consumed(VdHelperHub.Commit commit, int pid) {
        if (commit.consume() != null) return true;
        AdbLog.i(TAG, "交接的口令已失效（pid " + pid + "），不收");
        return false;
    }

    /** 持锁调用：认领一次交接（换代、记下助手、安排确认）。 */
    private void adoptLocked(Handoff h, String why) {
        cancelPending();
        int g = round.adopt(env.elapsed());
        Peer old = peer;
        setPeerLocked(h.peer, g, h.pid);
        if (old != null && old != h.peer) destroyAsync(old, "换成了重新交接的助手");
        clearLaunchLocked();
        pendingResume = null;
        confirmer.submit(() -> confirmAdopted(g, h.peer, why));
    }

    /** 各检查点和失败结算时都先认领本轮已接受的 resume，不能留下无主的助手。 */
    private synchronized boolean claimPending(int g, String why) {
        return pendingResume != null && round.current(g) && claimResumeLocked(g, why, false);
    }

    /** 调用方已复核轮次。放弃本次尝试前也要认领同代交接。 */
    private boolean claimResumeLocked(int g, String why, boolean discarding) {
        if (pendingResume == null || pendingResumeGen != g) return false;
        Handoff h = pendingResume;
        pendingResume = null;
        String pid = "（pid " + h.pid + "）";
        adoptLocked(h, discarding ? why + "；但已收到助手的重新交接" + pid + "，认领它" : why + pid + "，确认中");
        return true;
    }

    // ---- 后台线程 ----

    private void runAttempt(int g) { runAttempt(g, false); }

    private void runAttempt(int g, boolean qrPaired) {
        synchronized (this) {
            if (!round.current(g)) return;
        }
        try {
            attemptOnce(g, qrPaired);
        } finally {
            synchronized (this) {
                if (launchGen == g) clearLaunchLocked();
            }
        }
    }

    private void attemptOnce(int g, boolean qrPaired) {
        long t0 = env.elapsed();
        int n = round.attempt();
        String tag = "第 " + n + " 次";
        Traversal tr = new Traversal(AdbdGate.LAUNCH_NEED_MS, tag, qrPaired);
        try {
            if (claimPending(g, tag + "：开始前已收到助手的重新交接")) return;
            if (!env.paired()) {
                fail(g, FailCause.UNPAIRED, tag + "：还没配对，不握手");
                return;
            }
            // 检视 M2：镜投刚起来、可能有活着的助手时，先给它的重新交接留一点时间
            if (n == 1 && env.mayResume()) {
                long left = RESUME_GRACE_MS - env.processAge();
                if (left > 0) waitFor(g, env.elapsed() + left, null);
                if (claimPending(g, tag + "：宽限内收到助手的重新交接")) return;
            }
            if (!round.current(g)) return;
            AdbdGate.Verdict v = tr.check();
            if (v == AdbdGate.Verdict.BACKOFF) {
                long wait = gate.backoffLeft(env.elapsed());
                AdbLog.i(TAG, tag + "：握手退避中，等 " + wait + " ms");
                waitFor(g, env.elapsed() + wait, null);
                if (claimPending(g, tag + "：退避期间收到交接")) return;
                v = tr.check();
            }
            if (v == AdbdGate.Verdict.NO_WINDOW) {
                defer(g, tag + "：镜投在后台、剩余时间不够，推迟到下次打开镜投");
                return;
            }
            if (!round.to(g, HelperRound.Phase.CONNECTING)) return;
            changed(tag + "：连本机 adbd");
            Link link;
            try {
                link = connectLocked(tr);
            } catch (AdbConnectionException e) {
                if (e.reason == AdbConnectionException.Reason.UNAUTHORIZED) {
                    // 复检 F4：只有已确认过的 adbd（证书等于固定的指纹）用证书类告警明确拒绝，才推出配对被收回
                    if (tr.trustedRejection) {
                        fail(g, FailCause.REVOKED, tag + "：已确认过的 adbd 明确拒绝了钥匙，配对失效");
                    } else {
                        fail(g, FailCause.CONNECT_FAILED, tag + "：有端口拒绝了连接，但对端身份没确认过，不算配对失效");
                    }
                    return;
                }
                if (e.reason != AdbConnectionException.Reason.ABORTED) throw e;
                // 取锁后 / 握手前复核没过（集成检视 A2、A3），或剩余时间不够确认对端
                if (!env.paired()) {
                    fail(g, FailCause.UNPAIRED, tag + "：还没配对，不握手");
                } else if (tr.budgetShort || tr.check() == AdbdGate.Verdict.NO_WINDOW) {
                    defer(g, tag + "：等锁 / 换候选 / 确认对端时剩余时间不够了，推迟到下次打开镜投");
                } else {
                    fail(g, FailCause.CONNECT_FAILED, tag + "：握手退避中，这次不握手");
                }
                return;
            }
            AdbLog.i(TAG, tag + "：连上 adbd（" + link.source() + "），用时 " + (env.elapsed() - t0) + " ms");
            boolean closed = false;
            try {
                if (!round.current(g)) return;
                // 连接期间已经有助手来重新交接了（检视 M2、集成检视 A4）：不再起新的
                if (claimPending(g, tag + "：连接期间收到助手的重新交接，不再起新的")) return;
                // 集成检视 A1 / 复检 F2：对端身份已在 connectLocked 里确认（没通过的候选不会到这里）
                if (!checkNotRoot(g, link, tr)) return;
                // 集成检视 A3：起助手之前再看一次剩余时间，起了就要能盯完 2.5 + 1 秒
                if (tr.budget() < AdbdGate.CONFIRM_NEED_MS) {
                    defer(g, tag + "：连上了但剩余时间不够起助手，推迟到下次打开镜投");
                    return;
                }
                byte[] line;
                synchronized (this) {
                    // 集成检视 A6：口令在锁里、按代次签发；stop 也在锁里作废口令，两者不会交错
                    if (!round.current(g) || userStopped) return;
                    if (pendingResume != null) {
                        Handoff h = pendingResume;
                        pendingResume = null;
                        adoptLocked(h, tag + "：起助手前收到助手的重新交接（pid " + h.pid + "），不再起新的");
                        return;
                    }
                    if (!round.to(g, HelperRound.Phase.LAUNCHING)) return;
                    launchGen = g;
                    launchTr = tr;
                    launchLink = link;
                    launchHandoff = null;
                    launchNonce = env.issueNonce();
                    line = VdHelperHandoff.stdinLine(launchNonce);
                }
                changed(tag + "：起助手");
                // 复检 M1：开流和写口令不超过截止时间（到点关连接）；其间撤票、剩下的不够就当场关（closeWindow，夜间复检 Major 1）
                try {
                    link.launch(env.launchCommand(), line, tr.stepTimeout(LAUNCH_IO_MS));
                } catch (IOException e) {
                    if (round.current(g) && tr.budget() < AdbdGate.CONFIRM_NEED_MS) {
                        defer(g, tag + "：起助手时剩余时间不够了（凭据到期或被撤销），推迟到下次打开镜投");
                        return;
                    }
                    throw e;
                } finally {
                    synchronized (this) {
                        if (launchLink == link) launchLink = null;
                    }
                }
                long nonceAt = env.elapsed();
                long handoffUntil = nonceAt + handoffWaitMs;
                synchronized (this) {
                    if (!round.to(g, HelperRound.Phase.WAITING_HANDOFF)) return;
                    launchHandoffUntil = handoffUntil;
                }
                changed(tag + "：等交接（最多 " + handoffWaitMs / 1000 + " 秒）");
                // 在交接截止前接收同代交接，普通轮次还受凭据截止时间约束。
                Handoff got = waitFor(g, Math.min(handoffUntil, tr.deadline()), tr);
                if (claimPending(g, tag + "：等交接时先收到了旧助手的重新交接")) return;
                if (got == null) {
                    if (!round.current(g)) return;
                    if (tr.budget() < AdbdGate.CONFIRM_NEED_MS) {
                        defer(g, tag + "：交接超时，剩余时间不够再次启动，推迟到下次打开镜投");
                    } else {
                        fail(g, FailCause.NO_HANDOFF, tag + "：" + handoffWaitMs / 1000 + " 秒内没收到交接");
                    }
                    return;
                }
                Peer p = got.peer;
                synchronized (this) {
                    if (!round.handoff(g, env.elapsed())) return;
                    setPeerLocked(p, g, got.pid);
                    clearLaunchLocked();
                }
                if (!linkDeath(g, p)) return;
                AdbLog.i(TAG, tag + "：收到交接 pid " + got.pid + "，用时 " + (env.elapsed() - nonceAt) + " ms，流开着盯 "
                        + round.confirmMs() + " ms");
                changed(tag + "：交接到手，确认中");
                if (!variant.verifyBeforeClose) {
                    link.close(); // debug 对照：一到手就关
                    closed = true;
                }
                int held = awaitPhaseWithin(g, true, tr);
                if (held == OUT_OF_BUDGET) {
                    defer(g, tag + "：流开着盯的时候剩余时间不够了（凭据到期或被撤销），推迟到下次打开镜投");
                    return;
                }
                if (held != PHASE_DONE) return;
                if (!checkPhase(g, p, true, tag)) return;
            } finally {
                if (!closed) link.close();
            }
            if (!round.streamClosed(g, env.elapsed())) return;
            changed(tag + "：已关连接，再确认一下");
            int confirmed = awaitPhaseWithin(g, false, tr);
            if (confirmed == OUT_OF_BUDGET) {
                defer(g, tag + "：关连接后确认时剩余时间不够了（凭据到期或被撤销），推迟到下次打开镜投");
                return;
            }
            if (confirmed != PHASE_DONE) return;
            Peer p;
            synchronized (this) {
                p = peerGen == g ? peer : null;
            }
            if (p != null && checkPhase(g, p, false, tag)) {
                changed(tag + "：就绪（总用时 " + (env.elapsed() - t0) + " ms）");
            }
        } catch (AdbConnectionException e) {
            if (e.reason == AdbConnectionException.Reason.NOT_LOCAL) {
                fail(g, FailCause.UNSUPPORTED, tag + "：adbd 地址不是本机");
            } else {
                fail(g, FailCause.CONNECT_FAILED, tag + "：连不上 adbd（" + e.reason + "）");
            }
        } catch (AdbKeyUnreadableException e) {
            if (e.temporary) fail(g, FailCause.CONNECT_FAILED, tag + "：钥匙暂时读不出（Keystore 还没就绪？）");
            else fail(g, FailCause.KEY_BAD, tag + "：配对钥匙读不出来");
        } catch (InterruptedException | InterruptedIOException e) {
            AdbLog.i(TAG, tag + "：被中断（停止或换了助手）");
        } catch (IOException e) {
            fail(g, FailCause.OTHER, tag + "：adb 流出错：" + e);
        } catch (RuntimeException e) {
            fail(g, FailCause.OTHER, tag + "：意外错误：" + e);
        }
    }

    /** 一次连接遍历的状态（每次 connectLocked 一份）。 */
    private final class Traversal implements Guard {
        final long needMs;
        final String tag;
        final boolean qrPaired;
        /** 已确认过的 adbd 明确拒绝了钥匙（复检 F4）。 */
        boolean trustedRejection;
        /** 因为剩余时间不够（确认对端、截止时间到）停下。 */
        boolean budgetShort;

        Traversal(long needMs, String tag, boolean qrPaired) {
            this.needMs = needMs;
            this.tag = tag;
            this.qrPaired = qrPaired;
        }

        AdbdGate.Verdict check() {
            return gate.check(env.elapsed(), qrPaired || env.foreground(), inCast, needMs);
        }

        /** 启动流、交接、确认共用预算。扫码成功的第一轮按前台算。 */
        long budget() { return qrPaired ? Long.MAX_VALUE : VdHelperConnector.this.budget(); }

        /** 同 {@link #budget()}，前台状态由调用方先取好（在本对象的锁里用，不在锁里跨进程问前台）。 */
        long budgetAt(boolean foreground) {
            return qrPaired ? Long.MAX_VALUE : gate.budget(env.elapsed(), foreground, inCast);
        }

        /** 这一步最多用多久：不超过 capMs，也不超过到截止时间剩下的（不为负）。 */
        long stepTimeout(long capMs) { return Math.max(0, Math.min(capMs, budget())); }

        @Override
        public long deadline() {
            long b = budget();
            return b == Long.MAX_VALUE ? Long.MAX_VALUE : env.elapsed() + b;
        }

        @Override public boolean later(int port) { return gate.recentlyFailed(port); }

        /** 每端口只握一次。锁内本次遍历产生的退避不拦后续候选，仍检查剩余预算和配对。 */
        @Override
        public void beforeHandshake(int port, AdbConnectPort.Source source) throws AdbConnectionException {
            // 夜间复检 minor 2：清钥匙等握手锁超时或被打断时照样清，已装入旧身份的这次遍历不再拿它去握后面的候选
            if (!env.paired()) {
                throw new AdbConnectionException(AdbConnectionException.Reason.ABORTED,
                        "端口 " + port + " 握手前复核：配对已清掉");
            }
            if (budget() < needMs) {
                budgetShort = true;
                throw new AdbConnectionException(AdbConnectionException.Reason.ABORTED,
                        "端口 " + port + " 握手前复核：剩余时间不够");
            }
        }

        @Override
        public void onFailure(int port, AdbConnectPort.Source source, AdbConnectionException e) {
            if (e.handshakeFailure()) gate.onHandshakeFailed(env.elapsed(), port);
            if (e.reason == AdbConnectionException.Reason.UNAUTHORIZED && e.definite && e.peerCert != null
                    && e.peerCert.equals(env.pinnedPeer())) {
                trustedRejection = true;
            }
        }

        @Override
        public boolean accept(Link link) throws AdbConnectionException, InterruptedException {
            return verifyPeer(link, this);
        }
    }

    private Link connectLocked(long needMs) throws AdbConnectionException, AdbKeyUnreadableException, InterruptedException {
        return connectLocked(new Traversal(needMs, "", false));
    }

    /** 握手单飞，取锁后复核闸门，再由 Guard 逐候选把关。仅身份确认后才清失败计数并更新连接时间。 */
    private Link connectLocked(Traversal tr)
            throws AdbConnectionException, AdbKeyUnreadableException, InterruptedException {
        // 夜间复检 Major 1：排锁时也按剩余时间复核（撤票只唤醒本对象的 monitor，叫不醒排锁的线程），不够就不再等
        while (!handshake.tryLock(LOCK_POLL_MS, TimeUnit.MILLISECONDS)) {
            if (tr.budget() < tr.needMs) {
                tr.budgetShort = true;
                throw new AdbConnectionException(AdbConnectionException.Reason.ABORTED, "等握手锁时剩余时间不够了");
            }
        }
        try {
            if (!env.paired()) throw new AdbConnectionException(AdbConnectionException.Reason.ABORTED, "还没配对");
            AdbdGate.Verdict v = tr.check();
            if (v != AdbdGate.Verdict.GO) {
                if (v == AdbdGate.Verdict.NO_WINDOW) tr.budgetShort = true;
                throw new AdbConnectionException(AdbConnectionException.Reason.ABORTED, "取锁后复核：" + v);
            }
            Link link = adbd.connect(tr);
            gate.onConnected(env.wall());
            markConnected();
            return link;
        } finally {
            handshake.unlock();
        }
    }

    // ---- 集成检视 A1：确认对端是本机的 adbd ----

    /** 确认命令最多等多久（content 命令要起一个 app_process，一般 0.3～1 秒）。 */
    static final long CHALLENGE_TIMEOUT_MS = 5_000;
    /** 命令返回后再等 provider 那边记下结果的时间。 */
    static final long CHALLENGE_SETTLE_MS = 500;
    /** 确认至少要留多少时间（起一次 content 命令）。 */
    static final long CHALLENGE_NEED_MS = 1_500;

    /**
     * 端口来源不能证明身份。只直接信任已固定的指纹；首次或证书变化时必须由对端以 shell uid 2000
     * 经 provider 回答一次性挑战。通过才固定指纹，否则关闭该连接，继续下一候选。
     */
    private boolean verifyPeer(Link link, Traversal tr) throws AdbConnectionException, InterruptedException {
        String key = link.peerKey();
        if (key != null && key.equals(env.pinnedPeer())) return true;
        if (tr.budget() < tr.needMs + CHALLENGE_NEED_MS) {
            link.close();
            tr.budgetShort = true;
            throw new AdbConnectionException(AdbConnectionException.Reason.ABORTED, "对端要先确认身份，剩余时间不够");
        }
        String token = env.issueChallenge();
        if (token == null) {
            link.close();
            AdbLog.w(TAG, tr.tag + "：发不了对端确认口令");
            return false;
        }
        AdbLog.i(TAG, tr.tag + "：端口来自 " + link.source() + "，对端证书" + (env.pinnedPeer() == null ? "未确认过" : "变了")
                + "，先让它回调一次确认身份");
        long t = env.elapsed();
        boolean ok = false;
        try {
            long cmdMs = tr.stepTimeout(CHALLENGE_TIMEOUT_MS);
            try {
                link.run(env.challengeCommand(token), cmdMs);
            } catch (IOException e) {
                AdbLog.w(TAG, tr.tag + "：确认命令出错：" + e.getMessage());
            }
            long end = env.elapsed() + tr.stepTimeout(CHALLENGE_SETTLE_MS);
            ok = env.challengeAnswered(token);
            while (!ok && env.elapsed() < end) {
                Thread.sleep(50);
                ok = env.challengeAnswered(token);
            }
        } finally {
            // 复检 F3：不管答没答上、有没有被中断，这枚口令都作废
            env.cancelChallenge(token);
            if (!ok) link.close();
        }
        if (!ok) {
            AdbLog.w(TAG, tr.tag + "：对端没能以 shell 身份回调（" + (env.elapsed() - t) + " ms），不是本机无线调试，试下一个");
            return false;
        }
        AdbLog.i(TAG, tr.tag + "：对端通过身份确认（" + (env.elapsed() - t) + " ms），固定它的证书");
        if (key != null) env.pinPeer(key);
        return true;
    }

    /** 确认过对端之后才算「连上了本机无线调试」（静默续期用的最近连接时间）。 */
    private void markConnected() {
        Events ev = events;
        if (ev != null) ev.onAdbdConnected(env.wall());
    }

    /** 检视 m14：adbd 以 root 跑（工程机、adb root）时助手会自己退出，直接报环境不支持，不白等 15 秒。 */
    private boolean checkNotRoot(int g, Link link, Traversal tr) throws IOException, InterruptedException {
        synchronized (this) {
            if (rootChecked) return true;
        }
        String out = link.run("id -u", Math.max(1, tr.stepTimeout(3_000))).trim();
        if (out.equals("0")) {
            fail(g, FailCause.UNSUPPORTED, tr.tag + "：adbd 是 root，镜投助手不支持");
            return false;
        }
        synchronized (this) {
            rootChecked = true;
        }
        return true;
    }

    /** 只返回本代启动交接。换代、resume 待认领、超时或预算不足返回 null。宽限和退避只看 deadline。 */
    private Handoff waitFor(int g, long deadline, Traversal watch) throws InterruptedException {
        while (true) {
            // 前台状态锁外查，预算锁内算，与撤票和收下交接互斥。
            boolean fg = env.foreground();
            synchronized (this) {
                long b = watch == null ? Long.MAX_VALUE : watch.budgetAt(fg);
                boolean noBudget = b < AdbdGate.CONFIRM_NEED_MS;
                boolean noConfirmBudget = b < confirmNeedMs();
                if (!round.current(g) || pendingResume != null) return null;
                if (launchHandoff != null && launchGen == g) {
                    // 复检 M1：交接到了也要盯得完确认才收；盯不完就不收，由推迟叫它退出（已收的助手单独收尾）
                    return noConfirmBudget ? null : launchHandoff;
                }
                if (noBudget) return null;
                long left = deadline - env.elapsed();
                if (left <= 0) return null;
                wait(Math.min(left, 250));
            }
        }
    }

    /** 主动交接的助手：盯满确认时长，到点 ping 同一代 Binder。 */
    private void confirmAdopted(int g, Peer p, String why) {
        try {
            if (!linkDeath(g, p)) return;
            changed(why);
            if (awaitAdopted(g) && checkPhase(g, p, false, null)) changed("助手主动重新交接，就绪");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private synchronized boolean awaitAdopted(int g) throws InterruptedException {
        long left;
        while ((left = round.confirmWait(g, env.elapsed())) > 0) wait(left);
        return left == 0;
    }

    /** 锁外 ping 同一助手，锁内按代次结算。主动交接没有尝试标签，只走确认段。 */
    private boolean checkPhase(int g, Peer p, boolean hold, String tag) {
        boolean alive = p.ping();
        synchronized (this) {
            HelperRound.Decision d = hold ? round.hold(g, env.elapsed(), alive) : round.confirm(g, env.elapsed(), alive);
            if (d != null) {
                String failure = tag == null ? "主动交接的助手没站住" : tag + (hold ? "：流开着时助手就停了" : "：关连接后助手停了");
                decideLocked(g, d, failure);
                return false;
            }
        }
        return hold ? round.heldOk(g) : round.phase() == HelperRound.Phase.READY && round.current(g);
    }

    static final int PHASE_DONE = 1;
    static final int PHASE_LOST = 0;
    static final int OUT_OF_BUDGET = -1;
    /** 盯确认时额外留的余量（ping、跨进程问前台）。 */
    static final long CONFIRM_SLACK_MS = 300;
    /** 排握手锁时多久复核一次剩余时间。 */
    static final long LOCK_POLL_MS = 100;

    /** 收下一次启动口令来的交接至少要剩多少时间：盯完确认的两段加余量。 */
    private long confirmNeedMs() { return round.confirmMs() + round.postCloseMs() + CONFIRM_SLACK_MS; }

    /** 每次唤醒在锁外复核预算（问前台需 IPC）。最多等 250 ms，撤票时立即唤醒。 */
    private int awaitPhaseWithin(int g, boolean hold, Traversal tr) throws InterruptedException {
        while (true) {
            long b = tr.budget();
            synchronized (this) {
                long left = hold ? round.holdWait(g, env.elapsed()) : round.confirmWait(g, env.elapsed());
                if (left < 0) return PHASE_LOST;
                long need = left + (hold ? round.postCloseMs() : 0);
                if (b != Long.MAX_VALUE && b <= need) return OUT_OF_BUDGET;
                if (left == 0) return PHASE_DONE;
                wait(Math.min(left, 250));
            }
        }
    }

    private boolean samePeerLocked(int g, Peer p) { return peer == p && peerGen == g; }

    /**
     * 锁外登记，不能拿着连接器锁等 Peer。登记返回前就可能收到死亡通知，或被 stop 换代。
     * 成功后在同一把锁里复核并发布；同代重试也会换助手，不能只认代次。
     */
    private boolean linkDeath(int g, Peer p) {
        synchronized (this) {
            if (!samePeerLocked(g, p)) return false;
        }
        boolean linked;
        try {
            linked = p.linkToDeath(() -> onDied(g, p, false));
        } catch (RuntimeException e) {
            // 与已死返回 false 不同，登记异常时助手可能还活着，不能留着无人看管。
            AdbLog.w(TAG, "登记助手死亡通知失败", e);
            onDied(g, p, true);
            return false;
        }
        if (!linked) {
            onDied(g, p, false);
            return false;
        }
        synchronized (this) {
            if (samePeerLocked(g, p)) {
                peerLinked = true;
                return true;
            }
        }
        // 登记中就被撤掉了，dropPeerLocked 没接手这次登记，由登记线程自己注销。
        p.unlink();
        return false;
    }

    /** 助手 Binder 死了（binder 线程），或登记失败（连接 / 确认线程）。 */
    private void onDied(int g, Peer p, boolean registrationError) {
        HelperRound.Lost lost;
        int pid;
        int shortLives;
        int genAtLoss;
        synchronized (this) {
            if (!samePeerLocked(g, p)) return;
            notifyAll();
            pid = helperPid;
            Object r = round.died(g, env.elapsed());
            if (r == null) return;
            if (registrationError) destroyAsync(p, "无法登记死亡通知");
            if (r instanceof HelperRound.Decision decision) {
                decideLocked(g, decision, "确认前助手断开（pid " + pid + "）：起来又停了");
                return;
            }
            dropPeerLocked();
            lost = (HelperRound.Lost) r;
            shortLives = round.shortLives();
            genAtLoss = round.generation();
        }
        AdbLog.w(TAG, "助手死亡，就绪后 " + lost.upMs / 1000 + " 秒（pid " + pid + "，连续短命 " + shortLives + " 次）");
        Events ev = events;
        HelperRound.AfterLost what = ev != null ? ev.onLost(lost.upMs, shortLives)
                : HelperRound.afterLost(inCast, env.foreground(), shortLives);
        synchronized (this) {
            // 复检 F7：按死亡时的代次结算；锁外算 onLost 期间已经开了新一轮就什么都不动（不取消新一轮的任务）
            // 就绪后丢了：投屏中立刻重启的这一轮可以乐观恢复（交接后先给投屏暂用，确认照常）
            watchdogLocked(what, genAtLoss, shortLives, "助手死亡", true);
        }
    }

    private boolean idleLocked(int g) { return round.current(g) && round.phase() == HelperRound.Phase.IDLE; }

    /** 延时到点复核代次、停止意图和前台状态。只有就绪后丢失且仍在投屏才立刻乐观恢复。 */
    private void watchdogLocked(HelperRound.AfterLost what, int genAtLoss, int shortLives, String why,
            boolean afterReady) {
        if (userStopped) return;
        if (!idleLocked(genAtLoss)) {
            AdbLog.i(TAG, why + "：期间已经开了新一轮（" + round.phase() + "），旧事件不动它");
            return;
        }
        if (what == HelperRound.AfterLost.RESTART_NOW && castLeases == 0) {
            // DAY2 检视 Major 2：锁外算 onLost 时还在投屏，到这里投屏已经停了（停止和助手死亡交错）→ 不乐观，按不在投屏的规则
            what = HelperRound.afterLost(false, env.foreground(), shortLives);
            AdbLog.i(TAG, why + "：复核时已不在投屏（停止投屏和助手死亡交错），不立刻重启，按不在投屏处理 → " + what);
        }
        switch (what) {
            case RESTART_NOW -> {
                changed(why + "，投屏中，立刻重启" + (afterReady ? "（交接后先接上投屏，确认照常）" : ""));
                beginLocked(true, afterReady);
            }
            case RESTART_LATER -> {
                changed(why + "，" + HelperRound.WATCHDOG_DELAY_MS / 1000 + " 秒后重启");
                cancelPending();
                pending = worker.schedule(() -> {
                    boolean fg = env.foreground();
                    synchronized (VdHelperConnector.this) {
                        if (userStopped || !idleLocked(genAtLoss)) return;
                        HelperRound.AfterLost now = HelperRound.afterLost(inCast, fg, shortLives);
                        if (now == HelperRound.AfterLost.WAIT) {
                            changed(why + "：到点时镜投已在后台，等下次要用时再起");
                            return;
                        }
                        beginLocked(false, false);
                    }
                }, HelperRound.WATCHDOG_DELAY_MS, TimeUnit.MILLISECONDS);
            }
            case WAIT -> changed(why + "，不在投屏、镜投在后台：等下次要用时再起");
        }
    }

    private void beginLocked(boolean clearFailed, boolean optimistic) {
        int g = round.begin(clearFailed, env.elapsed(), optimistic);
        if (g < 0) return;
        cancelPending();
        changed("第 1 次：准备");
        pending = worker.submit(() -> runAttempt(g));
    }

    /** 同锁结算，旧失败不能取消新一轮；已有本代 resume 就优先认领。 */
    private synchronized void fail(int g, FailCause cause, String why) {
        if (pendingResume != null && round.current(g) && claimResumeLocked(g, why, true)) return;
        HelperRound.Decision d = round.fail(g, cause);
        if (d != null) decideLocked(g, d, why);
    }

    /** 持锁调用：执行一个失败决定。代次不对什么都不动。 */
    private void decideLocked(int g, HelperRound.Decision d, String why) {
        AdbLog.w(TAG, why + " → " + d);
        Peer kept = peerGen == g ? peer : null;
        if (peerGen == g) dropPeerLocked();
        if (launchGen == g) {
            // 夜间复检 Major 2：已经回了成功、还没认领的新助手（比如启动流随后出错）叫它退出，不只是丢掉引用
            Peer orphan = launchHandoff != null ? launchHandoff.peer : null;
            if (orphan != null && orphan != kept) destroyAsync(orphan, "这一次失败了，已交接但没认领的新助手");
            clearLaunchLocked();
        }
        switch (d.phase) {
            case RETRY_WAIT -> {
                changed(why + "；" + d.delayMs / 1000 + " 秒后第 " + d.nextAttempt + " 次");
                cancelPending();
                pending = worker.schedule(() -> {
                    if (round.retryNow(g)) runAttempt(g);
                }, d.delayMs, TimeUnit.MILLISECONDS);
            }
            case IDLE -> {
                // 主动交接的助手没站住：按看门狗规则决定要不要自己起一个（a1：延时就是延时）
                changed(why);
                HelperRound.AfterLost what = HelperRound.afterLost(inCast, env.foreground(), 0);
                watchdogLocked(what, round.generation(), 0, why, false);
            }
            default -> changed(why);
        }
    }

    /** 窗口不够：这一轮作废，记成推迟，下次 request 补做。 */
    private void defer(int g, String why) {
        Peer stale;
        Peer launched;
        Peer confirming;
        synchronized (this) {
            if (!round.current(g) || !round.preparing() || round.phase() == HelperRound.Phase.RETRY_WAIT) return;
            // 复检 F7：最后一个检查点之后、推迟之前到的 resume 交接已经回了成功：认领它，不推迟、不留无主的待认领
            if (claimResumeLocked(g, why, true)) return;
            // 别的代次留下的（不该有）：它已收到成功回执，叫它退出，不留无主的助手
            stale = pendingResume != null ? pendingResume.peer : null;
            // 与 stop、死亡通知在同一把锁里决定由谁收尾，不能拿着先前的快照再销毁一次。
            confirming = peerGen == g ? peer : null;
            if (confirming != null) dropPeerLocked();
            // 新起的助手已交接成功却要推迟（等交接那里拿到了会先认领，到这里说明没人认领）：同样叫它退出
            launched = launchHandoff != null ? launchHandoff.peer : null;
            pendingResume = null;
            round.stop();
            deferred = true;
            deferCount++;
            clearLaunchLocked();
        }
        if (confirming != null) destroyAsync(confirming, "确认没盯完");
        if (stale != null) destroyAsync(stale, "推迟时还有别的代次待认领的助手");
        if (launched != null && launched != stale) destroyAsync(launched, "推迟时已交接但没认领的新助手");
        AdbLog.i(TAG, why);
        changed(why);
    }

    // ---- 工具 ----

    private void clearLaunchLocked() {
        launchGen = -1;
        launchHandoff = null;
    }

    private void setPeerLocked(Peer p, int g, int pid) {
        if (peer != null) dropPeerLocked();
        peer = p;
        peerGen = g;
        helperPid = pid;
    }

    private void dropPeerLocked() {
        // 只注销已完成的登记。Peer 每次交接单独包装，旧回调即使迟到也过不了 onDied 的身份复核。
        if (peerLinked) worker.execute(peer::unlink);
        peerLinked = false;
        peer = null;
        peerGen = -1;
        helperPid = -1;
    }

    private void changed(String d) {
        State s;
        synchronized (this) {
            detail = d == null ? "" : d;
            s = state();
        }
        AdbLog.i(TAG, "状态 → " + s + "：" + d);
        Events ev = events;
        if (ev != null) ev.onChanged();
        Runnable r = () -> {
            for (Listener l : listeners) l.onHelperState(s, d);
        };
        if (main != null) main.post(r);
        else r.run();
    }

    private void cancelPending() {
        if (pending != null) pending.cancel(false);
        pending = null;
    }

    private void destroyAsync(Peer p, String why) { destroyAsync(p, why, null); }

    private void destroyAsync(Peer p, String why, ExitCheck result) {
        new Thread(() -> {
            boolean exited = false;
            try {
                ExitAction action = result == null ? ExitAction.DESTROY : result.action;
                exited = switch (action) {
                    case DESTROY -> destroyAndCheck(p, why);
                    case RETRY -> p.exited() || destroyAndCheck(p, why);
                    case RECHECK -> p.exited();
                };
            } catch (RuntimeException e) {
                AdbLog.w(TAG, "停止助手失败（" + why + "）", e);
            } finally {
                if (result != null) result.finish(exited);
            }
        }, "镜投-助手停止").start();
    }

    /** 正常退出也可能收不到应答。无论 destroy 如何返回，都要单独核对死亡。 */
    private static boolean destroyAndCheck(Peer p, String why) {
        try {
            p.destroy();
        } catch (RemoteException e) {
            AdbLog.d(TAG, "助手退出未收到应答（" + why + "）");
        }
        boolean exited = p.exited();
        if (!exited) AdbLog.w(TAG, "未确认助手退出（" + why + "）");
        return exited;
    }

    // ---- 真实实现 ----

    /** 镜投自己的签名证书指纹（助手每次交接前拿它核对镜投没被换包）。 */
    @SuppressWarnings("deprecation")
    static String ownCertPin(Context app) {
        try {
            PackageInfo pi = app.getPackageManager().getPackageInfo(app.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
            SigningInfo si = pi.signingInfo;
            List<byte[]> signers = new ArrayList<>();
            if (si != null && si.getApkContentsSigners() != null) {
                for (Signature s : si.getApkContentsSigners()) signers.add(s.toByteArray());
            }
            String pin = VdHelperHandoff.certPin(signers);
            if (pin == null) throw new IllegalStateException("读不出自己的签名证书");
            return pin;
        } catch (PackageManager.NameNotFoundException e) {
            throw new IllegalStateException("找不到自己的包信息", e);
        }
    }

    private static final class AndroidEnv implements Env {
        private final Context app;
        private String certPin;

        AndroidEnv(Context context) {
            app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        }

        @Override public boolean supported() { return AndroidAdb.supported(); }
        @Override public boolean paired() { return AndroidAdb.paired(app); }

        @Override
        public boolean foreground() {
            ActivityManager.RunningAppProcessInfo info = new ActivityManager.RunningAppProcessInfo();
            ActivityManager.getMyMemoryState(info);
            return info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE;
        }

        @Override public long elapsed() { return SystemClock.elapsedRealtime(); }
        @Override public long wall() { return System.currentTimeMillis(); }
        @Override public long processAge() { return SystemClock.elapsedRealtime() - Process.getStartElapsedRealtime(); }

        @Override
        public synchronized String launchCommand() {
            if (certPin == null) certPin = ownCertPin(app);
            return VdHelperHandoff.command(VdHelperConnector.get(app).variant(), app.getApplicationInfo().sourceDir,
                    app.getPackageName(), Process.myUid(), certPin);
        }

        @Override public String issueNonce() { return VdHelperHub.get(app).issueLaunchNonce(); }
        @Override public boolean mayResume() { return VdHelperHub.get(app).mayResume(); }
        @Override public void forgetNonces() { VdHelperHub.get(app).forget(); }

        private android.content.SharedPreferences peerPrefs() {
            return app.getSharedPreferences("vd_helper_peer", Context.MODE_PRIVATE);
        }

        @Override public String pinnedPeer() { return peerPrefs().getString("adbd_cert", null); }

        @Override
        public void pinPeer(String sha256) {
            if (!peerPrefs().edit().putString("adbd_cert", sha256).commit()) AdbLog.w(TAG, "对端证书指纹没写进去");
        }

        @Override public String issueChallenge() { return VdHelperHub.get(app).issueChallenge(); }

        @Override
        public String challengeCommand(String token) {
            return VdHelperHandoff.verifyCommand(app.getPackageName(), Process.myUid() / 100_000, token);
        }

        @Override public boolean challengeAnswered(String token) { return VdHelperHub.get(app).challengeAnswered(token); }
        @Override public void cancelChallenge(String token) { VdHelperHub.get(app).cancelChallenge(token); }

        @Override
        public boolean debuggable() {
            return (app.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        }
    }

    private static final class RealAdbd implements Adbd {
        private final Context app;
        private NsdAdbServiceFinder finder;

        RealAdbd(Context context) {
            app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        }

        private synchronized NsdAdbServiceFinder finder() {
            if (finder == null) finder = new NsdAdbServiceFinder(app);
            return finder;
        }

        /** 沿用 AndroidAdb 端口来源。TCP、TLS 和首包都受截止时间限制，确认后才写缓存。 */
        @Override
        public Link connect(Guard guard) throws AdbConnectionException, AdbKeyUnreadableException, InterruptedException {
            AdbTls tls = AndroidAdb.tls(AndroidAdb.identity(app));
            // 复检 M1：mDNS 的时长在真正轮到它时按那一刻的剩余时间算（属性、缓存可能已经花掉一部分）
            AdbConnectPort ports = new AdbConnectPort(AndroidAdb::tlsPortProperty,
                    clampedFinder(finder(), () -> left(guard)), AndroidAdb.portCache(app),
                    () -> VdHelperConnector.get(app).manualPort(), MDNS_MAX_MS);
            return ports.connect((host, p, source) -> {
                long ms = Math.min(CONNECT_TIMEOUT_MS, left(guard));
                if (ms < 200) {
                    throw new AdbConnectionException(AdbConnectionException.Reason.ABORTED, "截止时间到了，端口 " + p + " 不再连");
                }
                try {
                    AdbConnection c = AdbConnection.openWithin(host, p, tls, (int) ms,
                            () -> guard.beforeHandshake(p, source));
                    AdbLog.i(TAG, "已连上本机 adbd，端口 " + p + "（" + source + "），确认对端");
                    return new RealLink(c, source);
                } catch (AdbConnectionException e) {
                    if (e.reason != AdbConnectionException.Reason.ABORTED) guard.onFailure(p, source, e);
                    throw e;
                }
            }, (link, p, source) -> guard.accept(link), guard::later);
        }

        private static long left(Guard guard) {
            long d = guard.deadline();
            if (d == Long.MAX_VALUE) return Long.MAX_VALUE;
            return Math.max(0, d - SystemClock.elapsedRealtime());
        }
    }

    /** 找 mDNS 最多用多久（再按调用那一刻的剩余时间收紧）。 */
    static final long MDNS_MAX_MS = 3_000;

    /** 发现时长以实际调用时剩余时间为上限，不足 200ms 不再开始。 */
    static com.jinyule.mirror.sender.adb.AdbServiceFinder clampedFinder(com.jinyule.mirror.sender.adb.AdbServiceFinder f,
            java.util.function.LongSupplier left) {
        return new com.jinyule.mirror.sender.adb.AdbServiceFinder() {
            @Override
            public java.util.List<Integer> findPorts(String serviceType, long timeoutMs) throws InterruptedException {
                long ms = Math.min(timeoutMs, left.getAsLong());
                if (ms < 200) return java.util.Collections.emptyList();
                return f.findPorts(serviceType, ms);
            }

            @Override
            public java.util.List<Integer> findByName(String serviceType, String name, long timeoutMs, OtherListener others)
                    throws InterruptedException {
                long ms = Math.min(timeoutMs, left.getAsLong());
                if (ms < 200) return java.util.Collections.emptyList();
                return f.findByName(serviceType, name, ms, others);
            }
        };
    }

    private static final class RealLink implements Link {
        private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(
                r -> daemon(r, "镜投-adb计时"));
        private final AdbConnection conn;
        private final AdbConnectPort.Source source;

        RealLink(AdbConnection conn, AdbConnectPort.Source source) {
            this.conn = conn;
            this.source = source;
        }

        @Override public AdbConnectPort.Source source() { return source; }

        @Override public String peerKey() { return conn.peerCertSha256(); }

        @Override
        public String run(String command, long timeoutMs) throws IOException, InterruptedException {
            AtomicBoolean timedOut = new AtomicBoolean();
            ScheduledFuture<?> killer = TIMER.schedule(() -> {
                timedOut.set(true);
                conn.close();
            }, timeoutMs, TimeUnit.MILLISECONDS);
            try {
                byte[] out = conn.exec(command).readAll();
                if (timedOut.get()) throw new IOException("命令超时（" + timeoutMs + " ms）");
                return out == null ? "" : new String(out, StandardCharsets.UTF_8);
            } catch (IOException e) {
                if (timedOut.get()) throw new IOException("命令超时（" + timeoutMs + " ms）", e);
                throw e;
            } finally {
                killer.cancel(false);
            }
        }

        @Override
        public void launch(String command, byte[] stdinLine, long timeoutMs) throws IOException {
            if (timeoutMs <= 0) throw new IOException("截止时间到了，不再起助手");
            AtomicBoolean timedOut = new AtomicBoolean();
            ScheduledFuture<?> killer = TIMER.schedule(() -> {
                timedOut.set(true);
                conn.close();
            }, timeoutMs, TimeUnit.MILLISECONDS);
            try {
                AdbConnection.Stream s = conn.exec(command);
                s.write(stdinLine);
                if (timedOut.get()) throw new IOException("起助手超时（" + timeoutMs + " ms）");
            } catch (IOException e) {
                if (timedOut.get()) throw new IOException("起助手超时（" + timeoutMs + " ms）", e);
                throw e;
            } finally {
                killer.cancel(false);
            }
        }

        @Override public void close() { conn.close(); }
    }

    private static final class RealPeer implements Peer {
        private final IVdService service;
        private IBinder.DeathRecipient recipient;

        RealPeer(IVdService service) {
            this.service = service;
        }

        @Override
        public boolean ping() {
            try {
                return service.asBinder().pingBinder();
            } catch (RuntimeException e) {
                return false;
            }
        }

        @Override
        public synchronized boolean linkToDeath(Runnable onDeath) {
            unlink();
            IBinder.DeathRecipient r = onDeath::run;
            try {
                service.asBinder().linkToDeath(r, 0);
                recipient = r;
                return true;
            } catch (RemoteException e) {
                return false;
            }
        }

        /** 检视 m9：核对完、换代时 unlink，免得死亡通知越积越多。 */
        @Override
        public synchronized void unlink() {
            if (recipient == null) return;
            try {
                service.asBinder().unlinkToDeath(recipient, 0);
            } catch (RuntimeException ignored) {
            }
            recipient = null;
        }

        @Override public void destroy() throws RemoteException { service.destroy(); }

        @Override
        public boolean exited() {
            // ping() 也会把调用异常折成 false。停止需要明确的死亡状态，核对本地 Binder 标志。
            return !service.asBinder().isBinderAlive();
        }

        @Override public IVdService service() { return service; }
    }
}
