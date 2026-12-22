package com.local.mirror.receiver;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;

import com.local.mirror.proto.Protocol;

import java.security.SecureRandom;

/**
 * 第一次来访的确认页（BEHAVIOR-SPEC 第 51 节）：「让「手机名」投到这台电视吗？」。确认 = 允许并记住，返回 = 不允许（1 分钟内不再问）。
 * 判定都在 {@link TakeoverPolicy}，这里只画提示、收按键。
 * <ul>
 *   <li>由服务拉起（{@link #showIfNeeded}），等待页亮着、变暗、电视停在桌面或别的 App 里都能弹。清单里给了自己的任务栈：
 *       处理完就露出原来的画面，不会把等待页带到前面；</li>
 *   <li>右边带一个发现码：遥控器不在手边时，拿那台手机扫一下，它下一次请求（约 1 秒）带着令牌就直接接上；</li>
 *   <li>防误按：画出来（或换成另一台手机）后 {@link #ARM_MS} 内的确认 / 返回不算；按键只对画面上那一台生效；</li>
 *   <li>按主页键等离开这一页 = 不允许。被播放页盖住（已经有手机投上了）不算。</li>
 * </ul>
 */
public class FirstVisitActivity extends Activity implements MirrorHub.Listener {
    private static final String TAG = "FirstVisit";
    private static final long TICK_MS = 250;
    /** 手刚好在按遥控器时弹出来，那一下不能当成同意。 */
    static final long ARM_MS = 700;
    /** 提示没了以后再留一会儿：多半是扫了码、播放页正要出来，免得露一下下面的页面。 */
    static final long GONE_GRACE_MS = 700;
    /** 同意以后最多等手机多久连上来（老手机每秒请求一次）。 */
    static final long ALLOWED_WAIT_MS = 10000;
    /** 投上以后播放页一直没盖过来的兜底。 */
    private static final long COVER_WAIT_MS = 3000;
    /** 拉起一次没出来，隔多久再试；一个提示最多拉几次。 */
    private static final long RELAUNCH_MS = 4000;
    private static final int MAX_LAUNCHES = 3;

    private static boolean pageStarted;
    private static int launchedCycle = -1;
    private static int launches;
    private static long launchedAt;

    private final Handler handler = new Handler();
    private FirstVisitView view;
    /** 画面上画着第几个提示；按键只对它生效。 */
    private int drawnCycle = -1;
    private long drawnAt;
    private long goneSince = -1;
    /** 按过确认了，正在等它连上来。 */
    private long allowedAt = -1;
    private boolean sessionStarted;

    private final DiscoveryQrRefresh qr = new DiscoveryQrRefresh(new SecureRandom(), new DiscoveryQrRefresh.Issued() {
        @Override
        public void onIssued(String token) {
            DiscoveryScans.get().issued(token, SystemClock.elapsedRealtime(), System.currentTimeMillis());
        }
    });

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            render();
            if (!isFinishing()) handler.postDelayed(this, TICK_MS);
        }
    };

    private final Runnable finisher = new Runnable() {
        @Override
        public void run() {
            finish();
        }
    };

    /**
     * 每收到一次第一次来访的请求（约 1 秒一次）调一回，主线程。页面已经在、播放页还在（结束卡没走完）时不拉；
     * 没出来的隔 {@link #RELAUNCH_MS} 再试。
     */
    static void showIfNeeded(Context ctx) {
        TakeoverPolicy.Prompt p = MirrorHub.firstVisitPrompt();
        if (!p.visible || pageStarted || MirrorHub.playerVisible) return;
        long now = SystemClock.elapsedRealtime();
        if (p.cycle != launchedCycle) {
            launchedCycle = p.cycle;
            launches = 0;
        } else if (launches >= MAX_LAUNCHES || now - launchedAt < RELAUNCH_MS) {
            return;
        }
        launches++;
        launchedAt = now;
        try {
            ctx.startActivity(new Intent(ctx, FirstVisitActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            Log.w(TAG, "拉不起确认页：" + e);
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        view = new FirstVisitView(this);
        TvViews.Stage stage = new TvViews.Stage(this);
        stage.setBackgroundColor(TvTokens.Colors.PAGE_BG);
        stage.addView(view.content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(stage);
    }

    @Override
    protected void onStart() {
        super.onStart();
        pageStarted = true;
        MirrorHub.addListener(this);
        qr.start();
        handler.post(ticker);
    }

    @Override
    protected void onStop() {
        super.onStop();
        pageStarted = false;
        MirrorHub.removeListener(this);
        handler.removeCallbacks(ticker);
        qr.stop();
        if (isChangingConfigurations()) return;
        Session s = MirrorHub.current();
        if (!isFinishing() && allowedAt < 0 && (s == null || s.isClosed()) && MirrorHub.denyFirstVisit(drawnCycle)) {
            Log.i(TAG, "离开了确认页：当作不允许");
        }
        finish();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    private void render() {
        long now = SystemClock.elapsedRealtime();
        view.setQr(qr.update(now, DeviceInfo.ipv4Addresses(), Protocol.DEFAULT_PORT));
        if (sessionStarted) return;
        TakeoverPolicy.Prompt p = MirrorHub.firstVisitPrompt();
        if (p.visible) {
            goneSince = -1;
            if (p.cycle != drawnCycle) {
                drawnCycle = p.cycle;
                drawnAt = now;
                allowedAt = -1;
            }
            view.ask(p.name, leftMs(p, Protocol.nowUs()));
            return;
        }
        if (allowedAt >= 0) {
            if (now - allowedAt >= ALLOWED_WAIT_MS) finish();
            return;
        }
        if (goneSince < 0) goneSince = now;
        else if (now - goneSince >= GONE_GRACE_MS) finish();
    }

    /** 手机还等多久：它自己报的截止时刻；老手机没报，按 2 分钟的预算从第一次请求算。 */
    static long leftMs(TakeoverPolicy.Prompt p, long nowUs) {
        long deadline = p.deadlineUs >= 0 ? p.deadlineUs : p.startUs + Protocol.MAX_WAIT_LEFT_MS * 1000L;
        return Math.max(0, (deadline - nowUs) / 1000L);
    }

    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        PlayerKeys.Key k = PlayerKeys.classify(keyCode);
        if (k == PlayerKeys.Key.OTHER) return super.onKeyDown(keyCode, event);
        if (k != PlayerKeys.Key.CONFIRM && k != PlayerKeys.Key.BACK) return true;
        long now = SystemClock.elapsedRealtime();
        if (event.getRepeatCount() != 0 || sessionStarted) return true;
        if (allowedAt >= 0) {
            // 已经同意了，不想等它连上来：关掉页面
            if (k == PlayerKeys.Key.BACK) finish();
            return true;
        }
        if (drawnCycle < 0 || now - drawnAt < ARM_MS) {
            Log.i(TAG, "确认页刚出来，这次按键不算");
            return true;
        }
        if (k == PlayerKeys.Key.CONFIRM) {
            TakeoverPolicy.Prompt p = MirrorHub.firstVisitPrompt();
            if (MirrorHub.approveFirstVisit(drawnCycle)) {
                allowedAt = now;
                view.allowed(p.name);
            }
        } else {
            MirrorHub.denyFirstVisit(drawnCycle);
            finish();
        }
        return true;
    }

    @Override
    public void onSessionStarted(Session s) {
        // 播放页马上盖过来，盖住以后（onStop）再关，免得露出下面的页面
        sessionStarted = true;
        handler.postDelayed(finisher, COVER_WAIT_MS);
    }

    @Override
    public void onSessionEnded(Session s, EndReason reason) {
    }

    @Override
    public void onFirstFrame(Session s) {
    }

    @Override
    public void onModeConfirmed(String mode) {
    }

    @Override
    public void onVideoSize(int width, int height) {
    }

    @Override
    public void onChanged() {
    }

    @Override
    public void onRecreateSurface() {
    }

    @Override
    public void onViewConfirmed(String fit) {
    }

    @Override
    public void onTakeoverPrompt(String name) {
        if (!isFinishing()) render();
    }
}
