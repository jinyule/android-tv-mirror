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
package com.local.mirror.sender.vd;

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

import com.local.mirror.sender.adb.AdbConnection;
import com.local.mirror.sender.adb.AdbConnectPort;
import com.local.mirror.sender.adb.AdbConnectionException;
import com.local.mirror.sender.adb.AdbKeyUnreadableException;
import com.local.mirror.sender.adb.AdbLog;
import com.local.mirror.sender.adb.AndroidAdb;
import com.local.mirror.sender.adb.NsdAdbServiceFinder;
import com.local.mirror.sender.vd.builtin.AdbdGate;
import com.local.mirror.sender.vd.builtin.HelperRound;
import com.local.mirror.sender.vd.builtin.VdBuiltinSnapshot.FailCause;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 经本机无线调试（adbd）起镜投助手、等它交接 Binder、确认它站住了；就绪后它死了按看门狗规则处理。每个进程一份，
 * 是「当前助手」唯一的真相（检视 M2）。状态机在 {@link HelperRound}，这里只做 I/O 和调度。
 *
 * <p>一次尝试：（镜投刚起来、可能有活着的助手时先等 {@link #RESUME_GRACE_MS}）→ 过闸门（{@link AdbdGate}）→ 连本机 adbd
 * （握手锁内，单飞）→ 已有新交接就直接认领、不再起 → exec 启动命令、写一行口令 → 最多等 {@link #HANDOFF_WAIT_MS} 交接 →
 * 流开着盯 2.5 秒、到点 ping → 关连接 → 再盯 1 秒、到点 ping → READY。
 */
public final class VdHelperConnector implements VdHelperHub.Sink {
    private static final String TAG = "镜投.助手连接";
    /** 写完口令后等交接的上限（Mika 同为 15 秒）。 */
    public static final long HANDOFF_WAIT_MS = 15_000;
    /** 镜投进程刚起来时，给还活着的助手主动来重新交接留的时间（检视 M2）。 */
    public static final long RESUME_GRACE_MS = 2_000;
    static final int CONNECT_TIMEOUT_MS = 5_000;

    /** 给调试页看的粗状态（界面用 VdBuiltinSnapshot，不用它）。 */
    public enum State { IDLE, CONNECTING, LAUNCHING, WAITING_HANDOFF, VERIFYING, READY, RETRY_WAIT, FAILED, STOPPED }

    /** 状态变化（主线程）。 */
    public interface Listener {
        void onHelperState(State state, String detail);
    }

    /** 引擎关心的事件（任何线程，实现自己切线程）。 */
    public interface Events {
        /** 状态变了（phase、第几次、确认中、原因都从 {@link #round()} 读）。 */
        void onChanged();

        /** 成功连上本机无线调试（墙上时间，静默续期用）。 */
        void onAdbdConnected(long wallNow);

        /** 就绪后的助手丢了（不是这一轮的失败）；返回看门狗该怎么办。 */
        HelperRound.AfterLost onLost(long upMs, int shortLives);
    }

    // ---- I/O 接缝（单测换成假的）----

    /** 连 adbd。 */
    interface Adbd {
        /** guard：每个候选 TCP 连上后、握手前问一次，失败马上回报（集成检视 A2）。 */
        Link connect(AndroidAdb.ConnectGuard guard)
                throws AdbConnectionException, AdbKeyUnreadableException, InterruptedException;
    }

    /** 一条 adb 连接。 */
    interface Link {
        /** 跑一条短命令，读到关流为止。 */
        String run(String command, long timeoutMs) throws IOException, InterruptedException;

        /** 打开启动流（exec:），写一行口令。 */
        void launch(String command, byte[] stdinLine) throws IOException;

        void close();

        /** 端口从哪来的（集成检视 A1）。 */
        AdbConnectPort.Source source();

        /** 对端 TLS 证书的 SHA-256；拿不到时 null（集成检视 A1）。 */
        String peerKey();
    }

    /** 助手的 Binder。 */
    interface Peer {
        /** 真的发一次事务（不读缓存的存活标志）。 */
        boolean ping();

        /** 登记死亡通知；对方已经死了返回 false。 */
        boolean linkToDeath(Runnable onDeath);

        void unlink();

        void destroy();

        IVdService service();
    }

    interface Peers {
        Peer wrap(IVdService service);
    }

    /** 环境（单测可换）。 */
    interface Env {
        boolean supported();

        boolean paired();

        /** 镜投在前台（可见）。 */
        boolean foreground();

        long elapsed();

        long wall();

        /** 本进程起来到现在多久（毫秒）。 */
        long processAge();

        String launchCommand();

        String issueNonce();

        boolean mayResume();

        void forgetNonces();

        /** release 构建里忽略变体切换。 */
        boolean debuggable();
    }

    /** 只存 Application Context，不会泄漏 Activity。 */
    @SuppressLint("StaticFieldLeak")
    private static VdHelperConnector instance;

    public static synchronized VdHelperConnector get(Context context) {
        if (instance == null) instance = new VdHelperConnector(context);
        return instance;
    }

    private final Handler main;
    private final ScheduledExecutorService worker;
    private final ScheduledExecutorService confirmer;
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
    private volatile boolean inCast;

    // 以下字段由 this 的锁保护
    private String detail = "";
    private boolean userStopped;
    /** 正在跑的尝试的代次（没有时 -1）。 */
    private int attemptGen = -1;
    private java.util.concurrent.Future<?> pending;
    /** 当前代次的助手（交接到手起就有，READY 后就是可用的那个）。 */
    private Peer peer;
    private int peerGen = -1;
    private int helperPid = -1;
    /** hub 每转来一次交接加一；尝试据此认出「新的」交接。 */
    private long handoffSeq;
    private Peer lastHandoff;
    private int lastHandoffPid;
    /** 这个进程里 adbd 是不是 root 已经核过（只核一次）。 */
    private boolean rootChecked;
    /** 窗口不够时推迟的启动：下次 {@link #request} 补做。 */
    private boolean deferred;

    private VdHelperConnector(Context context) {
        this(new AndroidEnv(context), new RealAdbd(context), RealPeer::new, new HelperRound(),
                com.local.mirror.sender.vd.builtin.VdBuiltinLocks.GATE,
                com.local.mirror.sender.vd.builtin.VdBuiltinLocks.HANDSHAKE, HANDOFF_WAIT_MS,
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

    public void addListener(Listener l) {
        listeners.add(l);
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    public void setEvents(Events e) {
        events = e;
    }

    public HelperRound round() {
        return round;
    }

    public AdbdGate gate() {
        return gate;
    }

    /** 投屏那边告诉连接器：有单独投会话在用助手（看门狗、闸门都要知道）。 */
    public void setInCast(boolean on) {
        inCast = on;
    }

    public synchronized boolean userStopped() {
        return userStopped;
    }

    /** 进程重启后恢复「用户停了助手」（持久化在引擎的 prefs 里，检视 M3）。 */
    public synchronized void restoreUserStopped() {
        userStopped = true;
    }

    public synchronized State state() {
        if (userStopped && round.phase() == HelperRound.Phase.IDLE) return State.STOPPED;
        switch (round.phase()) {
            case CONNECTING: return State.CONNECTING;
            case LAUNCHING: return State.LAUNCHING;
            case WAITING_HANDOFF: return State.WAITING_HANDOFF;
            case HOLDING:
            case CONFIRMING: return State.VERIFYING;
            case RETRY_WAIT: return State.RETRY_WAIT;
            case READY: return State.READY;
            case FAILED: return State.FAILED;
            default: return State.IDLE;
        }
    }

    /** READY 时非空。 */
    public synchronized IVdService service() {
        return round.phase() == HelperRound.Phase.READY && peer != null && peerGen == round.generation() ? peer.service() : null;
    }

    public synchronized int helperPid() {
        return round.phase() == HelperRound.Phase.READY ? helperPid : -1;
    }

    /** 有推迟着没做的启动（窗口不够时）。 */
    public synchronized boolean deferred() {
        return deferred;
    }

    public void setManualPort(Integer port) {
        manualPort = port;
        AdbLog.i(TAG, "手填端口：" + (port == null ? "无" : port));
    }

    Integer manualPort() {
        return manualPort;
    }

    /** 换启动命令变体（下一次启动起生效）。只在 debug 构建里生效（检视 m11）。 */
    public void setVariant(VdHelperHandoff.Variant v) {
        if (v == null || !env.debuggable()) return;
        variant = v;
        AdbLog.i(TAG, "启动命令变体改为 " + v);
    }

    public VdHelperHandoff.Variant variant() {
        return variant;
    }

    /** 兼容入口（配对成功后 ENG-B 的协调器调）：等同用户要求准备，清掉这一轮失败。 */
    public void start() {
        request(true, true);
    }

    /**
     * 要求准备助手（幂等）。clearFailed：这一轮已失败时是否清掉重来；user：用户主动（清掉看门狗的短命计数和「用户停了」）。
     */
    public void request(boolean clearFailed, boolean user) {
        if (!env.supported()) {
            synchronized (this) {
                round.stop();
                int g = round.begin(true);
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
            int g = round.begin(clearFailed || deferred);
            if (g < 0) {
                AdbLog.i(TAG, "request：当前 " + round.phase() + "，不重复起");
                return;
            }
            deferred = false;
            cancelPending();
            AdbLog.i(TAG, "request：开始新一轮（" + (user ? "用户" : "自动") + "，变体 " + variant + "）");
            changed("第 1 次：准备");
            pending = worker.submit(() -> runAttempt(g));
        }
    }

    /**
     * 停止（设置页「停止镜投助手」、解除配对）：作废交接口令（检视 M3：手里没有 Binder 时，助手下次来交接也会被拒绝、自己退出），
     * 记「用户停了」，让手里的助手退出。停了以后非用户触发不会再起。
     */
    public void stop() {
        Peer target;
        synchronized (this) {
            userStopped = true;
            deferred = false;
            round.stop();
            cancelPending();
            target = peer != null ? peer : lastHandoff;
            dropPeerLocked();
            lastHandoff = null;
            changed(target != null ? "已让助手退出" : "已停止（手里没有助手）");
            notifyAll();
        }
        env.forgetNonces();
        if (target != null) destroyAsync(target, "stop()");
    }

    /**
     * 引擎在唤醒入口（开机广播、定时任务、填码广播）调：拿一份带绝对截止时间的凭据，until 之前镜投确定不会被冻
     * （集成检视 A3：每次唤醒各自一份，互不覆盖，可单独撤销）。
     */
    public AdbdGate.Ticket openWindow(String who, long untilElapsed) {
        return gate.open(who, untilElapsed);
    }

    /** 撤销这一份凭据（广播结束、onStopJob）：排着的等待和后续候选不再开始，已开始的握手让它做完。 */
    public void closeWindow(AdbdGate.Ticket t) {
        gate.close(t);
        synchronized (this) {
            notifyAll();
        }
    }

    /** 剩余可用时间（前台、投屏中不限）。 */
    long budget() {
        return gate.budget(env.elapsed(), env.foreground(), inCast);
    }

    /** 多行状态文本（调试页）。 */
    public synchronized String describe() {
        StringBuilder sb = new StringBuilder();
        sb.append("状态：").append(state()).append(detail.isEmpty() ? "" : "（" + detail + "）").append('\n');
        sb.append(round).append('\n');
        sb.append("助手 pid：").append(helperPid()).append('\n');
        sb.append("闸门：握手连续失败 ").append(gate.handshakeFailures()).append(" 次，退避还剩 ")
                .append(gate.backoffLeft(env.elapsed())).append(" ms\n");
        sb.append("投屏中：").append(inCast).append("；用户停了：").append(userStopped).append("；推迟中：").append(deferred)
                .append('\n');
        sb.append("手填端口：").append(manualPort == null ? "无" : manualPort).append("；命令变体：").append(variant);
        return sb.toString();
    }

    /** 静默续期那一下的结果（集成检视 a2：推迟、退避和真的连不上分开记）。 */
    public enum Touch {
        CONNECTED,
        /** 真的去连了，没连上。 */
        FAILED,
        /** 没去连：没配对、窗口不够、退避中，或者正在起助手（那一次连接就算续期）。 */
        SKIPPED,
    }

    /**
     * 连一下本机 adbd 就断开（静默续期，#29）。阻塞，不要在主线程调。走同一个闸门和握手锁。
     * 没配对、窗口不够、退避中、正在准备助手都不握手，返回 SKIPPED。
     */
    public Touch touchAdbd() throws InterruptedException {
        if (!env.supported() || !env.paired()) return Touch.SKIPPED;
        if (round.preparing()) return Touch.SKIPPED;
        Link link;
        try {
            link = connectLocked(AdbdGate.TOUCH_NEED_MS);
        } catch (AdbConnectionException e) {
            if (e.reason == AdbConnectionException.Reason.ABORTED) {
                AdbLog.i(TAG, "静默续期没去连：" + e.getMessage());
                return Touch.SKIPPED;
            }
            AdbLog.w(TAG, "静默续期没连上：" + e.getMessage());
            return Touch.FAILED;
        } catch (AdbKeyUnreadableException e) {
            AdbLog.w(TAG, "静默续期没连上：" + e.getMessage());
            return Touch.FAILED;
        }
        link.close();
        return Touch.CONNECTED;
    }

    /**
     * debug 页的一次性只读命令（检视 M1：正式版不开放任意命令；这里只认写死的白名单）。阻塞。
     */
    public String debugRead(String which, long timeoutMs) throws IOException, InterruptedException {
        String cmd;
        switch (which) {
            case "read_timeout": cmd = "settings get global adb_allowed_connection_time"; break;
            case "dumpsys_adb": cmd = "dumpsys adb"; break;
            case "id": cmd = "id"; break;
            default: throw new IOException("不认识的命令：" + which);
        }
        if (!env.debuggable()) throw new IOException("只在 debug 构建可用");
        if (!env.paired()) throw new IOException("还没配对");
        Link link;
        try {
            link = connectLocked(AdbdGate.TOUCH_NEED_MS);
        } catch (AdbKeyUnreadableException e) {
            throw new IOException("配对钥匙读不出来", e);
        }
        try {
            return link.run(cmd, timeoutMs);
        } finally {
            link.close();
        }
    }

    // ---- hub 回调 ----

    /** hub 收下了一个助手（provider 的 binder 线程）：可能是本次尝试起的，也可能是镜投重启后助手主动来的。 */
    @Override
    public void onHandoff(IVdService service, int pid, int uid) {
        Peer p = peers.wrap(service);
        synchronized (this) {
            handoffSeq++;
            lastHandoff = p;
            lastHandoffPid = pid;
            notifyAll();
            if (userStopped) {
                AdbLog.i(TAG, "用户停了助手时有助手来交接（pid " + pid + "），让它退出");
                lastHandoff = null;
                destroyAsync(p, "停止后来交接");
                return;
            }
            HelperRound.Phase ph = round.phase();
            if (attemptGen >= 0 && round.current(attemptGen)
                    && (ph == HelperRound.Phase.CONNECTING || ph == HelperRound.Phase.LAUNCHING
                    || ph == HelperRound.Phase.WAITING_HANDOFF)) {
                return; // 正在跑的尝试自己会认领（检视 M2：CONNECTING / LAUNCHING 阶段到的也认）
            }
            AdbLog.i(TAG, "助手主动来交接（pid " + pid + "，镜投重启后重新交接？）");
            cancelPending();
            int g = round.adopt(env.elapsed());
            Peer old = peer;
            setPeerLocked(p, g, pid);
            // 旧助手会被新的结束；死亡通知按代次过滤，不会触发看门狗
            if (old != null && old != p) old.unlink();
            changed("助手主动交接（pid " + pid + "），确认中");
            confirmer.submit(() -> confirmAdopted(g, p));
        }
    }

    // ---- 后台线程 ----

    private void runAttempt(int g) {
        synchronized (this) {
            if (!round.current(g)) return;
            attemptGen = g;
        }
        try {
            attemptOnce(g);
        } finally {
            synchronized (this) {
                if (attemptGen == g) attemptGen = -1;
            }
        }
    }

    private void attemptOnce(int g) {
        long t0 = env.elapsed();
        int n = round.attempt();
        String tag = "第 " + n + " 次";
        long seqBefore;
        synchronized (this) {
            seqBefore = handoffSeq;
        }
        try {
            if (!env.paired()) {
                fail(g, FailCause.UNPAIRED, tag + "：还没配对，不握手");
                return;
            }
            // 检视 M2：镜投刚起来、可能有活着的助手时，先给它的重新交接留一点时间
            if (n == 1 && env.mayResume()) {
                long left = RESUME_GRACE_MS - env.processAge();
                if (left > 0 && waitForHandoff(g, seqBefore, left)) {
                    claimEarly(g, tag + "：宽限内收到助手的重新交接");
                    return;
                }
            }
            if (!round.current(g)) return;
            AdbdGate.Verdict v = gate.check(env.elapsed(), env.foreground(), inCast, AdbdGate.LAUNCH_NEED_MS);
            if (v == AdbdGate.Verdict.BACKOFF) {
                long wait = gate.backoffLeft(env.elapsed());
                AdbLog.i(TAG, tag + "：握手退避中，等 " + wait + " ms");
                if (waitForHandoff(g, seqBefore, wait)) {
                    claimEarly(g, tag + "：退避期间收到交接");
                    return;
                }
                v = gate.check(env.elapsed(), env.foreground(), inCast, AdbdGate.LAUNCH_NEED_MS);
            }
            if (v == AdbdGate.Verdict.NO_WINDOW) {
                defer(g, tag + "：镜投在后台、剩余时间不够，推迟到下次打开镜投");
                return;
            }
            if (!round.to(g, HelperRound.Phase.CONNECTING)) return;
            changed(tag + "：连本机 adbd");
            Link link;
            try {
                link = connectLocked(AdbdGate.LAUNCH_NEED_MS);
            } catch (AdbConnectionException e) {
                if (e.reason != AdbConnectionException.Reason.ABORTED) throw e;
                // 取锁后 / 握手前复核没过（集成检视 A2、A3）
                if (!env.paired()) {
                    fail(g, FailCause.UNPAIRED, tag + "：还没配对，不握手");
                } else if (gate.check(env.elapsed(), env.foreground(), inCast, AdbdGate.LAUNCH_NEED_MS)
                        == AdbdGate.Verdict.NO_WINDOW) {
                    defer(g, tag + "：等锁 / 换候选时剩余时间不够了，推迟到下次打开镜投");
                } else {
                    fail(g, FailCause.CONNECT_FAILED, tag + "：握手退避中，这次不握手");
                }
                return;
            }
            AdbLog.i(TAG, tag + "：连上 adbd，用时 " + (env.elapsed() - t0) + " ms");
            boolean closed = false;
            try {
                if (!round.current(g)) return;
                // 连接期间已经有助手来交接了（检视 M2）：不再起新的
                if (handoffSince(seqBefore)) {
                    link.close();
                    closed = true;
                    claimEarly(g, tag + "：连接期间收到助手的重新交接，不再起新的");
                    return;
                }
                if (!checkNotRoot(g, link, tag)) return;
                // 集成检视 A3：起助手之前再看一次剩余时间，起了就要能盯完 2.5 + 1 秒
                if (budget() < AdbdGate.CONFIRM_NEED_MS) {
                    defer(g, tag + "：连上了但剩余时间不够起助手，推迟到下次打开镜投");
                    return;
                }
                if (!round.to(g, HelperRound.Phase.LAUNCHING)) return;
                changed(tag + "：起助手");
                link.launch(env.launchCommand(), VdHelperHandoff.stdinLine(env.issueNonce()));
                long nonceAt = env.elapsed();
                if (!round.to(g, HelperRound.Phase.WAITING_HANDOFF)) return;
                changed(tag + "：等交接（最多 " + handoffWaitMs / 1000 + " 秒）");
                if (!waitForHandoff(g, seqBefore, handoffWaitMs, true)) {
                    if (!round.current(g)) return;
                    if (budget() < AdbdGate.CONFIRM_NEED_MS) {
                        defer(g, tag + "：等交接时剩余时间不够了（凭据到期或被撤销），推迟到下次打开镜投");
                    } else {
                        fail(g, FailCause.NO_HANDOFF, tag + "：" + handoffWaitMs / 1000 + " 秒内没收到交接");
                    }
                    return;
                }
                Peer p;
                int pid;
                synchronized (this) {
                    p = lastHandoff;
                    pid = lastHandoffPid;
                    if (!round.handoff(g, env.elapsed())) return;
                    Peer old = peer;
                    setPeerLocked(p, g, pid);
                    if (old != null && old != p) old.unlink();
                }
                AdbLog.i(TAG, tag + "：收到交接 pid " + pid + "，用时 " + (env.elapsed() - nonceAt) + " ms，流开着盯 "
                        + round.confirmMs() + " ms");
                changed(tag + "：交接到手，确认中");
                if (!linkDeath(g, p)) return;
                if (!variant.verifyBeforeClose) {
                    link.close(); // debug 对照：一到手就关
                    closed = true;
                }
                if (!awaitPhaseDeadline(g, true)) return;
                HelperRound.Decision d = round.hold(g, env.elapsed(), p.ping());
                if (d != null) {
                    onDecision(g, d, tag + "：流开着时助手就停了");
                    return;
                }
                if (!round.heldOk(g)) return;
            } finally {
                if (!closed) link.close();
            }
            if (!round.streamClosed(g, env.elapsed())) return;
            changed(tag + "：已关连接，再确认一下");
            if (!awaitPhaseDeadline(g, false)) return;
            Peer p;
            synchronized (this) {
                p = peerGen == g ? peer : null;
            }
            if (p == null) return;
            HelperRound.Decision d = round.confirm(g, env.elapsed(), p.ping());
            if (d != null) {
                onDecision(g, d, tag + "：关连接后助手停了");
                return;
            }
            if (round.phase() == HelperRound.Phase.READY && round.current(g)) {
                changed(tag + "：就绪（总用时 " + (env.elapsed() - t0) + " ms）");
            }
        } catch (AdbConnectionException e) {
            switch (e.reason) {
                case UNAUTHORIZED:
                    fail(g, FailCause.REVOKED, tag + "：TLS 被拒，配对失效");
                    break;
                case NOT_LOCAL:
                    fail(g, FailCause.UNSUPPORTED, tag + "：adbd 地址不是本机");
                    break;
                default:
                    fail(g, FailCause.CONNECT_FAILED, tag + "：连不上 adbd（" + e.reason + "）");
                    break;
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

    /**
     * 共用入口（集成检视 A2）：握手锁内连 adbd（单飞）。取得锁之后先复核配对和闸门（退避、剩余时间），每个候选 TCP
     * 连上后、握手前再复核一次；每次实际开始的握手失败都马上记账。拦下时抛 {@link AdbConnectionException.Reason#ABORTED}。
     */
    private Link connectLocked(long needMs) throws AdbConnectionException, AdbKeyUnreadableException, InterruptedException {
        handshake.lockInterruptibly();
        try {
            if (!env.paired()) throw new AdbConnectionException(AdbConnectionException.Reason.ABORTED, "还没配对");
            AdbdGate.Verdict v = gate.check(env.elapsed(), env.foreground(), inCast, needMs);
            if (v != AdbdGate.Verdict.GO) {
                throw new AdbConnectionException(AdbConnectionException.Reason.ABORTED, "取锁后复核：" + v);
            }
            Link link = adbd.connect(new AndroidAdb.ConnectGuard() {
                @Override
                public void beforeHandshake(int port, AdbConnectPort.Source source) throws AdbConnectionException {
                    AdbdGate.Verdict w = gate.check(env.elapsed(), env.foreground(), inCast, needMs);
                    if (w != AdbdGate.Verdict.GO) {
                        throw new AdbConnectionException(AdbConnectionException.Reason.ABORTED,
                                "端口 " + port + " 握手前复核：" + w);
                    }
                }

                @Override
                public void onFailure(int port, AdbConnectPort.Source source, AdbConnectionException e) {
                    if (e.handshakeFailure()) gate.onHandshakeFailed(env.elapsed());
                }
            });
            long wall = env.wall();
            gate.onConnected(wall);
            Events ev = events;
            if (ev != null) ev.onAdbdConnected(wall);
            return link;
        } finally {
            handshake.unlock();
        }
    }

    /** 检视 m14：adbd 以 root 跑（工程机、adb root）时助手会自己退出，直接报环境不支持，不白等 15 秒。 */
    private boolean checkNotRoot(int g, Link link, String tag) throws IOException, InterruptedException {
        synchronized (this) {
            if (rootChecked) return true;
        }
        String out = link.run("id -u", 3_000).trim();
        if (out.equals("0")) {
            fail(g, FailCause.UNSUPPORTED, tag + "：adbd 是 root，镜投助手不支持");
            return false;
        }
        synchronized (this) {
            rootChecked = true;
        }
        return true;
    }

    /** 等到比 seqBefore 新的交接；代次变了或超时返回 false。 */
    private boolean waitForHandoff(int g, long seqBefore, long ms) throws InterruptedException {
        return waitForHandoff(g, seqBefore, ms, false);
    }

    /**
     * 同上；watchBudget 为真时剩余时间不够盯完确认（凭据到期或被撤销，集成检视 A3）也提前返回 false。
     */
    private boolean waitForHandoff(int g, long seqBefore, long ms, boolean watchBudget) throws InterruptedException {
        long deadline = env.elapsed() + ms;
        while (true) {
            // 剩余时间要问前台状态（跨进程），不拿着本对象的锁问
            if (watchBudget && budget() < AdbdGate.CONFIRM_NEED_MS) {
                synchronized (this) {
                    return handoffSeq > seqBefore && lastHandoff != null && round.current(g);
                }
            }
            synchronized (this) {
                if (!round.current(g)) return false;
                if (handoffSeq > seqBefore && lastHandoff != null) return true;
                long left = deadline - env.elapsed();
                if (left <= 0) return false;
                wait(Math.min(left, 250));
            }
        }
    }

    private synchronized boolean handoffSince(long seqBefore) {
        return handoffSeq > seqBefore && lastHandoff != null;
    }

    /** 尝试还没起助手，就有助手来交接了：认领它（同主动交接，确认后就绪）。 */
    private void claimEarly(int g, String why) {
        Peer p;
        int pid;
        int ng;
        synchronized (this) {
            if (!round.current(g)) return;
            p = lastHandoff;
            pid = lastHandoffPid;
            ng = round.adopt(env.elapsed());
            setPeerLocked(p, ng, pid);
        }
        AdbLog.i(TAG, why + "（pid " + pid + "）");
        changed(why + "，确认中");
        confirmAdopted(ng, p);
    }

    /** 主动交接的助手：盯满确认时长，到点 ping 同一代 Binder。 */
    private void confirmAdopted(int g, Peer p) {
        try {
            if (!linkDeath(g, p)) return;
            if (!awaitPhaseDeadline(g, false)) return;
            HelperRound.Decision d = round.confirm(g, env.elapsed(), p.ping());
            if (d != null) {
                onDecision(g, d, "主动交接的助手没站住");
                return;
            }
            if (round.phase() == HelperRound.Phase.READY && round.current(g)) changed("助手主动重新交接，就绪");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 盯到这一段到点（hold = HOLDING 段，否则 CONFIRMING 段）；期间死了或换代返回 false。 */
    private boolean awaitPhaseDeadline(int g, boolean hold) throws InterruptedException {
        synchronized (this) {
            while (true) {
                long left = hold ? round.holdWait(g, env.elapsed()) : round.confirmWait(g, env.elapsed());
                if (left < 0) return false;
                if (left == 0) return true;
                wait(left);
            }
        }
    }

    private boolean linkDeath(int g, Peer p) {
        if (p.linkToDeath(() -> onDied(g, p))) return true;
        onDied(g, p);
        return false;
    }

    /** 助手 Binder 死了（binder 线程）。 */
    private void onDied(int g, Peer p) {
        Object r;
        int pid;
        synchronized (this) {
            notifyAll();
            if (peer != p || peerGen != g) return;
            pid = helperPid;
            r = round.died(g, env.elapsed());
            if (r == null) return;
            if (r instanceof HelperRound.Lost) dropPeerLocked();
        }
        if (r instanceof HelperRound.Decision) {
            onDecision(g, (HelperRound.Decision) r, "确认前助手断开（pid " + pid + "）：起来又停了");
            return;
        }
        long up = ((HelperRound.Lost) r).upMs;
        int shortLives = round.shortLives();
        AdbLog.w(TAG, "助手死亡，就绪后 " + up / 1000 + " 秒（pid " + pid + "，连续短命 " + shortLives + " 次）");
        Events ev = events;
        HelperRound.AfterLost what = ev != null ? ev.onLost(up, shortLives)
                : HelperRound.afterLost(inCast, env.foreground(), shortLives);
        synchronized (this) {
            if (userStopped) return;
            switch (what) {
                case RESTART_NOW:
                    changed("助手死亡，投屏中，立刻重启");
                    beginLocked(true);
                    break;
                case RESTART_LATER:
                    changed("助手死亡，" + HelperRound.WATCHDOG_DELAY_MS / 1000 + " 秒后重启");
                    cancelPending();
                    pending = worker.schedule(() -> {
                        synchronized (VdHelperConnector.this) {
                            if (!userStopped) beginLocked(false);
                        }
                    }, HelperRound.WATCHDOG_DELAY_MS, TimeUnit.MILLISECONDS);
                    break;
                default:
                    changed("助手死亡，不在投屏、镜投在后台：等下次要用时再起");
                    break;
            }
        }
    }

    /** 持锁调用。 */
    private void beginLocked(boolean clearFailed) {
        int g = round.begin(clearFailed);
        if (g < 0) return;
        cancelPending();
        changed("第 1 次：准备");
        pending = worker.submit(() -> runAttempt(g));
    }

    private void fail(int g, FailCause cause, String why) {
        HelperRound.Decision d = round.fail(g, cause);
        if (d == null) return;
        onDecision(g, d, why);
    }

    private void onDecision(int g, HelperRound.Decision d, String why) {
        AdbLog.w(TAG, why + " → " + d);
        synchronized (this) {
            if (peerGen == g) dropPeerLocked();
            switch (d.phase) {
                case RETRY_WAIT:
                    changed(why + "；" + d.delayMs / 1000 + " 秒后第 " + d.nextAttempt + " 次");
                    cancelPending();
                    pending = worker.schedule(() -> {
                        if (round.retryNow(g)) runAttempt(g);
                    }, d.delayMs, TimeUnit.MILLISECONDS);
                    break;
                case IDLE:
                    // 主动交接的助手没站住：按看门狗规则决定要不要自己起一个
                    changed(why);
                    if (!userStopped && HelperRound.afterLost(inCast, env.foreground(), 0) != HelperRound.AfterLost.WAIT) {
                        beginLocked(true);
                    }
                    break;
                default:
                    changed(why);
                    break;
            }
        }
    }

    /** 窗口不够：这一轮作废，记成推迟，下次 request 补做。 */
    private void defer(int g, String why) {
        synchronized (this) {
            if (!round.current(g)) return;
            round.stop();
            deferred = true;
        }
        AdbLog.i(TAG, why);
        changed(why);
    }

    // ---- 工具 ----

    /** 持锁调用。 */
    private void setPeerLocked(Peer p, int g, int pid) {
        peer = p;
        peerGen = g;
        helperPid = pid;
    }

    /** 持锁调用。 */
    private void dropPeerLocked() {
        if (peer != null) peer.unlink();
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
        String dd = d;
        Runnable r = () -> {
            for (Listener l : listeners) l.onHelperState(s, dd);
        };
        if (main != null) main.post(r);
        else r.run();
    }

    /** 持锁调用。 */
    private void cancelPending() {
        if (pending != null) pending.cancel(false);
        pending = null;
    }

    private void destroyAsync(Peer p, String why) {
        new Thread(() -> {
            p.destroy();
            AdbLog.i(TAG, "已让助手退出（" + why + "）");
        }, "镜投-助手停止").start();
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

        @Override
        public Link connect(AndroidAdb.ConnectGuard guard)
                throws AdbConnectionException, AdbKeyUnreadableException, InterruptedException {
            AndroidAdb.Connected c = AndroidAdb.connect(app, finder(), () -> VdHelperConnector.get(app).manualPort(),
                    CONNECT_TIMEOUT_MS, guard);
            return new RealLink(c.connection, c.source);
        }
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

        @Override
        public AdbConnectPort.Source source() {
            return source;
        }

        @Override
        public String peerKey() {
            return conn.peerCertSha256();
        }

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
        public void launch(String command, byte[] stdinLine) throws IOException {
            AdbConnection.Stream s = conn.exec(command);
            s.write(stdinLine);
        }

        @Override
        public void close() {
            conn.close();
        }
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

        @Override
        public void destroy() {
            try {
                service.destroy();
            } catch (RemoteException | RuntimeException e) {
                // destroy 里助手 System.exit，调用方多半收到 DeadObjectException，属正常
            }
        }

        @Override
        public IVdService service() {
            return service;
        }
    }
}
