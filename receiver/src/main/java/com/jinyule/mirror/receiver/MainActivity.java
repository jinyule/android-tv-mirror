package com.jinyule.mirror.receiver;

import android.app.Activity;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.WindowManager;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.TvLabel;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Locale;
import java.util.TimeZone;

/** 等待页。A16 遥控说明与闲置变暗，A17 监听重试，A18 首次引导与日常版。 */
public class MainActivity extends Activity implements DiscoveryPage {
    private final Handler handler = new Handler();
    private WaitingView view;
    private boolean resumed, keepingOn;
    /** A17：按了重试、还没有结果。记下按时的失败次数，失败次数变了就是「仍失败」。 */
    private boolean retrying;
    private int failuresAtRetry;
    /** 等待页常亮（系统屏保不出现）+ 闲置 10 分钟自己变暗（用户 12-19 拍板，见 {@link WaitingAwake}）。 */
    private final WaitingAwake awake = new WaitingAwake();
    /** debug 构建的 {@link DebugExtras#EXTRA_FIRST_GUIDE}：强制显示首次引导版（release 恒为 false）。 */
    private boolean forceFirstGuide;
    /** 因为播放功能卡住拒绝过多少台手机（{@link MediaCheck#refusals}），变了就叫醒暗场（第 58 节）。 */
    private int seenRefusals;
    /** 上一次刷新时的地址列表，变了算网络事件（重新计时）。 */
    private String lastIps;
    /** 发现二维码（扫码添加电视）：等待页开着时每 3 分钟换码，网络变了立刻换；离开等待页停止。 */
    private final DiscoveryQrRefresh qr = DiscoveryPage.newRefresh();

    /** 二维码配对页出来 / 关掉（{@link QrPairHub.PageWatcher}）：出来时叫醒暗场，开着期间不变暗、不清常亮。 */
    private final QrPairHub.PageWatcher qrPage = this::qrPageChanged;

    /** 到点变暗、变暗后每分钟平移、满 2 小时放手（不等 2 秒一次的刷新）。 */
    private final Runnable dimCheck = this::applyAwake;

    /** 变暗时按了主页键，松手后过 1 秒页面还在前台：系统没接走，把页面叫醒（第 39 轮）。 */
    private final Runnable homeCheck = () -> {
        if (resumed && awake.onHomeIgnored(SystemClock.elapsedRealtime())) showAwake();
    };

    private final Runnable refresher = new Runnable() {
        @Override public void run() {
            refresh();
            handler.postDelayed(this, 2000);
        }
    };

    @Override protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        forceFirstGuide = BuildConfig.DEBUG && DebugExtras.forceFirstGuide(getApplicationInfo().flags, getIntent());
        MirrorService.start(this);
        view = new WaitingView(this);
        setContentView(new TvViews.Stage(view.content, true));
        QrPairHub.setPageWatcher(qrPage);
        if (QrPairHub.pageUp()) awake.onQrShown(SystemClock.elapsedRealtime());
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        forceFirstGuide = BuildConfig.DEBUG && DebugExtras.forceFirstGuide(getApplicationInfo().flags, intent);
    }

    @Override protected void onDestroy() {
        QrPairHub.clearPageWatcher(qrPage);
        super.onDestroy();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        TvOwnName.onPageShown();
        if (BuildConfig.DEBUG) {
            awake.setDimAfterMs(debugSeconds("debug.mirror.dim_s") * 1000L);
            awake.setHoldMs(debugSeconds("debug.mirror.hold_s") * 1000L);
        }
        awake.onVisible(SystemClock.elapsedRealtime());
        view.showDim(false, false);
        applyAwake();
        seenRefusals = MediaCheck.get().refusals();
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

    @Override protected void onPause() {
        super.onPause();
        resumed = false;
        MirrorHub.removeListener(this);
        handler.removeCallbacks(refresher);
        view.closeHelpNow();
        qr.stop();
        awake.onHidden();
        handler.removeCallbacks(dimCheck);
        handler.removeCallbacks(homeCheck);
        // 暗场不在这里撤：桌面还没画出来，撤了会闪一下等待页（第 39 轮）。回到等待页时 onResume 会撤
        applyAwake();
    }

    /** 被系统浮层（信源、弹窗）盖住也算切走：说明面板收起来，回来从头开始，免得接着按到问了一半的「忘掉」。 */
    @Override public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (!hasFocus) view.closeHelpNow();
    }

    /** 忘掉了手机：显示过的码都作废了，屏幕上这个也马上换新的。 */
    private final Runnable phoneForgotten = () -> {
        qr.start();
        refresh();
    };

    /** debug 专用 getprop 秒数，0 恢复默认。 */
    private long debugSeconds(String prop) {
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) == 0) return 0;
        java.io.BufferedReader r = null;
        try {
            Process p = Runtime.getRuntime().exec(new String[] {"getprop", prop});
            r = new java.io.BufferedReader(new java.io.InputStreamReader(p.getInputStream(), "UTF-8"));
            String line = r.readLine();
            return line == null || line.trim().isEmpty() ? 0 : Math.max(0, Long.parseLong(line.trim()));
        } catch (Exception e) {
            return 0;
        } finally {
            if (r != null) {
                try { r.close(); } catch (java.io.IOException ignored) {}
            }
        }
    }

    /** 依可见性、闲置时间及配对页状态更新系统常亮标志。 */
    private void applyAwake() {
        boolean on = awake.keepOn(SystemClock.elapsedRealtime());
        if (on != keepingOn) {
            keepingOn = on;
            android.util.Log.i("MainActivity", on ? "等待页常亮" : "等待页不再常亮（" + (resumed ? "闲置满放手时长" : "不可见") + "）");
            if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        applyDim();
    }

    /** 按 {@link WaitingAwake} 的结论进出暗场、平移，并把下一次到点检查排好。 */
    private void applyDim() {
        handler.removeCallbacks(dimCheck);
        if (!resumed) return;
        long now = SystemClock.elapsedRealtime();
        boolean dim = awake.dimmed(now);
        if (dim != view.dimShown()) view.showDim(dim, true);
        if (dim) {
            qr.pause();
            view.setDrift(awake.driftStep(now), true);
        }
        long next = dim ? awake.msUntilNextDrift(now) : awake.msUntilDim(now);
        long release = awake.msUntilRelease(now);
        if (release > 0) next = Math.min(next, release);
        handler.postDelayed(dimCheck, Math.max(1, next));
    }

    /** 网络变化、监听状态变化：没变暗时重新计时，变暗了不叫醒。 */
    private void wake() {
        awake.onActivity(SystemClock.elapsedRealtime());
        applyAwake();
    }

    /** 有手机连上来：变暗的立刻恢复；叫醒时马上换新码（暂停期间旧码可能过期了）。 */
    private void phoneActivity() {
        if (awake.onPhone(SystemClock.elapsedRealtime())) showAwake();
        else applyAwake();
    }

    /** 二维码配对页出来：变暗的立刻恢复（马上换新码）；关掉：变暗和放手重新计时。常亮按 {@link WaitingAwake#keepOn} 重新套。 */
    private void qrPageChanged(boolean up) {
        long now = SystemClock.elapsedRealtime();
        if (up) {
            boolean woke = awake.onQrShown(now);
            // 等待页可能已经 onPause、暗场还留着（第 39 轮），也要撤
            boolean dim = view.dimShown();
            view.showDim(false, resumed);
            if (woke && resumed) qr.resume();
            // 不在前台时也要重画，防止底下露出旧码。
            if ((woke && resumed) || dim) refresh();
        } else {
            awake.onQrHidden(now);
        }
        applyAwake();
    }

    /** 暗场被叫醒：恢复正常等待页、马上换新码。 */
    private void showAwake() {
        view.showDim(false, true);
        qr.resume();
        refresh();
        applyAwake();
    }

    @Override public boolean dispatchKeyEvent(KeyEvent event) {
        if (resumed) {
            WaitingAwake.KeyResult r = awake.onKey(event.getAction(), event.getKeyCode(), SystemClock.elapsedRealtime());
            if (r == WaitingAwake.KeyResult.WOKE || r == WaitingAwake.KeyResult.WOKE_PASS) {
                // 一般的键只用来叫醒、不再交给页面处理；信源 / 设置（WOKE_PASS，第 37 轮）叫醒的同时照常交给系统
                showAwake();
                if (r == WaitingAwake.KeyResult.WOKE) return true;
                return super.dispatchKeyEvent(event);
            }
            if (r == WaitingAwake.KeyResult.HOME_PASS) {
                // 主页键：交给系统，页面先不亮（否则回桌面前闪一下等待页）；松手后过 1 秒还在前台才叫醒。
                // 按住时每次长按重复都往后推，不会亮；抬起一直没来（被系统拿走）也有兜底
                handler.removeCallbacks(homeCheck);
                handler.postDelayed(homeCheck, event.getAction() == KeyEvent.ACTION_UP
                        ? WaitingAwake.HOME_WAKE_MS : WaitingAwake.HOME_HELD_WAKE_MS);
                return super.dispatchKeyEvent(event);
            }
            if (r == WaitingAwake.KeyResult.SWALLOW) return true;
            if (event.getAction() == KeyEvent.ACTION_DOWN) applyAwake();
        }
        return super.dispatchKeyEvent(event);
    }

    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override public boolean onKeyDown(int keyCode, KeyEvent event) {
        PlayerKeys.Key k = PlayerKeys.classify(keyCode);
        boolean helpOpen = view.helpOpen();
        if (helpOpen && view.phones.onKey(k, event.getRepeatCount(), FirstVisitActivity.pressedAt(event), phoneForgotten)) {
            return true;
        }
        WaitingPage.Action a = WaitingPage.decide(k, helpOpen, listenFailed());
        if (a == WaitingPage.Action.PASS) return super.onKeyDown(keyCode, event);
        if (event.getRepeatCount() != 0) return true;
        if (a == WaitingPage.Action.RETRY) {
            retrying = true;
            failuresAtRetry = MirrorService.listenFailures();
            MirrorService.retryListenNow(this);
            refresh();
        } else {
            view.showHelp(a == WaitingPage.Action.OPEN_HELP);
        }
        return true;
    }

    private static boolean listenFailed() {
        return !MirrorService.isListening() && !MirrorService.listenError().isEmpty();
    }

    private void refresh() {
        WaitingView.State st = new WaitingView.State();
        st.tvName = DeviceInfo.deviceName(this);
        // 电视上和手机上都显示「电视名-短号」，短号从同一个 tvId 算（第 43 轮）
        st.tvCode = TvLabel.code(DeviceInfo.tvId(this));
        ArrayList<String> nics = new ArrayList<>();
        st.ips = DeviceInfo.ipv4Addresses(nics);
        // 每次刷新（2 秒）都重新读：换 Wi‑Fi、插拔网线后跟着变。名字只交给界面，不打日志
        st.net = TvNetwork.current(this, nics);
        String ips = st.ips.toString();
        if (lastIps != null && !lastIps.equals(ips)) wake();
        lastIps = ips;
        boolean hasNet = !st.ips.isEmpty();
        long wall = System.currentTimeMillis();
        // 检视 TV-m12：时间可信 = 联网，且不早于系统编译时间（也不早于 2025 年）
        if (WaitingPage.timeTrusted(hasNet, wall, Build.TIME)) {
            st.wallMs = wall;
            Calendar cal = Calendar.getInstance();
            cal.setTimeInMillis(wall);
            st.clock = String.format(Locale.US, "%02d:%02d", cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE));
            st.date = TvText.date(cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH),
                    cal.get(Calendar.DAY_OF_WEEK));
        }
        if (MediaCheck.get().state() == MediaCheck.State.STUCK && !listenFailed()) {
            // 没连网时也先说这个：重启电视才有用
            retrying = false;
            st.page = WaitingView.Page.MEDIA_STUCK;
        } else if (MirrorService.isListening() || MirrorService.isStarting()) {
            // 正在开始（还在读解码器清单）时没接手机，但二维码照常出：扫了会自己重试到能连
            retrying = false;
            st.page = hasNet ? WaitingView.Page.WAITING : WaitingView.Page.NO_NETWORK;
        } else {
            // 同次失败仍在重试，即使服务暂时清空了错误也要保留按钮。
            retrying = retrying && MirrorService.listenFailures() == failuresAtRetry;
            String error = MirrorService.listenError();
            if (retrying || !error.isEmpty()) {
                st.page = WaitingView.Page.LISTEN_FAILED;
                st.retrying = retrying;
                st.tech = error;
            } // 其余保持默认 BOOTING
        }
        // 闲置变暗：暗场上只留时钟和电视名；二维码不更新（3 分钟换码暂停，叫醒时立刻换新码）
        if (awake.dimmed(SystemClock.elapsedRealtime())) {
            // 刷新和变暗赶在同一刻、刷新先到：先进暗场再画，不然码先没了
            if (resumed && !view.dimShown()) applyDim();
            qr.pause();
        }
        view.bindDim(st.clock, st.tvName, st.tvCode);
        // 发现二维码：只在等待手机连接（WAITING）时显示；没网、监听失败、启动中不显示
        if (st.page == WaitingView.Page.WAITING) {
            long now = SystemClock.elapsedRealtime();
            st.qr = qr.update(now, st.ips, Protocol.DEFAULT_PORT);
            if (st.qr != null) st.qrScannedBy = DiscoveryScans.get().notice(now);
        }
        // A18：第一次（还没出过首帧）显示三步引导；之后显示「上次」一行
        st.firstTime = forceFirstGuide || !CastHistory.everCast(this);
        if (!st.firstTime) {
            CastHistory.Last last = CastHistory.last(this);
            if (last.kind != null) {
                String when = WaitingPage.whenText(last.endWallMs, st.wallMs, TimeZone.getDefault());
                boolean hasName = last.name != null && !last.name.isEmpty();
                st.lastTemplate = TvText.waitLast(hasName ? "{phone}" : "", EndReason.textOf(last.kind), when);
                st.lastName = last.name;
            }
        }
        view.bind(st);
    }

    private void openPlayer() { startActivity(new Intent(this, PlayerActivity.class)); }

    @Override public void onSessionStarted(Session s) {
        if (resumed) phoneActivity();
        // 服务会拉起播放页；这里不重复启动
    }

    @Override public void onSessionEnded(Session s, EndReason reason) {
        if (resumed) {
            phoneActivity();
            refresh();
        }
    }

    @Override public void onChanged() {
        if (!resumed) return;
        int refusals = MediaCheck.get().refusals();
        if (refusals != seenRefusals) {
            seenRefusals = refusals;
            phoneActivity();
        } else {
            wake();
        }
        refresh();
    }
}

/** 等待和来访页共用的发现码登记与事件接口，各页独立换码，不处理播放器回调。 */
interface DiscoveryPage extends MirrorHub.Listener {
    static DiscoveryQrRefresh newRefresh() {
        return new DiscoveryQrRefresh(new SecureRandom(), token ->
                DiscoveryScans.get().issued(token, SystemClock.elapsedRealtime(), System.currentTimeMillis()));
    }

    @Override default void onFirstFrame(Session s) {}
    @Override default void onModeConfirmed(String mode) {}
    @Override default void onVideoSize(int width, int height) {}
    @Override default void onNewPlayer() {}
    @Override default void onRecreateSurface() {}
    @Override default void onViewConfirmed(String fit) {}
    @Override default void onTakeoverPrompt(String name) {}
    @Override default void onChanged() {}
    @Override default void onSessionEnded(Session s, EndReason reason) {}
}
