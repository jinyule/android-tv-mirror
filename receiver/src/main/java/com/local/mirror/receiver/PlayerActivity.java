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

import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.Protocol;

import java.util.Locale;
import java.util.Map;

/**
 * 播放页：全屏 SurfaceView（等比居中）+ 叠加层；处理遥控器按键。
 * 行为和状态都在 {@link PlayerModel}（按键判定在 {@link PlayerKeys}），这里只把事件喂给它，
 * 再由 {@link #render} 把它的快照画到几个 TextView 上（BEHAVIOR-SPEC 第 1 轮：沿用现有外观，
 * 第 2 轮按方案 2 影院暗场整体替换 {@link #render} 和视图创建）。
 */
public class PlayerActivity extends Activity implements MirrorHub.Listener, SurfaceHolder.Callback {
    private static final String TAG = "MirrorPlayer";
    /** 界面刷新节拍（倒计时、已等时长按秒走字，不需要更快；电视 UI 层只有 30Hz）。 */
    private static final long TICK_MS = 250;
    /** 统计浮层刷新间隔（A3：每 1 秒）。 */
    private static final long STATS_REFRESH_MS = 1000;

    private final Handler handler = new Handler();
    private final PlayerModel model = new PlayerModel();
    private FrameLayout root;
    private SurfaceView surfaceView;
    private TextView overlay;
    private TextView transition;
    private TextView statusLine;
    private TextView indicator;
    private TextView keyHint;
    private TextView toast;
    /** 换手机确认提示（另一台手机请求投屏时显示；A7 约 8 秒后缩到角落）。 */
    private TextView prompt;
    private TextView endCard;
    private boolean promptCompactShown;
    private PlayerModel.StatsLevel statsShown = PlayerModel.StatsLevel.OFF;
    private long statsUpdatedAt;
    private int videoW;
    private int videoH;
    private boolean leaving;
    /** onStart 之后、onStop 之前（播放页可见）。 */
    private boolean started;
    /** 模型当前展示的会话（播放页重建、换手机接管时据此判断是不是新会话）。 */
    private Session shown;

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
        surfaceView.getHolder().addCallback(this);
        root.addView(surfaceView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER));

        overlay = label(16, 0xA0000000, dp(10), dp(10));
        overlay.setTypeface(android.graphics.Typeface.MONOSPACE);
        overlay.setGravity(Gravity.START);
        addView(overlay, Gravity.TOP | Gravity.START, dp(20), dp(20), 0, 0);

        statusLine = label(22, 0xC0000000, dp(20), dp(10));
        addView(statusLine, Gravity.TOP | Gravity.CENTER_HORIZONTAL, 0, dp(30), 0, 0);

        indicator = label(22, 0xC0000000, dp(20), dp(10));
        addView(indicator, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL, 0, 0, 0, dp(110));

        toast = label(22, 0xC0000000, dp(20), dp(10));
        addView(toast, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL, 0, 0, 0, dp(170));

        keyHint = label(20, 0xC0000000, dp(24), dp(10));
        addView(keyHint, Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL, 0, 0, 0, dp(40));

        // 首帧前过渡页（A11）：整页盖住；视频层在 OSD 之下，不受影响
        transition = label(28, Color.BLACK, dp(40), dp(40));
        root.addView(transition, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER));

        prompt = label(26, 0xE0202020, dp(32), dp(20));
        root.addView(prompt, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        // 结束卡（A14）：整页
        endCard = label(30, Color.BLACK, dp(40), dp(40));
        root.addView(endCard, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER));

        root.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
                if (r - l != or - ol || b - t != ob - ot) applyAspect();
            }
        });
        setContentView(root);
    }

    private TextView label(int sp, int bg, int padH, int padV) {
        TextView tv = new TextView(this);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(Color.WHITE);
        tv.setBackgroundColor(bg);
        tv.setPadding(padH, padV, padH, padV);
        tv.setGravity(Gravity.CENTER);
        tv.setVisibility(View.GONE);
        return tv;
    }

    private void addView(View v, int gravity, int l, int t, int r, int b) {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, gravity);
        lp.setMargins(l, t, r, b);
        root.addView(v, lp);
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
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
        handler.removeCallbacks(ticker);
        handler.post(ticker);
    }

    /**
     * 离开播放页就结束投屏（DESIGN 第 7 节，用户决定）：主页键、切信号源、打开别的应用等让播放页 onStop 时，
     * 按返回键的方式断开（BYE reason=tv_exit）。Activity 重建、自己回等待页时不断开；
     * 酷开屏保盖上来时先不断开，每 5 秒检查一次，屏保退出而播放页没回来再断开（{@link LeavePolicy}）。
     * 结束卡显示期间离开（复检 n5）：取消结束卡，直接 finish()，不拉起等待页。
     */
    @Override
    protected void onStop() {
        super.onStop();
        started = false;
        MirrorHub.removeListener(this);
        handler.removeCallbacks(ticker);
        boolean hasSession = MirrorHub.current() != null;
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
        long now = nowMs();
        Session s = MirrorHub.current();
        PlayerKeys.Action a = PlayerKeys.decide(k, model.keyState(MirrorHub.takeoverPromptVisible()));
        switch (a) {
            case PASS:
                return super.onKeyDown(keyCode, event);
            case IGNORE:
                break;
            case DISMISS_END_CARD:
                goWaiting();
                break;
            case APPROVE_TAKEOVER:
                if (MirrorHub.approveTakeover()) model.notice("已允许切换，等待新手机连上…", now);
                break;
            case DENY_TAKEOVER:
                if (MirrorHub.denyTakeover()) model.notice("已拒绝这次投屏请求", now);
                break;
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

    // ---------------- 状态 → 界面（第 2 轮整体替换） ----------------

    private void tick() {
        long now = nowMs();
        Session s = MirrorHub.current();
        long since = s == null || s.isClosed() ? -1 : (Protocol.nowUs() - s.lastRecvUs()) / 1000L;
        boolean gaveUpBefore = model.gaveUpFirstFrame();
        if (model.tick(now, since)) {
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
        PlayerModel.Snapshot v = model.snapshot(now, MirrorHub.takeoverPrompt(), nowUs);

        boolean ended = v.phase == PlayerModel.Phase.END_CARD;
        show(endCard, ended ? v.endTitle + "\n\n" + v.endReason
                + (v.endName == null || v.endName.isEmpty() ? "" : "\n「" + v.endName + "」") : null);

        if (v.transitionTitle != null) {
            transition.animate().cancel();
            transition.setAlpha(1f);
            show(transition, v.transitionTitle + (v.transitionSlow != null ? "\n\n" + v.transitionSlow : ""));
        } else if (transition.getVisibility() == View.VISIBLE && transition.getAlpha() == 1f) {
            // 首帧后淡出（≤300 毫秒，A11）
            transition.animate().alpha(0f).setDuration(250).withEndAction(new Runnable() {
                @Override
                public void run() {
                    transition.setVisibility(View.GONE);
                }
            });
        }

        show(statusLine, join(v.stallLine, v.restoringLine, v.fallbackLine));
        show(indicator, join(v.modeLine, v.fitLine));
        show(keyHint, v.keyHint);
        show(toast, v.notice);
        renderPrompt(v);
        renderStats(v.stats, now);
    }

    private void renderPrompt(PlayerModel.Snapshot v) {
        if (!v.prompt) {
            show(prompt, null);
            return;
        }
        if (v.promptCompact != promptCompactShown) {
            // A7：约 8 秒没人处理就缩到角落（新一轮请求重新从居中开始）
            promptCompactShown = v.promptCompact;
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) prompt.getLayoutParams();
            lp.gravity = v.promptCompact ? Gravity.TOP | Gravity.END : Gravity.CENTER;
            lp.setMargins(0, v.promptCompact ? dp(20) : 0, v.promptCompact ? dp(20) : 0, 0);
            prompt.setLayoutParams(lp);
            prompt.setTextSize(TypedValue.COMPLEX_UNIT_SP, v.promptCompact ? 18 : 26);
        }
        String text = v.promptCompact
                ? "「" + v.promptName + "」请求投屏 · " + v.promptElapsed + "\n" + v.promptKeys
                : "「" + v.promptName + "」请求投屏\n" + v.promptElapsed + "\n" + v.promptKeys;
        if (v.promptBlocked != null) text += "\n" + v.promptBlocked;
        show(prompt, text);
    }

    private void renderStats(PlayerModel.StatsLevel level, long now) {
        if (level == PlayerModel.StatsLevel.OFF) {
            statsShown = level;
            show(overlay, null);
            return;
        }
        if (level == statsShown && now - statsUpdatedAt < STATS_REFRESH_MS && overlay.getVisibility() == View.VISIBLE) {
            return;
        }
        Session s = MirrorHub.current();
        if (s == null) return;
        statsShown = level;
        statsUpdatedAt = now;
        show(overlay, level == PlayerModel.StatsLevel.BRIEF ? briefStats(s) : detailStats(s));
    }

    private static String join(String... parts) {
        StringBuilder sb = new StringBuilder();
        for (String p : parts) {
            if (p == null) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(p);
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** 文字为 null 时隐藏；内容没变不重新 setText（避免每个节拍都触发重新布局）。 */
    private static void show(TextView v, String text) {
        if (text == null) {
            if (v.getVisibility() != View.GONE) v.setVisibility(View.GONE);
            return;
        }
        if (!text.contentEquals(v.getText())) v.setText(text);
        if (v.getVisibility() != View.VISIBLE) v.setVisibility(View.VISIBLE);
    }

    /** A3 简要档：几个大数。 */
    private static String briefStats(Session s) {
        Stats st = s.stats;
        return String.format(Locale.US, "延迟 %s   帧率 %.0f   码率 %.1f Mbps   %s",
                st.latencyMs >= 0 ? st.latencyMs + " ms" : "--", st.renderFps, st.recvBitrate / 1e6,
                PlayerModel.modeLabel(s.mode()));
    }

    /** A3 详细档：开发者数据，中文字段名，手机统计拆成字段。 */
    private static String detailStats(Session s) {
        Stats st = s.stats;
        PlayoutClock c = s.clock;
        StringBuilder sb = new StringBuilder();
        sb.append("模式    ").append(PlayerModel.modeLabel(s.mode())).append("   画面填充 ")
                .append(PlayerModel.fitLabel(s.fit())).append('\n');
        // §1.3：经过 NAT 时这是路由器的地址，只标「连接来源」，不当作手机地址
        sb.append("手机    ").append(s.senderName).append("  连接来源 ").append(s.remote()).append('\n');
        sb.append(String.format(Locale.US, "分辨率  %dx%d %s  标称 %dfps %.1fMbps%n",
                st.videoWidth, st.videoHeight, st.codec, st.senderFps, st.senderBitrate / 1e6));
        sb.append(String.format(Locale.US, "帧率    接收 %.1f  解码 %.1f  显示 %.1f fps%n",
                st.recvFps, st.decodeFps, st.renderFps));
        sb.append(String.format(Locale.US, "码率    %.2f Mbps%n", st.recvBitrate / 1e6));
        sb.append(String.format(Locale.US, "延迟    %d ms（采集→显示）  解码 %d ms/%.1f 帧（低延迟模式实测）  往返 %.1f ms%n",
                st.latencyMs, st.decodeDelayMs, st.decodeDepth, c.bestRttUs() / 1000.0));
        HiVoVideoPipeline hv = s.hiVo;
        if (hv != null) {
            sb.append("视频层  ").append(hv.describe()).append('\n');
        } else if (s.fellBack()) {
            // A13：原因只写在详细档
            sb.append("播放方式 兼容播放（").append(s.fallbackReason()).append("）\n");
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
        KeyValues phone = st.senderStats;
        if (phone != null && !phone.asMap().isEmpty()) {
            sb.append("\n手机   ");
            int n = 0;
            for (Map.Entry<String, String> e : phone.asMap().entrySet()) {
                if (n > 0 && n % 4 == 0) sb.append("\n       ");
                sb.append(' ').append(SenderStatLabels.label(e.getKey())).append(' ').append(e.getValue());
                n++;
            }
        }
        return sb.toString();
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
        Intent i = new Intent(this, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP);
        startActivity(i);
        finish();
    }

    private void startModel(Session s) {
        shown = s;
        model.onSessionStarted(displayName(s), s.reconnect, s.firstFrameShown(), nowMs());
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
        render();
    }
}
