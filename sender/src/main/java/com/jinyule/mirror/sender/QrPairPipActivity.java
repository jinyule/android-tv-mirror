package com.jinyule.mirror.sender;

import android.app.Activity;
import android.app.PictureInPictureParams;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.util.Rational;
import android.view.Gravity;
import android.view.View;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.lang.ref.WeakReference;

/**
 * 二维码配对的画中画小窗（V67，DESIGN-qr-pairing §3.3）：用户在系统设置里扫电视上的二维码时，镜投以小窗留在屏幕上，
 * 不被系统冻住（第 ① 层）。小窗里只放一张不可交互的卡，<b>不显示二维码、密码、服务名</b>。
 *
 * <p>只读引擎快照、只调 {@link VdBuiltinUi.Engine#setQrPip}，结束后拉起 {@link MainActivity}；不碰配对协调器（§12.3 C2）。
 * <ul>
 *   <li>进不成小窗（返回 false / 抛异常）→ 记 {@code qrPip = false}、关掉；无线调试照常由设置页打开（走第 ② 层）。</li>
 *   <li>配好 → 显示「配好了」并拉起 {@link MainActivity}（落到设置页，第 4 步自动开始；用户 12-19 拍板 Q1-A）。
 *       镜投回到前台时关掉小窗；系统拦住拉起时可以展开小窗回去。</li>
 *   <li>出错、超时、电视关掉 → 显示「没配上」3 秒后关掉（页面和通知负责说明）；取消、改用配对码 → 立刻关掉。</li>
 *   <li>用户把小窗展开成全屏 → 立刻关掉并拉起 {@link MainActivity}（V64）；拖出屏幕关掉 → 只记 {@code qrPip = false}。</li>
 *   <li>{@link MainActivity} 自己回到前台 → {@link #closeIfOpen}。</li>
 * </ul>
 */
public final class QrPairPipActivity extends Activity {
    private static final String TAG = "镜投.二维码";
    static final long DONE_SHOW_MS = 800;
    static final long FAILED_SHOW_MS = 3000;
    /** 小窗宽高比 2 : 1（尽量矮，少挡扫码框；大小和位置由系统定，真机待确认 #4）。 */
    static final Rational ASPECT = new Rational(2, 1);

    /** 单测换假引擎。 */
    static VdBuiltinUi.Engine testEngine;
    /** debug 夹具 / 单测：固定的「现在」（elapsedRealtime；0 = 用真时钟）。 */
    static long testNow;
    /** 单测：false = 不真的调系统的画中画（Robolectric 里看 {@link #enterPip} 的返回值）。 */
    static Boolean testPipResult;
    private static WeakReference<QrPairPipActivity> current = new WeakReference<>(null);

    /** 小窗的样子（§3.3 表）。 */
    enum Look { WAITING, WORKING, DONE, FAILED }

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable listener = this::onState;
    private VdBuiltinUi.Engine engine;
    private PhoneUi ui;
    private TextView title, sub;
    private LinearLayout card;
    private Look look;
    /** 已经定了要关（配好 / 出错 / 取消），之后的状态变化不再处理。 */
    private boolean ending;
    /** onStop 过：画中画被关掉时系统先 onStop 再报退出画中画；展开成全屏时不 onStop。 */
    private boolean stopped;
    private boolean inPip;

    /** 从设置页拉起（单独的任务，见清单「QR-UI 段落」）。 */
    static void launch(Context ctx) {
        try {
            ctx.startActivity(new Intent(ctx, QrPairPipActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            // 拉不起来：只是少了第 ① 层，通知（第 ② 层）还在
        }
    }

    /** 镜投自己回到前台：小窗关掉（页面 V64 有「回去扫码」）。 */
    static void closeIfOpen() {
        QrPairPipActivity a = current.get();
        if (a != null && !a.isFinishing()) a.finish();
    }

    /** 小窗报告配对成功后，即使进小窗未满 2.5 秒，镜投回前台也可以关掉它。 */
    static boolean returningAfterPairing() {
        QrPairPipActivity a = current.get();
        return a != null && a.look == Look.DONE;
    }

    static boolean isOpen() {
        QrPairPipActivity a = current.get();
        return a != null && !a.isFinishing() && !a.isDestroyed();
    }

    /** 快照 → 小窗该怎么显示；null = 不该有小窗了（取消、改用配对码、没有二维码会话）。 */
    static Look look(VdBuiltinUi.State s) {
        if (s.justPaired) return Look.DONE;
        switch (s.pair) {
            case TV_PENDING:
            case QR_WAITING: return Look.WAITING;
            case QR_WORKING: return Look.WORKING;
            default: return s.pair.qr() && s.pair.error() ? Look.FAILED : null;
        }
    }

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        current = new WeakReference<>(this);
        ui = new PhoneUi(this, PhoneColors.of(this));
        engine = testEngine != null ? testEngine : new VdBuiltinUi.Real(this);
        setContentView(content());
        engine.addListener(listener);
        onState();
        if (ending) return;
        boolean ok = enterPip();
        engine.setQrPip(ok);
        if (!ok) finish();
    }

    /** 进画中画；进不成返回 false（系统 / 用户关了画中画、窗口状态不对）。 */
    boolean enterPip() {
        if (testPipResult != null) {
            inPip = testPipResult;
            return testPipResult;
        }
        try {
            PictureInPictureParams.Builder b = new PictureInPictureParams.Builder().setAspectRatio(ASPECT);
            // 用户从小窗点开又按主页离开时也自动缩回小窗（API 31+；lint PictureInPictureIssue）
            if (android.os.Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(true);
            Rect hint = new Rect();
            if (card.getGlobalVisibleRect(hint)) b.setSourceRectHint(hint);
            PictureInPictureParams params = b.build();
            setPictureInPictureParams(params);
            return enterPictureInPictureMode(params);
        } catch (IllegalStateException | IllegalArgumentException | UnsupportedOperationException e) {
            return false;
        }
    }

    /** 一张卡：左 ic_mark 20 dp，右两行（13 sp 600 text1 / 12 sp text2）。 */
    private View content() {
        LinearLayout root = new LinearLayout(this);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(ui.c.bg);
        card = ui.hbox();
        card.setGravity(Gravity.CENTER_VERTICAL);
        card.setPadding(ui.dp(12), ui.dp(10), ui.dp(12), ui.dp(10));
        ImageView mark = new ImageView(this);
        mark.setImageResource(R.drawable.ic_mark);
        card.addView(mark, PhoneUi.lp(ui.dp(20), ui.dp(20)));
        LinearLayout words = ui.vbox();
        title = ui.text("", PhoneType.VD_PIP_TITLE, ui.c.text1);
        sub = ui.text("", PhoneType.VD_PIP_SUB, ui.c.text2);
        PhoneType.singleLine(title);
        PhoneType.singleLine(sub);
        words.addView(title, PhoneUi.wrap());
        words.addView(sub, ui.topMargin(PhoneUi.wrap(), 2));
        LinearLayout.LayoutParams wp = PhoneUi.wrap();
        wp.leftMargin = ui.dp(10);
        card.addView(words, wp);
        root.addView(card, PhoneUi.wrap());
        root.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        return root;
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (look != Look.WAITING) return;
            draw(engine.state());
            main.postDelayed(this, 1000);
        }
    };

    private void onState() {
        if (ending || isFinishing()) return;
        VdBuiltinUi.State s = engine.state();
        Look next = look(s);
        if (next == null) {
            ending = true;
            finish();
            return;
        }
        Look was = look;
        look = next;
        draw(s);
        if (next == Look.WAITING && was != Look.WAITING) {
            main.removeCallbacks(tick);
            main.postDelayed(tick, 1000);
        }
        if (next == Look.DONE) {
            ending = true;
            main.removeCallbacks(tick);
            backToMirror();
            main.postDelayed(() -> {
                if (!isFinishing()) sub.setText(CopyVdSetup.VD_HQ_PIP_TAP_BACK);
            }, DONE_SHOW_MS);
        } else if (next == Look.FAILED) {
            ending = true;
            main.postDelayed(this::finish, FAILED_SHOW_MS);
        }
    }

    private void draw(VdBuiltinUi.State s) {
        switch (look) {
            case WORKING:
                title.setText(CopyVdSetup.VD_HQ_PIP_WORKING);
                sub.setVisibility(View.GONE);
                break;
            case DONE:
                title.setText(CopyVdSetup.VD_HQ_PIP_DONE);
                sub.setText(CopyVdSetup.VD_HQ_PIP_BACK);
                sub.setVisibility(View.VISIBLE);
                break;
            case FAILED:
                title.setText(CopyVdSetup.VD_HQ_PIP_FAILED);
                sub.setText(CopyVdSetup.VD_HQ_PIP_OPEN);
                sub.setVisibility(View.VISIBLE);
                break;
            default: {
                title.setText(CopyVdSetup.VD_HQ_PIP_TITLE);
                long left = s.qrDeadline > 0 ? s.qrDeadline - (testNow != 0 ? testNow : SystemClock.elapsedRealtime()) : 0;
                sub.setText(Copy.f(CopyVdSetup.VD_HQ_PIP_LEFT, VdSetupFlow.countdown(left)));
                // 还没收到电视的到点时刻（理论上进小窗时已经有了）：不显示倒计时
                sub.setVisibility(s.qrDeadline > 0 ? View.VISIBLE : View.GONE);
                break;
            }
        }
        sub.setTextColor(look == Look.FAILED ? ui.c.red : ui.c.text2);
    }

    /** 回到镜投设置页（和点配对通知回来同一个入口：落到配对那一步，配好了就接着第 4 步）。 */
    private void backToMirror() {
        try {
            Log.i(TAG, "从配对小窗请求回到镜投");
            startActivity(new Intent(this, MainActivity.class)
                    .putExtra(com.jinyule.mirror.sender.adb.AdbPairingNotifier.EXTRA_OPEN_PAIRING, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
        } catch (RuntimeException e) {
            // 系统不让从小窗拉起时，保留小窗，用户展开后再拉起；配对通知也可以回镜投。
            Log.w(TAG, "从配对小窗拉起镜投失败", e);
        }
    }

    @Override public void onPictureInPictureModeChanged(boolean inPictureInPicture, Configuration newConfig) {
        super.onPictureInPictureModeChanged(inPictureInPicture, newConfig);
        boolean was = inPip;
        inPip = inPictureInPicture;
        if (!was || inPictureInPicture || isFinishing()) return;
        leftPip();
    }

    /** 离开画中画：先 onStop 过 = 小窗被拖出屏幕关掉；没 onStop = 用户点开成了全屏。 */
    void leftPip() {
        if (stopped) {
            if (look != Look.DONE) engine.setQrPip(false);
            ending = true;
            finish();
            return;
        }
        // 展开成全屏：扫码页会进 onPause、系统关掉配对窗口；回到镜投页面 V64（「回去扫码」）
        ending = true;
        backToMirror();
        finish();
    }

    @Override protected void onStart() {
        super.onStart();
        stopped = false;
    }

    @Override protected void onStop() {
        super.onStop();
        stopped = true;
    }

    @Override protected void onDestroy() {
        main.removeCallbacksAndMessages(null);
        if (engine != null) engine.removeListener(listener);
        if (current.get() == this) current = new WeakReference<>(null);
        super.onDestroy();
    }

    /** 单测看。 */
    Look lookNow() { return look; }

    CharSequence titleText() { return title.getText(); }

    CharSequence subText() { return sub.getVisibility() == View.VISIBLE ? sub.getText() : null; }
}
