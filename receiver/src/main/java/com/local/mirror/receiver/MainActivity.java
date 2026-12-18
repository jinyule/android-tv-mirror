package com.local.mirror.receiver;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;

/**
 * 等待页：电视名、本机 IP、端口和状态（方案 2 影院暗场，IMPL-SPEC §4.2，界面在 {@link WaitingView}）。有连接时跳到播放页。
 * BEHAVIOR-SPEC A16（确认 / 菜单打开按键说明）、A17（监听失败按确认立即重试）、A18（第一次 / 日常两种）。
 */
public class MainActivity extends Activity implements MirrorHub.Listener {
    private final Handler handler = new Handler();
    private WaitingView view;
    private boolean resumed;
    /** A17：按了重试、还没有结果。记下按时的失败次数，失败次数变了就是「仍失败」。 */
    private boolean retrying;
    private int failuresAtRetry;

    private final Runnable refresher = new Runnable() {
        @Override
        public void run() {
            refresh();
            handler.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        MirrorService.start(this);
        view = new WaitingView(this);
        TvViews.Stage stage = new TvViews.Stage(this);
        stage.setBackgroundColor(TvTokens.Colors.PAGE_BG);
        stage.addView(view.content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(stage);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        MirrorHub.addListener(this);
        Session s = MirrorHub.current();
        if (s != null && !s.isClosed()) {
            openPlayer();
            return;
        }
        handler.post(refresher);
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        MirrorHub.removeListener(this);
        handler.removeCallbacks(refresher);
    }

    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        PlayerKeys.Key k = PlayerKeys.classify(keyCode);
        boolean helpOpen = view.helpOpen();
        WaitingPage.Action a = WaitingPage.decide(k, helpOpen, listenFailed());
        if (a == WaitingPage.Action.PASS) return super.onKeyDown(keyCode, event);
        if (event.getRepeatCount() != 0) return true;
        switch (a) {
            case OPEN_HELP:
                view.showHelp(true);
                break;
            case CLOSE_HELP:
                view.showHelp(false);
                break;
            case RETRY:
                retrying = true;
                failuresAtRetry = MirrorService.listenFailures();
                MirrorService.retryListenNow(this);
                refresh();
                break;
            default:
                break;
        }
        return true;
    }

    private static boolean listenFailed() {
        return !MirrorService.isListening() && !MirrorService.listenError().isEmpty();
    }

    private void refresh() {
        WaitingView.State st = new WaitingView.State();
        st.tvName = DeviceInfo.deviceName(this);
        st.ips = DeviceInfo.ipv4Addresses();
        boolean hasNet = !st.ips.isEmpty();
        long wall = System.currentTimeMillis();
        // 检视 TV-m12：时间可信 = 联网，且不早于系统编译时间（也不早于 2025 年）
        boolean timeTrusted = WaitingPage.timeTrusted(hasNet, wall, Build.TIME);
        if (timeTrusted) {
            Calendar cal = Calendar.getInstance();
            cal.setTimeInMillis(wall);
            st.clock = String.format(Locale.US, "%02d:%02d", cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE));
            st.date = TvText.date(cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH),
                    cal.get(Calendar.DAY_OF_WEEK));
        }
        if (MirrorService.isListening()) {
            retrying = false;
            st.page = hasNet ? WaitingView.Page.WAITING : WaitingView.Page.NO_NETWORK;
        } else if (retrying && MirrorService.listenFailures() == failuresAtRetry) {
            st.page = WaitingView.Page.LISTEN_FAILED;
            st.retrying = true;
            st.tech = MirrorService.listenError();
        } else {
            retrying = false;
            String err = MirrorService.listenError();
            if (err.isEmpty()) {
                st.page = WaitingView.Page.BOOTING;
            } else {
                // A17：人话说明 + 按确认重试，原文收进技术信息小字
                st.page = WaitingView.Page.LISTEN_FAILED;
                st.tech = err;
            }
        }
        // A18：第一次（还没出过首帧）显示三步引导；之后显示「上次」一行
        st.firstTime = !CastHistory.everCast(this);
        if (!st.firstTime) {
            CastHistory.Last last = CastHistory.last(this);
            if (last.kind != null) {
                String when = WaitingPage.whenText(last.endWallMs, timeTrusted ? wall : 0L, TimeZone.getDefault());
                boolean hasName = last.name != null && !last.name.isEmpty();
                st.lastTemplate = TvText.waitLast(hasName ? "{phone}" : "", EndReason.textOf(last.kind), when);
                st.lastName = last.name;
            }
        }
        view.bind(st);
    }

    private void openPlayer() {
        Intent i = new Intent(this, PlayerActivity.class);
        startActivity(i);
    }

    @Override
    public void onSessionStarted(Session s) {
        // 服务会拉起播放页；这里不重复启动
    }

    @Override
    public void onSessionEnded(Session s, EndReason reason) {
        if (resumed) refresh();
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
        if (resumed) refresh();
    }

    @Override
    public void onRecreateSurface() {
    }

    @Override
    public void onViewConfirmed(String fit) {
    }

    @Override
    public void onTakeoverPrompt(String name) {
        // 提示由播放页显示
    }
}
