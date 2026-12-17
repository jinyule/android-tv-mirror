package com.local.mirror.receiver;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.os.Handler;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.local.mirror.proto.Protocol;

import java.util.ArrayList;

/** 等待页：显示设备名、本机 IP、端口和状态。有连接时跳到播放页。 */
public class MainActivity extends Activity implements MirrorHub.Listener {
    private final Handler handler = new Handler();
    private TextView nameView;
    private TextView addrView;
    private TextView statusView;
    private boolean resumed;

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

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(0xFF101820);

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

        TextView hint = text(20, 0xFF9FB3C8);
        hint.setPadding(0, dp(40), 0, 0);
        hint.setText("在手机上打开「镜投」，选择这台电视，或手动输入上面的 IP 地址\n"
                + "播放时：确认键/菜单键 切换低延迟/高画质，上键/信息键 显示统计，返回键 断开");
        root.addView(hint);

        setContentView(root);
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
        if (!MirrorService.isListening()) {
            String err = MirrorService.listenError();
            status = err.isEmpty() ? "正在启动服务…" : err;
        } else {
            status = "● 等待手机连接";
            String last = MirrorHub.lastEndReason();
            if (!last.isEmpty()) status += "（上次断开：" + last + "）";
        }
        statusView.setText(status);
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
    public void onSessionEnded(Session s, String reason) {
        if (resumed) refresh();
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
