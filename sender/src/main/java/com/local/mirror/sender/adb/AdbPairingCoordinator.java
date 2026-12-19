/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）以下文件@c1d5ff108，Kotlin→Java：
 *   app/src/main/java/com/wangzan101/mika/cap/phone/setup/PairingCoordinator.kt（begin/submit/end、10 分钟滑动时限、再提醒）
 *   app/src/main/java/com/wangzan101/mika/cap/phone/setup/SlidingDeadline.kt（滑动时限）
 *   core/src/main/kotlin/com/wangzan101/mika/core/device/shell/BuiltinShellEngine.kt 的 startDiscovery、startPairing、
 *   pairWithFallback（候选端口=填码带来的、已找到的、其余；都连不上再找 5 秒；码错保留端口）
 * 删去/改动：协程和 StateFlow 换成 HandlerThread 计时 + 线程池跑阻塞的寻找和配对；删去无障碍读码、配对后自动返回、
 * 重新配对（repairing）和按引擎状态推算通知（PairingNotice.follow）；配对直接调 AdbPairing，成功后标记已配对并按设置启动 shell 助手；
 * 候选端口和回退抽成纯逻辑 Fallback（JVM 单测）；每一步写 AdbLog 并带耗时（POC-1 统计用，不写配对码）。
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
package com.local.mirror.sender.adb;

import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;

import com.local.mirror.sender.vd.VdHelperConnector;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 一次无线调试配对的全过程：一开始就静静放好填码通知 → 找配对窗口（mDNS 的 _adb-tls-pairing._tcp）→
 * 找到就换成会弹出的填码通知（没人填按 8、20、40 秒再提醒）→ 用户在通知里填码（{@link AdbPairingCodeReceiver}）
 * 或在 App 里手填 → {@link #submit} 配对 → 显示结果，成功后按设置启动 shell 助手。
 * 跟着进程走，不跟界面（用户看配对码时镜投的界面已经不在前台）。单例，{@link #get}。
 */
public final class AdbPairingCoordinator {
    public enum State {
        /** 没在配对。 */
        IDLE,
        /** 系统低于 Android 12，内置配对用不了。 */
        UNSUPPORTED,
        /** 正在找配对窗口（填码通知已静静放好）。 */
        SEARCHING,
        /** 找到配对窗口（或码错后保留的端口），等填码。 */
        FOUND,
        /** 填了码，正在配对。 */
        PAIRING,
        /** 配好了。 */
        PAIRED,
        /** 出了配对阶段之外的问题（例如钥匙准备不出来）。 */
        FAILED
    }

    /** 状态变化，主线程回调（给 debug 页显示）。 */
    public interface Listener {
        void onPairingState(State state, String detail);
    }

    static final String TAG = "镜投.配对";
    /** 配对窗口开着的时间有限；从最后一次 begin/submit 起超过这么久没配上就不再找，下次 begin 再开始。 */
    static final long WINDOW_MS = 10 * 60_000L;
    /** 候选端口都连不上时再找配对端口的时长（填码后再找也来得及，不要求进程在后台一直活着监听）。 */
    static final long REFIND_MS = 5_000L;
    /** 一次 findPorts 最长等这么久，到点看一眼时限再接着找（时限可能被延长或已结束）。 */
    private static final long FIND_CHUNK_MS = 60_000L;
    /** 时限到了但正在配对：隔这么久再看，不打断正在进行的配对。 */
    private static final long DEADLINE_RECHECK_MS = 5_000L;
    private static final String PREFS = "adb_pairing";
    private static final String KEY_AUTO_HELPER = "auto_start_helper";

    private static volatile AdbPairingCoordinator instance;

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    /** 计时（时限、再提醒）。 */
    private final Handler timer;
    /** 跑阻塞的事：找配对端口、配对。 */
    private final ExecutorService worker;
    private final AdbServiceFinder finder;
    /** 等上一次寻找注销系统监听后再查（配对时取消的后台寻找也算）。 */
    private final Object findLock = new Object();
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Runnable deadlineCheck = this::checkDeadline;
    private final Object realertToken = new Object();

    // —— 以下都受 this 锁保护 ——
    private boolean active;
    /** 每开始一轮、每次 end 都加一；旧任务的结果据此丢掉。 */
    private int session;
    /** 滑动时限（elapsedRealtime）。 */
    private long until;
    private long beganAt;
    private long foundAt;
    private long submittedAt;
    /** 已找到的配对端口，先找到的在前；码错后只剩应答过的那个。 */
    private List<Integer> found = Collections.emptyList();
    private Future<?> discovery;
    private int discoveryGen;
    private FutureTask<Boolean> pairing;
    /** 通知上此刻显示的；再提醒前对一下代数，已经换成别的（比如刚填了码）就不再弹旧的。 */
    private AdbPairingNotice shown;
    private int shownGen;
    private State state = State.IDLE;
    private String detail = "";

    private AdbPairingCoordinator(Context context) {
        app = context.getApplicationContext();
        HandlerThread t = new HandlerThread("镜投-配对计时");
        t.start();
        timer = new Handler(t.getLooper());
        AtomicInteger n = new AtomicInteger();
        worker = Executors.newCachedThreadPool(r -> {
            Thread th = new Thread(r, "镜投-配对-" + n.incrementAndGet());
            th.setDaemon(true);
            return th;
        });
        finder = new NsdAdbServiceFinder(app);
    }

    public static AdbPairingCoordinator get(Context context) {
        AdbPairingCoordinator c = instance;
        if (c == null) {
            synchronized (AdbPairingCoordinator.class) {
                c = instance;
                if (c == null) instance = c = new AdbPairingCoordinator(context);
            }
        }
        return c;
    }

    // —— 设置 ——

    /** 「配对后自动启动助手」，默认开。 */
    public boolean autoStartHelper() {
        return app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_AUTO_HELPER, true);
    }

    public void setAutoStartHelper(boolean on) {
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_AUTO_HELPER, on).apply();
    }

    // —— 状态 ——

    public void addListener(Listener l) {
        listeners.add(l);
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    public synchronized State state() {
        return state;
    }

    /** 多行状态文本（给 debug 页）。 */
    public synchronized String describe() {
        long now = now();
        StringBuilder sb = new StringBuilder();
        sb.append("配对状态：").append(state).append(detail.isEmpty() ? "" : "（" + detail + "）");
        if (active) {
            sb.append("\n已找到端口：").append(found.isEmpty() ? "无" : found.toString());
            sb.append("\n寻找配对窗口：").append(discovery != null ? "进行中" : "未在找");
            sb.append("\n时限还剩 ").append(Math.max(0, (until - now) / 1000)).append(" 秒");
            sb.append("\n已开始 ").append(sec(now - beganAt)).append(" 秒");
        }
        sb.append("\n通知：").append(shown == null ? "无" : shown.kind());
        sb.append("\n配对后自动启动助手：").append(autoStartHelper() ? "开" : "关");
        return sb.toString();
    }

    // —— 开始、填码、结束 ——

    /** 开始配对；已在配对就把时限从现在起重新算 10 分钟，不重来一遍（免得通知又从头弹）。 */
    public void begin() {
        if (!AndroidAdb.supported()) {
            AdbLog.w(TAG, "系统是 Android " + Build.VERSION.RELEASE + "（API " + Build.VERSION.SDK_INT
                    + "），内置配对需要 Android 12（API 31）及以上");
            synchronized (this) {
                showLocked(new AdbPairingNotice.Problem(AdbPairingNotice.NEED_ANDROID_12));
                setStateLocked(State.UNSUPPORTED, AdbPairingNotice.NEED_ANDROID_12);
            }
            return;
        }
        synchronized (this) {
            until = now() + WINDOW_MS;
            if (active) {
                AdbLog.i(TAG, "已在配对，时限从现在起延长到 10 分钟（不重来）");
                // 寻找已经停了（例如上一次找了 10 分钟以内没找到又被结束）而且没在配对、也没有端口：接着找
                if (discovery == null && pairing == null && found.isEmpty()) startDiscoveryLocked();
                scheduleDeadlineLocked();
                return;
            }
            startSessionLocked();
            AdbLog.i(TAG, "开始配对：先静静放好填码通知，再找配对窗口（时限 10 分钟，再次开始会延长）");
            // 马上发（还没找到端口）：系统可能在用户切到系统设置后冻结镜投，等找到窗口再发就发不出去了
            showLocked(AdbPairingNotice.enterCode(null, null, true));
            setStateLocked(State.SEARCHING, "正在找配对窗口");
            startDiscoveryLocked();
        }
    }

    /**
     * 通知或 App 里填的码。不是 6 位数字就原地提示重填、不去试，返回 null；对的话马上换成「正在配对」，
     * 在后台配对，返回这次配对（true = 配好了）；通知那边据此等它做完再结束广播（见 {@link AdbPairingCodeReceiver}）。
     *
     * @param port 填码时带来的配对端口（通知里已找到的，或手填的），没有为 null
     */
    public Future<Boolean> submit(String raw, Integer port) {
        String code = PairingCode.normalize(raw);
        synchronized (this) {
            if (!AndroidAdb.supported()) {
                AdbLog.w(TAG, "收到配对码，但系统低于 Android 12，不配对");
                showLocked(new AdbPairingNotice.Problem(AdbPairingNotice.NEED_ANDROID_12));
                setStateLocked(State.UNSUPPORTED, AdbPairingNotice.NEED_ANDROID_12);
                return null;
            }
            if (code == null) {
                AdbLog.i(TAG, "填的不是 6 位数字，原地提示重填");
                Integer p = port != null ? port : (found.isEmpty() ? null : found.get(0));
                showLocked(AdbPairingNotice.enterCode(p, AdbPairingNotice.CODE_INVALID, false));
                return null;
            }
            if (pairing != null) {
                AdbLog.i(TAG, "正在配对，这次填码不重复配对");
                return pairing;
            }
            if (!active) startSessionLocked();
            long now = now();
            until = now + WINDOW_MS;
            submittedAt = now;
            List<Integer> candidates = Fallback.candidates(port, found);
            AdbLog.i(TAG, "收到配对码（" + (port != null ? "带端口 " + port : "没带端口") + "），距开始 " + sec(now - beganAt) + " 秒"
                    + (foundAt > 0 ? "，距找到端口 " + sec(now - foundAt) + " 秒" : "，还没找到端口") + "；候选端口 " + candidates);
            stopDiscoveryLocked();
            showLocked(AdbPairingNotice.WORKING);
            setStateLocked(State.PAIRING, "正在配对");
            int s = session;
            long t0 = submittedAt;
            FutureTask<Boolean> task = new FutureTask<>(() -> pairNow(s, code, candidates, t0));
            pairing = task;
            scheduleDeadlineLocked();
            worker.execute(task);
            return task;
        }
    }

    /** 不再配对：停止寻找、丢掉正在进行的配对结果、撤掉通知。 */
    public void end() {
        synchronized (this) {
            if (active || pairing != null) AdbLog.i(TAG, "停止配对");
            endLocked("已停止");
        }
    }

    // —— 内部 ——

    private void startSessionLocked() {
        active = true;
        session++;
        beganAt = now();
        foundAt = 0;
        submittedAt = 0;
        found = Collections.emptyList();
        until = beganAt + WINDOW_MS;
        scheduleDeadlineLocked();
    }

    private void endLocked(String why) {
        session++;
        active = false;
        stopDiscoveryLocked();
        if (pairing != null) {
            pairing.cancel(true);
            pairing = null;
        }
        timer.removeCallbacks(deadlineCheck);
        cancelNoticeLocked();
        found = Collections.emptyList();
        setStateLocked(State.IDLE, why);
    }

    private void startDiscoveryLocked() {
        stopDiscoveryLocked();
        int s = session;
        int g = discoveryGen;
        discovery = worker.submit(() -> discover(s, g));
    }

    private void stopDiscoveryLocked() {
        discoveryGen++;
        if (discovery != null) discovery.cancel(true);
        discovery = null;
    }

    /** 后台一直找到配对端口、时限到或被停止（中断）。 */
    private void discover(int s, int g) {
        long t0 = now();
        try {
            while (true) {
                long left;
                synchronized (this) {
                    if (s != session || g != discoveryGen || !active) return;
                    left = until - now();
                }
                if (left <= 0) return;
                List<Integer> ports = find(Math.min(left, FIND_CHUNK_MS));
                if (!ports.isEmpty()) {
                    onFound(s, g, ports, now() - t0);
                    return;
                }
            }
        } catch (InterruptedException e) {
            // 填了码或结束了：不用再找
        } catch (RuntimeException e) {
            AdbLog.w(TAG, "找配对窗口出错", e);
        } finally {
            synchronized (this) {
                if (g == discoveryGen) discovery = null;
            }
        }
    }

    private List<Integer> find(long timeoutMs) throws InterruptedException {
        synchronized (findLock) {
            List<Integer> ports = finder.findPorts(AdbServiceFinder.PAIRING, timeoutMs);
            return ports == null ? Collections.emptyList() : ports;
        }
    }

    private void onFound(int s, int g, List<Integer> ports, long searchMs) {
        synchronized (this) {
            if (s != session || g != discoveryGen || pairing != null) return;
            found = new ArrayList<>(ports);
            foundAt = now();
            AdbLog.i(TAG, "找到配对端口 " + ports + "：这次找了 " + sec(searchMs) + " 秒，距开始 " + sec(foundAt - beganAt) + " 秒");
            showLocked(AdbPairingNotice.enterCode(ports.get(0), null, false));
            setStateLocked(State.FOUND, "已找到配对窗口（端口 " + ports.get(0) + "），等填码");
        }
    }

    /** 在线程池里配对；返回是否配好。每条结果路径都在锁里清掉 {@link #pairing}（end 过的由 end 清）。 */
    private Boolean pairNow(int s, String code, List<Integer> candidates, long t0) {
        try {
            AdbTls tls;
            try {
                tls = AndroidAdb.tls(AndroidAdb.pairingIdentity(app));
            } catch (IOException | RuntimeException e) {
                AdbLog.w(TAG, "准备配对用的钥匙失败（距填码 " + sec(now() - t0) + " 秒）", e);
                synchronized (this) {
                    if (s != session) return false;
                    pairing = null;
                    showLocked(new AdbPairingNotice.Problem(AdbPairingNotice.KEY_FAILED));
                    setStateLocked(State.FAILED, AdbPairingNotice.KEY_FAILED);
                }
                return false;
            }
            AdbPairing adb = new AdbPairing(tls);
            Fallback.Result r = Fallback.run(candidates, port -> {
                long a = now();
                try {
                    adb.pair(AdbConnectPort.LOCALHOST, port, code);
                    AdbLog.i(TAG, "端口 " + port + " 配对成功（这一次 " + sec(now() - a) + " 秒）");
                    return null;
                } catch (AdbPairingException e) {
                    AdbLog.i(TAG, "端口 " + port + " 没配成：" + e.reason + "（这一次 " + sec(now() - a) + " 秒）"
                            + (e.getMessage() != null ? "：" + e.getMessage() : ""));
                    return e.reason;
                }
            }, timeoutMs -> {
                AdbLog.i(TAG, "候选端口都连不上，再找 " + timeoutMs / 1000 + " 秒配对窗口");
                long a = now();
                List<Integer> again = find(timeoutMs);
                AdbLog.i(TAG, "再找到 " + (again.isEmpty() ? "无" : again.toString()) + "（找了 " + sec(now() - a) + " 秒）");
                return again;
            }, REFIND_MS);
            onPairResult(s, r, t0);
            return r.kind == Fallback.Kind.SUCCESS;
        } catch (InterruptedException e) {
            AdbLog.i(TAG, "配对被停止（距填码 " + sec(now() - t0) + " 秒）");
            return false;
        } catch (RuntimeException e) {
            AdbLog.w(TAG, "配对出错（距填码 " + sec(now() - t0) + " 秒）", e);
            synchronized (this) {
                if (s == session) {
                    pairing = null;
                    found = Collections.emptyList();
                    showLocked(AdbPairingNotice.enterCode(null, AdbPairingNotice.PAIR_FAILED, false));
                    setStateLocked(State.SEARCHING, "配对出错，接着找配对窗口");
                    startDiscoveryLocked();
                }
            }
            return false;
        }
    }

    private void onPairResult(int s, Fallback.Result r, long t0) {
        long took = now() - t0;
        String tried = "试过端口 " + r.tried + (r.searchedAgain ? "，含再找" : "");
        switch (r.kind) {
            case SUCCESS: {
                // 对方已经认下了钥匙：不管这期间有没有点停止，都记为已配对
                AndroidAdb.setPaired(app, true);
                boolean startHelper;
                synchronized (this) {
                    AdbLog.i(TAG, "配对成功：端口 " + r.port + "，填码到已配对 " + sec(took) + " 秒"
                            + (beganAt > 0 ? "，距开始 " + sec(now() - beganAt) + " 秒" : "") + "；" + tried);
                    if (s != session) return;
                    active = false;
                    pairing = null;
                    found = Collections.emptyList();
                    stopDiscoveryLocked();
                    timer.removeCallbacks(deadlineCheck);
                    showLocked(AdbPairingNotice.DONE);
                    setStateLocked(State.PAIRED, "已配对，填码到已配对 " + sec(took) + " 秒");
                    startHelper = autoStartHelper();
                }
                if (startHelper) {
                    AdbLog.i(TAG, "配对后自动启动助手");
                    main.post(() -> VdHelperConnector.get(app).start());
                }
                return;
            }
            case WRONG_CODE:
                AdbLog.i(TAG, "配对码不对（端口 " + r.port + "），填码到答复 " + sec(took) + " 秒；保留端口等重填");
                synchronized (this) {
                    if (s != session) return;
                    pairing = null;
                    // 码错了窗口还开着：保留应答过的端口，输入框不消失；用户重开配对框换了端口，下次填码连不上会再找
                    found = Collections.singletonList(r.port);
                    showLocked(AdbPairingNotice.enterCode(r.port, AdbPairingNotice.WRONG_CODE, false));
                    setStateLocked(State.FOUND, "配对码不对，等重填（端口 " + r.port + "）");
                }
                return;
            case NOT_FOUND:
                AdbLog.i(TAG, "没找到配对窗口：候选端口都连不上，再找 " + REFIND_MS / 1000 + " 秒也没有（填码后 " + sec(took) + " 秒）；"
                        + tried + "；恢复寻找");
                synchronized (this) {
                    if (s != session) return;
                    pairing = null;
                    found = Collections.emptyList();
                    showLocked(AdbPairingNotice.enterCode(null, AdbPairingNotice.WINDOW_NOT_FOUND, false));
                    setStateLocked(State.SEARCHING, "没找到配对窗口，接着找");
                    startDiscoveryLocked();
                }
                return;
            case FAILED:
            default:
                AdbLog.w(TAG, "配对没成功：" + r.reason + "（端口 " + r.port + "，填码后 " + sec(took) + " 秒）；" + tried + "；恢复寻找");
                synchronized (this) {
                    if (s != session) return;
                    pairing = null;
                    found = Collections.emptyList();
                    showLocked(AdbPairingNotice.enterCode(null, AdbPairingNotice.PAIR_FAILED, false));
                    setStateLocked(State.SEARCHING, "配对没成功（" + r.reason + "），接着找配对窗口");
                    startDiscoveryLocked();
                }
        }
    }

    private void scheduleDeadlineLocked() {
        timer.removeCallbacks(deadlineCheck);
        timer.postDelayed(deadlineCheck, Math.max(0, until - now()));
    }

    private void checkDeadline() {
        synchronized (this) {
            if (!active) return;
            long left = until - now();
            if (left > 0) {
                timer.postDelayed(deadlineCheck, left);
                return;
            }
            if (pairing != null) {
                timer.postDelayed(deadlineCheck, DEADLINE_RECHECK_MS);
                return;
            }
            AdbLog.i(TAG, "从最后一次开始或填码起 10 分钟没配上，停止寻找、撤掉填码通知（距开始 " + sec(now() - beganAt) + " 秒）");
            endLocked("10 分钟没配上，已停止");
        }
    }

    /** 发出通知；会弹出的填码通知没人理就按 8、20、40 秒再弹，次数有上限。 */
    private void showLocked(AdbPairingNotice notice) {
        shown = notice;
        int gen = ++shownGen;
        timer.removeCallbacksAndMessages(realertToken);
        AdbLog.i(TAG, "通知：" + notice.kind());
        AdbPairingNotifier.show(app, notice);
        scheduleRealertLocked(notice, gen, 0);
    }

    private void scheduleRealertLocked(AdbPairingNotice notice, int gen, int sent) {
        Long delay = AdbPairingNotice.realertAfter(notice, sent);
        if (delay == null) return;
        timer.postAtTime(() -> {
            synchronized (this) {
                if (gen != shownGen) return;
                AdbLog.i(TAG, "没人填，第 " + (sent + 1) + " 次再提醒（隔 " + delay / 1000 + " 秒）");
                AdbPairingNotifier.show(app, notice);
                scheduleRealertLocked(notice, gen, sent + 1);
            }
        }, realertToken, SystemClock.uptimeMillis() + delay);
    }

    private void cancelNoticeLocked() {
        shown = null;
        shownGen++;
        timer.removeCallbacksAndMessages(realertToken);
        AdbPairingNotifier.cancel(app);
    }

    private void setStateLocked(State st, String d) {
        state = st;
        detail = d == null ? "" : d;
        String dd = detail;
        main.post(() -> {
            for (Listener l : listeners) l.onPairingState(st, dd);
        });
    }

    private static long now() {
        return SystemClock.elapsedRealtime();
    }

    static String sec(long ms) {
        return String.format(Locale.ROOT, "%.1f", ms / 1000.0);
    }

    /**
     * 候选端口排序和回退（纯逻辑，JVM 单测见 AdbPairingFallbackTest）：
     * 候选 = 填码带来的端口、已找到的端口及其余（去重、去掉不合法的），依次试；
     * 码错立即停（保留这个端口）；连不上换下一个；别的失败（握手失败等）也停；
     * 全都连不上（或一个候选都没有）就再找 {@code refindMs} 配对端口，把新找到的（没试过的）再试一遍。
     */
    static final class Fallback {
        enum Kind { SUCCESS, WRONG_CODE, NOT_FOUND, FAILED }

        /** 在一个端口上配对：成功返回 null，失败返回原因。 */
        interface Pairer {
            AdbPairingException.Reason pair(int port) throws InterruptedException;
        }

        /** 再找配对端口（阻塞，最多 timeoutMs）。 */
        interface Finder {
            List<Integer> find(long timeoutMs) throws InterruptedException;
        }

        static final class Result {
            final Kind kind;
            /** 成功、码错或别的失败时是那个端口；NOT_FOUND 为 null。 */
            final Integer port;
            /** FAILED / NOT_FOUND 时的原因。 */
            final AdbPairingException.Reason reason;
            /** 按顺序实际试过的端口。 */
            final List<Integer> tried;
            /** 是否走到了「再找一次」。 */
            final boolean searchedAgain;

            Result(Kind kind, Integer port, AdbPairingException.Reason reason, List<Integer> tried, boolean searchedAgain) {
                this.kind = kind;
                this.port = port;
                this.reason = reason;
                this.tried = tried;
                this.searchedAgain = searchedAgain;
            }
        }

        private Fallback() {
        }

        /** 填码带来的端口在前，然后是已找到的（先找到的在前）；去重，去掉 1–65535 以外的。 */
        static List<Integer> candidates(Integer entered, List<Integer> found) {
            LinkedHashSet<Integer> out = new LinkedHashSet<>();
            if (valid(entered)) out.add(entered);
            if (found != null) for (Integer p : found) if (valid(p)) out.add(p);
            return new ArrayList<>(out);
        }

        static Result run(List<Integer> candidates, Pairer pairer, Finder finder, long refindMs) throws InterruptedException {
            Set<Integer> tried = new LinkedHashSet<>();
            Result r = tryPorts(candidates, pairer, tried, false);
            if (r != null) return r;
            List<Integer> again = finder.find(refindMs);
            r = tryPorts(again, pairer, tried, true);
            if (r != null) return r;
            return new Result(Kind.NOT_FOUND, null, AdbPairingException.Reason.CONNECT_FAILED, new ArrayList<>(tried), true);
        }

        /** 依次试；全都连不上（或没有可试的）返回 null。 */
        private static Result tryPorts(List<Integer> ports, Pairer pairer, Set<Integer> tried, boolean again)
                throws InterruptedException {
            if (ports == null) return null;
            for (Integer port : ports) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                if (!valid(port) || !tried.add(port)) continue;
                AdbPairingException.Reason reason = pairer.pair(port);
                if (reason == null) return new Result(Kind.SUCCESS, port, null, new ArrayList<>(tried), again);
                if (reason == AdbPairingException.Reason.WRONG_CODE) {
                    return new Result(Kind.WRONG_CODE, port, reason, new ArrayList<>(tried), again);
                }
                if (reason != AdbPairingException.Reason.CONNECT_FAILED) {
                    return new Result(Kind.FAILED, port, reason, new ArrayList<>(tried), again);
                }
            }
            return null;
        }

        private static boolean valid(Integer p) {
            return p != null && p >= 1 && p <= 65535;
        }
    }
}
