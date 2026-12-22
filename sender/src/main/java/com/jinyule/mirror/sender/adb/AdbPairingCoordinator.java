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
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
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
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot;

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

/**
 * 一次无线调试配对的全过程（IMPL-SPEC §12.10.4 第 3 步、§12.10.5、§12.10.6；BEHAVIOR 增补稿 §3；POC 修订 1）：
 * 一开始就静静放好填码通知（N1）→ 找配对弹框（mDNS 的 _adb-tls-pairing._tcp；OriginOS 上镜投一进后台就被冻，
 * 这一步多半等不到，只是增强）→ 找到就换成会响的版本（N2，没人填 8、20、40 秒再提醒）→ 用户在通知里填码
 * （{@link AdbPairingCodeReceiver}，广播会让系统解冻镜投）→ <b>填码后再找端口</b> → 配对 → 结果写回会话。
 *
 * <p>会话状态是 {@link AdbPairingSession}，每次变化都同步写进 prefs（镜投被冻、被杀后回来能接着显示），
 * 并回报 {@link VdBuiltin#reportPairing}。跟着进程走，不跟界面。单例，{@link #get}；进程起来时 {@link #install}。
 *
 * <p>线程（检视 A7）：改状态的入口（开始、回到页面、填码、结束、看过结果）在主线程上调时转到配对线程去做，
 * 在别的线程上调就当场做（填码广播、引擎的解除配对要同步）；落盘、发通知、回报引擎、读系统服务都不在主线程。
 * 主线程只读已发布的会话（{@link #session}、{@link #snapshot}，不拿锁、不跨进程）。
 *
 * <p>二维码模式（DESIGN-qr-pairing §5、§6、§12.5）：这里只做状态转移和通知；连电视、发 show / hide、PING 在
 * {@link AdbQrTvLink}（{@link QrDisplay}），服务名、密码、二维码内容和名字匹配在 {@link AdbQrPayload}，按名字找在
 * {@link AdbServiceFinder#findByName}，「我已扫码」等通知按钮在 {@link AdbQrPairReceiver}。密码只在本类内存里
 * （{@link #qrPassword}，{@code char[]}），会话一结束（配好、失败、超时、取消、改用配对码、断网、解除配对）就清零。
 * 撤码时序（§6）：手机醒着时同一个处理里<b>先</b>发 hide（不等回包）<b>再</b>换 / 撤通知；冻住时 N11 由系统按
 * {@code setTimeoutAfter} 在和电视同一个到点时刻撤；进程被杀后下次起来补发 hide。
 */
public final class AdbPairingCoordinator {
    /** 状态变化，主线程回调。 */
    public interface Listener {
        void onPairing(AdbPairingSnapshot snapshot);
    }

    static final String TAG = "镜投.配对";
    /** 候选端口都连不上时再找配对端口的时长（填码后再找也来得及，不要求进程在后台一直活着监听）。 */
    static final long REFIND_MS = 5_000L;
    /** 后台（填码广播里）每个端口最多等这么久：广播窗口有限（检视 m4）。前台用 AdbPairing 默认的 15 秒。 */
    static final int BACKGROUND_PAIR_TIMEOUT_MS = 5_000;
    /** 二维码醒着时一下握手最多多久（§5.2 PAIRING 行「最长再 15 秒」）。 */
    static final int QR_PAIR_TIMEOUT_MS = 15_000;
    /**
     * 二维码过了显示截止，截止前已经开始的那一下握手最多再给这么久收尾（复检 M5；§5.2「到 qrDeadline 不打断，最长再 15 秒」）。
     * 到了还没结果就撤掉连接，按没配上结算。
     */
    static final long QR_FINISH_MS = QR_PAIR_TIMEOUT_MS;
    /** 一次 findPorts 最长等这么久，到点看一眼时限再接着找（时限可能被延长或已结束）。 */
    private static final long FIND_CHUNK_MS = 60_000L;
    /** 时限到了但正在配对：隔这么久再看，不打断正在进行的配对。 */
    private static final long DEADLINE_RECHECK_MS = 5_000L;
    /** Wi‑Fi 掉了以后等这么久还没回来才算断开（漫游、切频段时会短暂掉线）。 */
    static final long WIFI_LOST_GRACE_MS = 3_000L;
    private static final String SESSION_PREFS = "adb_pairing_session";
    /** 会话 prefs 里记「这次会话是帮你点开的、帮你点还在进行」的会话号（DAY2 新问题 B）。 */
    static final String ASSIST_KEY = "assist_session";
    /** 结果（成功、没准备好、失败）在进程里最多留这么久，之后回到「没有会话」（检视 m1；进程重启时 restore 同样处理）。 */
    static final long RESULT_KEEP_MS = AdbPairingSession.WINDOW_MS;

    @SuppressLint("StaticFieldLeak") // 只存 Application Context
    private static volatile AdbPairingCoordinator instance;

    /** 配对用的钥匙从哪来（单测换掉：JVM 上没有 AndroidKeyStore）。 */
    interface PairingKeys {
        AdbIdentitySource.PairingKey get(Context app) throws IOException, AdbKeyUnreadableException;
    }

    static volatile PairingKeys pairingKeys = AndroidAdb::pairingKey;

    /** 配对握手串行的那把锁（ENG-A 的 {@link VdBuiltin#withAdbdHandshake}；单测换掉，模拟排锁时丢了中断）。 */
    interface Handshake {
        void run(Callable<Void> body) throws Exception;
    }

    static volatile Handshake handshake = VdBuiltin::withAdbdHandshake;

    /** 在一个端口上真正配对（单测换掉：JVM 上没有 adbd）。 */
    interface PortPairer {
        void pair(AdbIdentity identity, int port, char[] code, int timeoutMs, AdbPairingDeadline deadline)
                throws AdbPairingException;
    }

    static volatile PortPairer portPairer = (identity, port, code, timeoutMs, deadline) ->
            new AdbPairing(AndroidAdb.tls(identity)).pair(AdbConnectPort.LOCALHOST, port, code, timeoutMs, deadline);

    /** 剩下的时间不到这么久就不再开始一次握手（握手加交换在本机上也要几百毫秒；集成复检 F4、F5）。 */
    static final int MIN_HANDSHAKE_MS = 500;
    /** 剩下的时间不到这么久就不再重新找端口。 */
    static final long MIN_REFIND_MS = 500L;
    /**
     * 「解除中」（集成复检 F9、今晚复检 M3）：{@link #beginUnpairing} 返回（解除一开始就同步调，不拿协调者的锁）；
     * 在它结束之前不开新的配对会话（开始推迟到结束后再做，填码不收），免得钥匙和已配对标记清掉之后还留着一个新开的会话。
     * {@link #seal} 封住会话和在途的配对结果；整个解除（收回、停助手、清钥匙、清引擎记录）做完、调用方在 finally 里
     * {@link #close} 时才结束（可以重复调）。清钥匙（{@link AndroidAdb#forget}）不结束它，也没有到点自动放行：
     * 解除卡住时不能让新会话先开起来。
     */
    public interface Unpairing extends AutoCloseable {
        /** 封住：结束会话、撤二维码、在途的配对结果作废、清「这个 Wi‑Fi 没被允许」的记录。同步，别在主线程；重复调只做一次。 */
        void seal();

        @Override
        void close();
    }
    private static volatile AdbPairingHelperBridge bridgeOverride;

    /** 连电视显示二维码（单测换成假电视）。 */
    static volatile QrDisplay.Factory qrDisplays = AdbQrTvLink.FACTORY;
    /** 找本机服务（单测换掉；要在第一次 {@link #get} 之前设）。 */
    static volatile AdbServiceFinder finderOverride;

    /** 此刻连没连 Wi‑Fi（单测换掉：Robolectric 里没有 Wi‑Fi）。 */
    interface WifiProbe {
        boolean onWifi(Context app);
    }

    static volatile WifiProbe wifiProbe = WirelessDebugSwitch::onWifi;
    /** 「我已扫码」后按名字找最多这么久（§3.5）。 */
    static final long QR_KICK_FIND_MS = 5_000L;
    /** 「我已扫码」的广播里找服务时给配对留的时间（广播里配对最多 2 秒）。 */
    static final long KICK_PAIR_RESERVE_MS = 2_000L;

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    /** 计时（时限、再提醒、Wi‑Fi 回调）。 */
    private final Handler timer;
    /** 跑阻塞的事：找配对端口、配对、准备钥匙。 */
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

    /** 已发布的会话：主线程不拿锁直接读（检视 A7）。 */
    private volatile AdbPairingSession published = AdbPairingSession.NONE;
    /** 最近一次在后台读到的通知能不能用（快照用，不在主线程上跨进程读）；没读过为 null。 */
    private volatile AdbPairingNotifCheck.Result notifNow;

    // —— 以下都受 this 锁保护 ——
    private AdbPairingSession session = AdbPairingSession.NONE;
    private boolean restored;
    /**
     * 帮你点开的、帮你点还在进行的那次会话号（0 = 没有）。帮你点结束（交回手动或配好）、用户自己点开始配对都清掉；
     * 持久化，镜投中途被杀后回来时据此结束没人管的会话（DAY2 新问题 B）。
     */
    private int assistSessionId;
    /**
     * 配对代次：每次填码开始配对、停止、超时、断网、解除配对都加一。配对结果只有代次还对得上才算数，
     * 晚到的成功也不写已配对标记（检视 A6）。
     */
    private int pairGen;
    /**
     * 这次「准备助手」已经见过引擎的新一轮了（走查 WALK-P1 #11 的 N9 误报）：配对成功、会话进准备中时置 false。
     * 引擎收到「配对成功」后要先在自己的线程上清掉上一轮的失败（REVOKED 等），在那之前发出的快照里助手还是旧的失败；
     * 见到一次不是失败的阶段（准备中、空闲、就绪）才算换了新一轮，之后的失败才是这次的、才发 N9。
     */
    private boolean helperFresh = true;
    /**
     * 这次进准备中（配对成功）的时刻（elapsedRealtime）：引擎快照带着这一轮助手的开始时刻时，早于它的那一轮的失败
     * 都是旧的，不发 N9（今晚复检 M7；没带时退回 {@link #helperFresh} 按到达顺序猜）。
     */
    private long pairedAt;
    /** 最近一次配对成功时的会话号和配对代次：起助手前核对还是这次成功（今晚复检 M3）。 */
    private int successSession = -1;
    private int successGen = -1;
    /** 产生最近一次配对成功的那份工作（今晚夜检 Major 3：广播只替自己那份成功起助手、回报阶段）。 */
    private FutureTask<Boolean> successJob;
    /**
     * 最近一次还算数的配对成功（会话号 + 配对代次，非 0；见 {@link #pairedToken}）；不算数了为 0。锁内写，任何线程读。
     */
    private volatile long successToken;
    /**
     * 入口代次：开始、二维码开始、填码、停止每做一次加一。解除做完时排进配对线程的回放带着排的时候的值，
     * 轮到时对不上（中间用户又点过停止或别的）就作废（今晚复检 M3）。
     */
    private long entryGen;

    /** 正在进行的解除配对（{@link Unpairing} 还没结束的个数）：受 {@link #holdLock} 保护，开始解除时不用等协调者的锁。 */
    private int unpairing;
    private final Object holdLock = new Object();

    /** 有推迟到解除做完的二维码配对（单测用）。 */
    synchronized boolean qrDeferred() {
        return qrAfterUnpair != null;
    }
    /** 解除中点了开始：结束后再开始。 */
    private boolean beginAfterUnpair;
    /**
     * 解除中点了二维码配对（今晚总集成接缝：F9 的「解除中推迟开始」也管二维码）：解除做完再开始，不在解除中连电视出码。
     * 和 {@link #beginAfterUnpair} 只留最后一次点的那个。
     */
    private VdBuiltinActions.QrTarget qrAfterUnpair;
    private long submittedAt;
    private long foundAt;
    /** 已找到的配对端口，先找到的在前；码错后只剩应答过的那个。 */
    private List<Integer> found = Collections.emptyList();
    /** 这次会话里系统报过的所有配对端口：通知里带回来的端口只认这些（检视 m15）。 */
    private final Set<Integer> seenPorts = new LinkedHashSet<>();
    private Future<?> discovery;
    private int discoveryGen;
    private FutureTask<Boolean> pairing;
    /** {@link #pairing} 这一次的截止时间（填码广播给的；页面里手填为 {@link AdbPairingDeadline#NONE}）。 */
    private AdbPairingDeadline pairingDeadline = AdbPairingDeadline.NONE;
    /** 通知上此刻显示的；再提醒前对一下代数，已经换成别的（比如刚填了码）就不再弹旧的。 */
    private AdbPairingNotice shown;
    private int shownGen;
    /** 二维码模式：这次会话的密码（只在内存；会话结束就清零，不落盘、不进日志、不进 Intent）。 */
    private char[] qrPassword;
    /** 二维码模式：到电视的连接（显示中）；没有为 null。 */
    private QrDisplay qrLink;
    /**
     * 二维码模式：{@link #qrLink} 是连接断了以后用同一个 sid 重连出来的、电视还没回话（第 29 轮 N1）。这一条再失败
     * 就不再重连，结束会话（{@link AdbPairingFailure#QR_TV_LOST}）；电视回了 shown 以后当普通连接，之后再断还能再重连。
     */
    private boolean qrReattaching;
    /** 二维码模式：正在配对时重连没接上、电视那边也许还留着码：结束时新开一条连接补发 hide（第 29 轮）。 */
    private boolean qrTvMayHold;
    /** 二维码模式：这次会话发给电视的手机名字（重连时原样带上）。 */
    private String qrPhoneName = "";
    /** 二维码模式：这次配对每一下握手的迹象（判「可能被抢先」，复检 M6）。每次开始配对换新的。 */
    private AdbQrPairEvidence qrEvidence = new AdbQrPairEvidence();
    /** 二维码模式：正在跑（或跑成了还没结算）的那一下握手属于哪个配对代次；没有为 -1（复检 M5）。 */
    private int qrAttemptGen = -1;
    /** 二维码模式：这次配对用的密码副本（配对线程用完清零；任务被撤时也清零，复检 m6）。单测看它清没清。 */
    private char[] qrSecret;
    private ConnectivityManager.NetworkCallback wifiWatch;
    private final Set<Network> wifiNets = new LinkedHashSet<>();
    private BroadcastReceiver screenWatch;

    private AdbPairingCoordinator(Context context) {
        app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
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
        // 集成复检 F10：引擎在主线程上回调，这里只投递到配对线程，拿锁、落盘、发通知都在那边做
        bridge.setListener((st, round) -> timer.post(() -> onHelperStage(st, round)));
        // 读回持久化的会话放到配对线程（构造可能发生在主线程上；检视 A7）；在那之前先到的调用会当场补做
        timer.post(this::ensureRestored);
    }

    public static AdbPairingCoordinator get(Context context) {
        AdbPairingCoordinator c = instance;
        if (c != null) return c;
        // 先让引擎入口起来：它第一次起来时会调 install → 回到这里（那时它已有实例，不会再绕回来）。
        // 必须在拿本类的锁之前：构造里要回报引擎，反过来拿锁会和引擎入口互相等（也会建出两份协调者）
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

    /**
     * 进程起来时调一次（幂等）：恢复持久化的会话，并把自己接进 {@link VdBuiltin#setPairingSessions}，
     * 界面的 {@code beginPairing / endPairing / submitPairingCode} 就到这里。
     */
    public static AdbPairingCoordinator install(Context context) {
        AdbPairingCoordinator c = get(context);
        VdBuiltin.setPairingSessions(new VdBuiltin.PairingSessions() {
            @Override
            public void begin() {
                c.begin();
            }

            @Override
            public void end() {
                c.end();
            }

            @Override
            public void submit(String code, Integer port) {
                c.submit(code, port, null, false);
            }

            @Override
            public void touch() {
                c.touch();
            }

            @Override
            public void beginQr(VdBuiltinActions.QrTarget target) {
                c.beginQr(target);
            }

            @Override
            public void switchToCode() {
                c.switchToCode();
            }

            @Override
            public void kickQr() {
                c.kickQr(new AdbPairingDeadline(SystemClock.elapsedRealtime() + AdbQrPairReceiver.HOLD_MS));
            }

            @Override
            public void setQrPip(boolean inPip) {
                c.setQrPip(inPip);
            }
        });
        AdbPairingEnv.install(context);
        return c;
    }

    /** 换掉「配对后准备助手」的接法（ENG-A 的正式引擎；单测）。要在第一次 {@link #get} 之前调。 */
    public static void setHelperBridge(AdbPairingHelperBridge b) {
        bridgeOverride = b;
    }

    // —— 设置 ——

    // —— 状态 ——

    public void addListener(Listener l) {
        listeners.add(l);
    }

    public void removeListener(Listener l) {
        listeners.remove(l);
    }

    /** 已发布的会话（不拿锁，主线程可以调）。 */
    public AdbPairingSession session() {
        return published;
    }

    public AdbPairingSession.Phase state() {
        return published.phase;
    }

    /** 给界面的快照（不拿锁、不跨进程：通知能不能用是最近一次在后台读到的）。 */
    public AdbPairingSnapshot snapshot() {
        return new AdbPairingSnapshot(published, now(), notifNow, AdbPairingKeepAlive.running());
    }

    /**
     * 持久化的会话读回来（并回报给引擎）以后，在主线程上执行 {@code r}。冷启动时点通知回到镜投，页面要等这一步再决定落到哪页
     * （读回放到了配对线程上；检视 A7、M3）。
     */
    public void whenRestored(Runnable r) {
        timer.post(() -> {
            ensureRestored();
            main.post(r);
        });
    }

    /** 主线程上调的转到配对线程；别的线程当场做。 */
    private void offMain(Runnable r) {
        if (Looper.myLooper() == Looper.getMainLooper()) timer.post(r);
        else r.run();
    }

    private void ensureRestored() {
        synchronized (this) {
            ensureRestoredLocked();
        }
    }

    private void ensureRestoredLocked() {
        if (restored) return;
        restored = true;
        restoreLocked();
    }

    /** 多行状态文本（给 debug 页）。 */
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

    /**
     * 第 3 步「开始配对」（镜投在前台调）：检查 Wi‑Fi 和通知 → 静静放好填码通知 → （开关开着时）开防冻结前台服务
     * → 准备钥匙 → 找配对弹框。已在配对就把时限从现在起重新算 10 分钟，不重来一遍（免得通知又从头弹）。
     */
    public void begin() {
        offMain(this::beginNow);
    }

    /**
     * 「帮你点」开始配对（同 {@link #begin()}），记下这次会话是帮你点开的：帮你点做到一半镜投被杀，下次进程起来时
     * 帮你点肯定已经不在了，恢复时直接结束这次会话、撤掉常驻的填码通知（DAY2 新问题 B）。帮你点结束时调
     * {@link #assistEnded()}。
     */
    public void beginForAssist() {
        offMain(() -> beginNow(-1, true));
    }

    /** 帮你点结束（配好、没点成交回手动、用户离开）：这次会话从此当用户自己的，进程重启也照常恢复。 */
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

    private void beginNow() {
        beginNow(-1);
    }

    private void beginNow(long replay) {
        beginNow(replay, false);
    }

    /** {@code replay} 是解除做完时排回放的入口代次；用户直接点的是 -1。{@code assist}：帮你点开的。 */
    private void beginNow(long replay, boolean assist) {
        if (!AndroidAdb.supported()) {
            AdbLog.w(TAG, "系统是 Android " + Build.VERSION.RELEASE + "（API " + Build.VERSION.SDK_INT
                    + "），内置配对需要 Android 12（API 31）及以上");
            return;
        }
        boolean wifi = wifiProbe.onWifi(app);
        AdbPairingNotifCheck.Result notif = AdbPairingNotifCheck.read(app);
        notifNow = notif;
        synchronized (this) {
            ensureRestoredLocked();
            if (staleReplayLocked(replay)) return;
            entryGen++;
            if (unpairingNow()) {
                // 集成复检 F9：正在解除配对，等解除做完（钥匙和标记清掉）再开始
                AdbLog.i(TAG, "正在解除配对，开始配对推迟到解除做完");
                beginAfterUnpair = true;
                if (qrAfterUnpair != null) {
                    // 之前推迟的是二维码：改成配对码，引擎快照里乐观写上的「等电视」要改回来
                    qrAfterUnpair = null;
                    report(new AdbPairingSnapshot(session, now(), null, AdbPairingKeepAlive.running()));
                }
                return;
            }
            if (session.isQr() && session.phase.open()) {
                // 二维码会话开着时点了「开始配对」（改用配对码走 switchToCode；这里兜底）：先撤码
                AdbLog.i(TAG, "二维码会话中改开配对码会话：先撤码");
                endQrLocked(Protocol.PAIR_QR_WHY_FALLBACK);
                stopWorkLocked();
                session = session.cancel(clock());
            }
            boolean wasOpen = session.phase.open();
            AdbPairingSession next = session.begin(clock(), wifi, notif);
            if (wasOpen && next.phase.open()) {
                AdbLog.i(TAG, "已在配对，时限从现在起延长到 10 分钟（不重来）");
                // 用户自己开的会话，帮你点接着用也还是用户的；用户自己再点开始，帮你点开的会话就归用户
                if (!assist) assistSessionId = 0;
                // 寻找已经停了而且没在配对、也没有端口：接着找
                if (discovery == null && pairing == null && found.isEmpty()) startDiscoveryLocked();
                applyLocked(next, false);
                return;
            }
            if (!next.phase.open()) {
                AdbLog.i(TAG, "不开始配对：" + next.failure + "（Wi‑Fi " + wifi + "，通知 " + notif + "）");
                assistSessionId = 0;
                applyLocked(next, false);
                return;
            }
            resetSessionLocked();
            assistSessionId = assist ? next.id : 0;
            AdbLog.i(TAG, "开始配对：先静静放好填码通知，再找配对弹框（时限 10 分钟，再次开始会延长）"
                    + (notif == AdbPairingNotifCheck.Result.LOW ? "；通知不会弹横幅，要下拉通知栏" : ""));
            // 马上发（还没找到端口）：系统可能在用户切到系统设置后冻结镜投，等找到弹框再发就发不出去了
            applyLocked(next, true);
            AdbPairingKeepAlive.start(app);
            startDiscoveryLocked();
        }
        // 先把钥匙准备好（第一次要生成 RSA-2048，低端机 1～3 秒），填码后的广播窗口里就不用再花这段时间（检视 m4）
        worker.execute(() -> {
            try {
                AndroidAdb.pairingKey(app);
            } catch (IOException | AdbKeyUnreadableException | RuntimeException e) {
                AdbLog.w(TAG, "预先准备配对钥匙失败（填码时再试）", e);
            }
        });
    }

    /**
     * 回到了配对页 / 点了通知：滑动窗口从现在重新计时（没有会话时什么都不做）。顺手刷新回报给引擎的环境
     * （通知能不能用、热点、这个 Wi‑Fi 有没有被允许），用户可能刚在系统设置里改过。
     */
    public void touch() {
        offMain(this::touchNow);
    }

    private void touchNow() {
        AdbPairingEnv.refresh(app);
        notifNow = AdbPairingNotifCheck.read(app);
        synchronized (this) {
            ensureRestoredLocked();
            if (!session.phase.open()) return;
            applyLocked(session.touch(clock()), false);
        }
    }

    /**
     * 通知或 App 里填的码。不是 6 位数字就原地提示重填、不去试，返回 null；对的话马上换成「正在配对」，
     * 在后台配对，返回这次配对（true = 配好了）；通知那边据此等它做完再结束广播（见 {@link AdbPairingCodeReceiver}）。
     *
     * @param port 填码时带来的配对端口（通知里已找到的，或手填的），没有为 null
     * @param noticeSession 从通知来的：发通知时的会话编号；App 里手填为 null
     * @param background 从通知广播来的（镜投在后台，窗口有限）：每个端口的超时缩短，配对成功后不自己起助手，
     *                   由接收器按剩下的时间决定（{@link #startHelperAfterPairing}）
     */
    public Future<Boolean> submit(String raw, Integer port, Integer noticeSession, boolean background) {
        return submit(raw, port, noticeSession, background, AdbPairingDeadline.NONE);
    }

    /**
     * 同上，带这次配对的绝对截止时间（集成复检 F5：填码广播从收到起算的 8 秒）：排握手锁、退避、重新找端口、连接都按它算，
     * 时间到了不再开始新的一步；广播结束时调 {@link #abandon} 撤掉这一份。
     */
    public Future<Boolean> submit(String raw, Integer port, Integer noticeSession, boolean background,
            AdbPairingDeadline deadline) {
        AdbPairingDeadline d = deadline != null ? deadline : AdbPairingDeadline.NONE;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            // 页面里手填（V47）：转到配对线程，结果看会话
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
            if (unpairingNow()) {
                // 集成复检 F9：解除配对中，不开新的配对（通知已经撤了，填码多半来自解除前的那条）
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
                // 通知的输入框发出后会一直转圈，直到通知更新：原样重发一次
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
            pairing = task;
            pairingDeadline = deadline;
            worker.execute(task);
            return task;
        }
    }

    /** 兼容 POC 的调用（debug 页手填）：当作在前台手填（主线程上调时返回 null）。 */
    public Future<Boolean> submit(String raw, Integer port) {
        return submit(raw, port, null, false);
    }

    /** 不再配对（通知上的「不配了」、页面上的停止）：停止寻找、丢掉正在进行的配对结果、撤掉通知。 */
    public void end() {
        offMain(this::endNow);
    }

    private void endNow() {
        synchronized (this) {
            ensureRestoredLocked();
            if (session.phase.open() || pairing != null) AdbLog.i(TAG, "停止配对");
            entryGen++;
            beginAfterUnpair = false;
            if (qrAfterUnpair != null) {
                // 推迟着的二维码配对不做了；引擎快照里乐观写上的「等电视」改回当前会话（applyLocked 看会话没变不会回报）
                qrAfterUnpair = null;
                report(new AdbPairingSnapshot(session, now(), null, AdbPairingKeepAlive.running()));
            }
            // 二维码模式（§6「用户取消」）：先让电视撤码，再撤 N11
            endQrLocked(Protocol.PAIR_QR_WHY_CANCEL);
            stopWorkLocked();
            applyLocked(session.cancel(clock()), false);
        }
    }

    /**
     * 页面看过结果、离开了成功页 / 出错页：会话回到「没有」（下次进第 3 步是 V41）。会话开着或正在准备助手时不动。
     */
    public void acknowledge() {
        offMain(this::acknowledgeNow);
    }

    private void acknowledgeNow() {
        synchronized (this) {
            ensureRestoredLocked();
            if (isResult(session.phase)) applyLocked(session.cancel(clock()), false);
        }
    }

    /** 成功、没准备好、失败这几种「已有结果」的阶段（不含准备中）。 */
    private static boolean isResult(AdbPairingSession.Phase p) {
        return p == AdbPairingSession.Phase.DONE || p == AdbPairingSession.Phase.PROBLEM || p == AdbPairingSession.Phase.FAILED;
    }

    /**
     * 解除配对（ENG-A 的 unpair 调，同步，别在主线程）：封住会话和配对结果（代次加一，在途的配对结果作废、
     * 不再写已配对标记），结束会话，并清掉「这个 Wi‑Fi 没被允许」的记录（检视 A6）。
     * 在 {@link AndroidAdb#forget} 之前调最稳；之后调也不会把标记写回来（钥匙代次挡着）。
     *
     * <p>集成复检 F9：返回「解除中」，close 之前不开新会话（开始推迟、填码不收）；调用方在整个解除做完后 close
     * （放在 finally 里），见 {@link Unpairing}。兼容旧接口：等于 {@link #beginUnpairing} 再 {@link Unpairing#seal}；
     * 今晚复检 M3 起引擎应在解除一开头调 {@link #beginUnpairing}，到封住那一步再 seal。
     */
    public Unpairing onUnpaired() {
        Unpairing h = beginUnpairing();
        h.seal();
        return h;
    }

    /**
     * 今晚复检 M3：开始解除配对（引擎 unpair 一开头同步调，在它自己的「解除中」之前）：从这里起不开新会话、不收填码，
     * 直到返回的 {@link Unpairing} close。只记个数，不拿协调者的锁（主线程上调也不会等配对线程），不封会话——封住用
     * {@link Unpairing#seal}。
     */
    public Unpairing beginUnpairing() {
        Hold h = new Hold();
        synchronized (holdLock) {
            unpairing++;
        }
        // 今晚夜检 Major 3：解除一开始，之前的配对成功就不再兑现（close 之后也不复活）
        successToken = 0;
        AdbLog.i(TAG, "开始解除配对：解除做完之前不开新会话、不收填码");
        return h;
    }

    /** 正在解除配对（{@link #beginUnpairing} 之后、close 之前）。任何线程。 */
    public boolean unpairing() {
        return unpairingNow();
    }

    private boolean unpairingNow() {
        synchronized (holdLock) {
            return unpairing > 0;
        }
    }

    private final class Hold implements Unpairing {
        /** 受 holdLock 保护。 */
        private boolean closed;
        /** 受协调者锁保护。 */
        private boolean sealed;

        @Override
        public void seal() {
            synchronized (AdbPairingCoordinator.this) {
                synchronized (holdLock) {
                    if (closed) return;
                }
                if (sealed) return;
                sealed = true;
                ensureRestoredLocked();
                AdbLog.i(TAG, "解除配对：封住配对会话和在途的配对结果");
                endQrLocked(Protocol.PAIR_QR_WHY_CANCEL);
                stopWorkLocked();
                applyLocked(session.cancel(clock()), false);
            }
            WirelessDebugSwitch.get(app).policy().clearAll();
        }

        @Override
        public void close() {
            synchronized (AdbPairingCoordinator.this) {
                synchronized (holdLock) {
                    if (closed) return;
                    closed = true;
                    if (--unpairing > 0) return;
                }
                AdbLog.i(TAG, "解除配对做完了" + (beginAfterUnpair || qrAfterUnpair != null ? "，接着开始推迟的那次配对" : ""));
                // 回放带上此刻的入口代次：轮到时中间用户又点过停止、开始或填码，就作废（今晚复检 M3）
                long g = entryGen;
                if (beginAfterUnpair) {
                    beginAfterUnpair = false;
                    timer.post(() -> beginNow(g));
                }
                VdBuiltinActions.QrTarget qt = qrAfterUnpair;
                if (qt != null) {
                    qrAfterUnpair = null;
                    timer.post(() -> beginQrNow(qt, g));
                }
            }
        }
    }

    /** 解除做完后排的回放轮到时，入口代次变了（中间用户又点过别的）：作废。锁内；{@code replay < 0} 是用户直接点的。 */
    private boolean staleReplayLocked(long replay) {
        if (replay < 0 || replay == entryGen) return false;
        AdbLog.i(TAG, "解除做完后推迟的那次配对还没开始，用户又点过别的：不再做");
        return true;
    }

    /**
     * 填码广播要结束了，这次配对还没做完（集成复检 F5）：撤掉同一份工作——连接马上关掉、后面的步骤不再开始，
     * 会话按「这次没配上」结算（输入框保留，换新码再填）。{@code job} 不是这次广播开始的那份（比如页面里手填的还在配）就不动。
     */
    public void abandon(Future<?> job, AdbPairingDeadline deadline) {
        if (deadline == null || deadline == AdbPairingDeadline.NONE) return;
        // 先关连接（不等锁）：配对线程可能正卡在读写上
        deadline.cancel();
        synchronized (this) {
            if (job == null || job != pairing || deadline != pairingDeadline) return;
            AdbLog.i(TAG, "填码广播结束了还没配完：撤掉这次配对（距填码 " + sec(now() - submittedAt) + " 秒）");
            FutureTask<Boolean> p = pairing;
            settleOutOfTimeLocked();
            p.cancel(true);
        }
    }

    /** 截止时间到了还没配完：这次结果作废（代次加一），会话按「这次没配上」结算。锁内。 */
    private void settleOutOfTimeLocked() {
        int s = session.id;
        pairGen++;
        settleLocked(s, new Fallback.Result(Fallback.Kind.FAILED, null, null, Collections.emptyList(), false));
    }

    /**
     * 今晚夜检 Major 3（和引擎 night-eng-a 约定的拉取接口）：最近一次还算数的配对成功的凭据，没有为 0。配对成功那次在发布
     * PREPARING（回报引擎 PAIRED / qrPaired）之前就设好，引擎在 reportPairing 回调里当场取、带进排给 work 线程的准备。
     * 不拿协调者的锁，任何线程可调。
     */
    public long pairedToken() {
        return successToken;
    }

    /**
     * 凭据还算不算数：停止、开新会话、换模式、二维码过期、开始解除配对（{@link #beginUnpairing}）之后都是 false。
     * 不拿协调者的锁（读 volatile 和解除中计数），引擎可以在 PrepareGate 的锁里调。{@code token} 为 0 返回 false。
     */
    public boolean pairedStillCurrent(long token) {
        return token != 0 && token == successToken && !unpairingNow();
    }

    private static long tokenOf(int session, int gen) {
        return ((long) (session + 1) << 32) | (gen & 0xffffffffL);
    }

    /** 旧调用（不知道是哪份工作的成功）：按最近一次成功。广播里请用 {@link #startHelperAfterPairing(Future, long)}。 */
    public AdbPairingHelperBridge.Stage startHelperAfterPairing(long leftMs) throws InterruptedException {
        Future<?> job;
        synchronized (this) {
            job = successJob;
        }
        return startHelperAfterPairing(job, leftMs);
    }

    /**
     * 填码广播里配对成功后调（接收器线程）：按剩下的安全时间决定此刻起不起助手，并等它就绪或失败（最多 {@code leftMs}）。
     * 返回等到的阶段（来不及时是 PREPARING 或 IDLE：等用户回到镜投时由引擎起，算正常路径，不算降级）。
     *
     * <p>今晚夜检 Major 3：只替 {@code job}（这次广播提交、配上的那份）的成功起助手、回报阶段；那次成功已经不算数（停了、
     * 解除了，或者别的广播 / 页面又配上了一次）就不起，免得 A 的广播拿自己的余量替 B 起。
     */
    public AdbPairingHelperBridge.Stage startHelperAfterPairing(Future<?> job, long leftMs) throws InterruptedException {
        long t0 = now();
        AdbPairingHelperBridge.Observed o;
        VdBuiltin.Window window;
        // 走查 WALK-P1 #1（第 25 轮）：起之前记下引擎推迟过几次，之后变多就是这次推迟了（锁外读，快照不碰这把锁）
        int deferralsBefore = bridge.observe().deferrals;
        // 今晚复检 M3：起助手和停止、解除的封住在同一把锁里排先后；配上之后已经停了、解除了或又开了新会话，就不起、不回报
        synchronized (this) {
            if (!successCurrentLocked(job)) {
                AdbLog.i(TAG, "填码广播里准备助手：这次配对成功已经不算数了（停止、解除、换了会话或不是这次广播配上的），不起");
                return AdbPairingHelperBridge.Stage.IDLE;
            }
            window = bridge.startAfterPairing(leftMs, successToken);
        }
        // 集成复检 F5：引擎给回的窗口在广播结束（这里返回）时撤掉，排着的步骤不再开始
        try (VdBuiltin.Window w = window) {
            o = waitForHelperStage(t0, leftMs, deferralsBefore);
        }
        AdbLog.i(TAG, "填码广播里准备助手：" + o.stage + "，用了 " + sec(now() - t0) + " 秒（给了 " + sec(leftMs) + " 秒）");
        onHelperStageFor(job, o.stage, o.roundStartedAt);
        return o.stage;
    }

    /** 二维码成功的状态回报已触发准备；通知广播只在自己的时限内等结果，最后只替 {@code job} 的成功回报（今晚夜检 Major 3）。 */
    AdbPairingHelperBridge.Stage awaitQrHelper(Future<?> job, long leftMs) throws InterruptedException {
        AdbPairingHelperBridge.Observed o = waitForHelperStage(now(), leftMs, Integer.MAX_VALUE);
        onHelperStageFor(job, o.stage, o.roundStartedAt);
        return o.stage;
    }

    /** 同 {@link #onHelperStage}，只在 {@code job} 的那次成功还算数时（准备中或出问题，会话、代次没变，没在解除）。 */
    private void onHelperStageFor(Future<?> job, AdbPairingHelperBridge.Stage st, long round) {
        synchronized (this) {
            if (job == null || job != successJob || session.id != successSession || pairGen != successGen || unpairingNow()) {
                AdbLog.i(TAG, "广播等到的助手阶段 " + st + " 不是替这次广播配上的那次成功的，不回报");
                return;
            }
            onHelperStage(st, round);
        }
    }

    /**
     * @param deferralsBefore 起助手前引擎推迟过几次；之后变多且这会儿空闲，就是引擎已经推迟到下次打开镜投，不再干等
     *                        （走查 WALK-P1 #1：原来一直轮询到窗口结束，广播挂着时被系统冻住，挂了 48 秒）；
     *                        {@link Integer#MAX_VALUE} = 不看
     */
    private AdbPairingHelperBridge.Observed waitForHelperStage(long t0, long leftMs, int deferralsBefore)
            throws InterruptedException {
        AdbPairingHelperBridge.Observed o = bridge.observe();
        // 配对成功前那一轮的失败（引擎还没清）不算结果，接着等（走查 WALK-P1 #11；今晚复检 M7 按这一轮的开始时刻认）
        while (!(currentStage(o.stage, o.roundStartedAt)
                && (o.stage == AdbPairingHelperBridge.Stage.READY || failure(o.stage)))) {
            if (o.stage == AdbPairingHelperBridge.Stage.IDLE && o.deferrals > deferralsBefore) {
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

    /**
     * 第 3 步「在电视上显示二维码」/「再显示一次」（界面已查过通知权限）：已有会话（任何模式）先结束、旧码撤掉；
     * 新服务名、新密码、新 sid → 连电视发 show（TV_PENDING）。
     */
    public void beginQr(VdBuiltinActions.QrTarget target) {
        if (target == null) return;
        offMain(() -> beginQrNow(target));
    }

    private void beginQrNow(VdBuiltinActions.QrTarget t) {
        beginQrNow(t, -1);
    }

    /** 同 {@link #beginNow(long)}。 */
    private void beginQrNow(VdBuiltinActions.QrTarget t, long replay) {
        if (!AndroidAdb.supported()) {
            AdbLog.w(TAG, "系统低于 Android 12，不做二维码配对");
            return;
        }
        boolean wifi = wifiProbe.onWifi(app);
        AdbPairingNotifCheck.Result notif = AdbPairingNotifCheck.read(app);
        notifNow = notif;
        synchronized (this) {
            ensureRestoredLocked();
            if (staleReplayLocked(replay)) {
                // 今晚夜检 minor 1：引擎在推迟时乐观写上了「等电视」；回放作废时（停止在 close 之后、回放之前，那时
                // qrAfterUnpair 已清空，endNow 没补报）这里把快照改回当前会话
                report(new AdbPairingSnapshot(session, now(), null, AdbPairingKeepAlive.running()));
                return;
            }
            entryGen++;
            if (unpairingNow()) {
                // 今晚总集成接缝（集成复检 F9 同一条规则）：解除配对没做完时不连电视出码，做完再开始；
                // 引擎快照保持「等电视」（V63），解除做完（引擎 finally 里 close）时开始
                AdbLog.i(TAG, "正在解除配对，二维码配对推迟到解除做完");
                qrAfterUnpair = t;
                beginAfterUnpair = false;
                return;
            }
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
                return;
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
            // O39：二维码内容（含密码）是 char[]，show 当场拼进消息负载；交出去的这份 show 一返回就清零，
            // 配对要用的密码只留 qrPassword 一份（会话结束时清零）
            char[] content = null;
            try {
                content = AdbQrPayload.content(service, pw);
                link.show(sid, t.phoneId, t.phoneName, content, Protocol.PAIR_QR_TTL_MS, qrEvents(id, link));
            } catch (IllegalArgumentException e) {
                AdbLog.w(TAG, "二维码请求的参数不对，不发：" + e.getMessage());
                endQrLocked(null);
                applyLocked(session.qrLinkFailed(clock(), QrDisplay.Failure.UNREACHABLE), false);
                return;
            } finally {
                AdbQrPayload.wipe(content);
            }
        }
        // 先把钥匙准备好（同配对码版），找到服务后的那一下就不用再花这段时间
        worker.execute(() -> {
            try {
                AndroidAdb.pairingKey(app);
            } catch (IOException | AdbKeyUnreadableException | RuntimeException e) {
                AdbLog.w(TAG, "预先准备配对钥匙失败（配对时再试）", e);
            }
        });
    }

    private QrDisplay.Events qrEvents(int id, QrDisplay link) {
        return new QrDisplay.Events() {
            @Override
            public void onShown(long ttlMs) {
                onQrShown(id, link, ttlMs);
            }

            @Override
            public void onRefused(String why) {
                // 重连时电视不接（正给别的手机显示等）：按连接断了结束（等扫码时 qrRefused 不认）
                onQrEnded(id, link, (s, reattach) -> reattach ? s.qrLinkFailed(clock(), QrDisplay.Failure.LOST)
                        : s.qrRefused(clock(), why), "电视不显示：" + why, false);
            }

            @Override
            public void onHidden(String why) {
                onQrEnded(id, link, (s, reattach) -> s.qrHidden(clock(), why), "电视撤码：" + why, false);
            }

            @Override
            public void onFailed(QrDisplay.Failure f) {
                if (f == QrDisplay.Failure.LOST && reattachQr(id, link)) return;
                onQrEnded(id, link, (s, reattach) -> s.qrLinkFailed(clock(), reattach ? QrDisplay.Failure.LOST : f),
                        "到电视的连接：" + f, true);
            }
        };
    }

    /**
     * 到电视的二维码连接断了（第 29 轮 N1：OriginOS 冻结镜投时系统把它的连接重置，解冻后才发现）：先用同一个 sid
     * 重连电视、重发 show（显示期带剩下的那段），电视认出是同一个会话就接着管（码一直在，hide / 已配好照常）；
     * 返回 false 时（这条本身就是重连出来的、不在等扫码 / 配对、密码没了、过了显示期）调用方照旧结束。
     */
    private boolean reattachQr(int id, QrDisplay lost) {
        synchronized (this) {
            if (session.id != id || qrLink != lost || !session.isQr() || qrReattaching) return false;
            AdbPairingSession.Phase ph = session.phase;
            if (ph != AdbPairingSession.Phase.WAITING && ph != AdbPairingSession.Phase.PAIRING) return false;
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
    }

    private void onQrShown(int id, QrDisplay link, long ttlMs) {
        synchronized (this) {
            if (session.id == id && qrLink == link && qrReattaching) {
                qrReattaching = false;
                AdbLog.i(TAG, "重连上电视了，接着管这个码（" + session.phase + "，电视说还剩 " + ttlMs / 1000 + " 秒）");
                return;
            }
            if (session.id != id || qrLink != link || session.phase != AdbPairingSession.Phase.TV_PENDING) return;
            AdbPairingSession next = session.qrShown(clock(), ttlMs);
            AdbLog.i(TAG, "电视已显示二维码，等扫码（显示期 " + ttlMs / 1000 + " 秒，距开始 " + sec(now() - session.beganAt) + " 秒）");
            // 静静放好 N11（setTimeoutAfter = 到点时刻 − 现在），开始按名字找（醒着时能直接找到）
            applyLocked(next, false);
            startDiscoveryLocked();
        }
    }

    private interface QrTransition {
        /** {@code reattach}：结束的这条是重连出来的、电视还没回话的那条（第 29 轮）。 */
        AdbPairingSession apply(AdbPairingSession s, boolean reattach);
    }

    /**
     * 电视那边结束了（拒绝、撤码、连接断了）：等显示 / 等扫码时结束会话；正在配对时不打断（配对在本机做）。
     * {@code linkDown}：是连接层面的失败（电视没明说码没了）。
     */
    private void onQrEnded(int id, QrDisplay link, QrTransition t, String why, boolean linkDown) {
        synchronized (this) {
            if (session.id != id || qrLink != link) return;
            boolean reattach = qrReattaching;
            qrLink = null;
            qrReattaching = false;
            link.close();
            AdbPairingSession next = t.apply(session, reattach);
            if (next.equals(session)) {
                // 重连连不上电视（不是电视明说码没了）：配完要撤码时新开连接补发 hide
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
    }

    /**
     * 让电视撤码、丢掉密码（锁内）。{@code why} 为 null：只关连接（用在电视已经结束、或 show 根本没发出去的时候；第 29 轮起电视不因断连接撤码）。
     * 连接已经没了的（进程重启后）由 restore 补发。
     */
    private void endQrLocked(String why) {
        AdbQrPayload.wipe(qrPassword);
        qrPassword = null;
        QrDisplay link = qrLink;
        qrLink = null;
        qrReattaching = false;
        boolean mayHold = qrTvMayHold;
        qrTvMayHold = false;
        if (link == null) {
            if (why != null && mayHold && session.isQr()) {
                // 第 29 轮：重连没接上时电视也许还留着码（电视不因断连接撤码了），新开一条连接补发
                AdbPairingSession.Qr q = session.qr;
                worker.execute(() -> qrDisplays.hideOnce(q.host, q.port, q.sid, q.phoneId, why));
            }
            return;
        }
        if (why != null) link.hide(why);
        else link.close();
    }

    /** 按名字找自己的服务；名字对不上的本机服务报陌生（§8.3）。 */
    private List<Integer> findQr(int s, String service, long timeoutMs) throws InterruptedException {
        return withFindLock(timeoutMs, left -> finder.findByName(AdbServiceFinder.PAIRING, service, left,
                name -> onQrOther(s, service, name)));
    }

    /** 配对中途再找自己的服务：过了显示截止不找（也不算服务没了），最多找到截止为止（复检 M5）。 */
    private List<Integer> findQrBefore(int s, String service, long qrDeadline, long timeoutMs) throws InterruptedException {
        long left = qrDeadline - now();
        if (left <= 0) throw new QrExpired();
        return findQr(s, service, Math.min(timeoutMs, left));
    }

    /**
     * 配对线程上，一下握手开始前（握手锁里，复检 M5）：二维码过了显示截止就不再开始（抛 {@link QrExpired}）；
     * 开始了就记下代次，到点时它有 {@link #QR_FINISH_MS} 的收尾时间。配对码会话不管。
     */
    private synchronized void qrAttemptStart(int s, int pg) throws QrExpired {
        if (s != session.id || !session.isQr()) return;
        if (now() >= session.qrDeadline()) throw new QrExpired();
        qrAttemptGen = pg;
    }

    /** 这一下握手没成（成了的留着，到结算为止都算在跑，免得到点时把配好的结果撤掉）。 */
    private synchronized void qrAttemptEnd(int pg) {
        if (qrAttemptGen == pg) qrAttemptGen = -1;
    }

    /** 记下这一下握手的迹象（复检 M6）。代次不对的（被撤掉的那次）不记。 */
    private synchronized void qrAttemptFailed(int pg, AdbPairingException.Peer peer) {
        qrAttemptEnd(pg);
        if (pg == pairGen && session.isQr()) qrEvidence.record(peer);
    }

    /** 配对线程发现二维码已过期、下一下握手没开始：还算数的话按超时作废。 */
    private void qrExpiredBeforeStart(int s, int pg) {
        synchronized (this) {
            if (!current(s, pg) || !session.isQr()) return;
            AdbLog.i(TAG, "二维码过了显示期，还没开始下一下握手：不再配，按超时作废");
            settleQrExpiredLocked();
        }
    }

    /**
     * 二维码过期作废（锁内，复检 M5）：撤掉在跑的配对（连接马上关掉、结果作废），电视撤码（hide timeout）、清零密码、
     * 会话按超时结束（N11 撤掉）。
     */
    private void settleQrExpiredLocked() {
        endQrLocked(Protocol.PAIR_QR_WHY_TIMEOUT);
        stopWorkLocked();
        qrAttemptGen = -1;
        applyLocked(session.qrExpired(clock()), false);
    }

    /** 二维码过了显示截止，下一下握手不再开始。 */
    static final class QrExpired extends InterruptedException {
        QrExpired() {
            super("二维码已过显示期");
        }
    }

    /** 单测：找到服务、换到配对中之前跑（今晚夜检 Major 5：在这里把钟拨过截止）。 */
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

    private void onQrFound(int s, int g, List<Integer> ports, long searchMs) {
        synchronized (this) {
            if (s != session.id || g != discoveryGen || pairing != null) return;
            AdbLog.i(TAG, "找到自己的二维码配对服务，端口 " + ports + "：这次找了 " + sec(searchMs) + " 秒，距开始 "
                    + sec(now() - session.beganAt) + " 秒");
            startQrPairingLocked(ports, null);
        }
    }

    /**
     * 找到了：用密码配对（锁内）。返回这次配对；没有密码（理论上不会）或二维码已过期时结束会话、返回 null。
     *
     * @param broadcast N11「我已扫码」广播的截止时间；null = 醒着时后台寻找找到的
     */
    private FutureTask<Boolean> startQrPairingLocked(List<Integer> ports, AdbPairingDeadline broadcast) {
        boolean background = broadcast != null;
        if (unpairingNow()) {
            // 今晚夜检 Major 3：解除配对已开始、还没封住：不再开始握手（封住时会结束这个会话）
            AdbLog.i(TAG, "找到了自己的二维码服务，但正在解除配对：不配");
            return null;
        }
        long qrDeadline = session.qrDeadline();
        // 今晚夜检 Major 5：查截止和换到配对中用同一个时刻，不会查的时候没过、换的时候过了（换成 FAILED 却当配对中往下走）
        AdbPairingSession.Clock ck = clock();
        if (ck.elapsed >= qrDeadline) {
            // 复检 M5：找到的时候二维码已经过了显示期：不用旧密码开始配对，按超时作废
            AdbLog.i(TAG, "找到了服务，但二维码已过期 " + sec(ck.elapsed - qrDeadline) + " 秒：不配，按超时作废");
            settleQrExpiredLocked();
            return null;
        }
        // 复检 M5：每次二维码配对都有一个能撤掉的截止时间（停止、解除、到点时连接马上关掉）。醒着时 = 显示截止 + 收尾时间；
        // 广播里用广播的（它总在显示截止 + 收尾时间之前，见 HOLD_MS）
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
        if (next.phase != AdbPairingSession.Phase.PAIRING) {
            // 防御：没换成配对中（不会发生：同一时刻已查过截止）就按超时作废，不留密码、连接和任务
            AdbLog.w(TAG, "找到服务后没进配对中（" + next + "），按超时作废");
            settleQrExpiredLocked();
            return null;
        }
        stopDiscoveryLocked();
        found = new ArrayList<>(ports);
        seenPorts.addAll(ports);
        foundAt = now();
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
        // 今晚热修 M1：二维码配好后由状态回报（qrPaired）触发第一次准备、按前台预算，配对线程不再自己起助手（startHelper=false）
        FutureTask<Boolean> task = new FutureTask<Boolean>(() -> pairNow(s, pg, secret, candidates, t0, timeout, false,
                deadline, ms -> findQrBefore(s, service, qrDeadline, ms))) {
            @Override
            protected void done() {
                // 做完或被撤（包括还没开始跑就被撤：pairNow 的 finally 不会执行）都清零（复检 m6）
                AdbQrPayload.wipe(secret);
            }
        };
        pairing = task;
        pairingDeadline = deadline;
        worker.execute(task);
        return task;
    }

    /**
     * 「我已扫码」（N11 点正文的广播里，接收器线程；阻塞最多 {@link #QR_KICK_FIND_MS}）：停掉后台寻找，按名字找一次，
     * 找到就配（返回这次配对，接收器据此等它做完）；找不到 → N11 换 retry，接着在后台找，返回 null。
     * 已经在配对：返回那次配对。不在等扫码：null。
     */
    public Future<Boolean> kickQr(AdbPairingDeadline deadline) {
        return kickQr(-1, deadline);
    }

    /**
     * 同 {@link #kickQr(AdbPairingDeadline)}，只对会话号 {@code sessionId} 的二维码会话做（N11 正文的广播，复检 m5）：
     * 旧通知的点按落到新会话上时不动。{@code sessionId} 为负数 = 当前会话（页面里的「我已扫码」）。
     */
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
            if (session.phase == AdbPairingSession.Phase.PAIRING) return pairing;
            if (session.phase != AdbPairingSession.Phase.WAITING) return null;
            if (now() >= session.qrDeadline()) {
                // 复检 M5：显示期已过（计时器被冻住还没来得及作废）：不再找、不再配
                AdbLog.i(TAG, "「我已扫码」时二维码已过期：按超时作废");
                settleQrExpiredLocked();
                return null;
            }
            // 今晚夜检 Major 1：按进锁后此刻剩下的算（广播晚调度、被锁挡住的都已扣掉），留出配对的 2 秒；
            // 不够找一次就不找也不配，N11 换成再点一次（新的广播有完整的时间），后台照常在找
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
            if (session.phase == AdbPairingSession.Phase.PAIRING) return pairing;
            if (session.phase != AdbPairingSession.Phase.WAITING) return null;
            if (ports.isEmpty()) {
                AdbLog.i(TAG, "「我已扫码」后找了 " + sec(now() - t0) + " 秒，没找到自己的服务：通知换成再点一次");
                applyLocked(session.qrKickMissed(clock()), false);
                startDiscoveryLocked();
                return null;
            }
            AdbLog.i(TAG, "「我已扫码」后 " + sec(now() - t0) + " 秒找到自己的服务，端口 " + ports);
            if (deadline.left() < MIN_HANDSHAKE_MS) {
                // 今晚夜检 Major 1：找完广播已经不够握手了：不在这个广播里开始（会被撤掉、把会话结算成失败），换成再点一次
                AdbLog.i(TAG, "找到时广播只剩 " + deadline.left() + " ms，不够握手：通知换成再点一次");
                applyLocked(session.qrKickMissed(clock()), false);
                startDiscoveryLocked();
                return null;
            }
            return startQrPairingLocked(ports, deadline);
        }
    }

    /**
     * 「改用配对码」（V64、V66、N11）：电视撤码（hide fallback）、撤 N11，开配对码会话（N1 静静放好）。
     * 没有二维码会话时等同 {@link #begin}。
     */
    public void switchToCode() {
        offMain(() -> {
            synchronized (this) {
                ensureRestoredLocked();
                if (session.isQr()) {
                    AdbLog.i(TAG, "改用配对码");
                    endQrLocked(session.phase.open() ? Protocol.PAIR_QR_WHY_FALLBACK : null);
                    stopWorkLocked();
                    // 不单独撤通知：下面的配对码会话用同一个通知 id 换上 N1（或因 P5 / P6 没开成时撤掉）
                    session = session.cancel(clock());
                }
            }
            beginNow();
        });
    }

    /**
     * N11「改用配对码」（复检 m5）：只对会话号 {@code sessionId} 的二维码会话做，旧通知的按钮落到新会话上时不动。
     * 核对和切换在同一把锁里，中间不会换会话。
     */
    public void switchToCode(int sessionId) {
        offMain(() -> {
            synchronized (this) {
                ensureRestoredLocked();
                if (!session.isQr() || session.id != sessionId) {
                    AdbLog.i(TAG, "「改用配对码」是会话 " + sessionId + " 的旧通知点的，现在是会话 " + session.id + "：不动");
                    return;
                }
                if (!(session.phase.open() || pairing != null)) {
                    // 今晚夜检 minor 5：同一会话已经配好 / 结束（排着的旧点按），不撤成功页、不开填码（同 endQr、kickQr）
                    AdbLog.i(TAG, "「改用配对码」点的时候会话 " + sessionId + " 已经 " + session.phase + "：不动");
                    return;
                }
                AdbLog.i(TAG, "改用配对码（通知）");
                endQrLocked(session.phase.open() ? Protocol.PAIR_QR_WHY_FALLBACK : null);
                stopWorkLocked();
                session = session.cancel(clock());
                beginNow();
            }
        });
    }

    /**
     * N11「不配了」（复检 m5）：只结束会话号 {@code sessionId} 的二维码会话（电视撤码 hide cancel、撤 N11），
     * 旧通知的按钮落到新会话上时不动。核对和结束在同一把锁里。
     */
    public void endQr(int sessionId) {
        offMain(() -> {
            synchronized (this) {
                ensureRestoredLocked();
                if (!session.isQr() || session.id != sessionId || !(session.phase.open() || pairing != null)) {
                    AdbLog.i(TAG, "「不配了」是会话 " + sessionId + " 的旧通知点的，现在是会话 " + session.id + "：不动");
                    return;
                }
                endNow();
            }
        });
    }

    /** 画中画小窗进成没有（V67；只记录，不改流程）。 */
    public void setQrPip(boolean inPip) {
        offMain(() -> {
            synchronized (this) {
                ensureRestoredLocked();
                AdbPairingSession next = session.qrPip(clock(), inPip);
                if (!next.equals(session)) applyLocked(next, false);
            }
        });
    }

    /**
     * 二维码配好以后回到镜投（用户拍板 Q1-A）：小窗在时由小窗（Q3 的 QrPairPipActivity）拉起，这里不重复；
     * 没有小窗时试着从后台拉起首页。系统不让后台拉起时没有异常可抓（只在系统日志里），所以 N7「点这里回到镜投」
     * 一直在，作为退路（真机待确认 #5）。
     */
    private void returnToAppLocked(AdbPairingSession s) {
        if (s.qr != null && s.qr.pip) return;
        try {
            app.startActivity(AdbPairingNotifier.openPairingIntent(app));
            AdbLog.i(TAG, "二维码配好了：试着回到镜投（系统不放行时靠通知）");
        } catch (RuntimeException e) {
            AdbLog.i(TAG, "二维码配好了，系统不让从后台回到镜投，靠通知：" + e.getClass().getSimpleName());
        }
    }

    /** 当前的二维码连接（单测用）。 */
    synchronized QrDisplay qrLink() {
        return qrLink;
    }

    /** 模拟 Wi‑Fi 断开的宽限期到了（单测用）。 */
    void checkWifiForTest() {
        timer.post(wifiCheck);
    }

    /** 协调者的计时线程（单测用：往上放一个卡住的任务，模拟镜投被冻住、到点检查没跑）。 */
    android.os.Handler timerForTest() {
        return timer;
    }

    /** 最近一次配对用的密码副本（单测用：看它清没清零；没开始过配对为 null）。 */
    synchronized char[] qrSecretForTest() {
        return qrSecret;
    }

    /** 密码还在不在内存里（单测用：会话结束就该清掉）。 */
    synchronized boolean qrPasswordHeld() {
        return qrPassword != null;
    }

    // —— 内部 ——

    private void resetSessionLocked() {
        foundAt = 0;
        submittedAt = 0;
        found = Collections.emptyList();
        seenPorts.clear();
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

    /**
     * 换上新的会话状态：持久化、换通知、开关计时 / Wi‑Fi 监听 / 前台服务、回报引擎、通知监听者。
     *
     * @param repost 通知内容没变也重发一次（填码后要让输入框停止转圈；码又错了要再响一次）
     */
    private void applyLocked(AdbPairingSession next, boolean repost) {
        applyLocked(next, repost, true);
    }

    /** @param alert 换了通知时要不要响（锁屏当时改的提示不响：屏幕关着，响了也没人看）。 */
    private void applyLocked(AdbPairingSession next, boolean repost, boolean alert) {
        AdbPairingSession prev = session;
        session = next;
        published = next;
        if (successToken != 0 && (next.id != successSession || !(next.phase == AdbPairingSession.Phase.PREPARING
                || next.phase == AdbPairingSession.Phase.PROBLEM || next.phase == AdbPairingSession.Phase.DONE))) {
            // 那次成功不算数了（结束、换会话、换模式）：引擎排着的准备不再兑现（今晚夜检 Major 3）
            successToken = 0;
        }
        if (next.phase == AdbPairingSession.Phase.PREPARING && (prev == null
                || (prev.phase != AdbPairingSession.Phase.PREPARING && prev.phase != AdbPairingSession.Phase.PROBLEM))) {
            helperFresh = false;
            pairedAt = now();
        }
        if (!next.equals(prev)) persistLocked(next);
        if (!next.equals(prev)) AdbLog.i(TAG, "会话：" + prev + " → " + next);
        AdbPairingNotice notice = AdbPairingNotice.of(next);
        if (notice == null) {
            if (shown != null) cancelNoticeLocked();
        } else if (repost || !notice.equals(shown)) {
            showLocked(notice, alert);
        } else if (notice.hasInput() && prev != null && next.until != prev.until) {
            // 滑动窗口延长了：内容没变也悄悄重发一次，让系统按新的剩余时间撤通知（检视 M4）
            showLocked(notice, false);
        }
        if (isResult(next.phase)) {
            timer.removeCallbacks(resultExpiry);
            timer.postDelayed(resultExpiry, RESULT_KEEP_MS);
        } else {
            timer.removeCallbacks(resultExpiry);
        }
        if (next.phase.open()) {
            scheduleDeadlineLocked();
            startWifiWatchLocked();
            startScreenWatchLocked();
        } else {
            timer.removeCallbacks(deadlineCheck);
            stopWifiWatchLocked();
            stopScreenWatchLocked();
            if (next.phase != AdbPairingSession.Phase.PREPARING) AdbPairingKeepAlive.stop(app);
        }
        if (prev == null || next.phase != prev.phase || next.failure != prev.failure
                || !java.util.Objects.equals(next.qr, prev.qr) || next.locked != prev.locked) {
            AdbPairingSnapshot snap = new AdbPairingSnapshot(next, now(), null, AdbPairingKeepAlive.running());
            // 今晚热修 M1：二维码这一轮刚配好，引擎第一次准备按前台预算；今晚复检 M3：解除配对中配上的不算（同 successCurrentLocked）
            boolean qrPaired = next.isQr() && next.phase == AdbPairingSession.Phase.PREPARING
                    && prev != null && prev.id == next.id && prev.phase == AdbPairingSession.Phase.PAIRING
                    && !unpairingNow();
            report(snap, qrPaired);
            main.post(() -> {
                AdbPairingSnapshot full = snapshot();
                for (Listener l : listeners) l.onPairing(full);
            });
        }
    }

    /** 回报引擎快照（含二维码字段；C2 的 VdBuiltinSnapshot）。 */
    private void report(AdbPairingSnapshot snap) {
        report(snap, false);
    }

    private void report(AdbPairingSnapshot snap, boolean qrPaired) {
        AdbPairingSession.Qr q = snap.qr;
        boolean open = snap.phase.open();
        VdBuiltin.reportPairing(app, snap.enginePhase(), snap.engineError(), snap.engineMode(),
                q == null ? "" : q.tvName, q == null || !open ? 0 : q.deadline, q == null ? 0 : q.kicks,
                q != null && open && q.pip, q != null && open && q.foreign, q != null && open && snap.locked, qrPaired);
    }

    /** 读回持久化的会话（配对线程上，或第一个改状态的调用里；锁内）。 */
    private void restoreLocked() {
        SharedPreferences p = app.getSharedPreferences(SESSION_PREFS, Context.MODE_PRIVATE);
        Map<String, String> m = new HashMap<>();
        for (Map.Entry<String, ?> e : p.getAll().entrySet()) m.put(e.getKey(), String.valueOf(e.getValue()));
        AdbPairingSession saved = AdbPairingSession.fromMap(m);
        // 集成检视 a4：中途被杀时，已配对标记是这次会话写的就按配上了接着走
        AdbPairingSession next = saved.restore(clock(),
                AdbPairingSession.pairedDuring(saved, AndroidAdb.paired(app), AndroidAdb.pairedSession(app)));
        assistSessionId = 0;
        if (orphanedAssist(saved, next, parseId(m.get(ASSIST_KEY)))) {
            // DAY2 新问题 B：帮你点做到一半镜投被杀（force-stop、被系统回收），进程重新起来帮你点已经不在了，
            // 用户也不在配对：直接结束，不再挂 10 分钟的填码通知
            AdbLog.i(TAG, "恢复配对会话：" + saved + " 是帮你点开的，帮你点已经不在进行，结束会话、撤通知");
            next = next.cancel(clock());
        }
        notifNow = AdbPairingNotifCheck.read(app);
        {
            session = saved;
            AdbLog.i(TAG, "恢复配对会话：" + saved + (next.equals(saved) ? "" : " → " + next));
            shown = null;
            // 进程重启后补发通知不再响（通知多半还在通知栏里，onlyAlertOnce 也挡一道）
            AdbPairingNotice notice = AdbPairingNotice.of(next);
            session = next;
            published = next;
            // 进程重启后接着准备：同样等见到引擎的新一轮再认失败
            helperFresh = next.phase != AdbPairingSession.Phase.PREPARING;
            pairedAt = next.changedAt;
            if (!next.equals(saved)) persistLocked(next);
            // 只补发会话里的那几条；结果（N8、N9）和失败不补发，免得每次进程起来都再出一次
            if (notice != null && next.phase.open()) showLocked(notice, false);
            else if (saved.phase.open()) AdbPairingNotifier.cancel(app);
            if (saved.isQr() && saved.phase.open()) {
                // §5.2 restore 行、§6「手机断开：进程被杀」：密码没了接不下去，新连接补发 hide（第 29 轮起电视不因断连接撤码，码还在的话靠这条撤）
                AdbPairingSession.Qr q = saved.qr;
                String why = next.phase.paired() ? Protocol.PAIR_QR_WHY_PAIRED : Protocol.PAIR_QR_WHY_FAILED;
                worker.execute(() -> qrDisplays.hideOnce(q.host, q.port, q.sid, q.phoneId, why));
            }
            if (next.phase.open()) {
                if (next.port != null) {
                    found = Collections.singletonList(next.port);
                    seenPorts.add(next.port);
                }
                scheduleDeadlineLocked();
                startWifiWatchLocked();
                startScreenWatchLocked();
                if (next.phase == AdbPairingSession.Phase.WAITING) startDiscoveryLocked();
            }
            if (isResult(next.phase)) {
                timer.postDelayed(resultExpiry, Math.max(0, RESULT_KEEP_MS - (now() - next.changedAt)));
            }
            AdbPairingSnapshot snap = new AdbPairingSnapshot(next, now(), null, false);
            report(snap);
            if (next.phase != AdbPairingSession.Phase.IDLE) {
                main.post(() -> {
                    AdbPairingSnapshot full = snapshot();
                    for (Listener l : listeners) l.onPairing(full);
                });
            }
        }
    }

    /** 结果在进程里放满 {@link #RESULT_KEEP_MS}：回到「没有会话」，下次进第 3 步不再显示旧的红字（检视 m1）。 */
    private void expireResult() {
        synchronized (this) {
            if (!isResult(session.phase)) return;
            long left = RESULT_KEEP_MS - (now() - session.changedAt);
            if (left > 0) {
                timer.postDelayed(resultExpiry, left);
                return;
            }
            AdbLog.i(TAG, "配对结果放了 " + RESULT_KEEP_MS / 60_000 + " 分钟没人看，清掉：" + session);
            applyLocked(session.cancel(clock()), false);
        }
    }

    /**
     * 纯逻辑（DAY2 新问题 B）：进程起来恢复会话时，读回的会话是帮你点开的（记的会话号对得上）、恢复后还开着（等填码一类），
     * 就该结束。二维码会话帮你点不开；已经配上的（中途被杀但这次配上了）照常接着准备。
     */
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
        // 同步写：镜投随时可能被冻住或杀掉（检视 M9）。部分 ROM 在配对线程第一次 fsync
        // 竞争时会返回 false，但已经把内存更新了，紧接着重写一次通常即可落盘。
        if (!commitSession(prefs, values) && !commitSession(prefs, values)) {
            AdbLog.w(TAG, "配对会话没写进去");
        }
    }

    static boolean commitSession(SharedPreferences prefs, Map<String, String> values) {
        SharedPreferences.Editor e = prefs.edit().clear();
        for (Map.Entry<String, String> kv : values.entrySet()) e.putString(kv.getKey(), kv.getValue());
        return e.commit();
    }

    /** @param round 这一轮助手准备开始的时刻（elapsedRealtime）；引擎没带时为 0。 */
    private void onHelperStage(AdbPairingHelperBridge.Stage st, long round) {
        synchronized (this) {
            ensureRestoredLocked();
            AdbPairingSession.Phase p = session.phase;
            if (p != AdbPairingSession.Phase.PREPARING && p != AdbPairingSession.Phase.PROBLEM) return;
            if (!currentStageLocked(st, round)) {
                AdbLog.i(TAG, "助手阶段 " + st + " 是配对成功前那一轮的（引擎还没清），不当成这次的失败");
                return;
            }
            AdbPairingSession next;
            switch (st) {
                case READY:
                    next = session.helperReady(clock());
                    break;
                case FAILED:
                case FAILED_STOPPED:
                case REVOKED:
                    next = session.helperFailed(clock(), AdbPairingHelperBridge.failureOf(st));
                    break;
                case PREPARING:
                    next = session.helperRetrying(clock());
                    break;
                case IDLE:
                default:
                    return;
            }
            if (!next.equals(session)) applyLocked(next, false);
        }
    }

    private static boolean failure(AdbPairingHelperBridge.Stage st) {
        return st == AdbPairingHelperBridge.Stage.FAILED || st == AdbPairingHelperBridge.Stage.FAILED_STOPPED
                || st == AdbPairingHelperBridge.Stage.REVOKED;
    }

    /**
     * 这个助手阶段算不算这次的（锁内）。不在准备中时都算；不是失败的阶段都算（并记下见过新一轮）。
     * 失败：引擎带了这一轮的开始时刻（{@code round > 0}）就按归属认——这一轮在配对成功之后才开始的才算（今晚复检 M7：
     * 排在后面的旧 IDLE 不会让旧 REVOKED 被当成这次的；新一轮在预检就失败、中间的准备中被合并掉时照样认）；
     * 没带时退回按到达顺序猜：见过新一轮之后的失败才算（走查 WALK-P1 #11）。
     */
    private boolean currentStageLocked(AdbPairingHelperBridge.Stage st, long round) {
        if (session.phase == AdbPairingSession.Phase.PROBLEM) {
            // 今晚夜检 Major 6：出问题之前已经认过这次（配对成功之后那一轮）的失败，之后真正的阶段都来自那一轮或更晚；
            // 带着配对成功前那一轮开始时刻的（排在后面的旧快照）不算——旧的准备中 / 就绪不能把「出问题」翻回去
            return round <= 0 || round >= pairedAt;
        }
        if (session.phase != AdbPairingSession.Phase.PREPARING) return true;
        if (!failure(st)) {
            helperFresh = true;
            return true;
        }
        if (round > 0) return round >= pairedAt;
        return helperFresh;
    }

    private synchronized boolean currentStage(AdbPairingHelperBridge.Stage st, long round) {
        return currentStageLocked(st, round);
    }

    /** 这次配对成功还算数：会话还在准备中、会话号和代次都还是成功时的、没在解除配对（今晚复检 M3）。锁内。 */
    private boolean successCurrentLocked() {
        return session.phase == AdbPairingSession.Phase.PREPARING && session.id == successSession
                && pairGen == successGen && !unpairingNow();
    }

    /** 同上，并且是 {@code job} 那份工作配上的（今晚夜检 Major 3）。锁内。 */
    private boolean successCurrentLocked(Future<?> job) {
        return job != null && job == successJob && successCurrentLocked();
    }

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

    /** 后台一直找到配对端口、时限到或被停止（中断）。 */
    private void discover(int s, int g) {
        long t0 = now();
        try {
            while (true) {
                long left;
                synchronized (this) {
                    if (s != session.id || g != discoveryGen || !session.phase.open()) return;
                    left = session.until - now();
                }
                if (left <= 0) return;
                String qrService;
                synchronized (this) {
                    qrService = session.isQr() ? session.qr.service : null;
                }
                List<Integer> ports = qrService != null ? findQr(s, qrService, Math.min(left, FIND_CHUNK_MS))
                        : find(Math.min(left, FIND_CHUNK_MS));
                if (!ports.isEmpty()) {
                    if (qrService != null) onQrFound(s, g, ports, now() - t0);
                    else onFound(s, g, ports, now() - t0);
                    return;
                }
            }
        } catch (InterruptedException e) {
            // 填了码或结束了：不用再找
        } catch (RuntimeException e) {
            AdbLog.w(TAG, "找配对弹框出错", e);
        } finally {
            synchronized (this) {
                if (g == discoveryGen) discovery = null;
            }
        }
    }

    /**
     * 配对端口从哪里来（可替换，协调者 12-19 预告：第 3 步可能改成「扫电视上的二维码」，那时按服务名找）。
     * 默认：本机公布的所有 {@code _adb-tls-pairing._tcp}（配对码方式）。
     */
    public interface PortSource {
        List<Integer> find(AdbServiceFinder finder, long timeoutMs) throws InterruptedException;
    }

    public static final PortSource ALL_PAIRING_PORTS = (f, timeoutMs) -> f.findPorts(AdbServiceFinder.PAIRING, timeoutMs);
    private volatile PortSource portSource = ALL_PAIRING_PORTS;

    /** 换找端口的方式（二维码配对用）；null 恢复默认。 */
    public void setPortSource(PortSource source) {
        portSource = source != null ? source : ALL_PAIRING_PORTS;
    }

    private List<Integer> find(long timeoutMs) throws InterruptedException {
        return withFindLock(timeoutMs, left -> portSource.find(finder, left));
    }

    /** 在 findLock 里找一次（包内可见给单测）。 */
    interface Search {
        List<Integer> run(long timeoutMs) throws InterruptedException;
    }

    /**
     * 复检 M1：等上一次寻找注销系统监听（findLock）也算在这次的时长里：从调用时起最多 {@code timeoutMs}，等锁花掉的从找的时长里
     * 扣掉，等不到锁或扣完了就当没找到，不在锁后按锁前算的时长再找一整段。
     */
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

    private void onFound(int s, int g, List<Integer> ports, long searchMs) {
        synchronized (this) {
            if (s != session.id || g != discoveryGen || pairing != null) return;
            found = new ArrayList<>(ports);
            seenPorts.addAll(ports);
            foundAt = now();
            AdbLog.i(TAG, "找到配对端口 " + ports + "：这次找了 " + sec(searchMs) + " 秒，距开始 " + sec(foundAt - session.beganAt) + " 秒");
            applyLocked(session.found(clock(), ports.get(0)), false);
        }
    }

    /**
     * 在线程池里配对；返回是否配好。每条结果路径都在锁里清掉 {@link #pairing}（end 过的由 end 清）。
     * {@code code} 是 SPAKE2 的口令：现在是用户填的 6 位码；二维码方式时换成镜投自己生成的随机密码，走同一条路
     * （密码从哪来由调用 {@link #submit} 的一方决定，这里不区分）。
     */
    private Boolean pairNow(int s, int pg, char[] code, List<Integer> candidates, long t0, int timeoutMs, boolean startHelper,
            AdbPairingDeadline deadline, Fallback.Finder refinder) {
        try {
            return pairWith(s, pg, code, candidates, t0, timeoutMs, startHelper, deadline, refinder);
        } finally {
            AdbQrPayload.wipe(code);
        }
    }

    private Boolean pairWith(int s, int pg, char[] code, List<Integer> candidates, long t0, int timeoutMs, boolean startHelper,
            AdbPairingDeadline deadline, Fallback.Finder refinder) {
        AdbIdentitySource.PairingKey key = null;
        try {
            AdbIdentity identity;
            try {
                // 暂时读不出旧钥匙就这次不配（旧钥匙不动，换新码再填就会重试）；永久读不出给一把只在内存里的新钥匙（检视 A8）
                key = pairingKeys.get(app);
                identity = key.identity;
            } catch (IOException | AdbKeyUnreadableException | RuntimeException e) {
                AdbLog.w(TAG, "准备配对用的钥匙失败（距填码 " + sec(now() - t0) + " 秒）", e);
                onPairResult(s, pg, null, new Fallback.Result(Fallback.Kind.FAILED, null, null, Collections.emptyList(), false), t0, false);
                return false;
            }
            Fallback.Result r = Fallback.run(candidates, port -> {
                long a = now();
                // 二维码（复检 M6）：握手锁里的这一段跑到了没有；没跑到（退避中直接抛）的失败不是对端的迹象
                boolean[] reached = {false};
                try {
                    // 配对端口也是 adbd 的 TLS：和启动助手、静默续期共用一把握手锁，不同时握手（检视 M6，ENG-A b6afc02）
                    handshake.run(() -> {
                        // 集成复检 F4：排完锁、等完退避（最多 5 秒）再看一眼：这次配对还算不算数（停止、超时、解除配对都会
                        // 让代次加一）、截止时间还够不够；不算数或不够就不握手，也不记进共享退避
                        if (!current(s, pg)) throw new Abandoned("会话或代次已变");
                        int t = deadline.stepTimeout(timeoutMs);
                        if (t < MIN_HANDSHAKE_MS) throw new Abandoned("离截止只剩 " + deadline.left() + " ms");
                        // 二维码（复检 M5）：过了显示截止就不再开始新的一下握手；开始了的这一下记下来，到点时给有限的收尾时间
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
                        // 集成复检 F4：配对握手成了也是一次成功的 adbd 握手：清掉共享的失败计数和退避
                        //（「最近一次成功连接」是静默续期用的，配对不算，原样留着）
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
                // 集成复检 F5：再找也按截止时间算，剩下的不够就不找了（报没找到弹框）
                long timeout = Math.min(refind, deadline.left());
                if (timeout < MIN_REFIND_MS) {
                    AdbLog.i(TAG, "候选端口都连不上，离截止只剩 " + deadline.left() + " ms，不再找配对服务");
                    return Collections.emptyList();
                }
                AdbLog.i(TAG, "候选端口都连不上，再找 " + timeout / 1000 + " 秒配对服务");
                long a = now();
                List<Integer> again = refinder.find(timeout);
                synchronized (this) {
                    seenPorts.addAll(again);
                }
                AdbLog.i(TAG, "再找到 " + (again.isEmpty() ? "无" : again.toString()) + "（找了 " + sec(now() - a) + " 秒）");
                return again;
            }, REFIND_MS);
            return onPairResult(s, pg, key, r, t0, startHelper, deadline);
        } catch (InterruptedException e) {
            AdbLog.i(TAG, "配对被停止（距填码 " + sec(now() - t0) + " 秒）"
                    + (e instanceof Abandoned || e instanceof QrExpired ? "：" + e.getMessage() : ""));
            // 截止时间到了而广播那边还没来得及撤（或者撤之前这边先看到了）：自己按「这次没配上」结算，不让会话停在配对中
            if (e instanceof QrExpired) qrExpiredBeforeStart(s, pg);
            else if (deadline.over()) giveUp(s, pg);
            return false;
        } catch (RuntimeException e) {
            AdbLog.w(TAG, "配对出错（距填码 " + sec(now() - t0) + " 秒）", e);
            onPairResult(s, pg, key, new Fallback.Result(Fallback.Kind.FAILED, null, null, Collections.emptyList(), false), t0, false);
            return false;
        }
    }

    /**
     * 单测：丢掉进程里这一份。Robolectric 每个用例换一个 Application，单例却还拿着建它那个用例的，
     * 后面的用例按自己的 Context 读 prefs 会读空。下次 {@link #get} 按当时的 Context 新建（要接进引擎再调 {@link #install}）。
     */
    static void resetForTest() {
        synchronized (AdbPairingCoordinator.class) {
            instance = null;
        }
        AdbPairingNotifier.resetForTest();
    }

    /** 建这份协调者时用的 Application（单测用：已配对标记、会话都存在它的 prefs 里）。 */
    Context appContext() {
        return app;
    }

    /** 这次配对还算数：会话、代次都没变，还在配对中。 */
    private synchronized boolean current(int s, int pg) {
        return s == session.id && pg == pairGen && session.phase == AdbPairingSession.Phase.PAIRING;
    }

    /** 截止时间到了还没配完（配对线程上发现的）：还算数的话按「这次没配上」结算。 */
    private void giveUp(int s, int pg) {
        synchronized (this) {
            if (!current(s, pg)) return;
            AdbLog.i(TAG, "截止时间到了还没配完：这次按没配上结算");
            settleOutOfTimeLocked();
        }
    }

    /** 不再往下做这次配对（不算 adbd 的握手失败，不记共享退避）。 */
    static final class Abandoned extends InterruptedException {
        Abandoned(String why) {
            super(why);
        }
    }

    /** 当前配对代次（单测用）。 */
    synchronized int pairGen() {
        return pairGen;
    }

    /** 配对结果；返回是否算配好（代次对不上、钥匙没提交成的不算）。包内可见给单测。 */
    boolean onPairResult(int s, int pg, AdbIdentitySource.PairingKey key, Fallback.Result r, long t0, boolean startHelper) {
        return onPairResult(s, pg, key, r, t0, startHelper, AdbPairingDeadline.NONE);
    }

    /** 同上；{@code deadline} 是这次配对的截止时间，成功也要在截止前才提交（复检 M1）。 */
    boolean onPairResult(int s, int pg, AdbIdentitySource.PairingKey key, Fallback.Result r, long t0, boolean startHelper,
            AdbPairingDeadline deadline) {
        long took = now() - t0;
        String tried = "试过端口 " + r.tried + (r.searchedAgain ? "，含再找" : "");
        synchronized (this) {
            AdbLog.i(TAG, "配对结果 " + r.kind + "（端口 " + r.port + (r.reason != null ? "，" + r.reason : "") + "），填码后 "
                    + sec(took) + " 秒；" + tried);
            if (s != session.id || pg != pairGen || session.phase != AdbPairingSession.Phase.PAIRING) {
                // 停止、超时、解除配对之后才回来的：丢掉，成功的也不写已配对标记（检视 A6；设备那边多认一把钥匙无害）
                AdbLog.i(TAG, "配对结果晚到（会话或代次已变），丢掉");
                return false;
            }
            if (deadline != null && deadline.over()) {
                // 复检 M1：协议成功时已经过了截止时间（广播那边还没来得及撤）：不提交，和到点没配完一样结算，
                // 免得广播已经结束、镜投随时被冻的时候才写标记、起助手（设备那边多认一把钥匙无害，换新码再填会重试）
                AdbLog.i(TAG, "配对结果在截止时间之后才回来（" + deadline + "），不提交，按没配上结算");
                settleOutOfTimeLocked();
                return false;
            }
            AdbPairingDeadline d = deadline != null ? deadline : AdbPairingDeadline.NONE;
            if (r.kind == Fallback.Kind.SUCCESS && !AndroidAdb.commitPairing(app, key, s, () -> !d.over())) {
                if (d.over()) {
                    // 今晚夜检 Major 1：同步落盘跨过了截止，或广播结束时 abandon 先撤了截止（它在等这把锁）：
                    // 标记已改回，按到点没配完结算（abandon 拿到锁时看到工作已结算，不再动）
                    AdbLog.i(TAG, "提交配对的过程中过了截止时间（" + d + "），不算配好，按没配上结算");
                    settleOutOfTimeLocked();
                    return false;
                }
                // 解除过配对（钥匙代次变了）、新钥匙存不下或已配对标记没落盘（集成复检 F13）：不算配好，换新码再填会重试
                r = new Fallback.Result(Fallback.Kind.FAILED, r.port, null, r.tried, r.searchedAgain);
            }
            if (r.kind == Fallback.Kind.SUCCESS) {
                // 今晚夜检 Major 3：发布 PREPARING（回报引擎）之前记下这次成功，引擎在回报里当场取凭据
                successSession = s;
                successGen = pairGen;
                successJob = pairing;
                successToken = tokenOf(s, pairGen);
            }
            settleLocked(s, r);
            if (r.kind == Fallback.Kind.SUCCESS) {
                // 页面里手填：镜投在前台，直接准备助手。今晚复检 M3：在锁里起，和停止、解除的封住排好先后
                if (startHelper && successCurrentLocked()) {
                    bridge.startAfterPairing(AdbPairingHelperBridge.FOREGROUND, successToken);
                }
            }
        }
        AdbPairingEnv.refresh(app);
        return r.kind == Fallback.Kind.SUCCESS;
    }

    /** 按结果换上新的会话、清掉这次配对（锁内；调用方已核对会话和代次）。 */
    private void settleLocked(int s, Fallback.Result r) {
        pairing = null;
        pairingDeadline = AdbPairingDeadline.NONE;
        // 结果回来时屏幕关着 / 锁着：也算锁过屏（ACTION_SCREEN_OFF 可能因为镜投被冻住还没送到）
        AdbPairingSession base = r.kind != Fallback.Kind.SUCCESS && screenLockedNow() ? session.screenLocked(clock()) : session;
        AdbPairingSession next = base.pairResult(clock(), s, r.kind, r.port);
        if (session.isQr()) {
            // 复检 M6：是「可能被抢先」还是普通的没配上，按每一下握手和对端走到哪一步判（不只看回退的结论）
            AdbPairingFailure qf = qrEvidence.failure(r.kind);
            if (qf != null) AdbLog.i(TAG, "二维码配对没配上：" + qf + "（" + r.kind + "，" + qrEvidence + "）");
            next = base.qrPairResult(clock(), s, qf);
            qrAttemptGen = -1;
            // §5.2 PAIRING 行、§6「配对成功」：先发 hide（不等回包），再换通知（N6 → N7 / N12）；密码清零；码作废
            endQrLocked(r.kind == Fallback.Kind.SUCCESS ? Protocol.PAIR_QR_WHY_PAIRED : Protocol.PAIR_QR_WHY_FAILED);
            stopDiscoveryLocked();
            found = Collections.emptyList();
            applyLocked(next, true);
            // 今晚夜检 Major 3：解除已开始（还没封住）时配上的不拉起镜投
            if (r.kind == Fallback.Kind.SUCCESS && !unpairingNow()) returnToAppLocked(next);
            return;
        }
        switch (r.kind) {
            case SUCCESS:
                stopDiscoveryLocked();
                found = Collections.emptyList();
                break;
            case WRONG_CODE:
                // 码错了弹框还开着：保留应答过的端口，输入框不消失；用户重开弹框换了端口，下次填码连不上会再找
                found = r.port != null ? Collections.singletonList(r.port) : Collections.emptyList();
                break;
            case NOT_FOUND:
            case FAILED:
            default:
                found = Collections.emptyList();
                startDiscoveryLocked();
                break;
        }
        // 填码后会话一定要换通知（输入框停止转圈），所以重发
        applyLocked(next, true);
    }

    private void scheduleDeadlineLocked() {
        timer.removeCallbacks(deadlineCheck);
        timer.postDelayed(deadlineCheck, Math.max(0, session.until - now()));
    }

    private void checkDeadline() {
        synchronized (this) {
            if (!session.phase.open()) return;
            long left = session.until - now();
            if (left > 0) {
                timer.postDelayed(deadlineCheck, left);
                return;
            }
            if (pairing != null && session.isQr()) {
                checkQrPairingDeadlineLocked();
                return;
            }
            if (pairing != null) {
                timer.postDelayed(deadlineCheck, DEADLINE_RECHECK_MS);
                return;
            }
            if (session.isQr()) {
                AdbLog.i(TAG, session.phase == AdbPairingSession.Phase.TV_PENDING ? "电视一直没回「已显示」，按连不上电视处理"
                        : "二维码显示期到了还没扫到，作废（距开始 " + sec(now() - session.beganAt) + " 秒）");
                // §6「超时作废」：先发 hide timeout，再撤 N11（setTimeoutAfter 也在同一时刻）
                endQrLocked(session.phase == AdbPairingSession.Phase.TV_PENDING ? Protocol.PAIR_QR_WHY_CANCEL
                        : Protocol.PAIR_QR_WHY_TIMEOUT);
                stopWorkLocked();
                applyLocked(session.tick(clock()), false);
                return;
            }
            AdbLog.i(TAG, "从最后一次开始、回到页面或填码起 10 分钟没配上，停止寻找、撤掉填码通知（距开始 "
                    + sec(now() - session.beganAt) + " 秒）");
            stopWorkLocked();
            applyLocked(session.tick(clock()), false);
        }
    }

    /**
     * 二维码过了显示截止、还在配对中（锁内，复检 M5）：截止前已经开始的那一下握手最多再给 {@link #QR_FINISH_MS}；
     * 没有在跑的握手（在排握手锁、在再找、在两下之间）就当场作废，不再开始。收尾时间到了还没结果：撤掉连接，按没配上结算。
     */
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

    // —— 会话中断 Wi‑Fi（P6） ——

    private void startWifiWatchLocked() {
        if (wifiWatch != null) return;
        ConnectivityManager cm = app.getSystemService(ConnectivityManager.class);
        if (cm == null) return;
        wifiNets.clear();
        ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
            @Override
            public void onAvailable(Network network) {
                synchronized (AdbPairingCoordinator.this) {
                    wifiNets.add(network);
                }
            }

            @Override
            public void onLost(Network network) {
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
            cm.registerNetworkCallback(new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb, timer);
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
            // 已经注销
        }
        wifiWatch = null;
        wifiNets.clear();
    }

    private void checkWifi() {
        if (wifiProbe.onWifi(app)) return;
        synchronized (this) {
            if (!session.phase.open() || pairing != null) return;
            AdbLog.i(TAG, "配对中断开了 Wi‑Fi，结束会话");
            // 二维码模式：尽力让电视撤码（多半发不出去；电视最晚到点自己撤）
            if (session.isQr()) endQrLocked(Protocol.PAIR_QR_WHY_CANCEL);
            stopWorkLocked();
            applyLocked(session.wifiLost(clock()), false);
        }
    }

    // —— 会话中锁屏（P3 锁屏变体；POC 第二段实测：一锁屏系统就关掉配对码弹框，配对端口不再监听） ——

    private void startScreenWatchLocked() {
        if (screenWatch != null) return;
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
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
            // 已经注销
        }
        screenWatch = null;
    }

    private void onScreenLocked() {
        synchronized (this) {
            if (!session.phase.open()) return;
            AdbPairingSession next = session.screenLocked(clock());
            if (next.equals(session)) return;
            boolean dropPort = session.phase == AdbPairingSession.Phase.FOUND;
            AdbLog.i(TAG, "配对中锁屏了（系统会关掉配对码弹框）：" + session.phase
                    + (dropPort ? "，作废已找到的端口、接着找" : ""));
            if (dropPort) {
                found = Collections.emptyList();
                startDiscoveryLocked();
            }
            applyLocked(next, false, false);
        }
    }

    /** 此刻屏幕关着或锁着。读不到当没锁。 */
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

    // —— 通知 ——

    /** 发出通知；会弹出的 N2 没人理就按 8、20、40 秒再弹，次数有上限。 */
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

    /** 系统多久后自动撤掉：带输入框的按会话剩下的窗口（窗口会滑动延长；检视 M4），其余按通知自己的。 */
    private long timeoutFor(AdbPairingNotice notice) {
        if (notice.hasInput()) return Math.max(1_000L, session.windowLeft(now()));
        // N11：和电视同一个到点时刻（不滑动；§6 规则 3）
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
