package com.jinyule.mirror.receiver;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;
import android.view.KeyEvent;
import android.view.WindowManager;

import com.jinyule.mirror.proto.Protocol;

/**
 * 第 51 节，首次来访。服务独立任务拉起，不带出等待页。确认记住，返回拒绝，也可用发现码直接接上。
 * 只允许操作画面上的轮次。失焦、切走或换人重新计时，提前确认只延到 EARLY_GAP_MS 之后。
 * 离开视为拒绝，已投上、已允许或重建除外。
 */
public class FirstVisitActivity extends Activity implements DiscoveryPage {
    private static final String TAG = "FirstVisit";
    private static final long TICK_MS = 250;
    // 弹窗时的误按不算。按早了要等超过系统首个重复间隔（500 ms），按住不能同意。
    static final long ARM_MS = 1500, EARLY_GAP_MS = 600, KEY_TIME_MAX_AGE_MS = 10000;
    // 提示消失、已允许、已投上分别等手机或播放页，避免露出底下页面。
    static final long GONE_GRACE_MS = 700, ALLOWED_WAIT_MS = 10000;
    private static final long COVER_WAIT_MS = 3000, RELAUNCH_MS = 4000;
    private static final int MAX_LAUNCHES = 3;

    private static boolean pageStarted;
    private static int launchedCycle = -1, launches;
    private static long launchedAt;

    private final Handler handler = new Handler();
    private FirstVisitView view;
    /** 画面上画着第几个提示；按键只对它生效。 */
    private int drawnCycle = -1;
    private boolean resumed, focused;
    // 与按键共用 uptimeMillis。-1 表示未亮或未排期。armFrom 和 loggedDown 只用于日志。
    private long armedAt = -1, armDue = -1, armFrom, loggedDown = -1;
    private long goneSince = -1, allowedAt = -1; // elapsedRealtime
    private boolean sessionStarted;

    private final DiscoveryQrRefresh qr = DiscoveryPage.newRefresh();

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            render();
            if (!isFinishing()) handler.postDelayed(this, TICK_MS);
        }
    };

    private final Runnable armer = () -> {
        armedAt = SystemClock.uptimeMillis();
        view.setArmed(true);
        view.setEarly(false);
        Log.i(TAG, "「确认」亮起，计时开始后 " + (armedAt - armFrom) + " ms");
    };
    private final Runnable finisher = this::finish;

    /**
     * 每收到一次第一次来访的请求（约 1 秒一次）调一回，主线程。页面已经在、播放页还在（结束卡没走完）时不拉；
     * 没出来的隔 {@link #RELAUNCH_MS} 再试。
     */
    static void showIfNeeded(Context ctx) {
        TakeoverPolicy.Prompt p = MirrorHub.firstVisitPrompt();
        if (!p.visible || pageStarted || MirrorHub.playerVisible()) return;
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

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_FULLSCREEN);
        view = new FirstVisitView(this);
        setContentView(new TvViews.Stage(view.content, true));
    }

    @Override protected void onStart() {
        super.onStart();
        pageStarted = true;
        MirrorHub.addListener(this);
        qr.start();
        handler.post(ticker);
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        rearm();
    }

    @Override protected void onPause() {
        super.onPause();
        resumed = false;
        rearm();
    }

    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        focused = hasFocus;
        rearm();
    }

    /** 「确认」先不算，从现在起重新计时；没有焦点、还没画出是哪一台时不计。 */
    private void rearm() {
        boolean run = resumed && focused && drawnCycle >= 0;
        armFrom = SystemClock.uptimeMillis();
        view.clearHint();
        armAt(run ? armFrom + ARM_MS : -1);
    }

    /** 按早了：原定的亮起时刻不变，只保证离这一下至少 {@link #EARLY_GAP_MS}。没在计时就还是不计。 */
    private void postpone() {
        if (armDue >= 0) armAt(Math.max(armDue, SystemClock.uptimeMillis() + EARLY_GAP_MS));
        view.setEarly(true);
    }

    /** 「确认」先置灰，到 due 再亮；-1 = 不计时。 */
    private void armAt(long due) {
        armedAt = -1;
        armDue = due;
        handler.removeCallbacks(armer);
        view.setArmed(false);
        if (due >= 0) handler.postAtTime(armer, due);
    }

    /** 每按一次记一行：键名、算不算、离「确认」亮起差多少（负 = 还没亮）。按住不放只记第一行。 */
    private void logKey(int keyCode, KeyEvent event, String result) {
        if (event.getRepeatCount() != 0 && event.getDownTime() == loggedDown) return;
        loggedDown = event.getDownTime();
        long due = armedAt >= 0 ? armedAt : armDue;
        Log.i(TAG, "按键 " + KeyEvent.keyCodeToString(keyCode) + (event.getRepeatCount() != 0 ? "（按住不放）" : "") + "："
                + result + "，" + (due < 0 ? "没在计时" : "离亮起 " + (pressedAt(event) - due) + " ms"));
    }

    /** 这一下是什么时候按的。有的电视给的时间不能用（0、晚于现在、早得离谱），改用收到的时刻，不然永远按不成。 */
    static long pressedAt(KeyEvent event) {
        long now = SystemClock.uptimeMillis();
        long t = event.getEventTime();
        return t <= 0 || t > now || now - t >= KEY_TIME_MAX_AGE_MS ? now : t;
    }

    @Override protected void onStop() {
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

    @Override protected void onDestroy() {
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
                allowedAt = -1;
                rearm();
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

    boolean okLitForTest() { return view.armedShown(); }

    /** 手机还等多久：它自己报的截止时刻；老手机没报，按 2 分钟的预算从第一次请求算。 */
    static long leftMs(TakeoverPolicy.Prompt p, long nowUs) {
        long deadline = p.deadlineUs >= 0 ? p.deadlineUs : p.startUs + Protocol.MAX_WAIT_LEFT_MS * 1000L;
        return Math.max(0, (deadline - nowUs) / 1000L);
    }

    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        PlayerKeys.Key k = PlayerKeys.classify(keyCode);
        if (k == PlayerKeys.Key.OTHER) {
            logKey(keyCode, event, "交给系统");
            return super.onKeyDown(keyCode, event);
        }
        if (sessionStarted) {
            logKey(keyCode, event, "不算（已经投上了）");
            return true;
        }
        if (allowedAt >= 0) {
            logKey(keyCode, event, k == PlayerKeys.Key.BACK ? "关掉页面" : "不算（已经同意了）");
            if (k == PlayerKeys.Key.BACK && event.getRepeatCount() == 0) finish();
            return true;
        }
        if (k != PlayerKeys.Key.CONFIRM && k != PlayerKeys.Key.BACK) {
            logKey(keyCode, event, "不算（这一页用不到）");
            view.setWrongKey();
            return true;
        }
        if (k == PlayerKeys.Key.CONFIRM) {
            // 按下的时刻也要在到点之后：主线程卡住时，之前按的那几下会晚到
            if (armedAt < 0 || pressedAt(event) < armedAt || event.getRepeatCount() != 0) {
                logKey(keyCode, event, event.getRepeatCount() == 0 ? "不算（按早了）" : "不算");
                postpone();
                return true;
            }
            TakeoverPolicy.Prompt p = MirrorHub.firstVisitPrompt();
            boolean ok = MirrorHub.approveFirstVisit(drawnCycle);
            logKey(keyCode, event, ok ? "算，同意了" : "不算（这台手机已经不等了）");
            if (ok) {
                allowedAt = SystemClock.elapsedRealtime();
                view.allowed(p.name);
            }
        } else if (event.getRepeatCount() == 0) {
            logKey(keyCode, event, "算，不允许");
            MirrorHub.denyFirstVisit(drawnCycle);
            finish();
        }
        return true;
    }

    @Override public void onSessionStarted(Session s) {
        // 播放页马上盖过来，盖住以后（onStop）再关，免得露出下面的页面
        sessionStarted = true;
        handler.postDelayed(finisher, COVER_WAIT_MS);
    }

    @Override public void onTakeoverPrompt(String name) {
        if (!isFinishing()) render();
    }
}
