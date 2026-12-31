/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）以下文件@c1d5ff108，Kotlin→Java：
 *   app/src/main/java/com/wangzan101/mika/cap/phone/setup/PairingCoordinator.kt（begin/submit/end、10 分钟滑动时限、再提醒）
 *   app/src/main/java/com/wangzan101/mika/cap/phone/setup/SlidingDeadline.kt（滑动时限）
 *   core/src/main/kotlin/com/wangzan101/mika/core/device/shell/BuiltinShellEngine.kt 的 startDiscovery、startPairing、
 *   pairWithFallback（候选端口=填码带来的、已找到的、其余；都连不上再找 5 秒；码错保留端口）
 * 删去/改动：协程和 StateFlow 换成 HandlerThread 计时 + 线程池跑阻塞的寻找和配对；删去无障碍读码、配对后自动返回、
 * 重新配对（repairing）和按引擎状态推算通知（PairingNotice.follow）；配对直接调 AdbPairing；
 * 候选端口和回退抽成纯逻辑 Fallback（JVM 单测）；每一步写 AdbLog 并带耗时（不写配对码）。
 * P1（WP-P1-eng-b）：会话状态抽成不可变的 AdbPairingSession（持久化，镜投被杀后接着显示）；通知按 N1–N9；
 * 结果回报 VdBuiltin（ENG-A）；断 Wi‑Fi 结束会话；可选的防冻结前台服务；配对成功后在填码广播的窗口内起助手。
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
package com.jinyule.mirror.sender.adb;

import android.annotation.SuppressLint;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;

import com.jinyule.mirror.proto.PairQr;
import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltin;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinLocks;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions;
import com.jinyule.mirror.sender.adb.AdbPairingSession.Phase;
import com.jinyule.mirror.sender.adb.AdbPairingHelperBridge.Stage;
import com.jinyule.mirror.sender.adb.AdbPairingHelperBridge.Observed;

import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicInteger;

/** 进程级配对控制（IMPL-SPEC §12.10、DESIGN-qr-pairing §5–6）。
 * 主线程只读已发布快照，写操作转到计时线程；广播与引擎在调用线程同步执行。
 * 状态变更在 this 锁内依次持久化、更新通知和计时、回报引擎。阻塞发现、配对由线程池执行。
 * 系统可能冻结后台进程，CODE 先发 N1，广播唤醒后可再找端口。QR 先通知电视撤码再换通知。
 */
public final class AdbPairingCoordinator {
    /** 主线程回调。 */
    public interface Listener { void onPairing(AdbPairingSnapshot snapshot); }

    static final String TAG = "镜投.配对";
    static final long REFIND_MS = 5_000L;
    static final int BACKGROUND_PAIR_TIMEOUT_MS = 5_000;
    static final int QR_PAIR_TIMEOUT_MS = 15_000;
    /** 只允许截止前已经开始的那一下握手收尾。 */
    static final long QR_FINISH_MS = QR_PAIR_TIMEOUT_MS;
    private static final long FIND_CHUNK_MS = 60_000L;
    private static final long DEADLINE_RECHECK_MS = 5_000L;
    /** 漫游、切频段会短暂掉线。 */
    static final long WIFI_LOST_GRACE_MS = 3_000L;
    private static final String SESSION_PREFS = "adb_pairing_session";
    static final String ASSIST_KEY = "assist_session";
    static final long RESULT_KEEP_MS = AdbPairingSession.WINDOW_MS;

    @SuppressLint("StaticFieldLeak") // 只存 Application Context
    private static volatile AdbPairingCoordinator instance;

    interface PairingKeys {
        AdbIdentitySource.PairingKey get(Context app) throws IOException, AdbKeyUnreadableException;
    }

    static volatile PairingKeys pairingKeys = AndroidAdb::pairingKey;

    interface Handshake { void run(Callable<Void> body) throws Exception; }

    static volatile Handshake handshake = VdBuiltin::withAdbdHandshake;

    interface PortPairer {
        void pair(AdbIdentity identity, int port, char[] code, int timeoutMs, AdbPairingDeadline deadline)
                throws AdbPairingException;
    }

    static volatile PortPairer portPairer = (identity, port, code, timeoutMs, deadline) ->
            new AdbPairing(AndroidAdb.tls(identity)).pair(AdbConnectPort.LOCALHOST, port, code, timeoutMs, deadline);

    static final int MIN_HANDSHAKE_MS = 500;
    static final long MIN_REFIND_MS = 500L;
    /** 入口立即挡住新会话、填码和旧成功。seal 作废在途任务，整个解除完成后在 finally 里 close，不自动放行。 */
    public interface Unpairing extends AutoCloseable {
        void seal();

        @Override
        void close();
    }
    private static volatile AdbPairingHelperBridge bridgeOverride;

    static volatile QrDisplay.Factory qrDisplays = AdbQrTvLink.FACTORY;
    /** 在首次 get 之前注入。 */
    static volatile AdbServiceFinder finderOverride;

    interface WifiProbe { boolean onWifi(Context app); }

    static volatile WifiProbe wifiProbe = WirelessDebugSwitch::onWifi;
    static final long QR_KICK_FIND_MS = 5_000L;
    static final long KICK_PAIR_RESERVE_MS = 2_000L;

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Handler timer;
    private final ExecutorService worker;
    private final AdbServiceFinder finder;
    /** 等上一次寻找注销系统监听后再查（配对时取消的后台寻找也算）。 */
    private final java.util.concurrent.locks.ReentrantLock findLock = new java.util.concurrent.locks.ReentrantLock();
    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final Runnable deadlineCheck = this::checkDeadline;
    private final Runnable wifiCheck = this::checkWifi;
    private final Runnable resultExpiry = this::expireResult;
    private final Object realertToken = new Object();
    private final AdbPairingHelperBridge bridge;

    private volatile AdbPairingSession published = AdbPairingSession.NONE;
    private volatile AdbPairingNotifCheck.Result notifNow;

    // —— 以下都受 this 锁保护 ——
    private AdbPairingSession session = AdbPairingSession.NONE;
    private boolean restored;
    /** 非零表示帮你点仍在进行，进程重启时结束失去控制的会话。 */
    private int assistSessionId;
    /** 开始配对或作废在途工作时递增，晚到的成功也不得写标记。 */
    private int pairGen;
    /** 助手轮次未知时，须先看到非失败阶段才接受失败，防止上一轮的失败误报 N9。 */
    private boolean helperFresh = true;
    /** 本轮配对成功的 elapsedRealtime，早于它的引擎轮次作废。 */
    private long pairedAt;
    /** 成功同时绑定会话、代次和提交它的工作。引擎读取 volatile token，无需协调者锁。 */
    private int successSession = -1;
    private int successGen = -1;
    private FutureTask<Boolean> successJob;
    private volatile long successToken;
    /** 解除后回放前若有其他入口操作，代次变化，回放作废。 */
    private long entryGen;

    /** 正在进行的解除配对（{@link Unpairing} 还没结束的个数）：受 {@link #holdLock} 保护，开始解除时不用等协调者的锁。 */
    private int unpairing;
    private final Object holdLock = new Object();

    synchronized boolean qrDeferred() { return qrAfterUnpair != null; }
    /** 解除中只保留最后一次请求。待回放且目标为空表示 CODE。 */
    private boolean beginAfterUnpair;
    private VdBuiltinActions.QrTarget qrAfterUnpair;
    private long submittedAt;
    private long foundAt;
    private List<Integer> found = Collections.emptyList();
    /** 这次会话里系统报过的所有配对端口：通知里带回来的端口只认这些（检视 m15）。 */
    private final Set<Integer> seenPorts = new LinkedHashSet<>();
    private Future<?> discovery;
    private int discoveryGen;
    private FutureTask<Boolean> pairing;
    private AdbPairingDeadline pairingDeadline = AdbPairingDeadline.NONE;
    private AdbPairingNotice shown;
    private int shownGen;
    /** 二维码模式：这次会话的密码（只在内存；会话结束就清零，不落盘、不进日志、不进 Intent）。 */
    private char[] qrPassword;
    private QrDisplay qrLink;
    /** 同 sid 重连未收到 shown 前不再重连；收到后仍按原截止时间。 */
    private boolean qrReattaching;
    /** 二维码模式：正在配对时重连没接上、电视那边也许还留着码：结束时新开一条连接补发 hide（第 29 轮）。 */
    private boolean qrTvMayHold;
    private String qrPhoneName = "";
    private AdbQrPairEvidence qrEvidence = new AdbQrPairEvidence();
    /** 二维码模式：正在跑（或跑成了还没结算）的那一下握手属于哪个配对代次；没有为 -1（复检 M5）。 */
    private int qrAttemptGen = -1;
    /** 配对线程用的副本，完成或取消时清零。 */
    private char[] qrSecret;
    private ConnectivityManager.NetworkCallback wifiWatch;
    private final Set<Network> wifiNets = new LinkedHashSet<>();
    private BroadcastReceiver screenWatch;

    private AdbPairingCoordinator(Context context) {
        app = AdbPairingEnv.application(context);
        HandlerThread t = new HandlerThread("镜投-配对计时");
        t.start();
        timer = new Handler(t.getLooper());
        AtomicInteger n = new AtomicInteger();
        worker = Executors.newCachedThreadPool(r -> {
            Thread th = new Thread(r, "镜投-配对-" + n.incrementAndGet());
            th.setDaemon(true);
            return th;
        });
        AdbServiceFinder fo = finderOverride;
        finder = fo != null ? fo : new NsdAdbServiceFinder(app);
        AdbPairingHelperBridge b = bridgeOverride;
        bridge = b != null ? b : AdbPairingHelperBridge.standard(app);
        // 引擎在主线程回调，只投递。若有入口先到，在锁内补做恢复。
        bridge.setListener((st, round) -> timer.post(() -> onHelperStage(st, round)));
        timer.post(this::ensureRestored);
    }

    public static AdbPairingCoordinator get(Context context) {
        AdbPairingCoordinator c = instance;
        if (c != null) return c;
        // 引擎首次启动会回调 install，必须先于本类锁，以免锁顺序反转或重复创建。
        VdBuiltin.get(context);
        c = instance;
        if (c == null) {
            synchronized (AdbPairingCoordinator.class) {
                c = instance;
                if (c == null) instance = c = new AdbPairingCoordinator(context);
            }
        }
        return c;
    }

    public static AdbPairingCoordinator install(Context context) {
        AdbPairingCoordinator c = get(context);
        VdBuiltin.setPairingSessions(new VdBuiltin.PairingSessions() {
            @Override public void begin() { c.begin(); }
            @Override public void end() { c.end(); }
            @Override public void submit(String code, Integer port) { c.submit(code, port, null, false); }
            @Override public void touch() { c.touch(); }
            @Override public void beginQr(VdBuiltinActions.QrTarget target) { c.beginQr(target); }
            @Override public void switchToCode() { c.switchToCode(); }

            @Override public void kickQr() {
                c.kickQr(new AdbPairingDeadline(SystemClock.elapsedRealtime() + AdbQrPairReceiver.HOLD_MS));
            }

            @Override public void setQrPip(boolean inPip) { c.setQrPip(inPip); }
        });
        AdbPairingEnv.install(context);
        return c;
    }

    public static void setHelperBridge(AdbPairingHelperBridge b) { bridgeOverride = b; }
    public void addListener(Listener l) { listeners.add(l); }
    public void removeListener(Listener l) { listeners.remove(l); }
    public AdbPairingSession session() { return published; }
    public Phase state() { return published.phase; }

    public AdbPairingSnapshot snapshot() {
        return new AdbPairingSnapshot(published, now(), notifNow, AdbPairingKeepAlive.running());
    }

    /** 完成持久化恢复并回报引擎后，在主线程执行。 */
    public void whenRestored(Runnable r) {
        timer.post(() -> {
            ensureRestored();
            main.post(r);
        });
    }

    private void offMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) timer.post(r);
        else r.run();
    }

    private synchronized void ensureRestored() { ensureRestoredLocked(); }

    private void ensureRestoredLocked() {
        if (restored) return;
        restored = true;
        restoreLocked();
    }

    public synchronized String describe() {
        long now = now();
        StringBuilder sb = new StringBuilder();
        AdbPairingSnapshot snap = new AdbPairingSnapshot(session, now, null, AdbPairingKeepAlive.running());
        sb.append("配对会话：").append(session).append(" → 页面 ").append(snap.pageState())
                .append(snap.pageReason() != null ? "/" + snap.pageReason() : "");
        if (session.phase.open()) {
            sb.append("\n已找到端口：").append(found.isEmpty() ? "无" : found.toString());
            sb.append("\n寻找配对弹框：").append(discovery != null ? "进行中" : "未在找");
            sb.append("\n时限还剩 ").append(session.windowLeft(now) / 1000).append(" 秒");
            sb.append("\n已开始 ").append(sec(now - session.beganAt)).append(" 秒");
        }
        sb.append("\n通知：").append(shown == null ? "无" : shown.describe());
        sb.append("\n防冻结前台服务：").append(AdbPairingKeepAlive.mode(app))
                .append(AdbPairingKeepAlive.running() ? "（开着）" : "（没开）");
        return sb.toString();
    }

    // —— 开始、计时、填码、结束 ——

    public void begin() { offMain(this::beginNow); }

    /** 自动操作中断时进程重启要清掉会话，交回手动后由 assistEnded 解除标记。 */
    public void beginForAssist() { offMain(() -> beginNow(null, -1, true)); }

    public void assistEnded() {
        offMain(() -> {
            synchronized (this) {
                ensureRestoredLocked();
                if (assistSessionId == 0) return;
                assistSessionId = 0;
                persistLocked(session);
            }
        });
    }

    private void beginNow() { beginNow(null, -1, false); }

    /** null 目标为配对码，负代次为用户直接操作。两种模式都在恢复后核对回放，再检查解除计数。 */
    private void beginNow(VdBuiltinActions.QrTarget target, long replay, boolean assist) {
        if (!AndroidAdb.supported()) {
            AdbLog.w(TAG, target != null ? "系统低于 Android 12，不做二维码配对"
                    : "系统是 Android " + Build.VERSION.RELEASE + "（API " + Build.VERSION.SDK_INT
                    + "），内置配对需要 Android 12（API 31）及以上");
            return;
        }
        boolean wifi = wifiProbe.onWifi(app);
        AdbPairingNotifCheck.Result notif = AdbPairingNotifCheck.read(app);
        notifNow = notif;
        synchronized (this) {
            ensureRestoredLocked();
            if (staleReplayLocked(replay)) {
                if (target != null) reportCurrentLocked();
                return;
            }
            entryGen++;
            if (unpairing()) {
                AdbLog.i(TAG, target == null ? "正在解除配对，开始配对推迟到解除做完" : "正在解除配对，二维码配对推迟到解除做完");
                beginAfterUnpair = true;
                if (target == null) discardDeferredQrLocked();
                else qrAfterUnpair = target;
                return;
            }
            boolean started = target == null ? beginCodeLocked(wifi, notif, assist) : beginQrLocked(target, wifi, notif);
            if (!started) return;
        }
        // 只为新会话预热，避免首次生成钥匙占用广播窗口。
        boolean qr = target != null;
        worker.execute(() -> {
            try {
                AndroidAdb.pairingKey(app);
            } catch (IOException | AdbKeyUnreadableException | RuntimeException e) {
                AdbLog.w(TAG, qr ? "预先准备配对钥匙失败（配对时再试）" : "预先准备配对钥匙失败（填码时再试）", e);
            }
        });
    }

    private void reportCurrentLocked() {
        report(new AdbPairingSnapshot(session, now(), null, AdbPairingKeepAlive.running()), false);
    }

    // 推迟的请求没有创建会话，取消时须主动纠正引擎乐观显示的「等电视」。
    private void discardDeferredQrLocked() {
        if (qrAfterUnpair == null) return;
        qrAfterUnpair = null;
        reportCurrentLocked();
    }

    private boolean beginCodeLocked(boolean wifi, AdbPairingNotifCheck.Result notif, boolean assist) {
        if (session.isQr() && session.phase.open()) {
            AdbLog.i(TAG, "二维码会话中改开配对码会话：先撤码");
            leaveQrLocked();
        }
        AdbPairingSession next = session.begin(clock(), wifi, notif);
        if (session.phase.open() && next.phase.open()) {
            AdbLog.i(TAG, "已在配对，时限从现在起延长到 10 分钟（不重来）");
            // 用户自己开的会话，帮你点接着用也还是用户的；用户自己再点开始，帮你点开的会话就归用户
            if (!assist) assistSessionId = 0;
            if (discovery == null && pairing == null && found.isEmpty()) startDiscoveryLocked();
            applyLocked(next, false);
            return false;
        }
        if (!next.phase.open()) {
            AdbLog.i(TAG, "不开始配对：" + next.failure + "（Wi‑Fi " + wifi + "，通知 " + notif + "）");
            assistSessionId = 0;
            applyLocked(next, false);
            return false;
        }
        resetSessionLocked();
        assistSessionId = assist ? next.id : 0;
        AdbLog.i(TAG, "开始配对：先静静放好填码通知，再找配对弹框（时限 10 分钟，再次开始会延长）"
                + (notif == AdbPairingNotifCheck.Result.LOW ? "；通知不会弹横幅，要下拉通知栏" : ""));
        applyLocked(next, true);
        AdbPairingKeepAlive.start(app);
        startDiscoveryLocked();
        return true;
    }

    public void touch() { offMain(this::touchNow); }

    private void touchNow() {
        AdbPairingEnv.refresh(app);
        notifNow = AdbPairingNotifCheck.read(app);
        synchronized (this) {
            ensureRestoredLocked();
            if (!session.phase.open()) return;
            applyLocked(session.touch(clock()), false);
        }
    }

    /** 通知端口须属于同次会话。主线程提交返回 null，广播拿到任务后按剩余预算准备助手。 */
    public Future<Boolean> submit(String raw, Integer port, Integer noticeSession, boolean background) {
        return submit(raw, port, noticeSession, background, AdbPairingDeadline.NONE);
    }

    /** 广播的绝对截止时间涵盖排锁、重找和连接。 */
    public Future<Boolean> submit(String raw, Integer port, Integer noticeSession, boolean background,
            AdbPairingDeadline deadline) {
        AdbPairingDeadline d = deadline != null ? deadline : AdbPairingDeadline.NONE;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            timer.post(() -> submitNow(raw, port, noticeSession, background, d));
            return null;
        }
        return submitNow(raw, port, noticeSession, background, d);
    }

    private Future<Boolean> submitNow(String raw, Integer port, Integer noticeSession, boolean background,
            AdbPairingDeadline deadline) {
        String code = PairingCode.normalize(raw);
        synchronized (this) {
            ensureRestoredLocked();
            if (!AndroidAdb.supported()) {
                AdbLog.w(TAG, "收到配对码，但系统低于 Android 12，不配对");
                return null;
            }
            entryGen++;
            if (unpairing()) {
                AdbLog.i(TAG, "正在解除配对，这次填码不收");
                return null;
            }
            if (noticeSession != null && port != null && (noticeSession != session.id || !seenPorts.contains(port))) {
                // 通知的 PendingIntent 是可变的，别的 App 可能塞端口进来：只认这次会话里系统报过的端口（检视 m15）
                AdbLog.w(TAG, "通知带来的端口不是这次会话找到的，丢掉，按没带端口处理");
                port = null;
            }
            if (session.isQr() && session.phase.open()) {
                AdbLog.i(TAG, "二维码会话中收到填码，不收");
                return null;
            }
            if (pairing != null) {
                AdbLog.i(TAG, "正在配对，这次填码不重复配对");
                showLocked(shown, false);
                return pairing;
            }
            boolean wasOpen = session.phase.open();
            AdbPairingSession next = session.submitted(clock(), code != null);
            if (!wasOpen) resetSessionLocked();
            if (code == null) {
                AdbLog.i(TAG, "填的不是 6 位数字，原地提示重填");
                applyLocked(next, true);
                return null;
            }
            long now = now();
            submittedAt = now;
            List<Integer> candidates = Fallback.candidates(port, found);
            AdbLog.i(TAG, "收到配对码（" + (port != null ? "带端口 " + port : "没带端口") + (background ? "，镜投在后台" : "")
                    + "），距开始 " + sec(now - next.beganAt) + " 秒"
                    + (foundAt > 0 ? "，距找到端口 " + sec(now - foundAt) + " 秒" : "，还没找到端口") + "；候选端口 " + candidates);
            stopDiscoveryLocked();
            applyLocked(next, true);
            int s = next.id;
            int pg = ++pairGen;
            long t0 = submittedAt;
            int timeout = background ? BACKGROUND_PAIR_TIMEOUT_MS : 15_000;
            char[] secret = code.toCharArray();
            FutureTask<Boolean> task = new FutureTask<>(
                    () -> pairNow(s, pg, secret, candidates, t0, timeout, !background, deadline, this::find));
            return executePairingLocked(task, deadline);
        }
    }

    public Future<Boolean> submit(String raw, Integer port) { return submit(raw, port, null, false); }
    public void end() { offMain(this::endNow); }

    private synchronized void endNow() {
        ensureRestoredLocked();
        if (session.phase.open() || pairing != null) AdbLog.i(TAG, "停止配对");
        entryGen++;
        beginAfterUnpair = false;
        discardDeferredQrLocked();
        cancelLocked();
    }

    public void acknowledge() { offMain(this::acknowledgeNow); }

    private synchronized void acknowledgeNow() {
        ensureRestoredLocked();
        if (isResult(session.phase)) applyLocked(session.cancel(clock()), false);
    }

    private static boolean isResult(Phase p) { return p == Phase.DONE || p == Phase.PROBLEM || p == Phase.FAILED; }

    public Unpairing onUnpaired() {
        Unpairing h = beginUnpairing();
        h.seal();
        return h;
    }

    /** M3：仅拿 holdLock 计数，入口不能等正在提交结果的协调者锁。 */
    public Unpairing beginUnpairing() {
        Hold h = new Hold();
        synchronized (holdLock) { unpairing++; }
        // 撤销在途凭据，close 不得恢复它。
        successToken = 0;
        AdbLog.i(TAG, "开始解除配对：解除做完之前不开新会话、不收填码");
        return h;
    }

    public boolean unpairing() {
        synchronized (holdLock) { return unpairing > 0; }
    }

    private final class Hold implements Unpairing {
        /** 受 holdLock 保护。 */
        private boolean closed;
        /** 受协调者锁保护。 */
        private boolean sealed;

        @Override public void seal() {
            synchronized (AdbPairingCoordinator.this) {
                synchronized (holdLock) {
                    if (closed) return;
                }
                if (sealed) return;
                sealed = true;
                ensureRestoredLocked();
                AdbLog.i(TAG, "解除配对：封住配对会话和在途的配对结果");
                cancelLocked();
            }
            WirelessDebugSwitch.get(app).policy().clearAll();
        }

        @Override public void close() {
            synchronized (AdbPairingCoordinator.this) {
                synchronized (holdLock) {
                    if (closed) return;
                    closed = true;
                    if (--unpairing > 0) return;
                }
                AdbLog.i(TAG, "解除配对做完了" + (beginAfterUnpair ? "，接着开始推迟的那次配对" : ""));
                if (!beginAfterUnpair) return;
                long g = entryGen;
                VdBuiltinActions.QrTarget target = qrAfterUnpair;
                beginAfterUnpair = false;
                qrAfterUnpair = null;
                timer.post(() -> beginNow(target, g, false));
            }
        }
    }

    private boolean staleReplayLocked(long replay) {
        if (replay < 0 || replay == entryGen) return false;
        AdbLog.i(TAG, "解除做完后推迟的那次配对还没开始，用户又点过别的：不再做");
        return true;
    }

    /** 广播结束前先关连接，再于锁内核对任务和截止对象，避免撤掉另一份配对。 */
    public void abandon(Future<?> job, AdbPairingDeadline deadline) {
        if (deadline == null || deadline == AdbPairingDeadline.NONE) return;
        deadline.cancel();
        synchronized (this) {
            if (job == null || job != pairing || deadline != pairingDeadline) return;
            AdbLog.i(TAG, "填码广播结束了还没配完：撤掉这次配对（距填码 " + sec(now() - submittedAt) + " 秒）");
            FutureTask<Boolean> p = pairing;
            settleOutOfTimeLocked();
            p.cancel(true);
        }
    }

    private static Fallback.Result failedAttempt() {
        return new Fallback.Result(Fallback.Kind.FAILED, null, null, Collections.emptyList(), false);
    }

    private void settleOutOfTimeLocked() {
        int s = session.id;
        pairGen++;
        settleLocked(s, failedAttempt());
    }

    /** 在回报 PREPARING 前发布，失效为零。 */
    public long pairedToken() { return successToken; }

    /** 可在 PrepareGate 内调用，不拿协调者锁。 */
    public boolean pairedStillCurrent(long token) { return token != 0 && token == successToken && !unpairing(); }

    private static long tokenOf(int session, int gen) {
        return ((long) (session + 1) << 32) | (gen & 0xffffffffL);
    }

    public Stage startHelperAfterPairing(long leftMs) throws InterruptedException {
        Future<?> job;
        synchronized (this) { job = successJob; }
        return startHelperAfterPairing(job, leftMs);
    }

    /** 只替此广播配好的 job 起助手。返回前关闭安全窗口，排队的步骤不得再启动。 */
    public Stage startHelperAfterPairing(Future<?> job, long leftMs) throws InterruptedException {
        long t0 = now();
        Observed o;
        VdBuiltin.Window window;
        // 锁外读取推迟计数，锁内与停止和 seal 串行启动。
        int deferralsBefore = bridge.observe().deferrals;
        synchronized (this) {
            if (!ownsSuccessLocked(job) || !successCurrentLocked()) {
                AdbLog.i(TAG, "填码广播里准备助手：这次配对成功已经不算数了（停止、解除、换了会话或不是这次广播配上的），不起");
                return Stage.IDLE;
            }
            window = bridge.startAfterPairing(leftMs, successToken);
        }
        try (window) {
            o = waitForHelperStage(t0, leftMs, deferralsBefore);
        }
        AdbLog.i(TAG, "填码广播里准备助手：" + o.stage + "，用了 " + sec(now() - t0) + " 秒（给了 " + sec(leftMs) + " 秒）");
        onHelperStageFor(job, o.stage, o.roundStartedAt);
        return o.stage;
    }

    /** QR 由引擎启动助手，广播只等自己那次成功的结果。 */
    Stage awaitQrHelper(Future<?> job, long leftMs) throws InterruptedException {
        Observed o = waitForHelperStage(now(), leftMs, Integer.MAX_VALUE);
        onHelperStageFor(job, o.stage, o.roundStartedAt);
        return o.stage;
    }

    private synchronized void onHelperStageFor(Future<?> job, Stage st, long round) {
        if (!ownsSuccessLocked(job) || !sameSuccessLocked()) {
            AdbLog.i(TAG, "广播等到的助手阶段 " + st + " 不是替这次广播配上的那次成功的，不回报");
            return;
        }
        onHelperStage(st, round);
    }

    /** 推迟计数增加且引擎空闲时提前返回。MAX_VALUE 表示不检查推迟。 */
    private Observed waitForHelperStage(long t0, long leftMs, int deferralsBefore)
            throws InterruptedException {
        Observed o = bridge.observe();
        while (!(currentStage(o.stage, o.roundStartedAt)
                && (o.stage == Stage.READY || failure(o.stage)))) {
            if (o.stage == Stage.IDLE && o.deferrals > deferralsBefore) {
                AdbLog.i(TAG, "填码广播里准备助手：引擎已推迟到下次打开镜投，不再等");
                break;
            }
            long left = leftMs - (now() - t0);
            if (left <= 0) break;
            Thread.sleep(Math.min(100, left));
            o = bridge.observe();
        }
        return o;
    }

    // —— 二维码模式（DESIGN-qr-pairing §5、§6） ——

    public void beginQr(VdBuiltinActions.QrTarget target) {
        if (target == null) return;
        offMain(() -> beginNow(target, -1, false));
    }

    private boolean beginQrLocked(VdBuiltinActions.QrTarget t, boolean wifi, AdbPairingNotifCheck.Result notif) {
        if (session.phase.open() || pairing != null) {
            AdbLog.i(TAG, "开始二维码配对：先结束开着的会话");
            endQrLocked(Protocol.PAIR_QR_WHY_CANCEL);
            stopWorkLocked();
        }
        SecureRandom rnd = AdbQrPayload.secureRandom();
        String service = AdbQrPayload.newServiceName(rnd);
        String sid = PairQr.newSid(rnd);
        AdbPairingSession.Qr q = AdbPairingSession.Qr.start(sid, service, t.host, t.port, t.tvName, t.tvId, t.phoneId);
        AdbPairingSession next = session.beginQr(clock(), wifi, notif, q);
        if (!next.phase.open()) {
            AdbLog.i(TAG, "不开始二维码配对：" + next.failure + "（Wi‑Fi " + wifi + "，通知 " + notif + "）");
            applyLocked(next, false);
            return false;
        }
        resetSessionLocked();
        char[] pw = AdbQrPayload.newPassword(rnd);
        qrPassword = pw;
        QrDisplay link = qrDisplays.open(t.host, t.port);
        qrLink = link;
        qrReattaching = false;
        qrTvMayHold = false;
        qrPhoneName = t.phoneName == null ? "" : t.phoneName;
        int id = next.id;
        AdbLog.i(TAG, "开始二维码配对：请「" + t.tvName + "」显示二维码（sid " + sid + "，服务 " + service + "）");
        applyLocked(next, false);
        // show 同步消费内容，返回立即清零。只有会话密码保留到结束。
        char[] content = null;
        try {
            content = AdbQrPayload.content(service, pw);
            link.show(sid, t.phoneId, t.phoneName, content, Protocol.PAIR_QR_TTL_MS, qrEvents(id, link));
        } catch (IllegalArgumentException e) {
            AdbLog.w(TAG, "二维码请求的参数不对，不发：" + e.getMessage());
            endQrLocked(null);
            applyLocked(session.qrLinkFailed(clock(), QrDisplay.Failure.UNREACHABLE), false);
            return false;
        } finally {
            AdbQrPayload.wipe(content);
        }
        return true;
    }

    private QrDisplay.Events qrEvents(int id, QrDisplay link) {
        return new QrDisplay.Events() {
            @Override public void onShown(long ttlMs) { onQrShown(id, link, ttlMs); }

            @Override public void onRefused(String why) {
                // 重连时电视不接（正给别的手机显示等）：按连接断了结束（等扫码时 qrRefused 不认）
                onQrEnded(id, link, (s, reattach) -> reattach ? s.qrLinkFailed(clock(), QrDisplay.Failure.LOST)
                        : s.qrRefused(clock(), why), "电视不显示：" + why, false);
            }

            @Override public void onHidden(String why) {
                onQrEnded(id, link, (s, reattach) -> s.qrHidden(clock(), why), "电视撤码：" + why, false);
            }

            @Override public void onFailed(QrDisplay.Failure f) {
                if (f == QrDisplay.Failure.LOST && reattachQr(id, link)) return;
                onQrEnded(id, link, (s, reattach) -> s.qrLinkFailed(clock(), reattach ? QrDisplay.Failure.LOST : f),
                        "到电视的连接：" + f, true);
            }
        };
    }

    /** 系统解冻后连接可能已重置，用同一 sid 和剩余显示期接管原码。 */
    private synchronized boolean reattachQr(int id, QrDisplay lost) {
        if (!currentLinkLocked(id, lost) || !session.isQr() || qrReattaching) return false;
        Phase ph = session.phase;
        if (ph != Phase.WAITING && ph != Phase.PAIRING) return false;
        long left = session.qrDeadline() - now();
        if (qrPassword == null || left <= 0) return false;
        AdbPairingSession.Qr q = session.qr;
        lost.close();
        QrDisplay link = qrDisplays.open(q.host, q.port);
        qrLink = link;
        qrReattaching = true;
        AdbLog.i(TAG, "到电视的二维码连接断了（" + ph + "）：用同一个 sid 重连电视接着管（sid " + q.sid + "，还剩 "
                + sec(left) + " 秒）");
        char[] content = null;
        try {
            content = AdbQrPayload.content(q.service, qrPassword);
            link.reattach(q.sid, q.phoneId, qrPhoneName, content, left, qrEvents(id, link));
        } catch (IllegalArgumentException e) {
            AdbLog.w(TAG, "重连电视的参数不对，不重连：" + e.getMessage());
            qrLink = lost;
            qrReattaching = false;
            link.close();
            return false;
        } finally {
            AdbQrPayload.wipe(content);
        }
        return true;
    }

    private boolean currentLinkLocked(int id, QrDisplay link) { return session.id == id && qrLink == link; }

    private synchronized void onQrShown(int id, QrDisplay link, long ttlMs) {
        if (!currentLinkLocked(id, link)) return;
        if (qrReattaching) {
            qrReattaching = false;
            AdbLog.i(TAG, "重连上电视了，接着管这个码（" + session.phase + "，电视说还剩 " + ttlMs / 1000 + " 秒）");
            return;
        }
        if (session.phase != Phase.TV_PENDING) return;
        AdbPairingSession next = session.qrShown(clock(), ttlMs);
        AdbLog.i(TAG, "电视已显示二维码，等扫码（显示期 " + ttlMs / 1000 + " 秒，距开始 " + sec(now() - session.beganAt) + " 秒）");
        applyLocked(next, false);
        startDiscoveryLocked();
    }

    private interface QrTransition {
        AdbPairingSession apply(AdbPairingSession s, boolean reattach);
    }

    /** 等待中结束会话，本机配对中不打断。linkDown 表示电视未明确撤码。 */
    private synchronized void onQrEnded(int id, QrDisplay link, QrTransition t, String why, boolean linkDown) {
        if (!currentLinkLocked(id, link)) return;
        boolean reattach = qrReattaching;
        qrLink = null;
        qrReattaching = false;
        link.close();
        AdbPairingSession next = t.apply(session, reattach);
        if (next.equals(session)) {
            if (reattach && linkDown) qrTvMayHold = true;
            AdbLog.i(TAG, why + (reattach ? (linkDown ? "（重连没接上）" : "（重连后电视说码已结束）") : "") + "（正在配对，不打断）");
            return;
        }
        if (reattach) AdbLog.i(TAG, linkDown ? "重连电视没接上" : "重连上了，电视说这个码已经结束");
        AdbLog.i(TAG, why + "，结束二维码会话");
        endQrLocked(null);
        stopWorkLocked();
        applyLocked(next, false);
    }

    /** 先擦除密码。why 为 null 时只关连接，电视不会因断连自动撤码。 */
    private void endQrLocked(String why) {
        AdbQrPayload.wipe(qrPassword);
        qrPassword = null;
        QrDisplay link = qrLink;
        qrLink = null;
        qrReattaching = false;
        boolean mayHold = qrTvMayHold;
        qrTvMayHold = false;
        if (link != null) {
            if (why == null) link.close();
            else link.hide(why);
        } else if (why != null && mayHold && session.isQr()) {
            hideOnce(session.qr, why);
        }
    }

    private void hideOnce(AdbPairingSession.Qr q, String why) {
        worker.execute(() -> qrDisplays.hideOnce(q.host, q.port, q.sid, q.phoneId, why));
    }

    private List<Integer> findQr(int s, String service, long timeoutMs) throws InterruptedException {
        return withFindLock(timeoutMs, left -> finder.findByName(AdbServiceFinder.PAIRING, service, left,
                name -> onQrOther(s, service, name)));
    }

    private List<Integer> findQrBefore(int s, String service, long qrDeadline, long timeoutMs) throws InterruptedException {
        long left = qrDeadline - now();
        if (left <= 0) throw new QrExpired();
        return findQr(s, service, Math.min(timeoutMs, left));
    }

    /** 持握手锁复查显示期限，记下获准收尾的代次。 */
    private synchronized void qrAttemptStart(int s, int pg) throws QrExpired {
        if (s != session.id || !session.isQr()) return;
        if (now() >= session.qrDeadline()) throw new QrExpired();
        qrAttemptGen = pg;
    }

    /** 只清失败的尝试，成功保留到结算。 */
    private synchronized void qrAttemptEnd(int pg) {
        if (qrAttemptGen == pg) qrAttemptGen = -1;
    }

    private synchronized void qrAttemptFailed(int pg, AdbPairingException.Peer peer) {
        qrAttemptEnd(pg);
        if (pg == pairGen && session.isQr()) qrEvidence.record(peer);
    }

    private synchronized void qrExpiredBeforeStart(int s, int pg) {
        if (!current(s, pg) || !session.isQr()) return;
        AdbLog.i(TAG, "二维码过了显示期，还没开始下一下握手：不再配，按超时作废");
        settleQrExpiredLocked();
    }

    private void settleQrExpiredLocked() {
        endQrLocked(Protocol.PAIR_QR_WHY_TIMEOUT);
        stopWorkLocked();
        qrAttemptGen = -1;
        applyLocked(session.qrExpired(clock()), false);
    }

    static final class QrExpired extends InterruptedException {
        QrExpired() { super("二维码已过显示期"); }
    }

    static volatile Runnable beforeQrFoundForTest;

    private void onQrOther(int s, String service, String name) {
        if (!AdbQrPayload.isForeign(name, service)) return;
        synchronized (this) {
            if (s != session.id || !session.isQr()) return;
            AdbPairingSession next = session.qrForeign(clock());
            if (next.equals(session)) return;
            AdbLog.i(TAG, "本机冒出了不是镜投的二维码配对服务「" + name + "」：用户扫的可能不是镜投的码，不配它");
            applyLocked(next, false);
        }
    }

    /** broadcast 为 null 时使用显示截止加收尾预算。 */
    private FutureTask<Boolean> startQrPairingLocked(List<Integer> ports, AdbPairingDeadline broadcast) {
        boolean background = broadcast != null;
        if (unpairing()) {
            AdbLog.i(TAG, "找到了自己的二维码服务，但正在解除配对：不配");
            return null;
        }
        long qrDeadline = session.qrDeadline();
        // 查截止和转入 PAIRING 必须用同一时刻。
        AdbPairingSession.Clock ck = clock();
        if (ck.elapsed >= qrDeadline) {
            AdbLog.i(TAG, "找到了服务，但二维码已过期 " + sec(ck.elapsed - qrDeadline) + " 秒：不配，按超时作废");
            settleQrExpiredLocked();
            return null;
        }
        AdbPairingDeadline deadline = background ? broadcast : new AdbPairingDeadline(qrDeadline + QR_FINISH_MS);
        if (qrPassword == null) {
            AdbLog.w(TAG, "找到了服务但密码已经没了，接不下去");
            endQrLocked(Protocol.PAIR_QR_WHY_FAILED);
            stopWorkLocked();
            applyLocked(session.qrFound(ck, ports.get(0)).pairResult(clock(), session.id, Fallback.Kind.FAILED, null), false);
            return null;
        }
        Runnable hook = beforeQrFoundForTest;
        if (hook != null) hook.run();
        AdbPairingSession next = session.qrFound(ck, ports.get(0));
        if (next.phase != Phase.PAIRING) {
            AdbLog.w(TAG, "找到服务后没进配对中（" + next + "），按超时作废");
            settleQrExpiredLocked();
            return null;
        }
        stopDiscoveryLocked();
        rememberPortsLocked(ports);
        submittedAt = foundAt;
        applyLocked(next, true);
        int s = next.id;
        int pg = ++pairGen;
        long t0 = submittedAt;
        char[] secret = qrPassword.clone(); // 配对线程用完清零；任务被撤时也清零（复检 m6）；本份在会话结束时清零
        qrSecret = secret;
        qrEvidence = new AdbQrPairEvidence();
        String service = next.qr.service;
        int timeout = background ? BACKGROUND_PAIR_TIMEOUT_MS : QR_PAIR_TIMEOUT_MS;
        List<Integer> candidates = Fallback.candidates(null, ports);
        // QR 由 qrPaired 回报启动助手，配对线程不重复启动。
        FutureTask<Boolean> task = new FutureTask<Boolean>(() -> pairNow(s, pg, secret, candidates, t0, timeout, false,
                deadline, ms -> findQrBefore(s, service, qrDeadline, ms))) {
            @Override protected void done() {
                // 执行前被撤销时不会进入 pairNow 的 finally。
                AdbQrPayload.wipe(secret);
            }
        };
        return executePairingLocked(task, deadline);
    }

    private FutureTask<Boolean> executePairingLocked(FutureTask<Boolean> task, AdbPairingDeadline deadline) {
        pairing = task;
        pairingDeadline = deadline;
        worker.execute(task);
        return task;
    }

    public Future<Boolean> kickQr(AdbPairingDeadline deadline) { return kickQr(-1, deadline); }

    /** 负号代表页面操作。广播只接受原会话，找不到则改成 retry 并恢复背景发现。 */
    public Future<Boolean> kickQr(int sessionId, AdbPairingDeadline deadline) {
        long findMs;
        int id;
        String service;
        synchronized (this) {
            ensureRestoredLocked();
            if (!session.isQr()) return null;
            if (sessionId >= 0 && session.id != sessionId) {
                AdbLog.i(TAG, "「我已扫码」是会话 " + sessionId + " 的旧通知点的，现在是会话 " + session.id + "：不动");
                return null;
            }
            if (session.phase == Phase.PAIRING) return pairing;
            if (session.phase != Phase.WAITING) return null;
            if (now() >= session.qrDeadline()) {
                AdbLog.i(TAG, "「我已扫码」时二维码已过期：按超时作废");
                settleQrExpiredLocked();
                return null;
            }
            // 拿锁后按剩余广播时间预留握手预算；不足时保留后台发现。
            findMs = Math.min(QR_KICK_FIND_MS, deadline.left() - KICK_PAIR_RESERVE_MS);
            if (findMs < MIN_REFIND_MS) {
                AdbLog.i(TAG, "「我已扫码」的广播只剩 " + deadline.left() + " ms，不够找再配：通知换成再点一次");
                applyLocked(session.qrKicked(clock()).qrKickMissed(clock()), false);
                return null;
            }
            applyLocked(session.qrKicked(clock()), false);
            stopDiscoveryLocked();
            id = session.id;
            service = session.qr.service;
        }
        long t0 = now();
        List<Integer> ports;
        try {
            ports = findQr(id, service, findMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        synchronized (this) {
            if (session.id != id) return null;
            if (session.phase == Phase.PAIRING) return pairing;
            if (session.phase != Phase.WAITING) return null;
            if (ports.isEmpty()) {
                AdbLog.i(TAG, "「我已扫码」后找了 " + sec(now() - t0) + " 秒，没找到自己的服务：通知换成再点一次");
            } else {
                AdbLog.i(TAG, "「我已扫码」后 " + sec(now() - t0) + " 秒找到自己的服务，端口 " + ports);
                if (deadline.left() >= MIN_HANDSHAKE_MS) return startQrPairingLocked(ports, deadline);
                AdbLog.i(TAG, "找到时广播只剩 " + deadline.left() + " ms，不够握手：通知换成再点一次");
            }
            applyLocked(session.qrKickMissed(clock()), false);
            startDiscoveryLocked();
            return null;
        }
    }

    // 使用同一通知 id 直接替换为 N1，避免先撤再发。
    private void leaveQrLocked() {
        endQrLocked(session.phase.open() ? Protocol.PAIR_QR_WHY_FALLBACK : null);
        stopWorkLocked();
        session = session.cancel(clock());
    }

    public void switchToCode() {
        offMain(() -> {
            synchronized (this) {
                ensureRestoredLocked();
                if (session.isQr()) {
                    AdbLog.i(TAG, "改用配对码");
                    leaveQrLocked();
                }
            }
            beginNow();
        });
    }

    public void switchToCode(int sessionId) { offMain(() -> qrAction(sessionId, true)); }
    public void endQr(int sessionId) { offMain(() -> qrAction(sessionId, false)); }

    /** N11 的校验和动作必须在同一个临界区。已结束的同号会话也不接受旧通知。 */
    private synchronized void qrAction(int sessionId, boolean toCode) {
        ensureRestoredLocked();
        boolean active = session.phase.open() || pairing != null;
        if (!session.isQr() || session.id != sessionId || !active) {
            if (toCode && session.isQr() && session.id == sessionId) {
                AdbLog.i(TAG, "「改用配对码」点的时候会话 " + sessionId + " 已经 " + session.phase + "：不动");
            } else {
                String action = toCode ? "改用配对码" : "不配了";
                AdbLog.i(TAG, "「" + action + "」是会话 " + sessionId + " 的旧通知点的，现在是会话 " + session.id + "：不动");
            }
            return;
        }
        if (toCode) {
            AdbLog.i(TAG, "改用配对码（通知）");
            leaveQrLocked();
            beginNow();
        } else {
            endNow();
        }
    }

    public void setQrPip(boolean inPip) {
        offMain(() -> {
            synchronized (this) {
                ensureRestoredLocked();
                AdbPairingSession next = session.qrPip(clock(), inPip);
                if (!next.equals(session)) applyLocked(next, false);
            }
        });
    }

    /** 小窗自行拉起；系统拦截后台启动时可点 N7 返回。 */
    private void returnToAppLocked(AdbPairingSession s) {
        if (s.qr != null && s.qr.pip) return;
        try {
            app.startActivity(AdbPairingNotifier.openPairingIntent(app));
            AdbLog.i(TAG, "二维码配好了：试着回到镜投（系统不放行时靠通知）");
        } catch (RuntimeException e) {
            AdbLog.i(TAG, "二维码配好了，系统不让从后台回到镜投，靠通知：" + e.getClass().getSimpleName());
        }
    }

    synchronized QrDisplay qrLink() { return qrLink; }
    void checkWifiForTest() { timer.post(wifiCheck); }
    android.os.Handler timerForTest() { return timer; }
    synchronized char[] qrSecretForTest() { return qrSecret; }
    synchronized boolean qrPasswordHeld() { return qrPassword != null; }

    // —— 内部 ——

    private void resetSessionLocked() {
        foundAt = 0;
        submittedAt = 0;
        found = Collections.emptyList();
        seenPorts.clear();
    }

    private void cancelLocked() {
        endQrLocked(Protocol.PAIR_QR_WHY_CANCEL);
        stopWorkLocked();
        applyLocked(session.cancel(clock()), false);
    }

    private void stopWorkLocked() {
        pairGen++;
        successToken = 0;
        stopDiscoveryLocked();
        if (pairing != null) {
            pairing.cancel(true);
            pairing = null;
        }
        pairingDeadline.cancel();
        pairingDeadline = AdbPairingDeadline.NONE;
        found = Collections.emptyList();
    }

    /** repost 用于让输入框停止转圈，锁屏时更新提示不响。 */
    private void applyLocked(AdbPairingSession next, boolean repost) { applyLocked(next, repost, true); }

    private void applyLocked(AdbPairingSession next, boolean repost, boolean alert) {
        AdbPairingSession prev = session;
        session = next;
        published = next;
        if (successToken != 0 && (next.id != successSession || !next.phase.paired())) successToken = 0;
        if (next.phase == Phase.PREPARING && (prev == null || !expectsHelper(prev.phase))) {
            helperFresh = false;
            pairedAt = now();
        }
        if (!next.equals(prev)) {
            persistLocked(next);
            AdbLog.i(TAG, "会话：" + prev + " → " + next);
        }
        AdbPairingNotice notice = AdbPairingNotice.of(next);
        switch (noticeChange(shown, notice, repost, prev != null && next.until != prev.until)) {
            case CANCEL -> cancelNoticeLocked();
            case SHOW -> showLocked(notice, alert);
            case EXTEND -> showLocked(notice, false);
            case KEEP -> { }
        }
        timer.removeCallbacks(resultExpiry);
        if (isResult(next.phase)) timer.postDelayed(resultExpiry, RESULT_KEEP_MS);
        if (next.phase.open()) {
            watchSessionLocked();
        } else {
            timer.removeCallbacks(deadlineCheck);
            stopWifiWatchLocked();
            stopScreenWatchLocked();
            if (next.phase != Phase.PREPARING) AdbPairingKeepAlive.stop(app);
        }
        if (prev == null || next.phase != prev.phase || next.failure != prev.failure
                || !java.util.Objects.equals(next.qr, prev.qr) || next.locked != prev.locked) {
            AdbPairingSnapshot snap = new AdbPairingSnapshot(next, now(), null, AdbPairingKeepAlive.running());
            boolean qrPaired = next.isQr() && next.phase == Phase.PREPARING
                    && prev != null && prev.id == next.id && prev.phase == Phase.PAIRING
                    && !unpairing();
            report(snap, qrPaired);
            notifyListeners();
        }
    }

    private enum NoticeChange { KEEP, CANCEL, SHOW, EXTEND }

    // M4：同内容的填码通知也要静默刷新系统撤销时间；QR 的显示期不滑动。
    private static NoticeChange noticeChange(AdbPairingNotice shown, AdbPairingNotice next, boolean repost, boolean moved) {
        if (next == null) return shown == null ? NoticeChange.KEEP : NoticeChange.CANCEL;
        if (repost || !next.equals(shown)) return NoticeChange.SHOW;
        return next.hasInput() && moved ? NoticeChange.EXTEND : NoticeChange.KEEP;
    }

    private void notifyListeners() {
        main.post(() -> {
            AdbPairingSnapshot full = snapshot();
            for (Listener l : listeners) l.onPairing(full);
        });
    }

    private void report(AdbPairingSnapshot snap, boolean qrPaired) {
        AdbPairingSession.Qr q = snap.qr;
        boolean liveQr = q != null && snap.phase.open();
        VdBuiltin.reportPairing(app, snap.enginePhase(), snap.engineError(), snap.engineMode(),
                q == null ? "" : q.tvName, liveQr ? q.deadline : 0, q == null ? 0 : q.kicks,
                liveQr && q.pip, liveQr && q.foreign, liveQr && snap.locked, qrPaired);
    }

    private void restoreLocked() {
        SharedPreferences p = app.getSharedPreferences(SESSION_PREFS, Context.MODE_PRIVATE);
        Map<String, String> m = new HashMap<>();
        for (Map.Entry<String, ?> e : p.getAll().entrySet()) m.put(e.getKey(), String.valueOf(e.getValue()));
        AdbPairingSession saved = AdbPairingSession.fromMap(m);
        AdbPairingSession next = saved.restore(clock(),
                AdbPairingSession.pairedDuring(saved, AndroidAdb.paired(app), AndroidAdb.pairedSession(app)));
        assistSessionId = 0;
        if (orphanedAssist(saved, next, parseId(m.get(ASSIST_KEY)))) {
            AdbLog.i(TAG, "恢复配对会话：" + saved + " 是帮你点开的，帮你点已经不在进行，结束会话、撤通知");
            next = next.cancel(clock());
        }
        notifNow = AdbPairingNotifCheck.read(app);
        session = saved;
        AdbLog.i(TAG, "恢复配对会话：" + saved + (next.equals(saved) ? "" : " → " + next));
        shown = null;
        AdbPairingNotice notice = AdbPairingNotice.of(next);
        session = next;
        published = next;
        helperFresh = next.phase != Phase.PREPARING;
        pairedAt = next.changedAt;
        if (!next.equals(saved)) persistLocked(next);
        // 只静默补发会话内通知，避免每次启动重复报告结果。
        if (notice != null && next.phase.open()) showLocked(notice, false);
        else if (saved.phase.open()) AdbPairingNotifier.cancel(app);
        if (saved.isQr() && saved.phase.open()) {
            // 进程重启后密码已丢失，用新连接补发 hide。
            hideOnce(saved.qr, next.phase.paired() ? Protocol.PAIR_QR_WHY_PAIRED : Protocol.PAIR_QR_WHY_FAILED);
        }
        if (next.phase.open()) {
            if (next.port != null) {
                found = Collections.singletonList(next.port);
                seenPorts.add(next.port);
            }
            watchSessionLocked();
            if (next.phase == Phase.WAITING) startDiscoveryLocked();
        }
        if (isResult(next.phase)) {
            timer.postDelayed(resultExpiry, Math.max(0, RESULT_KEEP_MS - (now() - next.changedAt)));
        }
        report(new AdbPairingSnapshot(next, now(), null, false), false);
        if (next.phase != Phase.IDLE) notifyListeners();
    }

    private synchronized void expireResult() {
        if (!isResult(session.phase)) return;
        long left = RESULT_KEEP_MS - (now() - session.changedAt);
        if (left > 0) {
            timer.postDelayed(resultExpiry, left);
            return;
        }
        AdbLog.i(TAG, "配对结果放了 " + RESULT_KEEP_MS / 60_000 + " 分钟没人看，清掉：" + session);
        applyLocked(session.cancel(clock()), false);
    }

    static boolean orphanedAssist(AdbPairingSession saved, AdbPairingSession next, int assistId) {
        return assistId != 0 && assistId == saved.id && !saved.isQr() && saved.phase.open() && next.phase.open();
    }

    private static int parseId(String v) {
        if (v == null || v.isEmpty()) return 0;
        try {
            return Integer.parseInt(v);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    private void persistLocked(AdbPairingSession s) {
        SharedPreferences prefs = app.getSharedPreferences(SESSION_PREFS, Context.MODE_PRIVATE);
        Map<String, String> values = s.toMap();
        if (assistSessionId != 0 && assistSessionId == s.id && s.phase.open()) {
            values.put(ASSIST_KEY, Integer.toString(assistSessionId));
        }
        // 冻结前必须同步落盘；部分 ROM 的首次 fsync 竞争失败会先更新内存，立即重试一次。
        if (!commitSession(prefs, values) && !commitSession(prefs, values)) AdbLog.w(TAG, "配对会话没写进去");
    }

    static boolean commitSession(SharedPreferences prefs, Map<String, String> values) {
        SharedPreferences.Editor e = prefs.edit().clear();
        for (Map.Entry<String, String> kv : values.entrySet()) e.putString(kv.getKey(), kv.getValue());
        return e.commit();
    }

    private static boolean expectsHelper(Phase p) { return p == Phase.PREPARING || p == Phase.PROBLEM; }

    private synchronized void onHelperStage(Stage st, long round) {
        ensureRestoredLocked();
        if (!expectsHelper(session.phase)) return;
        if (!currentStageLocked(st, round)) {
            AdbLog.i(TAG, "助手阶段 " + st + " 是配对成功前那一轮的（引擎还没清），不当成这次的失败");
            return;
        }
        AdbPairingSession next = switch (st) {
            case READY -> session.helperReady(clock());
            case FAILED, FAILED_STOPPED, REVOKED -> session.helperFailed(clock(), AdbPairingHelperBridge.failureOf(st));
            case PREPARING -> session.helperRetrying(clock());
            case IDLE -> session;
        };
        if (!next.equals(session)) applyLocked(next, false);
    }

    private static boolean failure(Stage st) { return st == Stage.FAILED || st == Stage.FAILED_STOPPED || st == Stage.REVOKED; }

    /** 已知轮次以开始时刻为准，防止旧 READY 覆盖 PROBLEM。无轮次时看 helperFresh。 */
    private boolean currentStageLocked(Stage st, long round) {
        if (session.phase == Phase.PROBLEM) return round <= 0 || round >= pairedAt;
        if (session.phase != Phase.PREPARING) return true;
        if (!failure(st)) {
            helperFresh = true;
            return true;
        }
        return round > 0 ? round >= pairedAt : helperFresh;
    }

    private synchronized boolean currentStage(Stage st, long round) { return currentStageLocked(st, round); }
    private boolean successCurrentLocked() { return session.phase == Phase.PREPARING && sameSuccessLocked(); }

    private boolean sameSuccessLocked() {
        return session.id == successSession && pairGen == successGen && !unpairing();
    }

    private boolean ownsSuccessLocked(Future<?> job) { return job != null && job == successJob; }

    private void startDiscoveryLocked() {
        stopDiscoveryLocked();
        int s = session.id;
        int g = discoveryGen;
        discovery = worker.submit(() -> discover(s, g));
    }

    private void stopDiscoveryLocked() {
        discoveryGen++;
        if (discovery != null) discovery.cancel(true);
        discovery = null;
    }

    private void discover(int s, int g) {
        long t0 = now();
        try {
            while (true) {
                long left;
                synchronized (this) {
                    if (!currentDiscoveryLocked(s, g) || !session.phase.open()) return;
                    left = session.until - now();
                }
                if (left <= 0) return;
                String qrService;
                synchronized (this) { qrService = session.isQr() ? session.qr.service : null; }
                long chunk = Math.min(left, FIND_CHUNK_MS);
                List<Integer> ports = qrService == null ? find(chunk) : findQr(s, qrService, chunk);
                if (!ports.isEmpty()) {
                    onFound(s, g, ports, now() - t0, qrService != null);
                    return;
                }
            }
        } catch (InterruptedException e) {
        } catch (RuntimeException e) {
            AdbLog.w(TAG, "找配对弹框出错", e);
        } finally {
            synchronized (this) {
                if (g == discoveryGen) discovery = null;
            }
        }
    }

    public interface PortSource {
        List<Integer> find(AdbServiceFinder finder, long timeoutMs) throws InterruptedException;
    }

    public static final PortSource ALL_PAIRING_PORTS = (f, timeoutMs) -> f.findPorts(AdbServiceFinder.PAIRING, timeoutMs);
    private volatile PortSource portSource = ALL_PAIRING_PORTS;

    public void setPortSource(PortSource source) { portSource = source != null ? source : ALL_PAIRING_PORTS; }

    private List<Integer> find(long timeoutMs) throws InterruptedException {
        return withFindLock(timeoutMs, left -> portSource.find(finder, left));
    }

    interface Search { List<Integer> run(long timeoutMs) throws InterruptedException; }

    /** 等上次注销系统监听也要扣除本次寻找预算。 */
    List<Integer> withFindLock(long timeoutMs, Search search) throws InterruptedException {
        long end = now() + Math.max(0, timeoutMs);
        if (!findLock.tryLock(Math.max(0, timeoutMs), java.util.concurrent.TimeUnit.MILLISECONDS)) {
            AdbLog.i(TAG, "等上一次寻找让出用完了这次的 " + timeoutMs + " ms，不再找");
            return Collections.emptyList();
        }
        try {
            long left = end - now();
            if (left <= 0) return Collections.emptyList();
            List<Integer> ports = search.run(left);
            return ports == null ? Collections.emptyList() : ports;
        } finally {
            findLock.unlock();
        }
    }

    private boolean currentDiscoveryLocked(int id, int generation) {
        return session.id == id && discoveryGen == generation;
    }

    private synchronized void onFound(int id, int generation, List<Integer> ports, long searchMs, boolean qr) {
        if (!currentDiscoveryLocked(id, generation) || pairing != null) return;
        if (qr) {
            AdbLog.i(TAG, "找到自己的二维码配对服务，端口 " + ports + "：这次找了 " + sec(searchMs) + " 秒，距开始 "
                    + sec(now() - session.beganAt) + " 秒");
            startQrPairingLocked(ports, null);
        } else {
            rememberPortsLocked(ports);
            AdbLog.i(TAG, "找到配对端口 " + ports + "：这次找了 " + sec(searchMs) + " 秒，距开始 " + sec(foundAt - session.beganAt) + " 秒");
            applyLocked(session.found(clock(), ports.get(0)), false);
        }
    }

    private void rememberPortsLocked(List<Integer> ports) {
        found = new ArrayList<>(ports);
        seenPorts.addAll(ports);
        foundAt = now();
    }

    private Boolean pairNow(int s, int pg, char[] code, List<Integer> candidates, long t0, int timeoutMs, boolean startHelper,
            AdbPairingDeadline deadline, Fallback.Finder refinder) {
        AdbIdentitySource.PairingKey key = null;
        try {
            AdbIdentity identity;
            try {
                key = pairingKeys.get(app);
                identity = key.identity;
            } catch (IOException | AdbKeyUnreadableException | RuntimeException e) {
                AdbLog.w(TAG, "准备配对用的钥匙失败（距填码 " + sec(now() - t0) + " 秒）", e);
                onPairResult(s, pg, null, failedAttempt(), t0, false);
                return false;
            }
            Fallback.Result r = Fallback.run(candidates, port -> {
                long a = now();
                // 退避等本地失败没有到达对端，不作被抢先的证据。
                boolean[] reached = {false};
                try {
                    handshake.run(() -> {
                        // 握手锁和退避都可能耗尽窗口，入锁后复核代次和截止。
                        if (!current(s, pg)) throw new Abandoned("会话或代次已变");
                        int t = deadline.stepTimeout(timeoutMs);
                        if (t < MIN_HANDSHAKE_MS) throw new Abandoned("离截止只剩 " + deadline.left() + " ms");
                        qrAttemptStart(s, pg);
                        reached[0] = true;
                        try {
                            portPairer.pair(identity, port, code, t, deadline);
                        } catch (AdbPairingException e) {
                            qrAttemptEnd(pg);
                            // 广播结束时撤掉了连接：是我们自己关的，不算 adbd 的握手失败
                            if (deadline.cancelled()) throw new Abandoned("截止时间到了，连接已撤掉");
                            throw e;
                        } catch (RuntimeException e) {
                            qrAttemptEnd(pg);
                            throw e;
                        }
                        // 清共享退避，保留静默续期所用的上次成功连接时刻。
                        VdBuiltinLocks.GATE.onConnected(VdBuiltinLocks.GATE.lastOkAt());
                        return null;
                    });
                    AdbLog.i(TAG, "端口 " + port + " 配对成功（这一次 " + sec(now() - a) + " 秒）");
                    return null;
                } catch (AdbPairingException e) {
                    AdbPairingException.Peer peer = reached[0] ? e.peer : AdbPairingException.Peer.NONE;
                    AdbLog.i(TAG, "端口 " + port + " 没配成：" + e.reason + "/" + peer + "（这一次 " + sec(now() - a) + " 秒）"
                            + (e.getMessage() != null ? "：" + e.getMessage() : ""));
                    qrAttemptFailed(pg, peer);
                    return e.reason;
                } catch (InterruptedException e) {
                    throw e;
                } catch (Exception e) {
                    AdbLog.w(TAG, "端口 " + port + " 配对出错", e);
                    qrAttemptFailed(pg, reached[0] ? AdbPairingException.Peer.OTHER : AdbPairingException.Peer.NONE);
                    return AdbPairingException.Reason.PROTOCOL;
                }
            }, refind -> {
                long timeout = Math.min(refind, deadline.left());
                if (timeout < MIN_REFIND_MS) {
                    AdbLog.i(TAG, "候选端口都连不上，离截止只剩 " + deadline.left() + " ms，不再找配对服务");
                    return Collections.emptyList();
                }
                AdbLog.i(TAG, "候选端口都连不上，再找 " + timeout / 1000 + " 秒配对服务");
                long a = now();
                List<Integer> again = refinder.find(timeout);
                synchronized (this) { seenPorts.addAll(again); }
                AdbLog.i(TAG, "再找到 " + (again.isEmpty() ? "无" : again.toString()) + "（找了 " + sec(now() - a) + " 秒）");
                return again;
            }, REFIND_MS);
            return onPairResult(s, pg, key, r, t0, startHelper, deadline);
        } catch (InterruptedException e) {
            AdbLog.i(TAG, "配对被停止（距填码 " + sec(now() - t0) + " 秒）"
                    + (e instanceof Abandoned || e instanceof QrExpired ? "：" + e.getMessage() : ""));
            if (e instanceof QrExpired) qrExpiredBeforeStart(s, pg);
            else if (deadline.over()) giveUp(s, pg);
            return false;
        } catch (RuntimeException e) {
            AdbLog.w(TAG, "配对出错（距填码 " + sec(now() - t0) + " 秒）", e);
            onPairResult(s, pg, key, failedAttempt(), t0, false);
            return false;
        } finally {
            AdbQrPayload.wipe(code);
        }
    }

    static void resetForTest() {
        synchronized (AdbPairingCoordinator.class) { instance = null; }
        AdbPairingNotifier.resetForTest();
    }

    Context appContext() { return app; }
    private synchronized boolean current(int s, int pg) { return currentLocked(s, pg); }

    private boolean currentLocked(int s, int pg) {
        return s == session.id && pg == pairGen && session.phase == Phase.PAIRING;
    }

    private synchronized void giveUp(int s, int pg) {
        if (!current(s, pg)) return;
        AdbLog.i(TAG, "截止时间到了还没配完：这次按没配上结算");
        settleOutOfTimeLocked();
    }

    static final class Abandoned extends InterruptedException {
        Abandoned(String why) { super(why); }
    }

    synchronized int pairGen() { return pairGen; }

    boolean onPairResult(int s, int pg, AdbIdentitySource.PairingKey key, Fallback.Result r, long t0, boolean startHelper) {
        return onPairResult(s, pg, key, r, t0, startHelper, AdbPairingDeadline.NONE);
    }

    boolean onPairResult(int s, int pg, AdbIdentitySource.PairingKey key, Fallback.Result r, long t0, boolean startHelper,
            AdbPairingDeadline deadline) {
        long took = now() - t0;
        String tried = "试过端口 " + r.tried + (r.searchedAgain ? "，含再找" : "");
        synchronized (this) {
            AdbLog.i(TAG, "配对结果 " + r.kind + "（端口 " + r.port + (r.reason != null ? "，" + r.reason : "") + "），填码后 "
                    + sec(took) + " 秒；" + tried);
            if (!currentLocked(s, pg)) {
                AdbLog.i(TAG, "配对结果晚到（会话或代次已变），丢掉");
                return false;
            }
            if (deadline != null && deadline.over()) {
                AdbLog.i(TAG, "配对结果在截止时间之后才回来（" + deadline + "），不提交，按没配上结算");
                settleOutOfTimeLocked();
                return false;
            }
            AdbPairingDeadline d = deadline != null ? deadline : AdbPairingDeadline.NONE;
            if (r.kind == Fallback.Kind.SUCCESS && !AndroidAdb.commitPairing(app, key, s, () -> !d.over())) {
                if (d.over()) {
                    // 同步落盘跨过截止，标记已回滚，按超时结算。
                    AdbLog.i(TAG, "提交配对的过程中过了截止时间（" + d + "），不算配好，按没配上结算");
                    settleOutOfTimeLocked();
                    return false;
                }
                r = new Fallback.Result(Fallback.Kind.FAILED, r.port, null, r.tried, r.searchedAgain);
            }
            if (r.kind == Fallback.Kind.SUCCESS) {
                // 引擎在 PREPARING 回报中读取凭据，必须先绑定成功再发布。
                successSession = s;
                successGen = pairGen;
                successJob = pairing;
                successToken = tokenOf(s, pairGen);
            }
            settleLocked(s, r);
            if (r.kind == Fallback.Kind.SUCCESS && startHelper && successCurrentLocked()) {
                bridge.startAfterPairing(AdbPairingHelperBridge.FOREGROUND, successToken);
            }
        }
        AdbPairingEnv.refresh(app);
        return r.kind == Fallback.Kind.SUCCESS;
    }

    private void settleLocked(int s, Fallback.Result r) {
        pairing = null;
        pairingDeadline = AdbPairingDeadline.NONE;
        // 结果回来时屏幕关着 / 锁着：也算锁过屏（ACTION_SCREEN_OFF 可能因为镜投被冻住还没送到）
        AdbPairingSession base = r.kind != Fallback.Kind.SUCCESS && screenLockedNow() ? session.screenLocked(clock()) : session;
        boolean qr = session.isQr();
        AdbPairingSession next;
        if (qr) {
            // M6：对端迹象和本地失败分开判断；先发 hide、擦除密码，再更新通知。
            AdbPairingFailure qf = qrEvidence.failure(r.kind);
            if (qf != null) AdbLog.i(TAG, "二维码配对没配上：" + qf + "（" + r.kind + "，" + qrEvidence + "）");
            next = base.qrPairResult(clock(), s, qf);
            qrAttemptGen = -1;
            endQrLocked(r.kind == Fallback.Kind.SUCCESS ? Protocol.PAIR_QR_WHY_PAIRED : Protocol.PAIR_QR_WHY_FAILED);
        } else {
            next = base.pairResult(clock(), s, r.kind, r.port);
        }
        switch (afterPairing(qr, r.kind)) {
            case STOP -> {
                stopDiscoveryLocked();
                found = Collections.emptyList();
            }
            case RETAIN -> found = r.port == null ? Collections.emptyList() : Collections.singletonList(r.port);
            case REFIND -> {
                found = Collections.emptyList();
                startDiscoveryLocked();
            }
        }
        applyLocked(next, true);
        if (qr && r.kind == Fallback.Kind.SUCCESS && !unpairing()) returnToAppLocked(next);
    }

    private enum Discovery { STOP, RETAIN, REFIND }

    private static Discovery afterPairing(boolean qr, Fallback.Kind kind) {
        if (qr || kind == Fallback.Kind.SUCCESS) return Discovery.STOP;
        return kind == Fallback.Kind.WRONG_CODE ? Discovery.RETAIN : Discovery.REFIND;
    }

    private void watchSessionLocked() {
        timer.removeCallbacks(deadlineCheck);
        timer.postDelayed(deadlineCheck, Math.max(0, session.until - now()));
        startWifiWatchLocked();
        startScreenWatchLocked();
    }

    private synchronized void checkDeadline() {
        if (!session.phase.open()) return;
        long left = session.until - now();
        if (left > 0) {
            timer.postDelayed(deadlineCheck, left);
            return;
        }
        if (pairing != null) {
            if (session.isQr()) checkQrPairingDeadlineLocked();
            else timer.postDelayed(deadlineCheck, DEADLINE_RECHECK_MS);
            return;
        }
        if (session.isQr()) {
            AdbLog.i(TAG, session.phase == Phase.TV_PENDING ? "电视一直没回「已显示」，按连不上电视处理"
                    : "二维码显示期到了还没扫到，作废（距开始 " + sec(now() - session.beganAt) + " 秒）");
            endQrLocked(session.phase == Phase.TV_PENDING ? Protocol.PAIR_QR_WHY_CANCEL
                    : Protocol.PAIR_QR_WHY_TIMEOUT);
        } else {
            AdbLog.i(TAG, "从最后一次开始、回到页面或填码起 10 分钟没配上，停止寻找、撤掉填码通知（距开始 "
                    + sec(now() - session.beganAt) + " 秒）");
        }
        stopWorkLocked();
        applyLocked(session.tick(clock()), false);
    }

    /** 等待锁、重新寻找、两次握手之间均无收尾资格。 */
    private void checkQrPairingDeadlineLocked() {
        long over = now() - session.qrDeadline();
        if (qrAttemptGen != pairGen) {
            AdbLog.i(TAG, "二维码过了显示期，配对还没开始握手：不再开始，按超时作废");
            settleQrExpiredLocked();
            return;
        }
        long left = QR_FINISH_MS - over;
        if (left > 0) {
            timer.postDelayed(deadlineCheck, Math.min(left, DEADLINE_RECHECK_MS));
            return;
        }
        AdbLog.i(TAG, "二维码过了显示期 " + sec(over) + " 秒，截止前开始的那一下握手还没结果：撤掉，按没配上结算");
        FutureTask<Boolean> p = pairing;
        AdbPairingDeadline d = pairingDeadline;
        settleOutOfTimeLocked();
        d.cancel();
        if (p != null) p.cancel(true);
    }

    private void startWifiWatchLocked() {
        if (wifiWatch != null) return;
        ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
        if (cm == null) return;
        wifiNets.clear();
        ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network network) {
                synchronized (AdbPairingCoordinator.this) { wifiNets.add(network); }
            }

            @Override public void onLost(Network network) {
                boolean none;
                synchronized (AdbPairingCoordinator.this) {
                    wifiNets.remove(network);
                    none = wifiNets.isEmpty();
                }
                if (none) {
                    timer.removeCallbacks(wifiCheck);
                    timer.postDelayed(wifiCheck, WIFI_LOST_GRACE_MS);
                }
            }
        };
        try {
            cm.registerNetworkCallback(AdbPairingEnv.wifiRequest(), cb, timer);
            wifiWatch = cb;
        } catch (RuntimeException e) {
            AdbLog.w(TAG, "监听 Wi‑Fi 失败（断网时页面不会马上知道）", e);
        }
    }

    private void stopWifiWatchLocked() {
        timer.removeCallbacks(wifiCheck);
        if (wifiWatch == null) return;
        try {
            app.getSystemService(ConnectivityManager.class).unregisterNetworkCallback(wifiWatch);
        } catch (RuntimeException ignored) {
        }
        wifiWatch = null;
        wifiNets.clear();
    }

    private void checkWifi() {
        if (wifiProbe.onWifi(app)) return;
        synchronized (this) {
            if (!session.phase.open() || pairing != null) return;
            AdbLog.i(TAG, "配对中断开了 Wi‑Fi，结束会话");
            if (session.isQr()) endQrLocked(Protocol.PAIR_QR_WHY_CANCEL);
            stopWorkLocked();
            applyLocked(session.wifiLost(clock()), false);
        }
    }

    private void startScreenWatchLocked() {
        if (screenWatch != null) return;
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction())) onScreenLocked();
            }
        };
        try {
            // 只收系统的受保护广播，不用标 exported
            app.registerReceiver(r, new IntentFilter(Intent.ACTION_SCREEN_OFF), null, timer);
            screenWatch = r;
        } catch (RuntimeException e) {
            AdbLog.w(TAG, "监听锁屏失败（锁屏后填码只会报没找到弹框）", e);
        }
    }

    private void stopScreenWatchLocked() {
        if (screenWatch == null) return;
        try {
            app.unregisterReceiver(screenWatch);
        } catch (RuntimeException ignored) {
        }
        screenWatch = null;
    }

    private synchronized void onScreenLocked() {
        if (!session.phase.open()) return;
        AdbPairingSession next = session.screenLocked(clock());
        if (next.equals(session)) return;
        boolean dropPort = session.phase == Phase.FOUND;
        AdbLog.i(TAG, "配对中锁屏了（系统会关掉配对码弹框）：" + session.phase
                + (dropPort ? "，作废已找到的端口、接着找" : ""));
        if (dropPort) {
            found = Collections.emptyList();
            startDiscoveryLocked();
        }
        applyLocked(next, false, false);
    }

    private boolean screenLockedNow() {
        try {
            PowerManager pm = app.getSystemService(PowerManager.class);
            if (pm != null && !pm.isInteractive()) return true;
            KeyguardManager km = app.getSystemService(KeyguardManager.class);
            return km != null && km.isKeyguardLocked();
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void showLocked(AdbPairingNotice notice, boolean alert) {
        if (notice == null) return;
        shown = notice;
        int gen = ++shownGen;
        timer.removeCallbacksAndMessages(realertToken);
        AdbLog.i(TAG, "通知：" + notice.describe() + (alert && notice.alerts() ? "（响）" : ""));
        AdbPairingNotifier.show(app, notice, session.id, alert, timeoutFor(notice));
        scheduleRealertLocked(notice, gen, 0);
    }

    private void scheduleRealertLocked(AdbPairingNotice notice, int gen, int sent) {
        Long delay = AdbPairingNotice.realertAfter(notice, sent);
        if (delay == null) return;
        timer.postAtTime(() -> {
            synchronized (this) {
                if (gen != shownGen) return;
                AdbLog.i(TAG, "没人填，第 " + (sent + 1) + " 次再提醒（隔 " + delay / 1000 + " 秒）");
                AdbPairingNotifier.show(app, notice, session.id, true, timeoutFor(notice));
                scheduleRealertLocked(notice, gen, sent + 1);
            }
        }, realertToken, SystemClock.uptimeMillis() + delay);
    }

    private long timeoutFor(AdbPairingNotice notice) {
        if (notice.hasInput()) return Math.max(1_000L, session.windowLeft(now()));
        if (notice.isQrWaiting()) return Math.max(1_000L, session.qrDeadline() - now());
        return notice.timeoutMs();
    }

    private void cancelNoticeLocked() {
        shown = null;
        shownGen++;
        timer.removeCallbacksAndMessages(realertToken);
        AdbPairingNotifier.cancel(app);
    }

    private static AdbPairingSession.Clock clock() {
        return new AdbPairingSession.Clock(SystemClock.elapsedRealtime(), System.currentTimeMillis());
    }

    private static long now() { return SystemClock.elapsedRealtime(); }
    static String sec(long ms) { return String.format(Locale.ROOT, "%.1f", ms / 1000.0); }

    /** 先试填码带来的端口，再试已发现的。仅全部连接失败时重找一次，跳过已试端口。 */
    static final class Fallback {
        enum Kind { SUCCESS, WRONG_CODE, NOT_FOUND, FAILED }

        interface Pairer { AdbPairingException.Reason pair(int port) throws InterruptedException; }

        interface Finder { List<Integer> find(long timeoutMs) throws InterruptedException; }

        static final class Result {
            final Kind kind;
            final Integer port;
            final AdbPairingException.Reason reason;
            final List<Integer> tried;
            final boolean searchedAgain;

            Result(Kind kind, Integer port, AdbPairingException.Reason reason, List<Integer> tried, boolean searchedAgain) {
                this.kind = kind;
                this.port = port;
                this.reason = reason;
                this.tried = tried;
                this.searchedAgain = searchedAgain;
            }
        }

        private Fallback() {}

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
            r = tryPorts(finder.find(refindMs), pairer, tried, true);
            if (r != null) return r;
            return new Result(Kind.NOT_FOUND, null, AdbPairingException.Reason.CONNECT_FAILED, new ArrayList<>(tried), true);
        }

        private static Result tryPorts(List<Integer> ports, Pairer pairer, Set<Integer> tried, boolean again)
                throws InterruptedException {
            if (ports == null) return null;
            for (Integer port : ports) {
                if (Thread.currentThread().isInterrupted()) throw new InterruptedException();
                if (!valid(port) || !tried.add(port)) continue;
                AdbPairingException.Reason reason = pairer.pair(port);
                if (reason == AdbPairingException.Reason.CONNECT_FAILED) continue;
                Kind kind = reason == null ? Kind.SUCCESS
                        : reason == AdbPairingException.Reason.WRONG_CODE ? Kind.WRONG_CODE : Kind.FAILED;
                return new Result(kind, port, reason, new ArrayList<>(tried), again);
            }
            return null;
        }

        private static boolean valid(Integer p) { return p != null && p >= 1 && p <= 65535; }
    }
}
