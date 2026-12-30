package com.jinyule.mirror.receiver;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;

import com.jinyule.mirror.proto.Protocol;


/**
 * 播放页：全屏 SurfaceView（等比居中）+ 叠加层；处理遥控器按键。
 * 行为和状态都在 {@link PlayerModel}（按键判定在 {@link PlayerKeys}），这里只把事件喂给它，
 * 再由 {@link #render} 把它的快照交给 {@link PlayerOverlays} 画（方案 2 影院暗场，IMPL-SPEC §3.2 / §4.3 / §4.4）。
 */
public class PlayerActivity extends Activity implements MirrorHub.Listener, SurfaceHolder.Callback {
    private static final String TAG = "MirrorPlayer";
    /** 界面刷新节拍（倒计时、已等时长按秒走字，不需要更快；电视 UI 层只有 30Hz）。 */
    private static final long TICK_MS = 250;

    private final Handler handler = new Handler();
    private final PlayerModel model = new PlayerModel();
    private FrameLayout root;
    private SurfaceView surfaceView;
    /** 过渡页、结束卡和全部浮层（画在 Activity 窗口 = OSD 图形层上，视频层在它下面）。 */
    private PlayerOverlays overlays;
    private int videoW;
    private int videoH;
    private boolean leaving;
    /** onStart 之后、onStop 之前（播放页可见）。 */
    private boolean started;
    /** 这一页是第几个出来的（{@link MirrorHub#onPlayerStarted}），两页并存时分得清谁新谁旧。 */
    private long order;
    /** 模型当前展示的会话（播放页重建、换手机接管时据此判断是不是新会话）。 */
    private Session shown;
    /** 最近一次画出来的换手机提示轮次（-1 = 没画）：按键只对画出来的那一轮生效（检视 M2）。 */
    private int drawnPromptCycle = -1;
    /** 黑屏说明（第 60 节）此刻写着没有，只用来在变化时记日志。 */
    private boolean blackTipDrawn;

    /** 屏保盖住播放页后定时检查：屏保走了而播放页没回来，结束投屏（Fable 复检 N6）。 */
    private final Runnable leaveWatcher = new Runnable() {
        @Override
        public void run() {
            // 盯着的这段时间里开了新的播放页：投屏在它上面放着，由它管
            if (!started && MirrorHub.newerPlayerVisible(order)) {
                closeReplaced();
                return;
            }
            String saver = ScreenSaverCheck.foregroundScreenSaver(PlayerActivity.this);
            LeavePolicy.Action a = LeavePolicy.onWatchTick(started, MirrorHub.hasSessionForExit(shown), saver);
            if (a == LeavePolicy.Action.WATCH) {
                handler.postDelayed(this, LeavePolicy.WATCH_INTERVAL_MS);
            } else if (a == LeavePolicy.Action.EXIT) {
                Log.i(TAG, "屏保已退出、播放页没回到前台：结束投屏");
                exitPlayer();
            }
        }
    };

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            tick();
            handler.postDelayed(this, TICK_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN);

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        surfaceView = new SurfaceView(this);
        configureVideoSurface(surfaceView);
        surfaceView.getHolder().addCallback(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER));

        // 1920 × 1080 舞台：浮层按 px 排，非 1080p 屏整体缩放（IMPL-SPEC §1.2）；SurfaceView 不放进舞台
        overlays = new PlayerOverlays(this);
        TvViews.Stage stage = new TvViews.Stage(this);
        stage.addView(overlays.content, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        root.addView(stage, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        root.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                if (r - l != or - ol || b - t != ob - ot) applyAspect();
            }
        });
        setContentView(root);
    }

    private static long nowMs() {
        return Protocol.nowUs() / 1000L;
    }

    /**
     * 监听在 onStart/onStop 注册（Fable 复检 N7）：半透明窗口（音量条、系统对话框）盖上来只会 onPause，
     * 播放页仍然可见，这期间也要收到连接结束、换手机提示、换 SurfaceView 等通知。
     */
    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        order = MirrorHub.onPlayerStarted(this);
        handler.removeCallbacks(leaveWatcher);
        leaving = false;
        MirrorHub.addListener(this);
        Session s = MirrorHub.current();
        if (s == null || s.isClosed()) {
            goWaiting();
            return;
        }
        if (shown != s) startModel(s);
        onVideoSize(s.stats.videoWidth, s.stats.videoHeight);
        // R2：不可见时发生了退回，换 SurfaceView 的通知没收到，回来补做
        if (MirrorHub.takeRecreatePending()) recreateSurfaceView();
        if (s.fellBack()) model.onFallback(nowMs());
        // 检视 M3：不可见期间接上的声音，回来时还在 2 秒内才补提示
        takeAudioJoined(s);
        handler.removeCallbacks(ticker);
        handler.post(ticker);
    }

    /**
     * 离开播放页就结束投屏（DESIGN 第 7 节，用户决定）：主页键、切信号源、打开别的应用等让播放页 onStop 时，
     * 按返回键的方式断开（BYE reason=tv_exit）。Activity 重建、自己回等待页时不断开；
     * 酷开屏保盖上来时先不断开，每 5 秒检查一次，屏保退出而播放页没回来再断开（{@link LeavePolicy}）。
     * 结束卡显示期间离开（复检 n5）：取消结束卡，直接 finish()，不拉起等待页。
     * 这时有比它晚出来的播放页可见，说明这一页是被换下来的，不是用户离开（{@link #closeReplaced}）。
     * 只剩更早的旧页可见不算：旧页的 onStop 晚到 2 秒多，这期间按主页键，停下的是正在放的新页，要当场断开。
     */
    @Override
    protected void onStop() {
        super.onStop();
        started = false;
        MirrorHub.onPlayerStopped(this);
        MirrorHub.removeListener(this);
        handler.removeCallbacks(ticker);
        if (MirrorHub.newerPlayerVisible(order) && !isChangingConfigurations()) {
            closeReplaced();
            return;
        }
        boolean hasSession = MirrorHub.hasSessionForExit(shown);
        boolean endCard = model.endCard();
        String saver = leaving || !hasSession || endCard ? null : ScreenSaverCheck.foregroundScreenSaver(this);
        LeavePolicy.Action a = LeavePolicy.onStop(leaving, isChangingConfigurations(), endCard, hasSession, saver);
        if (a == LeavePolicy.Action.CLOSE_END_CARD) {
            // n5：直接关闭、不回等待页；m3：等待中的手机照样按 A15 记为拒绝，否则它约 1 秒后被接受，播放页盖回桌面
            Log.i(TAG, "结束卡显示期间离开播放页：直接关闭，不回等待页");
            MirrorHub.onTvExit();
            model.cancelEndCard();
            leaving = true;
            finish();
            return;
        }
        if (a == LeavePolicy.Action.WATCH) {
            Log.i(TAG, "播放页被屏保（" + saver + "）盖住，暂不断开投屏，每 "
                    + LeavePolicy.WATCH_INTERVAL_MS / 1000 + " 秒检查一次");
            handler.removeCallbacks(leaveWatcher);
            handler.postDelayed(leaveWatcher, LeavePolicy.WATCH_INTERVAL_MS);
        } else if (a == LeavePolicy.Action.EXIT) {
            Log.i(TAG, "离开播放页：结束投屏");
            exitPlayer();
        }
    }

    /**
     * 这一页已经被新的播放页换下来了（停下时、屏保检查时、投屏结束时发现）：只收自己的定时任务和结束卡、
     * 关掉自己，不断投屏，也不把等着的手机记成拒绝。
     * 投屏中又打开一次镜投时，等待页（singleTask）清掉旧播放页、马上开了新的，旧页的 onStop 在真机上晚 2 秒多才到，
     * 以前被当成用户离开，把新页正在放的投屏断了（第 49 轮）。
     */
    private void closeReplaced() {
        Log.i(TAG, "已经有新的播放页：只关掉旧的这一页");
        handler.removeCallbacksAndMessages(null);
        model.cancelEndCard();
        leaving = true;
        finish();
    }

    /**
     * 销毁时清掉本实例挂在主线程上的所有定时任务（屏保检查、界面节拍）。
     * 否则屏保盖住期间系统单独销毁了这个已停止的实例、又重建出新播放页时，旧实例的屏保检查还会跑，
     * 它自己的 started 是 false，会把新播放页正在显示的会话按 tv_exit 断开（Fable 第三次复检 R1）。
     */
    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    /**
     * 以 BYE reason=tv_exit 断开当前投屏并关掉播放页。A15：先把等待中的手机记为拒绝（含关掉正在接管的连接），
     * 再断开——断开会在主线程上等最多 300ms 发 BYE，期间电视已算空闲，顺序反了等待中的手机会被直接接受。
     */
    private void exitPlayer() {
        MirrorHub.onTvExit();
        MirrorHub.disconnectCurrent(Protocol.BYE_TV_EXIT);
        leaving = true;
        finish();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
    }

    // ---------------- Surface ----------------

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        Log.i(TAG, "Surface 创建");
        MirrorHub.setSurface(holder.getSurface());
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        Log.i(TAG, "Surface 尺寸 " + width + "x" + height);
    }

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        Log.i(TAG, "Surface 销毁");
        MirrorHub.clearSurface(holder.getSurface());
    }

    /** 按视频宽高比把 SurfaceView 等比缩放并居中（竖屏视频两侧黑边）。 */
    private void applyAspect() {
        int cw = root.getWidth();
        int ch = root.getHeight();
        if (cw <= 0 || ch <= 0 || videoW <= 0 || videoH <= 0) return;
        int w;
        int h;
        if ((long) cw * videoH > (long) ch * videoW) {
            h = ch;
            w = (int) ((long) ch * videoW / videoH);
        } else {
            w = cw;
            h = (int) ((long) cw * videoH / videoW);
        }
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) surfaceView.getLayoutParams();
        if (lp.width == w && lp.height == h) return;
        lp.width = w;
        lp.height = h;
        lp.gravity = Gravity.CENTER;
        surfaceView.setLayoutParams(lp);
        Log.i(TAG, "视频 " + videoW + "x" + videoH + " → 显示区域 " + w + "x" + h);
    }

    // ---------------- 按键（BEHAVIOR-SPEC §1.2） ----------------

    /**
     * 遥控器按键。返回键在这里处理（断开投屏 / 关统计 / 拒绝换手机），所以不走预测性返回：
     * 电视（API 21）没有返回手势，lint 的 GestureBackNavigation 不适用。
     */
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        PlayerKeys.Key k = PlayerKeys.classify(keyCode);
        if (k == PlayerKeys.Key.OTHER) return super.onKeyDown(keyCode, event);
        // 长按不连发，只认第一次按下（和现状一致）
        if (event.getRepeatCount() != 0) return true;
        // m4：顺延中的首帧按键提示条（T11）不再补播，按键本身照常处理
        model.onRemoteKey(k);
        long now = nowMs();
        Session s = MirrorHub.current();
        TakeoverPolicy.Prompt live = MirrorHub.takeoverPrompt();
        if (PlayerKeys.staleTakeoverKey(k, live.visible, live.cycle, drawnPromptCycle, overlays.promptOnScreen())) {
            // 检视 M2：画面上的提示已经过时（刚到期在淡出，或新一轮还没画出来）：这一下只收掉旧画面，不执行
            Log.i(TAG, "换手机提示已过时（画的是第 " + drawnPromptCycle + " 轮，现在"
                    + (live.visible ? "是第 " + live.cycle + " 轮" : "没有提示") + "），这次按键不执行");
            overlays.hidePromptNow();
            render();
            return true;
        }
        PlayerKeys.Action a = PlayerKeys.decide(k, model.keyState(live.visible));
        switch (a) {
            case PASS:
                return super.onKeyDown(keyCode, event);
            case IGNORE:
                break;
            case DISMISS_END_CARD:
                goWaiting();
                break;
            case APPROVE_TAKEOVER: {
                String who = MirrorHub.takeoverPrompt().name;
                if (MirrorHub.approveTakeover()) model.onTakeoverAllowed(who, now);
                break;
            }
            case DENY_TAKEOVER: {
                String who = MirrorHub.takeoverPrompt().name;
                if (MirrorHub.denyTakeover()) model.onTakeoverDenied(who, now);
                break;
            }
            case TAKEOVER_BLOCKED:
                model.promptBlocked(now);
                break;
            case CANCEL_SESSION:
            case DISCONNECT:
                disconnectByUser(s, a == PlayerKeys.Action.CANCEL_SESSION);
                break;
            case CYCLE_STATS:
                model.cycleStats();
                break;
            case CLOSE_STATS:
                model.closeStats();
                break;
            case TOGGLE_MODE:
                if (s != null) s.requestMode(model.requestMode(s.mode(), now));
                break;
            case MODE_BLOCKED:
                model.modeBlocked(now);
                break;
            case FIT_PREV:
            case FIT_NEXT:
                if (s != null) s.requestView(model.requestFit(a == PlayerKeys.Action.FIT_NEXT, s.fit(), now));
                break;
            case FIT_BLOCKED:
                model.fitBlocked(now);
                break;
            case SHOW_KEY_HINT:
                model.showKeyHint(now);
                break;
            default:
                break;
        }
        render();
        return true;
    }

    /** 返回键断开 / 首帧前取消：BYE user，先进结束卡（A14「你在电视上结束了投屏」）。 */
    private void disconnectByUser(Session s, boolean cancel) {
        Log.i(TAG, cancel ? "首帧前按返回：取消这次投屏" : "返回键：断开连接");
        if (s == null) {
            goWaiting();
            return;
        }
        model.onSessionEnded(EndReason.tvClose(Protocol.BYE_USER), displayName(s), nowMs());
        MirrorHub.disconnectCurrent(Protocol.BYE_USER);
    }

    /** m6：手机没带名字时为空串（过渡页写「手机」，结束卡省掉名字）。 */
    private static String displayName(Session s) {
        return TakeoverPolicy.sanitizeName(s.senderName, "");
    }

    // ---------------- 状态 → 界面 ----------------

    /** 第 60 节：手机说没说电视上是黑的。先读最近一次、再读起点（会话里反着写），读到一半变了也只会当成收起。 */
    static void feedBlackTip(PlayerModel model, Session s, long now) {
        long saidUs = s == null || s.isClosed() ? 0 : s.blackTipUs();
        if (saidUs == 0) model.blackTip(-1, -1, now);
        else model.blackTip(s.blackTipSinceUs() / 1000L, saidUs / 1000L, now);
    }

    private void tick() {
        long nowUs = Protocol.nowUs();
        long now = nowUs / 1000L;
        Session s = MirrorHub.current();
        long since = s == null || s.isClosed() ? -1 : (nowUs - s.lastRecvUs()) / 1000L;
        feedBlackTip(model, s == shown ? s : null, now);
        boolean gaveUpBefore = model.gaveUpFirstFrame();
        if (model.tick(now, since, MirrorHub.takeoverPrompt(), nowUs)) {
            goWaiting();
            return;
        }
        if (!gaveUpBefore && model.gaveUpFirstFrame() && s != null) {
            HiVoVideoPipeline hv = s.hiVo;
            Log.w(TAG, "#" + s.id + " " + PlayerModel.FIRST_FRAME_GIVE_UP_MS / 1000 + " 秒没有首帧回调，收起过渡页 / 恢复画面小字：收到视频帧 "
                    + s.stats.videoFrames.get() + "，显示 " + s.stats.rendered.get() + "，管线 "
                    + (hv != null ? "视频层 " + hv.describe() : s.fellBack() ? "MediaCodec（已退回）" : "MediaCodec"));
        }
        render();
    }

    private void render() {
        long nowUs = Protocol.nowUs();
        long now = nowUs / 1000L;
        TakeoverPolicy.Prompt p = MirrorHub.takeoverPrompt();
        PlayerModel.Snapshot v = model.snapshot(now, p, nowUs);
        Session s = MirrorHub.current();
        overlays.bind(v, s != null && !s.isClosed() ? s : null, now, videoW, videoH);
        drawnPromptCycle = v.prompt ? p.cycle : -1;
        if (v.blackTip != blackTipDrawn) {
            blackTipDrawn = v.blackTip;
            Log.i(TAG, v.blackTip ? "写上黑屏说明" : "收起黑屏说明");
        }
    }

    // ---------------- 连接事件 ----------------

    /**
     * 回等待页。A14（M4）：执行前再查一次，已经有新会话就留在播放页（新会话已撤掉结束卡）。
     */
    private void goWaiting() {
        Session s = MirrorHub.current();
        LeavePolicy.GoWaiting g = LeavePolicy.goWaiting(leaving, s != null && !s.isClosed());
        if (g == LeavePolicy.GoWaiting.SKIP) return;
        if (g == LeavePolicy.GoWaiting.STAY) {
            if (shown != s) startModel(s);
            render();
            return;
        }
        leaving = true;
        if (LeavePolicy.waitingHow(QrPairHub.pageUp()) == LeavePolicy.WaitingHow.FINISH_ONLY) {
            // 第 32 轮：二维码页开着，只关播放页，码留着；二维码页这时换成不在投屏版。
            // 第 34 轮：播放页是任务的根（电视停在桌面时投屏）也只关自己，告诉 hub 下面没有等待页，二维码页关掉时先拉起等待页
            boolean root = isTaskRoot();
            Log.i(TAG, "二维码页还开着：只关播放页，码留着" + (root ? "（播放页是任务的根，二维码页关掉时再拉起等待页）" : ""));
            QrPairHub qr = QrPairHub.get();
            if (qr != null) qr.onPlayerGone(root);
            finish();
            return;
        }
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
        startActivity(i);
        finish();
    }

    private void startModel(Session s) {
        // 检视 M2 / M4：换了会话（接管、结束卡期间来了新会话）时旧会话的交互浮层立即收掉，详情按新会话立即重画
        if (shown != null && shown != s) overlays.onSessionChanged();
        shown = s;
        model.onSessionStarted(displayName(s), s.reconnect, s.firstFrameShown(), nowMs());
        model.setFirstTrusted(s.firstTrusted);
    }

    @Override
    public void onSessionStarted(Session s) {
        // 结束卡期间来了新会话：立即撤卡，留在播放页按新会话首帧流程走（A14 M4）
        startModel(s);
        onVideoSize(s.stats.videoWidth, s.stats.videoHeight);
        render();
    }

    @Override
    public void onSessionEnded(Session s, EndReason reason) {
        if (leaving) return;
        if (!MirrorHub.lastPlayer(order)) {
            // 旧页还没来得及停下：结束卡和回等待页归新页管。用户刚离开新页时，旧页再去开等待页会盖住桌面
            closeReplaced();
            return;
        }
        Log.i(TAG, "连接结束：" + reason);
        if (model.onSessionEnded(reason, displayName(s), nowMs())) {
            render();
        } else {
            goWaiting();
        }
    }

    @Override
    public void onFirstFrame(Session s) {
        model.onFirstFrame(nowMs());
        render();
    }

    @Override
    public void onModeConfirmed(String mode) {
        model.onModeConfirmed(mode, nowMs());
        render();
    }

    @Override
    public void onVideoSize(int width, int height) {
        if (width <= 0 || height <= 0) return;
        videoW = width;
        videoH = height;
        applyAspect();
    }

    /**
     * 视频层起了新播放器（断线重连、顶替、播放器重建）：大小没变也再排一次版。这几台电视的系统只在 SurfaceView 排版时
     * 把位置告诉绑在上面的播放器，大小一样时本来不会再排（BEHAVIOR-SPEC 第 66 节）。播放器这时还在准备，画面不会跳。
     * 两页并存时旧页不排：新播放器不在它上面，绑过的那个早就释放了。
     */
    @Override
    public void onNewPlayer() {
        if (MirrorHub.lastPlayer(order)) surfaceView.requestLayout();
    }

    /**
     * 视频管线换了（视频层退回 MediaCodec）：换一个新的 SurfaceView，不复用可能还被 MediaPlayer 占着的旧 Surface。
     * 待办只能取一次：两页并存时留给最后出来的那一页，旧页不取。
     */
    @Override
    public void onRecreateSurface() {
        if (MirrorHub.lastPlayer(order) && MirrorHub.takeRecreatePending()) recreateSurfaceView();
    }

    private void recreateSurfaceView() {
        Log.i(TAG, "重建 SurfaceView");
        SurfaceView old = surfaceView;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) old.getLayoutParams();
        old.getHolder().removeCallback(this);
        MirrorHub.clearSurface(old.getHolder().getSurface());
        root.removeView(old);
        surfaceView = new SurfaceView(this);
        configureVideoSurface(surfaceView);
        surfaceView.getHolder().addCallback(this);
        root.addView(surfaceView, 0, new FrameLayout.LayoutParams(lp));
    }

    static boolean usesLegacyVideoSurfaceFormat(int sdk) {
        return sdk < Build.VERSION_CODES.LOLLIPOP;
    }

    private static void configureVideoSurface(SurfaceView view) {
        // 海思播放器把视频送到独立的 VO 层。API 19 上若沿用 SurfaceView 默认
        // RGB_565（format=4），SurfaceFlinger 会把这层标成不透明黑层，盖住 VO。
        // 5.0+ 保留原来的默认格式，避免改变已验证的客厅行为。
        if (usesLegacyVideoSurfaceFormat(Build.VERSION.SDK_INT)) {
            view.getHolder().setFormat(PixelFormat.RGBA_8888);
        }
    }

    /** 提示画在 Activity 窗口（OSD 图形层）上；视频层在 OSD 之下（win Z=0），不会被盖住。 */
    @Override
    public void onViewConfirmed(String fit) {
        model.onFitConfirmed(fit, nowMs());
        render();
    }

    @Override
    public void onTakeoverPrompt(String name) {
        render();
    }

    @Override
    public void onChanged() {
        Session s = MirrorHub.current();
        // A13：退回兼容播放，同一会话提示一次
        if (s != null && s == shown && s.fellBack()) model.onFallback(nowMs());
        // A28 c：会话中途接上了手机的声音，提示 2 秒
        if (s != null && s == shown) takeAudioJoined(s);
        render();
    }

    /** 检视 M3：取走会话里「中途接上声音」的事件（电视真的开始出声的时刻），交给模型判断还要不要提示。 */
    private void takeAudioJoined(Session s) {
        long atUs = s.takeAudioJoinedUs();
        if (atUs > 0) model.onAudioJoined(atUs / 1000L, nowMs());
    }
}
