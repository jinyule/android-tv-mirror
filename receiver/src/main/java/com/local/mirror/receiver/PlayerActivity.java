package com.local.mirror.receiver;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.TextView;

import com.local.mirror.proto.Protocol;

import java.util.Locale;

/** 播放页：全屏 SurfaceView（等比居中）+ 统计叠加层；处理遥控器按键。 */
public class PlayerActivity extends Activity implements MirrorHub.Listener, SurfaceHolder.Callback {
    private static final String TAG = "MirrorPlayer";

    private final Handler handler = new Handler();
    private FrameLayout root;
    private SurfaceView surfaceView;
    private TextView overlay;
    private TextView toast;
    /** 换手机确认提示（另一台手机请求投屏时显示）。 */
    private TextView prompt;
    private boolean overlayOn;
    private int videoW;
    private int videoH;
    private boolean leaving;
    /** onStart 之后、onStop 之前（播放页可见）。 */
    private boolean started;
    private String shownMode;

    /** 屏保盖住播放页后定时检查：屏保走了而播放页没回来，结束投屏（Fable 复检 N6）。 */
    private final Runnable leaveWatcher = new Runnable() {
        @Override
        public void run() {
            String saver = ScreenSaverCheck.foregroundScreenSaver(PlayerActivity.this);
            LeavePolicy.Action a = LeavePolicy.onWatchTick(started, MirrorHub.current() != null, saver);
            if (a == LeavePolicy.Action.WATCH) {
                handler.postDelayed(this, LeavePolicy.WATCH_INTERVAL_MS);
            } else if (a == LeavePolicy.Action.EXIT) {
                Log.i(TAG, "屏保已退出、播放页没回到前台：结束投屏");
                exitPlayer();
            }
        }
    };

    private final Runnable overlayUpdater = new Runnable() {
        @Override
        public void run() {
            updateOverlay();
            handler.postDelayed(this, 500);
        }
    };

    private final Runnable hideToast = new Runnable() {
        @Override
        public void run() {
            toast.setVisibility(View.GONE);
        }
    };

    /** 提示显示期间每 0.5 秒检查一次：手机停止请求 5 秒后自动消失。 */
    private final Runnable promptChecker = new Runnable() {
        @Override
        public void run() {
            if (MirrorHub.takeoverPromptVisible()) {
                handler.postDelayed(this, 500);
            } else {
                prompt.setVisibility(View.GONE);
            }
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
        surfaceView.getHolder().addCallback(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER));

        overlay = new TextView(this);
        overlay.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        overlay.setTextColor(Color.WHITE);
        overlay.setBackgroundColor(0xA0000000);
        overlay.setTypeface(android.graphics.Typeface.MONOSPACE);
        int pad = dp(10);
        overlay.setPadding(pad, pad, pad, pad);
        overlay.setVisibility(View.GONE);
        FrameLayout.LayoutParams olp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.START);
        olp.setMargins(dp(20), dp(20), 0, 0);
        root.addView(overlay, olp);

        toast = new TextView(this);
        toast.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        toast.setTextColor(Color.WHITE);
        toast.setBackgroundColor(0xC0000000);
        toast.setPadding(dp(20), dp(10), dp(20), dp(10));
        toast.setVisibility(View.GONE);
        FrameLayout.LayoutParams tlp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        tlp.setMargins(0, 0, 0, dp(40));
        root.addView(toast, tlp);

        prompt = new TextView(this);
        prompt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        prompt.setTextColor(Color.WHITE);
        prompt.setBackgroundColor(0xE0202020);
        prompt.setPadding(dp(32), dp(20), dp(32), dp(20));
        prompt.setGravity(Gravity.CENTER);
        prompt.setVisibility(View.GONE);
        root.addView(prompt, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        root.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                if (r - l != or - ol || b - t != ob - ot) applyAspect();
            }
        });
        setContentView(root);
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    /**
     * 监听在 onStart/onStop 注册（Fable 复检 N7）：半透明窗口（音量条、系统对话框）盖上来只会 onPause，
     * 播放页仍然可见，这期间也要收到连接结束、换手机提示、换 SurfaceView 等通知。
     */
    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        handler.removeCallbacks(leaveWatcher);
        leaving = false;
        MirrorHub.addListener(this);
        Session s = MirrorHub.current();
        if (s == null || s.isClosed()) {
            goWaiting();
            return;
        }
        shownMode = s.mode();
        onVideoSize(s.stats.videoWidth, s.stats.videoHeight);
        // R2：不可见时发生了退回，换 SurfaceView 的通知没收到，回来补做
        if (MirrorHub.takeRecreatePending()) recreateSurfaceView();
        if (MirrorHub.takeoverPromptVisible()) showPrompt();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (overlayOn) {
            handler.removeCallbacks(overlayUpdater);
            handler.post(overlayUpdater);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        handler.removeCallbacks(overlayUpdater);
    }

    /**
     * 离开播放页就结束投屏（DESIGN 第 7 节，用户决定）：主页键、切信号源、打开别的应用等让播放页 onStop 时，
     * 按返回键的方式断开（BYE reason=tv_exit）。Activity 重建、自己回等待页时不断开；
     * 酷开屏保盖上来时先不断开，每 5 秒检查一次，屏保退出而播放页没回来再断开（{@link LeavePolicy}）。
     */
    @Override
    protected void onStop() {
        super.onStop();
        started = false;
        MirrorHub.removeListener(this);
        handler.removeCallbacks(promptChecker);
        boolean hasSession = MirrorHub.current() != null;
        String saver = leaving || !hasSession ? null : ScreenSaverCheck.foregroundScreenSaver(this);
        LeavePolicy.Action a = LeavePolicy.onStop(leaving, isChangingConfigurations(), hasSession, saver);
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
     * 销毁时清掉本实例挂在主线程上的所有定时任务（屏保检查、提示检查、叠加层刷新、隐藏 toast）。
     * 否则屏保盖住期间系统单独销毁了这个已停止的实例、又重建出新播放页时，旧实例的屏保检查还会跑，
     * 它自己的 started 是 false，会把新播放页正在显示的会话按 tv_exit 断开（Fable 第三次复检 R1）。
     */
    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        super.onDestroy();
    }

    /** 以 BYE reason=tv_exit 断开当前投屏并关掉播放页。 */
    private void exitPlayer() {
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

    // ---------------- 按键 ----------------

    /**
     * 遥控器按键。返回键在这里处理（断开投屏并回等待页），所以不走预测性返回：
     * 电视（API 21）没有返回手势，lint 的 GestureBackNavigation 不适用。
     */
    @android.annotation.SuppressLint("GestureBackNavigation")
    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        Session s = MirrorHub.current();
        // 换手机确认提示显示期间，确认键和返回键只作用于提示
        if (event.getRepeatCount() == 0 && MirrorHub.takeoverPromptVisible()) {
            if (isConfirmKey(keyCode) && MirrorHub.approveTakeover()) {
                hidePrompt();
                showToast("已允许切换，等待新手机连上…");
                return true;
            }
            if (keyCode == KeyEvent.KEYCODE_BACK && MirrorHub.denyTakeover()) {
                hidePrompt();
                showToast("已拒绝这次投屏请求");
                return true;
            }
        }
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER:
            case KeyEvent.KEYCODE_MENU:
                if (event.getRepeatCount() == 0 && s != null) {
                    s.requestModeToggle();
                    showToast("请求切换到" + modeLabel(s.isQualityMode()
                            ? Protocol.MODE_LOW_LATENCY : Protocol.MODE_QUALITY) + "…");
                }
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (event.getRepeatCount() == 0 && s != null) {
                    s.requestViewCycle(keyCode == KeyEvent.KEYCODE_DPAD_RIGHT);
                }
                return true;
            case KeyEvent.KEYCODE_INFO:
            case KeyEvent.KEYCODE_DPAD_UP:
                if (event.getRepeatCount() == 0) toggleOverlay();
                return true;
            case KeyEvent.KEYCODE_BACK:
                if (event.getRepeatCount() == 0) {
                    Log.i(TAG, "返回键：断开连接");
                    MirrorHub.disconnectCurrent(Protocol.BYE_USER);
                    goWaiting();
                }
                return true;
            default:
                return super.onKeyDown(keyCode, event);
        }
    }

    private static boolean isConfirmKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER;
    }

    private void showPrompt() {
        prompt.setText("「" + MirrorHub.takeoverPromptName() + "」请求投屏\n按确认键切换，按返回键拒绝");
        prompt.setVisibility(View.VISIBLE);
        handler.removeCallbacks(promptChecker);
        handler.postDelayed(promptChecker, 500);
    }

    private void hidePrompt() {
        handler.removeCallbacks(promptChecker);
        prompt.setVisibility(View.GONE);
    }

    @Override
    public void onTakeoverPrompt(String name) {
        showPrompt();
    }

    private void toggleOverlay() {
        overlayOn = !overlayOn;
        overlay.setVisibility(overlayOn ? View.VISIBLE : View.GONE);
        handler.removeCallbacks(overlayUpdater);
        if (overlayOn) handler.post(overlayUpdater);
    }

    private void showToast(String msg) {
        showToast(msg, 2500);
    }

    private void showToast(String msg, long ms) {
        toast.setText(msg);
        toast.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideToast);
        handler.postDelayed(hideToast, ms);
    }

    private static String modeLabel(String mode) {
        return Protocol.MODE_QUALITY.equals(mode) ? "高画质模式" : "低延迟模式";
    }

    private void updateOverlay() {
        Session s = MirrorHub.current();
        if (s == null) return;
        Stats st = s.stats;
        PlayoutClock c = s.clock;
        StringBuilder sb = new StringBuilder();
        sb.append("模式    ").append(modeLabel(s.mode())).append("   画面填充 ").append(fitLabel(s.fit()))
                .append(" (").append(s.fit()).append(")\n");
        sb.append("来源    ").append(s.senderName).append(" (").append(s.remote()).append(")\n");
        sb.append(String.format(Locale.US, "分辨率  %dx%d %s  标称 %dfps %.1fMbps%n",
                st.videoWidth, st.videoHeight, st.codec, st.senderFps, st.senderBitrate / 1e6));
        sb.append(String.format(Locale.US, "帧率    接收 %.1f  解码 %.1f  显示 %.1f fps%n",
                st.recvFps, st.decodeFps, st.renderFps));
        sb.append(String.format(Locale.US, "码率    %.2f Mbps%n", st.recvBitrate / 1e6));
        sb.append(String.format(Locale.US, "延迟    %d ms（采集→显示）  解码 %d ms/%.1f 帧（低延迟模式实测）  RTT %.1f ms%n",
                st.latencyMs, st.decodeDelayMs, st.decodeDepth, c.bestRttUs() / 1000.0));
        HiVoVideoPipeline hv = s.hiVo;
        if (hv != null) {
            sb.append("视频层  ").append(hv.describe()).append('\n');
        } else if (s.fellBack()) {
            sb.append("管线    已退回 MediaCodec（").append(s.fallbackReason()).append("）\n");
        } else if (s.isQualityMode()) {
            sb.append(String.format(Locale.US, "缓冲    %d ms  抖动P98 %d ms  音频主时钟 %s%n",
                    c.playoutDelayUs() / 1000, c.transitP98Us() / 1000,
                    c.audioMasterActive(Protocol.nowUs()) ? "是" : "否"));
        }
        sb.append(String.format(Locale.US, "帧数    收 %d  显示 %d  丢 %d  关键帧 %d%n",
                st.videoFrames.get(), st.rendered.get(), st.dropped.get(), st.keyFrames.get()));
        sb.append(String.format(Locale.US, "队列    视频 %d+%d  音频 %d%n",
                s.video.queueSize(), s.video.inDecoder(), s.audio.queueSize()));
        sb.append(String.format(Locale.US, "音频    块 %d  整块丢 %d  微调 删%d/插%d 采样  跳变 %d  延迟 %d ms（目标 %d）  音画偏差 %d ms%n",
                st.audioChunks.get(), st.audioDropped.get(), st.audioFramesDropped.get(), st.audioFramesInserted.get(),
                st.audioJumps.get(), st.audioLatencyMs, st.audioTargetMs, st.avOffsetMs));
        sb.append(String.format(Locale.US, "其他    请求关键帧 %d  解码器重建 %d",
                st.keyframeRequests.get(), st.decoderResets.get()));
        if (!st.senderStats.isEmpty()) sb.append('\n').append("手机    ").append(st.senderStats);
        overlay.setText(sb.toString());
    }

    // ---------------- 连接事件 ----------------

    private void goWaiting() {
        if (leaving) return;
        leaving = true;
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
        startActivity(i);
        finish();
    }

    @Override
    public void onSessionStarted(Session s) {
        showToast("已连接：" + s.senderName);
        shownMode = s.mode();
        onVideoSize(s.stats.videoWidth, s.stats.videoHeight);
    }

    @Override
    public void onSessionEnded(Session s, String reason) {
        Log.i(TAG, "连接结束：" + reason + "，回到等待页");
        goWaiting();
    }

    @Override
    public void onVideoSize(int width, int height) {
        if (width <= 0 || height <= 0) return;
        videoW = width;
        videoH = height;
        applyAspect();
    }

    /** 视频管线换了（视频层退回 MediaCodec）：换一个新的 SurfaceView，不复用可能还被 MediaPlayer 占着的旧 Surface。 */
    @Override
    public void onRecreateSurface() {
        if (MirrorHub.takeRecreatePending()) recreateSurfaceView();
    }

    private void recreateSurfaceView() {
        Log.i(TAG, "重建 SurfaceView");
        SurfaceView old = surfaceView;
        FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) old.getLayoutParams();
        old.getHolder().removeCallback(this);
        MirrorHub.clearSurface(old.getHolder().getSurface());
        root.removeView(old);
        surfaceView = new SurfaceView(this);
        surfaceView.getHolder().addCallback(this);
        root.addView(surfaceView, 0, new FrameLayout.LayoutParams(lp));
    }

    static String fitLabel(String fit) {
        if (Protocol.FIT_COVER.equals(fit)) return "放大铺满";
        if (Protocol.FIT_STRETCH.equals(fit)) return "拉伸铺满";
        return "完整显示";
    }

    /** 提示画在 Activity 窗口（OSD 图形层）上；视频层在 OSD 之下（win Z=0），不会被盖住。 */
    @Override
    public void onViewConfirmed(String fit) {
        showToast(fitLabel(fit), 1500);
    }

    @Override
    public void onChanged() {
        Session s = MirrorHub.current();
        if (s != null && shownMode != null && !shownMode.equals(s.mode())) {
            showToast("已切换到" + modeLabel(s.mode()));
        }
        if (s != null) shownMode = s.mode();
        if (overlayOn) updateOverlay();
    }
}
