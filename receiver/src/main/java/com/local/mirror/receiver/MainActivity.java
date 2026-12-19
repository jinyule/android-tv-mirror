package com.local.mirror.receiver;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;

import com.local.mirror.proto.Protocol;

import java.security.SecureRandom;
import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;

/**
 * 等待页：电视名、本机 IP、端口和状态（方案 2 影院暗场，IMPL-SPEC §4.2，界面在 {@link WaitingView}）。有连接时跳到播放页。
 * BEHAVIOR-SPEC A16（确认 / 菜单打开按键说明；限时保持亮屏，见 {@link WaitingAwake}）、A17（监听失败按确认立即重试）、
 * A18（第一次 / 日常两种）。
 */
public class MainActivity extends Activity implements MirrorHub.Listener {
    private final Handler handler = new Handler();
    private WaitingView view;
    private boolean resumed;
    /** A17：按了重试、还没有结果。记下按时的失败次数，失败次数变了就是「仍失败」。 */
    private boolean retrying;
    private int failuresAtRetry;
    /** 限时保持亮屏（A16 屏保，第 9 轮）：FLAG_KEEP_SCREEN_ON + 到点清掉。 */
    private final WaitingAwake awake = new WaitingAwake();
    private boolean keepingOn;
    /** 上一次刷新时的地址列表，变了算网络事件（重新计时）。 */
    private String lastIps;
    /** 发现二维码（扫码添加电视）：等待页开着时每 3 分钟换码，网络变了立刻换；离开等待页停止。 */
    private final DiscoveryQrRefresh qr = new DiscoveryQrRefresh(new SecureRandom(), new DiscoveryQrRefresh.Issued() {
        @Override
        public void onIssued(String token) {
            DiscoveryScans.get().issued(token);
        }
    });
    private String tvId;

    private final Runnable awakeExpire = new Runnable() {
        @Override
        public void run() {
            applyAwake();
        }
    };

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
        tvId = DeviceInfo.tvId(this);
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
        awake.onVisible(SystemClock.elapsedRealtime());
        applyAwake();
        MirrorHub.addListener(this);
        Session s = MirrorHub.current();
        if (s != null && !s.isClosed()) {
            openPlayer();
            return;
        }
        // 回到等待页：立刻生成一个新码
        qr.start();
        handler.post(refresher);
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        MirrorHub.removeListener(this);
        handler.removeCallbacks(refresher);
        qr.stop();
        awake.onHidden();
        applyAwake();
    }

    /** 按 {@link WaitingAwake} 的结论加 / 清 FLAG_KEEP_SCREEN_ON，并把到点检查排到放开的那一刻。 */
    private void applyAwake() {
        long now = SystemClock.elapsedRealtime();
        boolean on = awake.keepOn(now);
        if (on != keepingOn) {
            keepingOn = on;
            if (on) {
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } else {
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
        }
        handler.removeCallbacks(awakeExpire);
        if (on) handler.postDelayed(awakeExpire, awake.msLeft(now));
    }

    /** 遥控器按键、网络变化、会话 / 监听事件：重新计时。 */
    private void wake() {
        awake.onActivity(SystemClock.elapsedRealtime());
        applyAwake();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN && resumed) wake();
        return super.dispatchKeyEvent(event);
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
        String ips = st.ips.toString();
        if (lastIps != null && !lastIps.equals(ips)) wake();
        lastIps = ips;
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
        // 发现二维码：只在等待手机连接（WAITING）时显示；没网、监听失败、启动中不显示
        if (st.page == WaitingView.Page.WAITING) {
            long now = SystemClock.elapsedRealtime();
            st.qr = qr.update(now, st.ips, Protocol.DEFAULT_PORT, tvId, st.tvName);
            if (st.qr != null) st.qrScannedBy = DiscoveryScans.get().notice(now);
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
        if (resumed) wake();
        // 服务会拉起播放页；这里不重复启动
    }

    @Override
    public void onSessionEnded(Session s, EndReason reason) {
        if (resumed) {
            wake();
            refresh();
        }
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
        if (resumed) {
            wake();
            refresh();
        }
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
