package com.jinyule.mirror.sender;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.ProtocolFields;
import com.jinyule.mirror.proto.TrustProof;
import com.jinyule.mirror.proto.TvTip;
import com.jinyule.mirror.sender.vd.VdAppState.Location;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltin;

import java.io.IOException;
import java.net.Socket;
import java.util.Locale;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 一次投屏会话：持有采集（视频 / 声音）和当前连接，负责连接等待、断线重连（{@link RetryPolicy}）和投屏中切换电视（A20）。
 *
 * <p>线程：
 * <ul>
 *   <li>「镜投-控制」：连接的建立、提交、关闭和所有状态变化都在这里串行执行（当前电视的连接尝试也在这里同步握手）。</li>
 *   <li>「镜投-切换」：A20 候选电视的连接尝试（同步握手最长约 8 秒，不能卡住控制线程）。握手成功后 post 回控制线程提交。</li>
 * </ul>
 *
 * <p>Android 依赖都经 {@link Env}（实现见 {@link MirrorSessionAndroid}），单测用假实现在 JVM 上跑双假接收端。
 * 状态只通过 {@link #status()} 快照对外，变化时回调 {@link Callback#onStateChanged}。
 */
final class MirrorSession implements Connection.Listener, VideoPipeline.ErrorListener {
    private static final String TAG = "镜投.会话";

    interface Callback {
        /** 状态有变化（任意线程调用，实现要自己切线程、可合并）。 */
        void onStateChanged(MirrorSession s);

        /** 会话结束（控制线程上调用一次）。 */
        void onSessionEnded(MirrorSession s, EndReason reason);
    }

    /**
     * 检视 M5：单独投 App 的来源对会话暴露的部分（预览、触控、换 App 等界面操作不经过会话）。
     * 一个会话一个实例，A20 换电视不重建。
     */
    interface VdSource {
        /** 会话开始时调用一次：开始绑定 Shizuku UserService。 */
        void start(MirrorSession session);
        /** 第一次拿到电视能力时调用一次：按电视框确定虚拟屏尺寸（本次投屏不再改）。 */
        void configure(int width, int height);
        /** 会话结束时调用一次，在停编码和撤音频之前（StopPlan：先暂停，再销毁虚拟屏，最后撤音频策略）。 */
        void release(boolean moveToPhone);
        VdUi.Live snapshot();
    }

    /** 会话用到的外部环境。 */
    interface Env {
        /** 单调时钟毫秒。 */
        long nowMs();

        /** 墙钟毫秒（通知计时）。 */
        long wallMs();

        /** HELLO 的基础字段：proto、name、model、sdk、id。 */
        KeyValues helloBase();

        VideoSource createVideo(int initialBitrate, VideoPipeline.ErrorListener errors);

        /** 新建声音采集对象；没有权限或失败返回 null。 */
        AudioSlot.Capture createAudio();

        boolean hasAudioPermission();

        void saveFit(String fit);

        default void saveMode(String mode) {}

        /** 写入「最近使用」（放到最前）；tvId 是 HELLO_ACK 里的 P6 标识，老电视为 null。 */
        void remember(Target t, String tvId);

        /** 连上了历史里已有的电视且它带 tvId：按 A19 冲突规则更新历史（检视 m14，不改顺序）。 */
        void learnTvId(Target t, String tvId);

        /** 用电视回的名字更新历史里这一条的名字（不改顺序，A22 / D14）。 */
        void rename(Target t);

        /** 注销 MediaProjection 回调并停止投屏（会话结束时调用一次）。 */
        void releaseProjection();

        default VdSource vd() { return null; }

        /** 屏幕亮着而且没锁屏（第 53 节判黑用）。 */
        default boolean screenUsable() { return true; }

        /** 系统里有媒体在出声（App 不让录音、或没有录音权限时也看得出来）。 */
        default boolean mediaPlaying() { return false; }

        /** 镜投自己的界面在前台。 */
        default boolean appInFront() { return false; }

        /** 连之前：记着的地址归了另一台时给它现在的地址，找不到返回 null（第 70 节）。会阻塞。 */
        default Target locate(Target t) { return t; }

        /** {@code t} 那个地址上答话的是 {@code tvId}：是记录里的另一台就记下它在这里，返回 true（第 70 节）。 */
        default boolean isAnother(Target t, String name, String tvId) { return false; }

        /** 第 51 节：往 HELLO 里加扫码令牌和信任证明（老电视忽略）。 */
        default void signHello(KeyValues hello, Target t) {}

        /** 第 51 节：电视接受了 / 回绝了，更新「哪些电视认得这台手机」。 */
        default Connection.Acceptance tvAccepted(String host, int port, KeyValues ack) {
            return Connection.Acceptance.withoutStore(ack);
        }

        default void tvRejected(Target t, Connection.RejectedException e) {}
    }

    /** 轻提示（A20 切换结果、A28 c 声音），seq 递增，界面看到新的 seq 才显示。 */
    static final class Notice {
        /** 界面怎么显示（IMPL-SPEC §3.1.7 / §3.1.9）。 */
        enum Kind {
            /** 普通轻提示，3 秒。 */
            INFO,
            /** 失败类轻提示，4 秒。 */
            FAIL,
            /** A28 c「已接上声音」：常驻行 ok 变体，3 秒。 */
            AUDIO_JOINED,
            /** A28 c 没能接上声音：常驻行（状态里是 {@link SessionStatus.Audio#JOIN_FAILED}）。 */
            AUDIO_FAILED,
        }

        final int seq;
        final String text;
        /** 产生时刻（Env.nowMs），界面只显示近几秒内的（检视 m6）。 */
        final long atMs;
        final Kind kind;

        Notice(int seq, String text, long atMs, Kind kind) {
            this.seq = seq;
            this.text = text;
            this.atMs = atMs;
            this.kind = kind;
        }
    }

    /** A20 的一次切换（候选电视）。 */
    private static final class Switch {
        final int gen;
        /** 按编号在新地址上找到它时会换（{@link Env#locate}）。 */
        volatile Target to;
        final RetryPolicy retry;
        /** 候选正在握手的 Socket（取消 / 停止时在调用线程上直接关）。 */
        volatile Socket socket;
        /** 已握手成功、等提交的候选连接：只在控制线程上判断和清空（n1）。 */
        Connection candidateConn;
        volatile ConnectFailure lastFailure;
        volatile boolean cancelled;
        /** n2：只允许这一代候选打断 X；换代时标志随旧 Switch 一起失效。 */
        volatile boolean supersedesCurrent;
        /** 旧电视没了（只剩候选，n3 / n4）。 */
        volatile boolean oldGone;
        /** 旧电视没了时，候选也失败的话会话按这个原因结束。 */
        volatile EndReason oldGoneReason;

        Switch(int gen, Target to, RetryPolicy retry) {
            this.gen = gen;
            this.to = to;
            this.retry = retry;
        }
    }

    /** 每次连接尝试一份：拥塞控制对编码器的操作只在「所属连接 == current」时生效（A20.4 硬约束 1）。 */
    private final class ConnActions implements CongestionController.Actions {
        volatile Connection owner;

        @Override
        public void setVideoBitrate(int bps) {
            Connection o = owner;
            VideoSource v = video;
            if (o == null || o != current || v == null) return;
            v.setBitrate(bps);
            // 检视 m13：判断和调用之间提交了切换（current 已换成新连接）→ 再对齐一次新连接的码率。
            // 提交先改 current 再对齐码率，所以这里要么看到新 current 并纠正，要么提交的对齐落在本次调用之后。
            Connection now = current;
            if (now != o && now != null) v.setBitrate(now.cc.bitrate());
        }

        @Override
        public void requestKeyFrame() {
            Connection o = owner;
            VideoSource v = video;
            if (o != null && o == current && v != null) v.requestKeyFrame();
        }

        @Override
        public void onEvent(String msg) {
            Connection o = owner;
            Log.i(TAG, (o != null && o == current ? "" : "[非当前连接] ") + msg);
        }
    }

    private final Env env;
    private final Callback callback;
    private final ScheduledThreadPoolExecutor ctl = executor("镜投-控制");
    private final ScheduledThreadPoolExecutor swExec = executor("镜投-切换");

    /** 当前（旧）电视。 */
    private volatile Target target;
    private volatile String mode;
    private volatile String fit;
    private volatile int resolution;
    /** 用户最后选的清晰度；{@link #choosing} 是选了、控制线程还没换完的次数。 */
    private volatile int chosenResolution;
    private final java.util.concurrent.atomic.AtomicInteger choosing = new java.util.concurrent.atomic.AtomicInteger();
    private volatile boolean autoCrop;
    private volatile Connection current;
    private volatile VideoSource video;
    /** 当前连接的电视端能力（HELLO_ACK，收到 CAPS 后替换），只在控制线程访问。 */
    private volatile KeyValues caps = new KeyValues();
    /** A13：当前连接的电视管线（HELLO_ACK / CAPS 的 pipeline，老电视为 null）。控制线程写，界面读。 */
    private volatile String pipeline;
    /** A13：电视在这条连接中途改用了兼容播放（新连接清除）。 */
    private volatile boolean compatPlayback;
    private boolean vdDisplayOff;
    /** 关屏撤回仍在交接。只在控制线程读写，网络在撤回线程上。 */
    private Socket sleepWithdrawal;
    /** 检视 m2：首次连上之前收到的虚拟屏电源状态（true = 关），连上后按它处理。只在控制线程访问。 */
    private boolean vdOffBeforeCast;
    private volatile AudioSlot audio = new AudioSlot(null);
    /** A28 c：会话开始时因为没有权限而无声。 */
    private volatile boolean silentForNoPermission;
    /** A28 c：本次会话只试一次。 */
    private volatile boolean audioRetryTried;
    /** A28 c：中途装上的采集对象（不是会话开始时就有的那个）。只在控制线程访问。 */
    private boolean audioJoinedMidSession;
    /**
     * A28 c：中途接声音没成功（新建 / 装上 / 启动采集任一步失败，包括装上后到 onConnected 才启动失败）。
     * 检视 M1：单独记，不再借 silentForNoPermission 推断，否则 attach 失败时会算成 UNAVAILABLE、常驻行消失。
     */
    private volatile boolean audioJoinFailed;
    /** 当前电视的等待 / 重连预算。 */
    private volatile RetryPolicy retry;
    private volatile ConnectFailure lastFailure;
    /** 当前电视正在连接 / 握手的 Socket：停止时、候选被接受时（n2）关掉它，立即打断等待。 */
    private volatile Socket pendingSocket;
    /** 串行化候选取消、换代、抢占和 X 握手的发布。只取状态和引用，锁外关连接、发撤回及回调。 */
    private final Object switchLock = new Object();
    /** A20.1 首次连接中改投：调用线程打断了当前电视的握手（不记失败、不排重试）；由 doSwitchTo 清除（检视 m3：和 xSuperseded 分开）。 */
    private volatile boolean xRetargeting;
    /** 当前电视的连接尝试代次：提交切换 / 改目标后旧的尝试结果作废。只在控制线程访问。 */
    private int linkGen;
    private ScheduledFuture<?> connectFuture;
    /** 当前电视在 HELLO_ACK 里给的 P6 tvId（老电视为 null）。 */
    private volatile String targetTvId;
    /** A20.1「X 还在首次连接时改投 Y」：连上后写入历史。 */
    private volatile boolean rememberOnConnect;
    private volatile Switch sw;
    private volatile int switchGen;
    private volatile boolean stopped;
    private volatile boolean ended;
    private volatile EndReason endReason;
    private volatile long castingSinceWallMs;
    private volatile Notice notice;
    private int noticeSeq;
    /** 最近几条轻提示（检视 m6：两次轮询之间产生多条时不漏）。 */
    private final java.util.ArrayDeque<Notice> recentNotices = new java.util.ArrayDeque<>();
    private boolean projectionReleased;
    /** 投屏中的两种提示（第 53 节），每秒看一次。 */
    private final CastTips tips = new CastTips();
    static final long TIP_TICK_MS = 1000;
    /** 实际隔多久看一次；只有测试会改（测试的会话时钟走得更快）。 */
    long tipTickMs = TIP_TICK_MS;
    private ScheduledFuture<?> tipFuture;
    /** 「电视上是黑的」也写在电视上（第 60 节）。 */
    private final TvTipSender tvTip = new TvTipSender();
    private boolean tvTipWatching;
    /** 画面黑着的时候最近一次采到声音的时刻（Env.nowMs）。 */
    private volatile long heardAtMs = Long.MIN_VALUE / 2;

    /** 单测钩子：候选握手成功、post 提交之前在「镜投-切换」线程上调用。 */
    volatile Consumer<Connection> testBeforeCandidateAccepted;
    /** 单测屏障：候选已取得打断权，尚未关闭 X 的握手。 */
    volatile Runnable testAfterCandidateClaim;
    /** 单测屏障：调用线程观察到首次连接，尚未开始撤回。 */
    volatile Runnable testBeforeFirstRetarget;

    MirrorSession(Env env, Target target, String mode, String fit, int resolution, boolean autoCrop, Callback callback) {
        this.env = env;
        this.target = target;
        this.mode = mode;
        this.fit = DeviceHistory.normalizeFit(fit);
        this.resolution = resolution == 720 ? 720 : 1080;
        this.autoCrop = autoCrop;
        this.callback = callback;
    }

    private static ScheduledThreadPoolExecutor executor(String name) {
        ScheduledThreadPoolExecutor e = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, name);
            t.setDaemon(true);
            return t;
        });
        // 检视 m1：shutdown 之后，已排队的任务照常执行（各任务自己判 stopped，例如 candidateAccepted 会关掉候选连接）。
        // 不能用 false：Android 的 onShutdown 改过（b/202927404），策略为 false 时会丢掉队列里所有非周期任务，
        // 连零延迟的 execute() 也丢；OpenJDK 只丢还没到期的。改成 true 两边行为一致。
        // 需要在结束时作废的延迟任务（connectFuture、提交后的码率复核）由 shutdown() 自己 cancel。
        e.setExecuteExistingDelayedTasksAfterShutdownPolicy(true);
        e.setRemoveOnCancelPolicy(true);
        return e;
    }

    void start() {
        AudioSlot.Capture cap = env.createAudio();
        silentForNoPermission = cap == null && !env.hasAudioPermission();
        audio = new AudioSlot(cap);
        retry = new RetryPolicy(env.nowMs());
        VdSource vd = env.vd();
        if (vd != null) vd.start(this);
        post(() -> connect(linkGen));
        changed();
    }

    // ---------------- 对外操作（任意线程） ----------------

    /** 本机用户停止（界面 / 通知）。 */
    void stopByUser(String detail) {
        Switch s0 = sw;
        if (s0 != null && s0.oldGone) {
            // 只剩候选时「停止投屏」= 取消切换，结束原因用旧电视那边的（n4；检视 PH-M6：出结果卡、不出「已停止投屏」）
            stop(s0.oldGoneReason, Protocol.BYE_USER);
            return;
        }
        // IMPL-SPEC §6.7：还没投上（首次连接中）点取消 →「已取消投屏」，投上过 →「已停止投屏」
        EndReason r = EndReason.localStop(target, env.nowMs(), detail, castingSinceWallMs == 0);
        VdSource vd = env.vd();
        if (vd != null && castingSinceWallMs != 0) {
            VdUi.Live live = vd.snapshot();
            r = EndReason.vdStop(target, env.nowMs(), live.app.label, live.location == Location.PHONE
                    ? EndReason.CODE_VD_STOPPED_ON_PHONE : EndReason.CODE_VD_STOPPED);
        }
        stop(r, Protocol.BYE_USER);
    }

    /**
     * 系统停止了屏幕采集（MediaProjection.Callback.onStop）。
     *
     * @param screenOff 当时屏幕已关：按锁屏处理，否则按「在状态栏停止了共享」处理（IMPL-SPEC §6.6）
     */
    void onProjectionStopped(boolean screenOff) {
        Log.i(TAG, "MediaProjection 被系统停止" + (screenOff ? "（屏幕已关）" : ""));
        stop(EndReason.projectionStopped(target, env.nowMs(), screenOff), Protocol.BYE_PROJECTION_STOPPED);
    }

    /** 主动停止：随时生效，正在进行的连接尝试（含候选）会被立即打断。 */
    void stop(EndReason reason, String byeReason) {
        Socket pending;
        Switch s;
        synchronized (switchLock) {
            if (stopped) return;
            stopped = true;
            pending = pendingSocket;
            s = sw;
            if (s != null) s.cancelled = true;
        }
        boolean user = Protocol.BYE_USER.equals(byeReason) || Protocol.BYE_VD_LOST.equals(byeReason);
        RetryPolicy rp = retry;
        // O6 / P8：首次连接和断线重连（检视 m7：重连时电视被另一台手机接管也会弹确认）等确认时都撤回
        if (user && current == null && rp != null) withdrawConfirmation(target, rp);
        closeQuietly(pending);
        if (s != null) {
            if (user) withdrawConfirmation(s.to, s.retry);
            closeQuietly(s.socket);
        }
        if (!post(() -> shutdown(reason, byeReason))) shutdown(reason, byeReason);
    }

    VdSource vd() { return env.vd(); }

    void moveVdToPhone() {
        VdSource vd = env.vd();
        if (vd != null) stop(EndReason.vdStop(target, env.nowMs(), vd.snapshot().app.label, EndReason.CODE_VD_MOVED),
                Protocol.BYE_USER);
    }

    void onVdLost() {
        // 经镜投助手投的单独投：结果卡 V59「镜投助手停了」；否则还是 V24（WP-P1-UI-B / ENG-A 接口，集成时接上）
        EndReason reason = EndReason.vdLost(target, env.nowMs(), VdBuiltin.castViaHelper());
        stop(reason, reason.byeCodeForVd());
    }

    void onVdAudioStopped() {
        post(() -> {
            if (stopped) return;
            audio.disable();
            Connection c = current;
            if (c != null) c.cc.setAudioOn(false);
            changed();
        });
    }

    void onVdRecovered() {
        post(() -> {
            VideoSource v = video;
            if (!stopped && v != null) v.requestKeyFrame();
            changed();
        });
    }

    void onVdGeometryChanged() {
        VideoSource v = video;
        if (v != null) v.onContentGeometryChanged();
    }

    /**
     * Android 11–12 不可信虚拟屏随锁屏关闭（V30，IMPL-SPEC §12.4 C1）：OFF → 断开当前连接、进「重连中」并暂停计时
     * （检视 m2 定论：OFF 期间不累计「已等 N 秒」、不发起重连）；ON → 重新开始一轮重连。首次连上之前的 OFF
     * 先记下，连上后按 OFF 处理。
     */
    void onVdDisplayPowerChanged(boolean on) {
        post(() -> {
            if (stopped) return;
            if (castingSinceWallMs == 0) {
                vdOffBeforeCast = !on;
                return;
            }
            applyVdDisplayPower(!on);
        });
    }

    /** 控制线程。 */
    private void applyVdDisplayPower(boolean off) {
        if (off == vdDisplayOff) return;
        vdDisplayOff = off;
        long now = env.nowMs();
        if (off) {
            Connection active = current;
            if (active != null) {
                detach(active);
                active.close(null, 0);
            }
            if (connectFuture != null) connectFuture.cancel(false);
            String waitId = retry.withdrawWaitId(false);
            if (waitId != null) withdrawOnSleep(target, retry, waitId);
            retry.onLost(now);
            retry.pause(now);
            lastFailure = null;
        } else if (current == null) {
            retry.onLost(now);
            if (sleepWithdrawal == null) scheduleConnect(0);
        }
        changed();
    }

    void captureChanged() { changed(); }

    void captureNotice(String text, boolean failed) {
        post(() -> { if (!stopped) notice(failed ? Notice.Kind.FAIL : Notice.Kind.INFO, text); });
    }

    void setMode(String newMode) {
        post(() -> applyMode(newMode, true));
    }

    void setFit(String f) {
        post(() -> applyFit(f, true));
    }

    void setResolution(int res) {
        int r = res == 720 ? 720 : 1080;
        chosenResolution = r;
        choosing.incrementAndGet();
        post(() -> {
            try {
                applyResolution(r);
            } finally {
                choosing.decrementAndGet();
            }
        });
    }

    void setAutoCrop(boolean on) {
        autoCrop = on;
        VideoSource v = video;
        if (v != null) v.setAutoCrop(on);
    }

    String mode() {
        return mode;
    }

    String fit() {
        return fit;
    }

    int resolution() {
        return resolution;
    }

    /** 画面设置里显示的清晰度：用户一选就变，不等控制线程真的换完。 */
    int shownResolution() {
        return choosing.get() > 0 ? chosenResolution : resolution;
    }

    Target target() {
        return target;
    }

    /** 当前电视的 P6 tvId（HELLO_ACK，没连上过或老电视为 null）；A20.5 用它判断「选中的就是当前电视」。 */
    String targetTvId() {
        return targetTvId;
    }

    boolean audioRetryTried() {
        return audioRetryTried;
    }

    Notice notice() {
        return notice;
    }

    /** seq 大于 afterSeq、且产生于 maxAgeMs 以内的轻提示（按产生顺序）。界面用它，避免重放旧提示和漏掉提示（检视 m6）。 */
    java.util.List<Notice> notices(int afterSeq, long maxAgeMs) {
        long now = env.nowMs();
        java.util.List<Notice> out = new java.util.ArrayList<>();
        synchronized (recentNotices) {
            for (Notice n : recentNotices) {
                if (n.seq > afterSeq && now - n.atMs <= maxAgeMs) out.add(n);
            }
        }
        return out;
    }

    /** 已产生的轻提示序号（界面第一次看到这个会话时以它为起点）。 */
    int lastNoticeSeq() {
        Notice n = notice;
        return n == null ? 0 : n.seq;
    }

    /**
     * A20：切换到另一台电视。当前还在首次连接（电视上还没有画面）→ 放弃当前目标、改连 to；
     * 已连接 / 重连中 → 先连新、接上再断旧。选中的就是当前电视 → 什么都不做。
     */
    void switchTo(Target to) {
        if (stopped || to == null) return;
        Switch old = sw;
        if (to.sameAddress(target)) {
            // 检视 m2：切换途中又选了当前电视 = 取消切换。
            // m7（WP-S 第 2 轮定论）：只剩候选时当前电视已经断了，再选它 = 改选目标，按改投 Z 的路径重新连它
            if (old == null) return;
            if (!old.oldGone) {
                cancelSwitch(old);
                return;
            }
        }
        if (old != null && !old.to.sameAddress(to)) {
            // 改投 Z：在调用线程上直接关 Y 的握手（控制线程可能阻塞在 X 的 open 里，n2）
            cancelCandidate(old);
        }
        RetryPolicy rp = retry;
        if (current == null && rp != null && rp.firstConnection() && !to.sameAddress(target)) {
            Runnable hook = testBeforeFirstRetarget;
            if (hook != null) hook.run();
            // 与 onConnected/onLost 串行复核。调用线程可能已挂起一整轮，不能撤掉重连或关错 socket。
            Socket interrupted = null;
            Target withdraw = null;
            String waitId = null;
            synchronized (rp) {
                if (rp == retry && rp.firstConnection() && current == null && !to.sameAddress(target)) {
                    xRetargeting = true;
                    waitId = rp.withdrawWaitId(true);
                    withdraw = target;
                    interrupted = pendingSocket;
                }
            }
            if (waitId != null) sendConfirmationWithdrawal(withdraw, waitId);
            closeQuietly(interrupted);
        }
        post(() -> doSwitchTo(to));
    }

    /** A20：取消切换（只剩候选时 = 停止投屏，n4）。 */
    void cancelSwitch() {
        cancelSwitch(sw);
    }

    private void cancelSwitch(Switch s) {
        if (s == null || !cancelCandidate(s)) return;
        if (s.oldGone) {
            // 只剩候选：取消 = 结束会话，原因用旧电视那边的
            stop(s.oldGoneReason, Protocol.BYE_USER);
            return;
        }
        post(() -> endSwitch(s, null, Notice.Kind.INFO, Copy.f(Copy.P_SNACK_SW_CANCEL, Copy.q(target))));
    }

    private boolean cancelCandidate(Switch s) {
        synchronized (switchLock) {
            if (!activeCandidate(s)) return false;
            s.cancelled = true;
        }
        String waitId = s.retry.withdrawWaitId(true);
        if (waitId != null) sendConfirmationWithdrawal(s.to, waitId);
        closeQuietly(s.socket);
        return true;
    }

    /** A28 c：中途接上声音（会话开始时没有权限、本次没试过才会真的去试）。 */
    void enableAudio() {
        if (stopped || !silentForNoPermission || audioRetryTried) return;
        post(this::doEnableAudio);
    }

    // ---------------- 状态 ----------------

    SessionStatus.Phase phase() {
        if (ended) return SessionStatus.Phase.STOPPED;
        if (current != null) return SessionStatus.Phase.CONNECTED;
        RetryPolicy rp = retry;
        if (rp == null || rp.firstConnection()) return waitPhase(lastFailure);
        return SessionStatus.Phase.RECONNECTING;
    }

    private static SessionStatus.Phase waitPhase(ConnectFailure f) {
        if (f != null && f.waitsForTv()) return SessionStatus.Phase.WAIT_CONFIRM;
        if (f != null && f.waitsForTurn()) return SessionStatus.Phase.BUSY;
        return SessionStatus.Phase.CONNECTING;
    }

    SessionStatus status() {
        long now = env.nowMs();
        SessionStatus.Phase p = phase();
        RetryPolicy rp = retry;
        long waited = rp == null ? 0 : rp.waitedMs(now);
        long budget = rp == null ? RetryPolicy.FIRST_BUDGET_MS : rp.budgetMs();
        SessionStatus.Switching sws = null;
        Switch s = sw;
        if (s != null && p != SessionStatus.Phase.STOPPED) {
            SessionStatus.Old old = s.oldGone ? SessionStatus.Old.GONE
                    : p == SessionStatus.Phase.CONNECTED ? SessionStatus.Old.CASTING : SessionStatus.Old.RECONNECTING;
            EndReason gone = s.oldGoneReason;
            boolean endedByTv = gone != null && gone.kind != EndReason.Kind.SWITCH_FAILED_OLD_LOST
                    && gone.kind != EndReason.Kind.RECONNECT_FAILED && gone.kind != EndReason.Kind.TRUST_SAVE_FAILED
                    && gone.kind != EndReason.Kind.TARGET_DELETED;
            sws = new SessionStatus.Switching(s.to, waitPhase(s.lastFailure), s.retry.waitedMs(now),
                    s.retry.budgetMs(), s.lastFailure, old, s.oldGone && endedByTv);
        }
        SessionStatus.Audio a = audioStatus(audio.available(), audioJoinFailed, silentForNoPermission);
        return new SessionStatus(p, target, waited, budget, lastFailure, sws, mode, fit, resolution, a,
                castingSinceWallMs, compatPlayback, endReason, targetFps());
    }

    /** A28 c 声音状态（检视 M1：中途接声音失败优先于「没有权限 / 不可用」）。 */
    static SessionStatus.Audio audioStatus(boolean available, boolean joinFailed, boolean silentForNoPermission) {
        if (available) return SessionStatus.Audio.ON;
        if (joinFailed) return SessionStatus.Audio.JOIN_FAILED;
        return silentForNoPermission ? SessionStatus.Audio.NO_PERMISSION : SessionStatus.Audio.UNAVAILABLE;
    }

    private void changed() {
        try {
            callback.onStateChanged(this);
        } catch (RuntimeException e) {
            Log.w(TAG, "状态回调出错", e);
        }
    }

    private void notice(String text) {
        notice(Notice.Kind.INFO, text);
    }

    private void notice(Notice.Kind kind, String text) {
        Log.i(TAG, "提示：" + text);
        Notice n = new Notice(++noticeSeq, text, env.nowMs(), kind);
        synchronized (recentNotices) {
            recentNotices.addLast(n);
            while (recentNotices.size() > 5) recentNotices.removeFirst();
        }
        notice = n;
        changed();
    }

    // ---------------- 控制线程 ----------------

    private boolean post(Runnable r) {
        try {
            ctl.execute(guard(r));
            return true;
        } catch (RejectedExecutionException e) {
            return false;
        }
    }

    private static Runnable guard(Runnable r) {
        return () -> {
            try {
                r.run();
            } catch (RuntimeException e) {
                Log.e(TAG, "控制线程任务出错", e);
            }
        };
    }

    private void scheduleConnect(long delayMs) {
        if (connectFuture != null) connectFuture.cancel(false);
        final int gen = linkGen;
        try {
            connectFuture = ctl.schedule(guard(() -> connect(gen)), Math.max(0, delayMs), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
        }
    }

    private KeyValues hello(String m, String f, RetryPolicy rp, Target to) {
        long now = env.nowMs();
        long waited = rp.waitedMs(now);
        // 持久随机标识 id 在 helloBase 里：电视按它区分"同一台手机断线重连"和"换了一台手机"
        KeyValues kv = env.helloBase().put("mode", m).put("fit", f);
        env.signHello(kv, to);
        // A6 / P1：本轮等待已过去多久、预算还剩多久（相对时长，电视换算成本地时钟；切换从开始切换算）
        ProtocolFields.putWait(kv, waited, rp.budgetMs() - waited);
        kv.put(Protocol.KEY_WAIT_ID, rp.waitId());
        // 4 KiB 按 UTF-8 字节算。只缩短可显示的名称和型号，保留 id、证明、令牌和轮次。
        int excess = kv.encode().length - Protocol.MAX_HANDSHAKE_PAYLOAD;
        if (excess > 0) excess = trimHelloField(kv, "name", excess);
        if (excess > 0) excess = trimHelloField(kv, "model", excess);
        if (excess > 0) throw new IllegalArgumentException("握手负载过长");
        return kv;
    }

    private static int trimHelloField(KeyValues kv, String key, int excess) {
        byte[] bytes = kv.get(key, "").getBytes(Protocol.UTF8);
        if (bytes.length == 0) return excess;
        int end = Math.max(0, bytes.length - excess);
        while (end > 0 && (bytes[end] & 0xc0) == 0x80) end--;
        kv.put(key, new String(bytes, 0, end, Protocol.UTF8));
        return excess - (bytes.length - end);
    }

    private void withdrawConfirmation(Target to, RetryPolicy rp) {
        String waitId = rp.withdrawWaitId(false);
        if (waitId != null) sendConfirmationWithdrawal(to, waitId);
    }

    private void sendConfirmationWithdrawal(Target to, String waitId) {
        sendWithdrawal(to, waitId, new Socket(), null);
    }

    private void sendWithdrawal(Target to, String waitId, Socket socket, Runnable done) {
        Thread sender = new Thread(() -> {
            try {
                Connection.withdrawConfirmation(socket, to, env.helloBase().get("id", ""), waitId, done != null);
            } catch (IOException | RuntimeException e) {
                Log.i(TAG, "撤回连接结束：" + e);
            } finally {
                closeQuietly(socket);
                if (done != null) post(done);
            }
        }, "镜投-撤回请求");
        sender.setDaemon(true);
        sender.start();
    }

    /** 新电视按 waitId 区分两轮。旧电视只按手机 id 匹配，唤醒给旧连接至多一秒完成处理。 */
    private void withdrawOnSleep(Target to, RetryPolicy rp, String waitId) {
        Socket socket = new Socket();
        sleepWithdrawal = socket;
        Runnable finish = () -> {
            closeQuietly(socket);
            if (sleepWithdrawal != socket) return;
            sleepWithdrawal = null;
            if (retry == rp && !vdDisplayOff) resumeOldIfIdle(null);
        };
        ctl.schedule(finish, Connection.WITHDRAW_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        sendWithdrawal(to, waitId, socket, finish);
    }

    /** 握手时才知道连到的是记录里的另一台（路由器重启后地址对调，记录还没更新）：不能投，断开，下次按编号找。 */
    private boolean another(Target t, String name, String tvId) {
        if (t.tvId == null || tvId == null || t.tvId.equals(tvId) || !env.isAnother(t, name, tvId)) return false;
        Log.i(TAG, "这个地址上现在是另一台电视，断开，按编号另找");
        return true;
    }

    private boolean xSuperseded() {
        Switch s = sw;
        return s != null && s.supersedesCurrent;
    }

    /** 当前电视的一次连接尝试（同步握手，在控制线程上）。 */
    private void connect(int gen) {
        if (stopped || gen != linkGen || current != null || vdDisplayOff) return;
        RetryPolicy rp = retry;
        Target t = target;
        long now = env.nowMs();
        Socket sock = new Socket();
        synchronized (switchLock) {
            if (stopped || xSuperseded() || xRetargeting) return;
            rp.onAttemptStart(now);
            pendingSocket = sock;
        }
        ConnActions acts = new ConnActions();
        String hm = mode;
        String hf = fit;
        Connection c;
        try {
            if (stopped || xSuperseded() || xRetargeting) return;
            Log.i(TAG, "连接 " + t + (rp.firstConnection() ? "（首次连接" : "（断线重连") + "，已等 "
                    + rp.waitedMs(now) / 1000 + " 秒，第 " + (rp.attempts() + 1) + " 次）");
            Target at = env.locate(t);
            if (stopped || xSuperseded() || xRetargeting || gen != linkGen) return;
            if (at == null) {
                Log.i(TAG, "记着的地址归了另一台电视，按编号没找到它，不连");
                onConnectFailed(ConnectFailure.UNREACHABLE);
                return;
            }
            target = t = at;
            c = Connection.open(sock, t.host, t.port, hello(hm, hf, rp, t), hm, resolution, audio.available(), acts, this);
        } catch (Connection.RejectedException e) {
            if (another(t, null, e.tvId)) {
                if (RetryPolicy.isConfirmationRequest(e.reason)) sendConfirmationWithdrawal(t, rp.waitId());
                if (!stopped && !xSuperseded() && !xRetargeting && gen == linkGen) onConnectFailed(ConnectFailure.UNREACHABLE);
                return;
            }
            env.tvRejected(t, e);
            if (rp.sawRejection(e.reason)) sendConfirmationWithdrawal(t, rp.waitId());
            if (stopped || xSuperseded() || xRetargeting || gen != linkGen) return;
            ConnectFailure f = ConnectFailure.classify(e);
            if (f != null) {
                // need_confirm：电视正在投另一台手机，等电视上按确认键；busy：电视正为另一台手机显示提示。都约每 1 秒再请求一次
                Log.i(TAG, "电视端暂不接受（" + e.reason + "）");
                onConnectFailed(f);
            } else {
                Log.i(TAG, "电视端拒绝连接: " + e.reason);
                onCurrentEnded(EndReason.rejected(e, t, env.nowMs()));
            }
            return;
        } catch (Exception e) {
            if (stopped || gen != linkGen) return;
            if (xSuperseded() || xRetargeting) {
                Log.i(TAG, "当前电视的这次连接被切换取代，不记失败: " + e);
                return;
            }
            if (e instanceof Connection.TrustException failure) {
                onCurrentEnded(EndReason.trustFailure(failure, t, env.nowMs()));
                return;
            }
            // 异常原文只进日志，界面用分类后的中文提示
            ConnectFailure f = ConnectFailure.classify(e);
            Log.w(TAG, "连接失败（" + f + "）: " + e);
            onConnectFailed(f);
            return;
        } finally {
            synchronized (switchLock) {
                pendingSocket = null;
            }
        }
        acts.owner = c;
        if (stopped || gen != linkGen) {
            c.closeAsync(Protocol.BYE_USER, 500);
            return;
        }
        if (another(t, c.helloAck.get("name", null), ProtocolFields.tvId(c.helloAck))) {
            c.closeAsync(Protocol.BYE_USER, 300);
            if (!xSuperseded() && !xRetargeting) onConnectFailed(ConnectFailure.UNREACHABLE);
            return;
        }
        onConnected(c, hm, hf);
    }

    private void onConnectFailed(ConnectFailure f) {
        RetryPolicy rp = retry;
        long now = env.nowMs();
        lastFailure = f;
        long delay = rp.onFailure(now, f);
        if (delay < 0) {
            onCurrentEnded(EndReason.timeout(rp.firstConnection(), target, f, now));
            return;
        }
        Log.i(TAG, (rp.firstConnection() ? "等待电视就绪" : "重连") + "：已等 " + rp.waitedMs(now) / 1000 + " 秒，"
                + delay + "ms 后再试");
        scheduleConnect(delay);
        changed();
    }

    /**
     * 当前电视没了（终止性拒绝、预算用完、发来 BYE）。切换中 → 只剩候选（n3），候选也失败时按 reason 结束；
     * 否则直接结束会话。
     */
    private void onCurrentEnded(EndReason reason) {
        Switch s = sw;
        if (s != null && !stopped) {
            if (connectFuture != null) connectFuture.cancel(false);
            linkGen++;
            // 检视 m6：存原始原因。用户点停止 / 取消时直接用它（X 重连失败 → p_end_recon_failed，IMPL-SPEC §6.6）；
            // 只有候选自己也失败时才在 endSwitch 里按当时的候选合成「切换失败且旧电视已断」
            s.oldGoneReason = reason;
            s.oldGone = true;
            Log.i(TAG, "切换中旧电视结束（" + reason + "），只剩 " + s.to);
            changed();
            return;
        }
        shutdown(reason, null);
    }

    private void onConnected(Connection c, String helloMode, String helloFit) {
        Log.i(TAG, "已连接 " + target + "，HELLO_ACK " + TrustProof.redact(c.helloAck));
        current = c;
        retry.onConnected(env.nowMs());
        lastFailure = null;
        if (castingSinceWallMs == 0) castingSinceWallMs = env.wallMs();
        // A22 / D14：用电视回的名字（去前缀）回填
        String ackName = DeviceHistory.displayName(c.helloAck.get("name", null));
        targetTvId = ProtocolFields.tvId(c.helloAck);
        if (ackName != null && !ackName.equals(target.name)) {
            target = target.withName(ackName);
            // 有编号的下面按编号更新；按地址改会把记着同一个地址的另一台也改了
            if (!rememberOnConnect && targetTvId == null) env.rename(target);
        }
        if (rememberOnConnect) {
            rememberOnConnect = false;
            env.remember(target, targetTvId);
        } else if (targetTvId != null) {
            env.learnTvId(target, targetTvId);
        }
        // 上面两处要知道原来想投的是哪台：编号没见过的，换它那一条的
        target = target.withId(targetTvId);
        tips.netChanged(env.nowMs(), SlowNetJudge.WARMUP_MS);
        c.setStatsSource(this::fillStats);
        final Connection conn = c;
        VideoPipeline.Sink sink = new VideoPipeline.Sink() {
            @Override
            public void onVideoFormat(KeyValues kv) {
                conn.cc.expectKeyFrame();
                conn.sendVideoFormat(kv);
            }

            @Override
            public void onVideoData(byte[] data, int flags, long ptsUs) {
                conn.sendVideo(data, flags, ptsUs);
            }
        };
        // A20.4 硬约束 3：声音状态按此刻对齐（握手时取的 audioOn 可能已过时）
        c.cc.setAudioOn(audio.available());
        if (audio.available()) {
            c.sendAudioFormat(AudioPipeline.format());
            if (!audio.attach(audioSink(c))) {
                Log.w(TAG, "启动声音采集失败，只投画面（已释放 AudioRecord）", audio.startError());
                c.cc.setAudioOn(false);
                if (audioJoinedMidSession) {
                    // A28 c：中途装上、等到这次连上才启动的采集失败了 → 常驻「这次没能接上声音」（检视 M1）
                    audioJoinFailed = true;
                    notice(Notice.Kind.AUDIO_FAILED, Copy.P_AUDIO_JOIN_FAILED);
                }
            }
        }
        // 电视端能力：按当前模式取 maxFps.<mode> / maxSize.<mode>，见 Caps
        caps = c.helloAck;
        pipeline = ProtocolFields.pipeline(caps);
        compatPlayback = false;
        Caps cur = Caps.forMode(caps, mode, resolution);
        Log.i(TAG, "当前模式 " + mode + " 的能力 " + cur);
        VideoSource v = video;
        if (v == null) {
            VdSource vd = env.vd();
            if (vd != null) vd.configure(cur.boxLong, cur.boxShort);
            v = env.createVideo(c.cc.bitrate(), this);
            video = v;
            v.setAutoCrop(autoCrop);
            v.setFit(fit);
            v.setLimits(cur.fps, cur.boxLong, cur.boxShort);
            v.setKeyFrameInterval(keyFrameIntervalUs(mode));
            v.attach(sink);
            v.start();
        } else {
            v.setLimits(cur.fps, cur.boxLong, cur.boxShort);
            v.setKeyFrameInterval(keyFrameIntervalUs(mode));
            // 编码器码率对齐到这条连接的控制器（A20.4 硬约束 1）
            v.setBitrate(c.cc.bitrate());
            v.attach(sink);
        }
        // 模式以本端为准：HELLO 之后本端又切过模式，同步本端拥塞控制，并给电视补发 MODE / VIEW（A20.4 硬约束 2）
        if (!mode.equals(c.cc.mode())) c.cc.setMode(mode, Protocol.nowUs());
        if (!mode.equals(helloMode)) c.sendMode(mode);
        if (!fit.equals(helloFit)) c.sendView(fit);
        // 提交前（或回调先于 current 赋值）收到的 CAPS 不丢
        KeyValues lc = c.lastCaps();
        if (lc != null) applyCaps(c, lc);
        changed();
        if (vdOffBeforeCast) {
            vdOffBeforeCast = false;
            Log.i(TAG, "首次连上之前虚拟屏已关，按关屏处理");
            applyVdDisplayPower(true);
        }
        startTips();
    }

    // ---------------- 投屏中的提示（第 53 节） ----------------

    private void startTips() {
        if (tipFuture != null) return;
        try {
            tipFuture = ctl.scheduleWithFixedDelay(guard(this::tipTick), tipTickMs, tipTickMs, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
        }
    }

    /** 控制线程，每秒一次：只读现有数据。 */
    private void tipTick() {
        if (stopped) return;
        Connection c = current;
        VideoSource v = video;
        long now = env.nowMs();
        CastTips.In in = new CastTips.In();
        in.steady = c != null && v != null && sw == null && !vdDisplayOff;
        in.wholeScreen = env.vd() == null;
        in.above720 = above720();
        in.lowLatency = !Protocol.MODE_QUALITY.equals(mode);
        in.selfFront = env.appInFront();
        if (in.steady) {
            if (in.wholeScreen) in.blackForMs = v.blackForMs();
            if (in.blackForMs > 0) {
                // 只在黑着的时候才问系统
                in.screenUsable = env.screenUsable();
                in.sound = now - heardAtMs <= 2 * TIP_TICK_MS || env.mediaPlaying();
            }
            CongestionController.Snapshot s = c.cc.snapshot();
            in.net = new SlowNetJudge.Sample(s.mode, s.bitrate, c.cc.modeMaxBps(), c.sendBps(), c.cc.audioOn(),
                    s.netDelayMs, s.rttMs, s.congested, s.congestionEvents, c.lateSends());
        }
        if (tips.tick(now, in)) {
            Log.i(TAG, "投屏提示：" + tips.show().kind + (tips.show().popup ? "（弹通知）" : ""));
            changed();
        }
        syncTvTip();
    }

    /**
     * 控制线程：电视上该写就写、该收就收（第 60 节）。写着的时候每 1/4 个节拍再看一眼画面，亮了马上收，不等下一秒。
     */
    private void syncTvTip() {
        if (stopped) return;
        Connection c = current;
        VideoSource v = video;
        long now = env.nowMs();
        boolean want = c != null && v != null && tips.blackOnTv(now) && v.blackForMs() > 0;
        boolean before = tvTip.on();
        String code = tvTip.next(now, c, c != null && TvTip.supported(c.helloAck), want);
        if (code != null) {
            c.sendTvTip(code);
            if (tvTip.on() != before) Log.i(TAG, tvTip.on() ? "让电视写上黑屏说明" : "让电视收起黑屏说明");
        }
        if (!tvTip.on() || tvTipWatching) return;
        try {
            ctl.schedule(guard(() -> {
                tvTipWatching = false;
                syncTvTip();
            }), Math.max(1, tipTickMs / 4), TimeUnit.MILLISECONDS);
            tvTipWatching = true;
        } catch (RejectedExecutionException ignored) {
        }
    }

    /** 声音照常发给电视；画面黑着时顺便看一眼有没有声音。 */
    private AudioPipeline.Sink audioSink(Connection c) {
        return (pcm, ptsUs) -> {
            VideoSource v = video;
            if (v != null && v.blackForMs() > 0 && audible(pcm)) heardAtMs = env.nowMs();
            c.sendAudio(pcm, ptsUs);
        };
    }

    /** s16le 里有没有超过约 -54dBFS 的采样（听得到就提前返回）。 */
    static boolean audible(byte[] pcm) {
        for (int i = 0; i + 1 < pcm.length; i += 2) {
            int s = (short) ((pcm[i] & 0xff) | (pcm[i + 1] << 8));
            if (s > 64 || s < -64) return true;
        }
        return false;
    }

    /** 此刻要显示的提示。任意线程。 */
    CastTips.Show tip() {
        return tips.show();
    }

    private boolean above720() {
        return Caps.forMode(caps, mode, resolution).boxShort > 720;
    }

    /**
     * 正在问的就是这一条，而且现在的设置还用得上它。提示每秒才跟一次，这一秒里用户或遥控器可能刚自己换过。任意线程。
     */
    boolean slowTipFits(CastTips.Kind kind) {
        return tips.show().kind == kind && kind == CastTips.advice(!Protocol.MODE_QUALITY.equals(mode), above720());
    }

    /**
     * 用户答了「网络有点慢」（卡片或通知按钮，任意线程）。改用观影、改用 720p 都只管这次投屏，不写进保存的设置。
     */
    void answerSlowTip(CastTips.Kind kind, boolean use) {
        post(() -> {
            if (stopped) return;
            boolean fits = slowTipFits(kind);
            if (!tips.answerSlow(kind, use)) return;
            if (!use) {
                notice(CopyTips.SNACK_NO);
            } else if (!fits) {
                changed(); // 只把卡片收起
            } else if (kind == CastTips.Kind.SLOW_QUALITY) {
                applyMode(Protocol.MODE_QUALITY, true, false);
                notice(CopyTips.SNACK_DONE_QUALITY);
            } else {
                applyResolution(720);
                notice(CopyTips.SNACK_DONE_720);
            }
        });
    }

    void dismissBlackTip() {
        post(() -> {
            if (!stopped && tips.dismissBlack()) changed();
        });
    }

    /** 握手线程，读写线程启动之前。 */
    @Override
    public Connection.Acceptance onAccepted(Connection c) {
        return env.tvAccepted(c.host, c.port, c.helloAck);
    }

    static long keyFrameIntervalUs(String mode) {
        return Protocol.MODE_QUALITY.equals(mode) ? 2_000_000L : 1_000_000L;
    }

    private void detach(Connection c) {
        if (current != c) return;
        current = null;
        VideoSource v = video;
        if (v != null) v.attach(null);
        audio.detach();
    }

    private void applyMode(String newMode, boolean local) {
        applyMode(newMode, local, true);
    }

    /** @param save 记成以后的默认；从「网络有点慢」里换的只管这一次 */
    private void applyMode(String newMode, boolean local, boolean save) {
        if (!Protocol.MODE_LOW_LATENCY.equals(newMode) && !Protocol.MODE_QUALITY.equals(newMode)) {
            Log.w(TAG, "忽略未知模式: " + newMode);
            return;
        }
        Log.i(TAG, (local ? "本端" : "电视端请求") + "切换模式: " + mode + " → " + newMode);
        Caps before = Caps.forMode(caps, mode, resolution);
        mode = newMode;
        if (save) env.saveMode(newMode);
        VideoSource v = video;
        if (v != null) v.setKeyFrameInterval(keyFrameIntervalUs(newMode));
        Connection c = current;
        if (c != null) {
            // 码率换算到新模式的能力（编码器重建时用这个码率）
            c.cc.setMode(newMode, Protocol.nowUs());
            tips.netChanged(env.nowMs(), SlowNetJudge.MODE_WARMUP_MS);
            // 本端是模式的权威：无论谁发起，都回发 MODE 作为确认/通知；必须在重建编码器之前，
            // 电视端先按新模式准备好，再收到新的 VIDEO_FORMAT + CODEC_CONFIG + 关键帧
            c.sendMode(newMode);
            Caps after = Caps.forMode(caps, newMode, resolution);
            if (v != null && !after.sameAs(before)) {
                Log.i(TAG, "两种模式的能力不同（" + before + " → " + after + "），重建编码器");
                v.setLimits(after.fps, after.boxLong, after.boxShort);
            }
        }
        changed();
    }

    private void applyFit(String f, boolean local) {
        if (!DeviceHistory.isFit(f)) {
            Log.w(TAG, "忽略未知画面填充方式: " + f);
            return;
        }
        Log.i(TAG, (local ? "本端" : "电视端请求") + "画面填充: " + fit + " → " + f);
        fit = f;
        env.saveFit(f);
        VideoSource v = video;
        if (v != null) v.setFit(f);
        // 本端是权威：应用、保存后回发 VIEW 确认（本端修改时就是通知）
        Connection c = current;
        if (c != null) c.sendView(f);
        changed();
    }

    private void applyResolution(int res) {
        if (res == resolution) return;
        Caps before = Caps.forMode(caps, mode, resolution);
        resolution = res;
        Caps after = Caps.forMode(caps, mode, res);
        tips.netChanged(env.nowMs(), SlowNetJudge.WARMUP_MS);
        Log.i(TAG, "清晰度改为 " + res + "p：" + before + " → " + after);
        Connection c = current;
        if (c != null) {
            int[] bps = Caps.defaultBitrates(caps, res);
            c.cc.setCaps(caps.getLong("maxBitrate", 0), bps[0], bps[1], Protocol.nowUs());
        }
        VideoSource v = video;
        if (v != null) v.setLimits(after.fps, after.boxLong, after.boxShort);
        changed();
    }

    private void applyCaps(Connection c, KeyValues kv) {
        // CAPS 整体替换能力字段（只给了 maxFps/maxSize 时不能沿用旧的分模式字段）；没给 maxBitrate 时沿用旧值
        KeyValues next = KeyValues.decode(kv.encode());
        if (!next.has("maxBitrate") && caps.has("maxBitrate")) next.put("maxBitrate", caps.get("maxBitrate", ""));
        if (Caps.fellBackToCodec(caps, pipeline, kv, mode) && !compatPlayback) {
            Log.i(TAG, "电视改用了兼容播放（A13）");
            compatPlayback = true;
            changed();
        }
        String p = ProtocolFields.pipeline(kv);
        if (p != null) pipeline = p;
        Caps before = Caps.forMode(caps, mode, resolution);
        caps = next;
        Caps after = Caps.forMode(caps, mode, resolution);
        Log.i(TAG, "电视端能力变化 " + kv + "，当前模式 " + before + " → " + after);
        tips.netChanged(env.nowMs(), SlowNetJudge.WARMUP_MS);
        int[] bps = Caps.defaultBitrates(caps, resolution);
        c.cc.setCaps(caps.getLong("maxBitrate", 0), bps[0], bps[1], Protocol.nowUs());
        VideoSource v = video;
        if (v != null) v.setLimits(after.fps, after.boxLong, after.boxShort);
    }

    private void doEnableAudio() {
        // 先判 stopped：排在 shutdown 之后执行会新建一个没人释放的 AudioRecord（A28 c）
        if (stopped || !silentForNoPermission || audioRetryTried) return;
        audioRetryTried = true;
        AudioSlot.Capture cap = env.createAudio();
        if (cap == null || !audio.install(cap)) {
            if (cap != null) cap.stop();
            audioJoinFailed = true;
            notice(Notice.Kind.AUDIO_FAILED, Copy.P_AUDIO_JOIN_FAILED);
            return;
        }
        audioJoinedMidSession = true;
        Connection c = current;
        if (c != null) {
            // 给音频预留码率 → AUDIO_FORMAT → 接上采集（电视在第一块音频到达时才建 AudioTrack）
            c.cc.setAudioOn(true);
            c.sendAudioFormat(AudioPipeline.format());
            if (!audio.attach(audioSink(c))) {
                Log.w(TAG, "中途启动声音采集失败", audio.startError());
                c.cc.setAudioOn(false);
                // 检视 M1：先记失败再发提示，status() 才会给 JOIN_FAILED 常驻行而不是 UNAVAILABLE
                audioJoinFailed = true;
                notice(Notice.Kind.AUDIO_FAILED, Copy.P_AUDIO_JOIN_FAILED);
                return;
            }
        }
        silentForNoPermission = false;
        // 没有连接（重连中 / 切换提交前）时由 onConnected 按现有逻辑补发
        notice(Notice.Kind.AUDIO_JOINED, Copy.P_AUDIO_JOINED);
    }

    // ---------------- A20 切换 ----------------

    private void doSwitchTo(Target to) {
        if (stopped) return;
        // xRetargeting 只由调用线程在「首次连接中改投」时置上；这里统一清掉，没走改投分支时由 resumeOldIfIdle 接回旧电视的重连
        boolean wasRetargeting = xRetargeting;
        xRetargeting = false;
        Switch cur0 = sw;
        boolean reconnectGoneOld = to.sameAddress(target) && cur0 != null && cur0.oldGone;
        if (to.sameAddress(target) && !reconnectGoneOld) {
            Switch cur = sw;
            if (cur != null && !cur.oldGone) {
                Log.i(TAG, "切换途中选回了当前电视，取消切换");
                cancelCandidate(cur);
                endSwitch(cur, null, Notice.Kind.INFO, Copy.f(Copy.P_SNACK_SW_CANCEL, Copy.q(target)));
            } else {
                Log.i(TAG, "选中的就是当前电视，不切换");
            }
            if (wasRetargeting) resumeOldIfIdle(null);
            return;
        }
        if (current == null && retry.firstConnection() && !reconnectGoneOld) {
            // A20.1：X 还在首次连接（电视上还没有画面）→ 放弃 X，改连 Y
            Log.i(TAG, "首次连接中改投 " + to + "，放弃 " + target);
            linkGen++;
            if (connectFuture != null) connectFuture.cancel(false);
            target = to;
            targetTvId = null;
            retry = new RetryPolicy(env.nowMs());
            lastFailure = null;
            rememberOnConnect = true;
            scheduleConnect(0);
            changed();
            return;
        }
        if (wasRetargeting) resumeOldIfIdle(null);
        Switch old = sw;
        boolean oldGone = false;
        EndReason oldGoneReason = null;
        if (old != null) {
            if (old.to.sameAddress(to) && !old.cancelled) return;
            oldGone = old.oldGone;
            oldGoneReason = old.oldGoneReason;
            // 连续改投时，调用线程可能还没看到这代候选；这里补做取消，已取消的不重复撤回。
            cancelCandidate(old);
            abandon(old);
        }
        Switch s;
        RetryPolicy candidateRetry = new RetryPolicy(env.nowMs());
        synchronized (switchLock) {
            if (stopped) return;
            s = new Switch(++switchGen, to, candidateRetry);
            s.oldGone = oldGone;
            s.oldGoneReason = oldGoneReason;
            sw = s;
        }
        // m3：Y 已打断 X、提交前改投 Z。由换代方接回 X，不靠迟到的 Y 提交清标志。
        if (old != null && old.supersedesCurrent) resumeOldIfIdle(null);
        Log.i(TAG, "开始切换：" + target + " → " + to);
        try {
            swExec.execute(guard(() -> candidateAttempt(s)));
        } catch (RejectedExecutionException ignored) {
        }
        changed();
    }

    /** 关掉候选（握手中 → 关 socket；已握手 → BYE user 后关），并让排队的提交作废。控制线程。 */
    private void abandon(Switch s) {
        synchronized (switchLock) {
            if (sw != s) return;
            s.cancelled = true;
            sw = null;
            switchGen++;
        }
        closeQuietly(s.socket);
        Connection c = s.candidateConn;
        s.candidateConn = null;
        if (c != null) c.closeAsync(Protocol.BYE_USER, 300);
    }

    private boolean activeCandidate(Switch s) {
        return !stopped && !s.cancelled && sw == s && s.gen == switchGen;
    }

    /** 候选的一次连接尝试（「镜投-切换」线程）。 */
    private void candidateAttempt(Switch s) {
        long now = env.nowMs();
        Socket sock = new Socket();
        synchronized (switchLock) {
            if (!activeCandidate(s)) return;
            s.retry.onAttemptStart(now);
            s.socket = sock;
        }
        if (stopped || s.cancelled) {
            closeQuietly(sock);
            return;
        }
        ConnActions acts = new ConnActions();
        String hm = mode;
        String hf = fit;
        Connection c;
        try {
            Log.i(TAG, "切换：连接 " + s.to + "，已等 " + s.retry.waitedMs(env.nowMs()) / 1000 + " 秒，第 "
                    + (s.retry.attempts() + 1) + " 次");
            Target at = env.locate(s.to);
            if (stopped || s.cancelled) return;
            if (at == null) {
                Log.i(TAG, "切换：记着的地址归了另一台电视，按编号没找到它，不连");
                candidateFailed(s, ConnectFailure.UNREACHABLE);
                return;
            }
            s.to = at;
            c = Connection.open(sock, s.to.host, s.to.port, hello(hm, hf, s.retry, s.to), hm, resolution, audio.available(),
                    acts, this);
        } catch (Connection.RejectedException e) {
            if (another(s.to, null, e.tvId)) {
                if (RetryPolicy.isConfirmationRequest(e.reason)) sendConfirmationWithdrawal(s.to, s.retry.waitId());
                candidateFailed(s, ConnectFailure.UNREACHABLE);
                return;
            }
            env.tvRejected(s.to, e);
            if (s.retry.sawRejection(e.reason)) sendConfirmationWithdrawal(s.to, s.retry.waitId());
            if (stopped || s.cancelled) return;
            ConnectFailure f = ConnectFailure.classify(e);
            if (f != null) {
                candidateFailed(s, f);
            } else {
                Log.i(TAG, "切换：" + s.to + " 拒绝: " + e.reason);
                EndReason r = EndReason.rejected(e, s.to, env.nowMs());
                post(() -> endSwitch(s, r, Notice.Kind.FAIL, ConnectFailure.switchRejectedText(s.to, r, target)));
            }
            return;
        } catch (Exception e) {
            if (stopped || s.cancelled) return;
            if (e instanceof Connection.TrustException failure) {
                EndReason r = EndReason.trustFailure(failure, s.to, env.nowMs());
                post(() -> {
                    synchronized (switchLock) {
                        if (!activeCandidate(s)) return;
                        s.cancelled = true; // 同取消切换互斥，只有先结束这一代的一方发提示。
                    }
                    String text = CopyTrust.TR_REMOVED_T;
                    if (r.kind == EndReason.Kind.TRUST_SAVE_FAILED) {
                        text = current == null ? CopyTrust.TR_SAVE_N : Copy.f(CopyTrust.TR_SAVE_SW, Copy.q(target));
                    }
                    endSwitch(s, r, Notice.Kind.FAIL, text);
                });
                return;
            }
            ConnectFailure f = ConnectFailure.classify(e);
            Log.w(TAG, "切换：连接 " + s.to + " 失败（" + f + "）: " + e);
            candidateFailed(s, f);
            return;
        } finally {
            s.socket = null;
        }
        acts.owner = c;
        if (another(s.to, c.helloAck.get("name", null), ProtocolFields.tvId(c.helloAck))) {
            c.closeAsync(Protocol.BYE_USER, 300);
            candidateFailed(s, ConnectFailure.UNREACHABLE);
            return;
        }
        Consumer<Connection> hook = testBeforeCandidateAccepted;
        if (hook != null) hook.accept(c);
        // n2：不能排在阻塞的控制线程后。和取消、换代、X 发布握手互斥，只关本次捕获的 socket。
        Socket interrupted = null;
        boolean active;
        synchronized (switchLock) {
            active = activeCandidate(s);
            if (active) {
                s.supersedesCurrent = true;
                interrupted = pendingSocket;
            }
        }
        if (!active) {
            c.closeAsync(Protocol.BYE_USER, 300);
            return;
        }
        Runnable claimed = testAfterCandidateClaim;
        if (claimed != null) claimed.run();
        closeQuietly(interrupted);
        if (!post(() -> candidateAccepted(s, c, hm, hf))) c.closeAsync(Protocol.BYE_USER, 300);
    }

    /** 候选这次尝试失败（可重试的分类）：按候选预算排下一次，预算用完则切换终止。任意线程。 */
    private void candidateFailed(Switch s, ConnectFailure f) {
        if (!activeCandidate(s)) return;
        s.lastFailure = f;
        long delay = s.retry.onFailure(env.nowMs(), f);
        if (delay < 0) {
            post(() -> endSwitch(s, null, Notice.Kind.FAIL, ConnectFailure.switchGiveUpText(s.to, f, target)));
            return;
        }
        changed();
        try {
            swExec.schedule(guard(() -> candidateAttempt(s)), delay, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
        }
    }

    /** 控制线程：候选握手成功（A20.5 第 0 步检查 + 提交）。 */
    private void candidateAccepted(Switch s, Connection c, String hm, String hf) {
        // 0a：与调用线程取消互斥。决定提交就结束这一代，后续 detach / BYE / 接入全在锁外。
        boolean active;
        boolean commit;
        synchronized (switchLock) {
            active = activeCandidate(s);
            commit = active && !c.isClosed();
            if (commit) switchGen++;
        }
        if (!active) {
            Log.i(TAG, "切换：候选握手成功但切换已终止，关掉它");
            c.closeAsync(Protocol.BYE_USER, 300);
            return;
        }
        // 0b：C 的断开 / BYE 回调早于这里到达、已被丢弃 → 按候选失败处理一次（n1）
        if (!commit) {
            s.supersedesCurrent = false;
            resumeOldIfIdle(null);
            String bye = c.remoteByeReason();
            if (bye != null) {
                onCandidateBye(s, bye);
            } else {
                Log.i(TAG, "切换：候选连接在提交前断开: " + c.lostCause());
                candidateFailed(s, failureOf(c.lostCause()));
            }
            return;
        }
        s.candidateConn = c;
        commitSwitch(s, c, hm, hf);
    }

    private static ConnectFailure failureOf(Exception e) {
        ConnectFailure f = e == null ? null : ConnectFailure.classify(e);
        return f == null ? ConnectFailure.HANDSHAKE : f;
    }

    /**
     * 检视 m3：当前电视没连上、也没有排着的重连、不在握手中（控制线程上调用，握手是同步的）→ 重连链断了，接回来：
     * 预算内立即重连，预算用完按超时处理。不依赖任何标志位。ending 是正在终止的切换（它终止后旧电视也没了时，
     * 结束原因用「切换失败且旧电视已断」，检视 m14）。控制线程。
     */
    private void resumeOldIfIdle(Switch ending) {
        Switch s = sw;
        if (stopped || current != null || vdDisplayOff || xSuperseded() || xRetargeting || (s != null && s.oldGone)) return;
        if (sleepWithdrawal != null || connectFuture != null && !connectFuture.isDone()) return;
        RetryPolicy rp = retry;
        long now = env.nowMs();
        if (rp.waitedMs(now) < rp.budgetMs()) {
            Log.i(TAG, "当前电视没有在重连，立即重排一次");
            scheduleConnect(0);
            return;
        }
        ConnectFailure f = lastFailure == null ? ConnectFailure.UNREACHABLE : lastFailure;
        if (ending != null && !rp.firstConnection()) {
            shutdown(EndReason.switchFailedOldLost(target, ending.to, f, now), null);
        } else {
            onCurrentEnded(EndReason.timeout(rp.firstConnection(), target, f, now));
        }
    }

    /** A20.5 第 1–4 步。控制线程。 */
    private void commitSwitch(Switch s, Connection c, String hm, String hf) {
        Log.i(TAG, "切换提交：" + target + " → " + s.to);
        // 1. 取消旧电视的重连（正在进行的那次已被关了 socket）
        linkGen++;
        if (connectFuture != null) connectFuture.cancel(false);
        // 2. 摘下旧电视（编码、采集都不停），BYE switched 放后台写
        Connection x = current;
        if (x != null) {
            detach(x);
            x.closeAsync(Protocol.BYE_SWITCHED, 300);
        }
        // 3. 目标换成新电视。旧电视在重连中（x == null）时它可能正挂着本机的等确认请求（重连时被别的手机接管，
        //    P8）：撤回，否则旧电视上的确认提示要等它自己超时（联动 R3-2）。选回的就是旧电视（m7）时不撤。
        Target old = target;
        if (x == null && !old.sameAddress(s.to)) withdrawConfirmation(old, retry);
        target = s.to;
        sleepWithdrawal = null;
        retry = s.retry;
        s.candidateConn = null;
        synchronized (switchLock) {
            sw = null; // 提交决定时已让这一代失效
        }
        // 4. 接上新连接：补发格式 / SPS/PPS / 关键帧，补发 MODE / VIEW，声音按当前状态
        onConnected(c, hm, hf);
        // 切换成功写入历史（名字已用 HELLO_ACK 回填，A20.5 第 3 步）
        env.remember(target, targetTvId);
        notice(Copy.f(old.sameAddress(target) ? Copy.P_SNACK_BACK : Copy.P_SNACK_SWITCHED, Copy.q(target)));
    }

    /** 候选在提交前收到 BYE（Y 上按了返回 / 主页，或被别的手机顶掉）：切换终止。控制线程。 */
    private void onCandidateBye(Switch s, String reason) {
        Log.i(TAG, "切换：" + s.to + " 在接上前结束了连接（" + reason + "）");
        endSwitch(s, null, Notice.Kind.FAIL, Copy.f(Copy.P_SNACK_SW_BYE, Copy.q(s.to), Copy.q(target)));
    }

    /**
     * 切换终止（拒绝 / 预算用完 / 取消 / Y 的 BYE）：关候选，switchGen++。旧电视还在 → 轻提示；
     * 只剩候选 → 会话结束，原因用旧电视那边的（n3 / n4）。控制线程。
     */
    private void endSwitch(Switch s, EndReason candidateReason, Notice.Kind noticeKind, String noticeText) {
        if (sw != s) return;
        abandon(s);
        if (s.oldGone) {
            shutdown(onlyCandidateFailedReason(s.oldGoneReason, target, s.to, candidateReason), null);
            return;
        }
        resumeOldIfIdle(s);
        // 检视 m14：旧电视的预算恰好也用完了 → 会话已按「切换失败且旧电视已断」结束，不再提示「仍在投 X」
        if (ended) return;
        notice(noticeKind, noticeText);
    }

    /**
     * 只剩候选、候选也失败时的结束原因：旧电视重连失败 → 「和 X 的连接断了，<这次的候选> 也没有接上」
     * （按此刻的候选合成，改投过第三台时不会指向已放弃的那台，检视 m6）；旧电视那边结束的 → 用旧电视的原因。
     */
    static EndReason onlyCandidateFailedReason(EndReason oldGone, Target oldTv, Target candidate,
            EndReason candidateReason) {
        // 新电视的授权没存成时，保留能让用户解决本机问题的提示。
        if (oldGone == null || candidateReason != null && candidateReason.kind == EndReason.Kind.TRUST_SAVE_FAILED) {
            return candidateReason;
        }
        if (oldGone.kind == EndReason.Kind.RECONNECT_FAILED) {
            return EndReason.switchFailedOldLost(oldTv, candidate, oldGone.failure, oldGone.atMs);
        }
        return oldGone;
    }

    // ---------------- 结束 ----------------

    private void shutdown(EndReason reason, String byeReason) {
        synchronized (switchLock) {
            stopped = true;
        }
        if (ended) return;
        ended = true;
        Log.i(TAG, "结束投屏: " + reason);
        Switch s = sw;
        if (s != null) abandon(s);
        if (connectFuture != null) connectFuture.cancel(false);
        if (tipFuture != null) tipFuture.cancel(false);
        Connection c = current;
        if (c != null) {
            detach(c);
            c.close(byeReason, 800);
        }
        VideoSource v = video;
        // VD 先执行 StopPlan。暂停键送到仍在输出的虚拟屏，再放掉编码端 Surface。
        VdSource vd = env.vd();
        if (vd != null) vd.release(EndReason.CODE_VD_MOVED.equals(reason.code));
        if (v != null) v.stop();
        // 没启动过（从未连上、等待中停止）也要释放 AudioRecord
        audio.release();
        if (vd == null && !projectionReleased) {
            projectionReleased = true;
            try {
                env.releaseProjection();
            } catch (RuntimeException ignored) {
            }
        }
        endReason = reason;
        try {
            callback.onSessionEnded(this, reason);
        } catch (RuntimeException e) {
            Log.w(TAG, "结束回调出错", e);
        }
        changed();
        ctl.shutdown();
        swExec.shutdownNow();
    }

    private static void closeQuietly(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }

    // ---------------- Connection.Listener（读线程回调，转到控制线程） ----------------

    @Override
    public void onKeyFrameRequest(Connection c) {
        Log.i(TAG, "电视端请求关键帧");
        VideoSource v = video;
        if (v != null && c == current) v.requestKeyFrame();
    }

    @Override
    public void onModeRequest(Connection c, String newMode) {
        post(() -> {
            if (c == current) applyMode(newMode, false);
        });
    }

    @Override
    public void onViewRequest(Connection c, String f) {
        post(() -> {
            if (c == current) applyFit(f, false);
        });
    }

    @Override
    public void onCaps(Connection c, KeyValues kv) {
        // 候选的 CAPS 由 Connection.lastCaps 记下，提交时补用
        post(() -> {
            if (c == current) applyCaps(c, kv);
        });
    }

    @Override
    public void onRemoteBye(Connection c, String reason) {
        post(() -> {
            if (c == current) {
                detach(c);
                // 电视端主动结束（replaced/user/tv_exit……）都是终止，不重连；切换中 → 只剩候选（n3）
                Log.i(TAG, "电视端 BYE: " + reason);
                onCurrentEnded(EndReason.bye(reason, target, env.nowMs()));
                return;
            }
            Switch s = sw;
            if (s != null && c == s.candidateConn) {
                s.candidateConn = null;
                onCandidateBye(s, reason);
            }
        });
    }

    @Override
    public void onLost(Connection c, Exception e) {
        post(() -> {
            if (c == current) {
                detach(c);
                c.close(null, 0);
                if (stopped) return;
                Log.i(TAG, "连接断开: " + e);
                lastFailure = null;
                long delay = retry.onLost(env.nowMs());
                scheduleConnect(delay);
                changed();
                return;
            }
            Switch s = sw;
            if (s != null && c == s.candidateConn) {
                // 每个候选的失败只处理一次：先置空，排队的提交在第 0 步 a 放弃（n1）
                s.candidateConn = null;
                candidateFailed(s, failureOf(e));
            }
        });
    }

    @Override
    public void onVideoError(String msg) {
        stop(EndReason.encoderError(target, env.nowMs(), msg), Protocol.BYE_ENCODER_ERROR);
    }

    // ---------------- 统计 ----------------

    private void fillStats(KeyValues kv) {
        VideoSource v = video;
        if (v != null) {
            kv.put("fps", String.format(Locale.ROOT, "%.1f", v.fps()));
            kv.put("size", v.sizeText());
        }
        kv.put("audio", audio.available() ? 1 : 0);
    }

    /** 当前模式下的目标帧率（银幕卡标签「60 帧」，兼容播放时 30）。 */
    int targetFps() {
        try {
            return Caps.forMode(caps, mode, resolution).fps;
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /**
     * 电视现在是不是兼容播放：中途改用的，和一开始就是的（没有海思视频层的电视）都算。
     * 只给「连接详情」用；提示和通知仍只说「中途改用」（{@link #compatPlayback}，BEHAVIOR-SPEC A13）。
     */
    boolean tvPlaysCompat() {
        return compatPlayback || Protocol.PIPELINE_CODEC.equals(pipeline);
    }

    /** 连接详情（IMPL-SPEC §6.7 p_kv_*）的一次快照；没有连接时返回 null。 */
    Stats stats() {
        Connection c = current;
        VideoSource v = video;
        if (c == null || v == null) return null;
        CongestionController.Snapshot s = c.cc.snapshot();
        return new Stats(v.sizeText(), Math.round(v.fps()), s.bitrate, c.sendBps(), c.bestRttMs(), s.netDelayMs,
                s.congested, s.droppedVideo, tips.netSlow());
    }

    /** 连接详情快照（不可变）。 */
    static final class Stats {
        final String size;
        final int fps;
        final long targetBps;
        final double sendBps;
        final long rttMs;
        final long queueMs;
        final boolean congested;
        final long dropped;
        /** 网络慢（第 53 节的判断）：网络评价直接写「网络较差」，不和提示卡打架。 */
        final boolean slow;

        Stats(String size, int fps, long targetBps, double sendBps, long rttMs, long queueMs, boolean congested,
              long dropped) {
            this(size, fps, targetBps, sendBps, rttMs, queueMs, congested, dropped, false);
        }

        Stats(String size, int fps, long targetBps, double sendBps, long rttMs, long queueMs, boolean congested,
              long dropped, boolean slow) {
            this.size = size;
            this.fps = fps;
            this.targetBps = targetBps;
            this.sendBps = sendBps;
            this.rttMs = rttMs;
            this.queueMs = queueMs;
            this.congested = congested;
            this.dropped = dropped;
            this.slow = slow;
        }
    }

    /** 单测用：控制线程 shutdown 后是否执行已排队的任务（检视 m1）。 */
    boolean keepsQueuedTasksAfterShutdown() {
        return ctl.getExecuteExistingDelayedTasksAfterShutdownPolicy();
    }

    /** 单测用：当前连接。 */
    Connection currentConnection() {
        return current;
    }
}
