package com.local.mirror.receiver;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;

/**
 * 二维码配对页（DESIGN-qr-pairing §4.1）：半透明 Activity（{@code TvTheme.Translucent}），盖在等待页或播放页上；
 * 投屏中只让播放页 onPause，不触发「离开播放页就结束投屏」。版面分不在投屏版（T52 整页大码，不透明底；没在投屏、或要配对的
 * 就是正在投屏的这台手机）和投屏版（T53 右侧卡片，透明底；别的手机在投屏），见 {@link QrPairHub.View#casting}。内容从 {@link QrPairHub} 取（二维码不经 Intent 传），
 * 界面在 {@link QrPairView}。
 * <ul>
 *   <li>onResume 告诉 hub「真的显示出来了」（hub 这时才回 shown）；onStop = 被切走（hidden left）；</li>
 *   <li>返回键 = 关掉二维码（hidden user）；音量、主页、信源、设置交给系统（{@link #passToSystem}）；其余键吞掉不做事，T54 / T55 时立即关；</li>
 *   <li>每秒刷新倒计时；投屏版页面下面的投屏会话结束、连续不在投屏 2 秒，换成不在投屏版（{@link QrPairHub#uiTick}）；</li>
 *   <li>下面作为任务根的播放页结束过时，关页前先拉起等待页（{@link QrPairHub.View#thenWaiting}）；</li>
 *   <li>页面在时 FLAG_KEEP_SCREEN_ON，挡屏保；不进最近任务；没有可聚焦控件。</li>
 * </ul>
 */
public class QrPairActivity extends Activity implements QrPairHub.UiListener {
    private final Handler handler = new Handler();
    private QrPairHub hub;
    private QrPairView view;
    private TvViews.Stage stage;
    private QrPairHub.View current = QrPairHub.View.NONE;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            // 第 32 轮：投屏中叠码时会话结束了，连续不在投屏 2 秒就换成不在投屏版（hub 换了内容会回 onQrView）
            if (hub != null) hub.uiTick();
            render();
            handler.postDelayed(this, 1000 - SystemClock.elapsedRealtime() % 1000 + 5);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        hub = QrPairHub.get();
        if (hub == null) {
            finish();
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        view = new QrPairView(this);
        stage = new TvViews.Stage(this);
        stage.addView(view.content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(stage);
        hub.setUiListener(this);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (hub == null) return;
        hub.setUiListener(this);
        onQrView(hub.uiResumed(this));
        handler.post(ticker);
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(ticker);
        if (hub != null) hub.uiPaused(this);
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (hub != null) hub.uiStopped(this);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        handler.removeCallbacksAndMessages(null);
        if (hub != null) hub.clearUiListener(this);
        if (view != null) view.bind(QrPairHub.View.NONE, 0);
    }

    /** hub 换了内容（主线程）。NONE = 关页；{@link QrPairHub.View#thenWaiting} = 先拉起等待页再关（第 34 轮）。 */
    @Override
    public void onQrView(QrPairHub.View v) {
        current = v;
        if (v.phase == QrPairHub.View.Phase.NONE) {
            if (view != null) view.bind(v, 0);
            if (!isFinishing()) {
                if (v.thenWaiting()) {
                    // 下面的播放页是任务的根、已经关了：不拉起等待页的话任务就空了、回到系统桌面。
                    // 和没码时投屏结束一样落到等待页（PlayerActivity.goWaiting 的老做法）
                    Intent i = new Intent(this, MainActivity.class);
                    i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
                    startActivity(i);
                }
                finish();
            }
            return;
        }
        render();
    }

    private void render() {
        if (view == null) return;
        view.bind(current, SystemClock.elapsedRealtime());
        // 第 33 轮（m1）：不在投屏版时整个舞台（含非 16:9 屏上舞台外那一圈）也铺不透明底，下面的页面一点都不露；
        // 投屏版不压暗画面，舞台透明
        int bg = view.isIdleLayout() ? TvTokens.Colors.QR_SCRIM : android.graphics.Color.TRANSPARENT;
        if (bg != stageBg) {
            stageBg = bg;
            stage.setBackgroundColor(bg);
        }
    }

    private int stageBg = android.graphics.Color.TRANSPARENT;

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (passToSystem(code)) return super.dispatchKeyEvent(event);
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0 && hub != null) {
            if (PlayerKeys.classify(code) == PlayerKeys.Key.BACK) {
                hub.uiBack(this);
            } else {
                hub.uiOtherKey(this);
            }
        }
        return true;
    }

    /**
     * 不消费、原样交给系统的键：音量；主页、信源、设置（第 36 轮）。酷开 / 创维 Android 5.0 的按键策略先把主页键交给前台应用，
     * 应用不处理才回主页，二维码页吃掉它就回不了桌面。播放页、等待页都不处理这几个键，二维码页和它们一致：
     * 按主页键回桌面，二维码页随之 onStop，照原有规则撤码（why=left）。也不当成「其余键」关 T54 / T55。
     */
    static boolean passToSystem(int keyCode) {
        switch (keyCode) {
            case KeyEvent.KEYCODE_VOLUME_UP:
            case KeyEvent.KEYCODE_VOLUME_DOWN:
            case KeyEvent.KEYCODE_VOLUME_MUTE:
            case KeyEvent.KEYCODE_HOME:
            case KeyEvent.KEYCODE_TV_INPUT:
            case KeyEvent.KEYCODE_SETTINGS:
                return true;
            default:
                return false;
        }
    }

    @android.annotation.SuppressLint("GestureBackNavigation")
    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        // 返回键已在 dispatchKeyEvent 里处理（hub.uiBack），这里不让系统直接关页
    }
}
