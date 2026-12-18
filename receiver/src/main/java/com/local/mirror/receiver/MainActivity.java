package com.local.mirror.receiver;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.local.mirror.proto.Protocol;

import java.util.ArrayList;
import java.util.TimeZone;

/**
 * 等待页：显示设备名、本机 IP、端口和状态。有连接时跳到播放页。
 * BEHAVIOR-SPEC A16（确认 / 菜单打开按键说明）、A17（监听失败按确认立即重试）、A18（第一次 / 日常两种）。
 * 第 1 轮只做行为，沿用现有外观；第 2 轮按方案 2 影院暗场换肤。
 */
public class MainActivity extends Activity implements MirrorHub.Listener {
    private final Handler handler = new Handler();
    private TextView nameView;
    private TextView addrView;
    private TextView statusView;
    private TextView detailView;
    private TextView guideView;
    private TextView helpPanel;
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

        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(0xFF101820);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        frame.addView(root, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        TextView title = text(56, Color.WHITE);
        title.setText("镜投");
        root.addView(title);

        TextView sub = text(22, 0xFF9FB3C8);
        sub.setText("把手机画面投到这台电视");
        sub.setPadding(0, 0, 0, dp(36));
        root.addView(sub);

        nameView = text(30, Color.WHITE);
        root.addView(nameView);
        addrView = text(40, 0xFFFFD54F);
        addrView.setPadding(0, dp(12), 0, dp(12));
        root.addView(addrView);
        statusView = text(26, 0xFF80CBC4);
        root.addView(statusView);
        detailView = text(16, 0xFF9FB3C8);
        root.addView(detailView);

        guideView = text(20, 0xFF9FB3C8);
        guideView.setPadding(0, dp(40), 0, 0);
        root.addView(guideView);

        // A16「遥控器怎么用」面板：无焦点控件，按键由 onKeyDown 处理
        helpPanel = text(24, Color.WHITE);
        helpPanel.setBackgroundColor(0xF0202830);
        helpPanel.setPadding(dp(48), dp(32), dp(48), dp(32));
        helpPanel.setText(helpText());
        helpPanel.setVisibility(View.GONE);
        frame.addView(helpPanel, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER));

        setContentView(frame);
    }

    private TextView text(int sp, int color) {
        TextView tv = new TextView(this);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        tv.setTextColor(color);
        tv.setGravity(Gravity.CENTER);
        return tv;
    }

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density);
    }

    /** A16 按键说明（C6：菜单键就是遥控器上的齿轮键；没有信息键，不列）。 */
    static String helpText() {
        return "遥控器怎么用\n\n"
                + "等待时\n确认 / 菜单（齿轮）　打开这个说明　　返回　离开\n\n"
                + "投屏时\n确认 / 菜单（齿轮）　切换低延迟 / 高画质\n左右　切换画面填充\n上　看统计（简要 → 详细 → 关）\n"
                + "下　再看一次按键提示\n返回　先关统计，再按一次断开\n主页　离开并结束投屏\n\n"
                + "有别的手机请求投屏时\n确认　换成那台手机　　返回　拒绝\n\n"
                + "按返回、确认或菜单关闭";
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
        boolean helpOpen = helpPanel.getVisibility() == View.VISIBLE;
        WaitingPage.Action a = WaitingPage.decide(k, helpOpen, listenFailed());
        if (a == WaitingPage.Action.PASS) return super.onKeyDown(keyCode, event);
        if (event.getRepeatCount() != 0) return true;
        switch (a) {
            case OPEN_HELP:
                helpPanel.setVisibility(View.VISIBLE);
                break;
            case CLOSE_HELP:
                helpPanel.setVisibility(View.GONE);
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
        nameView.setText("电视名：" + DeviceInfo.deviceName(this));
        ArrayList<String> ips = DeviceInfo.ipv4Addresses();
        StringBuilder sb = new StringBuilder();
        if (ips.isEmpty()) {
            sb.append("未连接网络");
        } else {
            for (int i = 0; i < ips.size(); i++) {
                if (i > 0) sb.append("   ");
                sb.append(ips.get(i));
            }
            sb.append("  端口 ").append(Protocol.DEFAULT_PORT);
        }
        addrView.setText(sb.toString());
        String status;
        String detail = "";
        if (MirrorService.isListening()) {
            retrying = false;
            status = "● 等待手机连接";
        } else if (retrying && MirrorService.listenFailures() == failuresAtRetry) {
            status = "正在重试…";
        } else {
            retrying = false;
            String err = MirrorService.listenError();
            if (err.isEmpty()) {
                status = "正在启动服务…";
            } else {
                // A17：人话原因 + 按确认重试，原文收进小字
                status = WaitingPage.listenErrorText(err) + "　按确认键重试";
                detail = err;
            }
        }
        statusView.setText(status);
        detailView.setText(detail);
        detailView.setVisibility(detail.isEmpty() ? View.GONE : View.VISIBLE);
        guideView.setText(guideText());
    }

    /** A18：第一次（还没出过首帧）显示三步引导；之后显示「上次」一行。 */
    private String guideText() {
        String keys = "确认 / 菜单（齿轮）：遥控器怎么用";
        if (!CastHistory.everCast(this)) {
            return "第一次使用？三步就能投屏：\n"
                    + "1. 手机和电视连同一个网络\n"
                    + "2. 在手机上打开「镜投」，选择这台电视\n"
                    + "3. 点「开始投屏」，在手机上允许录屏\n"
                    + "（如果按键没反应，先按返回关掉屏保）\n\n" + keys;
        }
        CastHistory.Last last = CastHistory.last(this);
        String line = last.kind == null ? "在手机上打开「镜投」，选择这台电视即可投屏"
                : WaitingPage.lastLine(last.name, last.kind, last.endWallMs, System.currentTimeMillis(),
                TimeZone.getDefault());
        return line + "\n\n" + keys;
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
