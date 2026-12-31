package com.jinyule.mirror.receiver;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.WindowManager;

/**
 * 半透明配对页让播放页只 onPause。矩阵取自 hub，绝不经 Intent。
 * onResume 才确认 shown，onStop 报 hidden left。页面常亮且不进最近任务。
 * T52 不透明全屏，T53 在视频上叠右侧卡片，由 hub 决定切换。返回撤码，其他应用键可关 T54/T55。
 */
public class QrPairActivity extends Activity implements QrPairHub.UiListener {
    private final Handler handler = new Handler();
    private QrPairHub hub;
    private QrPairView view;
    private TvViews.Stage stage;
    private QrPairHub.View current = QrPairHub.View.NONE;

    private final Runnable ticker = new Runnable() {
        @Override public void run() {
            // 第 32 轮：投屏中叠码时会话结束了，连续不在投屏 2 秒就换成不在投屏版（hub 换了内容会回 onQrView）
            if (hub != null) hub.uiTick();
            render();
            handler.postDelayed(this, 1000 - SystemClock.elapsedRealtime() % 1000 + 5);
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        hub = QrPairHub.get();
        if (hub == null) {
            finish();
            return;
        }
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        view = new QrPairView(this);
        stage = new TvViews.Stage(view.content, false);
        setContentView(stage);
        hub.setUiListener(this);
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
    }

    @Override protected void onResume() {
        super.onResume();
        if (hub == null) return;
        hub.setUiListener(this);
        onQrView(hub.uiResumed(this));
        handler.post(ticker);
    }

    @Override protected void onPause() {
        super.onPause();
        handler.removeCallbacks(ticker);
        if (hub != null) hub.uiPaused(this);
    }

    @Override protected void onStop() {
        super.onStop();
        if (hub != null) hub.uiStopped(this);
    }

    @Override protected void onDestroy() {
        super.onDestroy();
        handler.removeCallbacksAndMessages(null);
        if (hub != null) hub.clearUiListener(this);
        if (view != null) view.bind(QrPairHub.View.NONE, 0);
    }

    /** hub 换了内容（主线程）。NONE = 关页；{@link QrPairHub.View#thenWaiting} = 先拉起等待页再关（第 34 轮）。 */
    @Override public void onQrView(QrPairHub.View v) {
        current = v;
        if (v.phase == QrPairHub.View.Phase.NONE) {
            if (view != null) view.bind(v, 0);
            if (!isFinishing()) {
                if (v.thenWaiting()) {
                    // 播放页是任务根且已关闭，先拉起等待页，避免落到桌面。
                    startActivity(new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP));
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

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        if (passToSystem(code)) return super.dispatchKeyEvent(event);
        if (event.getAction() == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0 && hub != null) {
            if (PlayerKeys.classify(code) == PlayerKeys.Key.BACK) hub.uiBack(this);
            else hub.uiOtherKey(this);
        }
        return true;
    }

    /** 音量及系统离页键始终放行，不能因它们关掉结果页。数字、频道、媒体和厂商自定义键仍由本页消费。 */
    static boolean passToSystem(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                || keyCode == KeyEvent.KEYCODE_VOLUME_MUTE || PlayerKeys.leavesPage(keyCode);
    }

    @android.annotation.SuppressLint("GestureBackNavigation")
    @SuppressWarnings("deprecation")
    @Override public void onBackPressed() {
        // 返回键已在 dispatchKeyEvent 里处理（hub.uiBack），这里不让系统直接关页
    }
}
