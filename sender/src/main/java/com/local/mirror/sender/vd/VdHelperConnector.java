/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）app/src/main/java/com/wangzan101/mika/cap/phone/setup/BuiltinShellManager.kt（launchOver）
 * 和 core/src/main/kotlin/com/wangzan101/mika/core/device/shell/BuiltinShellEngine.kt（Backoff、attempt、看门狗）@c1d5ff108，Kotlin→Java。
 * 删去/改动：协程/StateFlow 换成单线程 ScheduledExecutorService + 主线程回调；删去 Shizuku、root、本机 tcpip 端口、USB 启动、
 * 配对发现、自动打开无线调试和 Wi-Fi 判断；状态改成 CONTRACT 定的 State 枚举；新增「交接后 3 秒 Binder 仍活着才算就绪」
 * （调研报告 §3 卡点 5b）、READY 后死亡的看门狗计数从 0 起、一次性 exec 命令；Backoff 改为第 1～maxAttempts 次失败都重试
 * （2、4、8、16、32 秒），Mika 是第 maxAttempts 次失败即停。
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
import android.content.Context;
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
import com.local.mirror.sender.adb.AdbConnectionException;
import com.local.mirror.sender.adb.AdbKeyUnreadableException;
import com.local.mirror.sender.adb.AdbLog;
import com.local.mirror.sender.adb.AndroidAdb;
import com.local.mirror.sender.adb.NsdAdbServiceFinder;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 经本机无线调试（adbd）起 shell 助手、等它交接 Binder，并在它死掉时自动重起（看门狗）。每个进程一份。
 *
 * <p>一次尝试：连本机 adbd → exec 启动命令 → 写一行启动口令 → 流一直开着，最多等 15 秒收到<b>新的</b>交接 →
 * 关掉整条 adb 连接 → 再等 3 秒，Binder 还活着才算 READY（调研报告 §3 卡点 5b）。
 * 所有尝试都在一条后台线程上跑；状态回调在主线程。
 */
public final class VdHelperConnector {
    private static final String TAG = "镜投.助手连接";
    /** 写完口令后等交接的上限（Mika 同为 15 秒）。 */
    public static final long HANDOFF_WAIT_MS = 15_000;
    /** 关流后再等多久确认助手没被系统顺手杀掉。 */
    public static final long SETTLE_MS = 3_000;
    static final int CONNECT_TIMEOUT_MS = 5_000;

    public enum State { IDLE, CONNECTING, LAUNCHING, WAITING_HANDOFF, VERIFYING, READY, RETRY_WAIT, FAILED, STOPPED }

    /** 主线程回调。 */
    public interface Listener {
        void onHelperState(State state, String detail);
    }

    /**
     * 自动重试的间隔：第 n 次失败后等 base·2^(n-1)，封顶 maxMs；第 maxAttempts 次失败之后不再重试。
     * 默认 2、4、8、16、32 秒，共重试 5 次。
     */
    static final class Backoff {
        final long baseMs;
        final long maxMs;
        final int maxAttempts;

        Backoff(long baseMs, long maxMs, int maxAttempts) {
            this.baseMs = baseMs;
            this.maxMs = maxMs;
            this.maxAttempts = maxAttempts;
        }

        static final Backoff DEFAULT = new Backoff(2_000, 60_000, 5);

        /** 连续失败 failures 次后等多久再试；不再重试返回 null。 */
        Long delayAfter(int failures) {
            if (failures < 1 || failures > maxAttempts) return null;
            long d = baseMs << Math.min(failures - 1, 20);
            return Math.min(d, maxMs);
        }
    }

    /** 只存 Application Context，不会泄漏 Activity。 */
    @SuppressLint("StaticFieldLeak")
    private static VdHelperConnector instance;

    public static synchronized VdHelperConnector get(Context context) {
        if (instance == null) instance = new VdHelperConnector(context);
        return instance;
    }

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "镜投-助手连接");
        t.setDaemon(true);
        return t;
    });
    /** exec 命令的超时计时（不占 worker，免得被正在跑的尝试堵住）。 */
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "镜投-助手计时");
        t.setDaemon(true);
        return t;
    });
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Backoff backoff = Backoff.DEFAULT;
    /** 启动命令变体；POC-2 在真机上对照时由 debug 页切换（默认与 Mika 相同）。 */
    private volatile VdHelperHandoff.Variant variant = VdHelperHandoff.DEFAULT_VARIANT;
    private NsdAdbServiceFinder finder;
    private String certPin;

    private volatile Integer manualPort;
    private volatile boolean autoRestart = true;
    private volatile AdbConnection currentConnection;

    // 以下字段都由 this 的锁保护
    private State state = State.IDLE;
    private String detail = "";
    /** 每次 start/stop/换助手加一：排着的任务和正在跑的尝试一看代数变了就作废。 */
    private int generation;
    private Future<?> pending;
    private boolean attemptRunning;
    private boolean stopped;
    /** 本轮（从 start 或看门狗重起算起）第几次尝试。 */
    private int attempts;
    /** 连续失败次数（Backoff 用）。 */
    private int failures;
    private String lastFailure;
    private long lastFailureAt;
    private IVdService readyService;
    private long readyAt;
    private int helperPid = -1;
    private int helperUid = -1;
    /** 正在核对（3 秒）的助手和它有没有死。 */
    private IVdService candidate;
    private boolean candidateDied;
    /** hub 每收下一个助手加一；尝试据此认出「新的」交接。 */
    private long handoffSeq;
    private Handoff lastHandoff;

    private static final class Handoff {
        final IVdService service;
        final int pid;
        final int uid;
        final long at;

        Handoff(IVdService service, int pid, int uid, long at) {
            this.service = service;
            this.pid = pid;
            this.uid = uid;
            this.at = at;
        }
    }

    private VdHelperConnector(Context context) {
        app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
    }

    public void addListener(Listener l) {
        listeners.add(l);
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    public synchronized State state() {
        return state;
    }

    /** READY 时非空。 */
    public synchronized IVdService service() {
        return state == State.READY ? readyService : null;
    }

    public void setManualPort(Integer port) {
        manualPort = port;
        AdbLog.i(TAG, "手填端口：" + (port == null ? "无" : port));
    }

    /** 就绪后助手死了是否由看门狗自动重起（默认 true）。 */
    /** 换启动命令变体（下一次启动起生效）。只给 debug 页做 POC-2 对照用。 */
    public void setVariant(VdHelperHandoff.Variant v) {
        if (v == null) return;
        variant = v;
        AdbLog.i(TAG, "启动命令变体改为 " + v);
    }

    public VdHelperHandoff.Variant variant() {
        return variant;
    }

    public void setAutoRestart(boolean on) {
        autoRestart = on;
        AdbLog.i(TAG, "自动重起：" + (on ? "开" : "关"));
    }

    /** 手动启动：清零看门狗计数；已在启动中或 READY 时不重复起（RETRY_WAIT 时取消等待、马上再试）。 */
    public void start() {
        if (!AndroidAdb.supported()) {
            synchronized (this) {
                generation++;
                cancelPending(false);
                setState(State.FAILED, "需要 Android 12");
            }
            return;
        }
        synchronized (this) {
            switch (state) {
                case CONNECTING:
                case LAUNCHING:
                case WAITING_HANDOFF:
                case VERIFYING:
                case READY:
                    AdbLog.i(TAG, "start：当前 " + state + "，不重复起");
                    return;
                default:
                    break;
            }
            AdbLog.i(TAG, "start：手动启动（命令变体 " + variant + "）");
            stopped = false;
            failures = 0;
            attempts = 0;
            generation++;
            cancelPending(false);
            int g = generation;
            pending = worker.submit(() -> runAttempt(g));
        }
    }

    /** 停看门狗 + 让助手 destroy（退出进程）。停的过程中助手死了不重起。 */
    public void stop() {
        IVdService fromHub = VdHelperHub.get(app).current();
        IVdService target;
        synchronized (this) {
            generation++;
            stopped = true;
            cancelPending(true);
            target = readyService != null ? readyService : fromHub;
            readyService = null;
            candidate = null;
            helperPid = -1;
            helperUid = -1;
            setState(State.STOPPED, target != null ? "已让助手退出" : "已停止（手里没有助手）");
            notifyAll();
        }
        AdbConnection c = currentConnection;
        if (c != null) c.close();
        if (target != null) destroyAsync(target, "stop()");
    }

    /** 多行状态文本：状态、第几次尝试、助手 pid/uid、就绪了多久、最近一次失败原因。 */
    public synchronized String describe() {
        long now = SystemClock.elapsedRealtime();
        StringBuilder sb = new StringBuilder();
        sb.append("状态：").append(state).append(detail.isEmpty() ? "" : "（" + detail + "）").append('\n');
        sb.append("本轮第 ").append(attempts).append(" 次尝试，连续失败 ").append(failures).append(" 次\n");
        if (readyService != null) {
            sb.append("助手：pid ").append(helperPid).append(" uid ").append(helperUid).append('\n');
            sb.append("就绪：已 ").append((now - readyAt) / 1000).append(" 秒\n");
        } else {
            sb.append("助手：无\n");
        }
        sb.append("最近一次失败：");
        if (lastFailure == null) sb.append("无");
        else sb.append(lastFailure).append("（").append((now - lastFailureAt) / 1000).append(" 秒前）");
        sb.append('\n');
        sb.append("自动重起：").append(autoRestart ? "开" : "关")
                .append("；手填端口：").append(manualPort == null ? "无" : manualPort)
                .append("；命令变体：").append(variant);
        return sb.toString();
    }

    /** 一次性命令（例如 settings get、dumpsys adb），经本机 adbd 的 exec: 跑，返回输出。阻塞，不要在主线程调。 */
    public String exec(String command, long timeoutMs) throws IOException, InterruptedException {
        if (!AndroidAdb.supported()) throw new IOException("需要 Android 12");
        long t0 = SystemClock.elapsedRealtime();
        AdbConnection conn;
        try {
            conn = AndroidAdb.connect(app, finder(), () -> manualPort, CONNECT_TIMEOUT_MS);
        } catch (AdbKeyUnreadableException e) {
            throw new IOException("配对钥匙读不出来，要重新配对", e);
        }
        AtomicBoolean timedOut = new AtomicBoolean();
        ScheduledFuture<?> killer = timer.schedule(() -> {
            timedOut.set(true);
            conn.close();
        }, timeoutMs, TimeUnit.MILLISECONDS);
        try {
            AdbConnection.Stream s = conn.exec(command);
            byte[] out = s.readAll();
            if (timedOut.get()) throw new IOException("命令超时（" + timeoutMs + " ms）");
            String text = out == null ? "" : new String(out, StandardCharsets.UTF_8);
            AdbLog.i(TAG, "exec「" + abbreviate(command) + "」用时 " + (SystemClock.elapsedRealtime() - t0)
                    + " ms，输出 " + text.length() + " 字");
            return text;
        } catch (IOException e) {
            if (timedOut.get()) throw new IOException("命令超时（" + timeoutMs + " ms）", e);
            throw e;
        } finally {
            killer.cancel(false);
            conn.close();
        }
    }

    // ---- hub 回调 ----

    /** hub 收下了一个助手（在 provider 的 binder 线程上）：可能是本次尝试起的，也可能是镜投重启后助手主动来的。 */
    void onHandoff(IVdService service, int pid, int uid) {
        synchronized (this) {
            handoffSeq++;
            lastHandoff = new Handoff(service, pid, uid, SystemClock.elapsedRealtime());
            notifyAll();
            if (stopped) {
                AdbLog.i(TAG, "已停止时有助手来交接（pid " + pid + "），让它退出");
                destroyAsync(service, "停止后来交接");
                return;
            }
            if (attemptRunning) return; // 正在跑的尝试自己会认领
            if (service == readyService) return;
            AdbLog.i(TAG, "助手主动来交接（pid " + pid + "，镜投重启后重新交接？）");
            generation++;
            cancelPending(true);
            // 旧助手会被新的结束：先放掉它，它的死亡通知就不会触发看门狗
            readyService = null;
            int g = generation;
            pending = worker.submit(() -> adopt(g, service, pid, uid));
        }
    }

    // ---- 后台线程 ----

    private void runAttempt(int g) {
        int n;
        synchronized (this) {
            if (g != generation) return;
            attemptRunning = true;
            n = ++attempts;
        }
        try {
            attemptOnce(g, n);
        } finally {
            synchronized (this) {
                attemptRunning = false;
            }
            currentConnection = null;
        }
    }

    private void attemptOnce(int g, int n) {
        long t0 = SystemClock.elapsedRealtime();
        String tag = "第 " + n + " 次";
        if (!setStateIf(g, State.CONNECTING, tag + "：连本机 adbd")) return;
        try {
            String command = VdHelperHandoff.command(variant, app.getApplicationInfo().sourceDir,
                    app.getPackageName(), Process.myUid(), ownCertPin());
            AdbConnection conn = AndroidAdb.connect(app, finder(), () -> manualPort, CONNECT_TIMEOUT_MS);
            currentConnection = conn;
            long connectMs = SystemClock.elapsedRealtime() - t0;
            AdbLog.i(TAG, tag + "：连上 adbd，用时 " + connectMs + " ms");
            Handoff h;
            long nonceAt;
            try {
                if (!setStateIf(g, State.LAUNCHING, tag + "：起助手（" + variant + "）")) return;
                AdbConnection.Stream s = conn.exec(command);
                long seqBefore;
                synchronized (this) {
                    seqBefore = handoffSeq;
                }
                s.write(VdHelperHandoff.stdinLine(VdHelperHub.get(app).issueLaunchNonce()));
                nonceAt = SystemClock.elapsedRealtime();
                AdbLog.i(TAG, tag + "：exec 已开、口令已写，用时 " + (nonceAt - t0 - connectMs) + " ms");
                if (!setStateIf(g, State.WAITING_HANDOFF, tag + "：等交接（最多 " + HANDOFF_WAIT_MS / 1000 + " 秒）")) return;
                h = awaitHandoff(g, seqBefore, s);
                if (h != null && variant.verifyBeforeClose) {
                    // EXP-R1：流留到「交接到手 + 活过 3 秒」再关
                    AdbLog.i(TAG, tag + "：收到交接 pid " + h.pid + "，交接用时 " + (h.at - nonceAt) + " ms，流开着核对 "
                            + SETTLE_MS / 1000 + " 秒");
                    if (!setStateIf(g, State.VERIFYING, tag + "：交接到手，流开着核对 " + SETTLE_MS / 1000 + " 秒")) return;
                    if (!verify(g, h.service)) {
                        if (current(g)) fail(g, true, "交接后流还开着，" + SETTLE_MS / 1000 + " 秒内助手就死了");
                        return;
                    }
                }
            } finally {
                // 关掉整条连接（sh 随之结束，助手已 setsid 另起会话）
                conn.close();
                currentConnection = null;
            }
            if (!current(g)) return;
            if (h == null) {
                fail(g, true, "交接超时（" + HANDOFF_WAIT_MS / 1000 + " 秒内没收到新的助手）");
                return;
            }
            long handoffMs = h.at - nonceAt;
            AdbLog.i(TAG, tag + "：收到交接 pid " + h.pid + " uid " + h.uid + "，交接用时 " + handoffMs + " ms，已关流（" + variant + "）");
            if (!setStateIf(g, State.VERIFYING, tag + "：已关流，关流后核对 " + SETTLE_MS / 1000 + " 秒")) return;
            if (!verify(g, h.service)) {
                if (current(g)) fail(g, true, "交接后 " + SETTLE_MS / 1000 + " 秒内助手死亡（关流时被清理？）");
                return;
            }
            ready(g, h, "连 adbd " + connectMs + " ms，交接 " + handoffMs + " ms，总用时 "
                    + (SystemClock.elapsedRealtime() - t0) + " ms（含核对 " + (variant.verifyBeforeClose ? 2 : 1) + "×"
                    + SETTLE_MS / 1000 + " 秒）");
        } catch (AdbConnectionException e) {
            switch (e.reason) {
                case UNAUTHORIZED:
                    fail(g, false, "授权被收回，要重新配对");
                    break;
                case NOT_LOCAL:
                    fail(g, false, "adbd 地址不是本机：" + e.getMessage());
                    break;
                default:
                    fail(g, true, "连不上 adbd（" + e.reason + "）：" + e.getMessage());
                    break;
            }
        } catch (AdbKeyUnreadableException e) {
            fail(g, false, "配对钥匙读不出来，要重新配对");
        } catch (InterruptedException | InterruptedIOException e) {
            AdbLog.i(TAG, tag + "：被中断（停止或换了助手）");
        } catch (IOException e) {
            fail(g, true, "adb 流出错：" + e);
        } catch (RuntimeException e) {
            fail(g, true, "意外错误：" + e);
        }
    }

    /** 等 hub 收下一个比 seqBefore 新的助手；超时或代数变了返回 null。 */
    private Handoff awaitHandoff(int g, long seqBefore, AdbConnection.Stream s) throws InterruptedException {
        long deadline = SystemClock.elapsedRealtime() + HANDOFF_WAIT_MS;
        boolean closedLogged = false;
        synchronized (this) {
            while (true) {
                if (g != generation) return null;
                if (handoffSeq > seqBefore && lastHandoff != null) return lastHandoff;
                long left = deadline - SystemClock.elapsedRealtime();
                if (left <= 0) return null;
                wait(Math.min(left, 250));
                if (!closedLogged && s.isRemoteClosed()) {
                    closedLogged = true;
                    AdbLog.w(TAG, "exec 流被对方关了（sh 提前退出），继续等交接");
                }
            }
        }
    }

    /** 主动来交接的助手（不是本连接器起的）：同样核对 3 秒再算就绪。 */
    private void adopt(int g, IVdService service, int pid, int uid) {
        synchronized (this) {
            if (g != generation) return;
            attempts = 0;
            failures = 0;
        }
        if (!setStateIf(g, State.VERIFYING, "助手主动交接（pid " + pid + "），核对 " + SETTLE_MS / 1000 + " 秒")) return;
        try {
            if (!verify(g, service)) {
                if (current(g)) fail(g, true, "主动交接的助手 " + SETTLE_MS / 1000 + " 秒内死亡");
                return;
            }
        } catch (InterruptedException e) {
            return;
        }
        ready(g, new Handoff(service, pid, uid, SystemClock.elapsedRealtime()), "助手主动重新交接");
    }

    /** 盯着死亡通知等 SETTLE_MS；期间没死、最后 pingBinder 也通才返回 true。 */
    private boolean verify(int g, IVdService service) throws InterruptedException {
        IBinder b = service.asBinder();
        synchronized (this) {
            candidate = service;
            candidateDied = false;
        }
        try {
            b.linkToDeath(() -> onDied(service), 0);
        } catch (RemoteException e) {
            synchronized (this) {
                candidate = null;
            }
            return false;
        }
        long deadline = SystemClock.elapsedRealtime() + SETTLE_MS;
        boolean died;
        synchronized (this) {
            while (!candidateDied && g == generation) {
                long left = deadline - SystemClock.elapsedRealtime();
                if (left <= 0) break;
                wait(left);
            }
            died = candidateDied;
            if (candidate == service) candidate = null;
        }
        return !died && b.pingBinder();
    }

    private void ready(int g, Handoff h, String timing) {
        synchronized (this) {
            if (g != generation) return;
            if (!h.service.asBinder().isBinderAlive()) {
                // 核对结束到这里之间死掉的：死亡通知已经错过了，按 3 秒内死亡处理
                fail(g, true, "交接后 " + SETTLE_MS / 1000 + " 秒内助手死亡");
                return;
            }
            readyService = h.service;
            readyAt = SystemClock.elapsedRealtime();
            helperPid = h.pid;
            helperUid = h.uid;
            failures = 0;
            setState(State.READY, "助手 pid " + h.pid + " uid " + h.uid + "；" + timing);
        }
    }

    /** 记失败；能自动重试的按 Backoff 排下一次，用完了就 FAILED。在 worker 线程上调。 */
    private void fail(int g, boolean retryable, String reason) {
        synchronized (this) {
            if (g != generation) return;
            lastFailure = reason;
            lastFailureAt = SystemClock.elapsedRealtime();
            failures++;
            if (!retryable) {
                setState(State.FAILED, reason);
                return;
            }
            Long d = backoff.delayAfter(failures);
            if (d == null) {
                setState(State.FAILED, "连续失败 " + failures + " 次，不再自动重试：" + reason);
                return;
            }
            setState(State.RETRY_WAIT, "第 " + failures + " 次失败：" + reason + "；" + d / 1000 + " 秒后第 " + (failures + 1) + " 次");
            // 本任务就是 pending，不能取消自己：直接排下一次
            int next = generation;
            pending = worker.schedule(() -> runAttempt(next), d, TimeUnit.MILLISECONDS);
        }
    }

    /** 助手 Binder 死亡（binder 线程）。 */
    private void onDied(IVdService service) {
        synchronized (this) {
            if (service == candidate) {
                candidateDied = true;
                notifyAll();
            }
            if (service != readyService) return;
            long up = (SystemClock.elapsedRealtime() - readyAt) / 1000;
            AdbLog.w(TAG, "助手死亡，就绪后 " + up + " 秒（pid " + helperPid + "）");
            readyService = null;
            helperPid = -1;
            helperUid = -1;
            lastFailure = "助手死亡，就绪后 " + up + " 秒";
            lastFailureAt = SystemClock.elapsedRealtime();
            if (stopped) return;
            generation++;
            cancelPending(false);
            if (!autoRestart) {
                setState(State.FAILED, "助手已退出（自动重起关着）");
                return;
            }
            // 看门狗重起：计数从 0 起
            failures = 0;
            attempts = 0;
            setState(State.RETRY_WAIT, "助手死亡，看门狗 " + backoff.baseMs / 1000 + " 秒后重起");
            int g = generation;
            pending = worker.schedule(() -> runAttempt(g), backoff.baseMs, TimeUnit.MILLISECONDS);
        }
    }

    // ---- 工具 ----

    private synchronized boolean current(int g) {
        return g == generation;
    }

    private synchronized boolean setStateIf(int g, State s, String d) {
        if (g != generation) return false;
        setState(s, d);
        return true;
    }

    /** 持锁调用。 */
    private void setState(State s, String d) {
        state = s;
        detail = d == null ? "" : d;
        AdbLog.i(TAG, "状态 → " + s + "：" + detail);
        String dd = detail;
        main.post(() -> {
            for (Listener l : listeners) l.onHelperState(s, dd);
        });
    }

    /** 持锁调用。 */
    private void cancelPending(boolean interrupt) {
        if (pending != null) pending.cancel(interrupt);
        pending = null;
    }

    private void destroyAsync(IVdService service, String why) {
        new Thread(() -> {
            try {
                service.destroy();
                AdbLog.i(TAG, "已让助手退出（" + why + "）");
            } catch (RemoteException | RuntimeException e) {
                // destroy 里助手 System.exit，调用方多半收到 DeadObjectException，属正常
                AdbLog.i(TAG, "助手已退出（" + why + "）：" + e.getClass().getSimpleName());
            }
        }, "镜投-助手停止").start();
    }

    private synchronized NsdAdbServiceFinder finder() {
        if (finder == null) finder = new NsdAdbServiceFinder(app);
        return finder;
    }

    /** 镜投自己的签名证书指纹（助手每次交接前拿它核对镜投没被换包）。 */
    @SuppressWarnings("deprecation")
    private synchronized String ownCertPin() {
        if (certPin != null) return certPin;
        try {
            PackageInfo pi = app.getPackageManager().getPackageInfo(app.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES);
            SigningInfo si = pi.signingInfo;
            List<byte[]> signers = new ArrayList<>();
            if (si != null && si.getApkContentsSigners() != null) {
                for (Signature s : si.getApkContentsSigners()) signers.add(s.toByteArray());
            }
            String pin = VdHelperHandoff.certPin(signers);
            if (pin == null) throw new IllegalStateException("读不出自己的签名证书");
            certPin = pin;
            return pin;
        } catch (PackageManager.NameNotFoundException e) {
            throw new IllegalStateException("找不到自己的包信息", e);
        }
    }

    private static String abbreviate(String s) {
        return s.length() <= 60 ? s : s.substring(0, 60) + "…";
    }
}
