package com.local.mirror.receiver;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

import com.local.mirror.proto.Discovery;
import com.local.mirror.proto.Protocol;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * 常驻前台服务：监听 TCP 27183（连接）和 UDP 27183（发现应答）。
 * 新连接握手成功后交给 {@link MirrorHub}，并拉起播放页。
 */
public class MirrorService extends Service implements MirrorHub.Listener {
    private static final String TAG = "MirrorService";
    private static final int NOTIFICATION_ID = 1;
    /** 建议手机端总码率上限（电视 2.4G 链路实测有效吞吐约 44Mbps，留余量）。 */
    static final long MAX_BITRATE = 24000000L;

    private static volatile boolean listening;
    private static volatile String listenError = "";

    private volatile boolean running;
    private ServerSocket serverSocket;
    private DatagramSocket udpSocket;
    private String deviceName;
    private String screen;
    private String decoders;

    static void start(Context ctx) {
        ctx.startService(new Intent(ctx, MirrorService.class));
    }

    static boolean isListening() {
        return listening;
    }

    static String listenError() {
        return listenError;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        deviceName = DeviceInfo.deviceName(this);
        screen = DeviceInfo.screen(this);
        decoders = DeviceInfo.decoders();
        Log.i(TAG, "服务启动 name=" + deviceName + " screen=" + screen + " decoders=" + decoders);
        startForeground(NOTIFICATION_ID, buildNotification());
        MirrorHub.addListener(this);
        running = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                tcpLoop();
            }
        }, "镜投-TCP监听").start();
        new Thread(new Runnable() {
            @Override
            public void run() {
                udpLoop();
            }
        }, "镜投-UDP发现").start();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "服务停止");
        running = false;
        MirrorHub.removeListener(this);
        closeQuietly(serverSocket);
        if (udpSocket != null) udpSocket.close();
        MirrorHub.disconnectCurrent("receiver_stopped");
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @SuppressWarnings("deprecation")
    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        int piFlags = android.os.Build.VERSION.SDK_INT >= 23 ? PendingIntent.FLAG_IMMUTABLE : 0;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, piFlags);
        Notification.Builder b = android.os.Build.VERSION.SDK_INT >= 26
                ? Api26.builderWithChannel(this) : new Notification.Builder(this);
        return b.setSmallIcon(R.drawable.ic_notify)
                .setContentTitle("镜投接收端")
                .setContentText("正在等待手机投屏，端口 " + Protocol.DEFAULT_PORT)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    /** API 26+ 才有的通知渠道，单独放一个类，避免 API 21 上类校验出问题。 */
    @android.annotation.TargetApi(26)
    private static final class Api26 {
        static Notification.Builder builderWithChannel(Context ctx) {
            android.app.NotificationManager nm =
                    (android.app.NotificationManager) ctx.getSystemService(NOTIFICATION_SERVICE);
            nm.createNotificationChannel(new android.app.NotificationChannel(
                    "mirror", "镜投接收端", android.app.NotificationManager.IMPORTANCE_LOW));
            return new Notification.Builder(ctx, "mirror");
        }
    }

    // ---------------- TCP ----------------

    private void tcpLoop() {
        while (running) {
            try {
                ServerSocket ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.setReceiveBufferSize(512 * 1024);
                ss.bind(new InetSocketAddress(Protocol.DEFAULT_PORT));
                serverSocket = ss;
                listening = true;
                listenError = "";
                Log.i(TAG, "TCP 监听 " + Protocol.DEFAULT_PORT);
                MirrorHub.notifyChanged();
                while (running) {
                    final Socket s = ss.accept();
                    new Thread(new Runnable() {
                        @Override
                        public void run() {
                            handleConnection(s);
                        }
                    }, "镜投-握手").start();
                }
            } catch (IOException e) {
                listening = false;
                if (!running) break;
                listenError = "监听失败：" + e.getMessage();
                Log.e(TAG, "TCP 监听出错，2 秒后重试", e);
                MirrorHub.notifyChanged();
                closeQuietly(serverSocket);
                sleepQuietly(2000);
            }
        }
        listening = false;
    }

    private void handleConnection(Socket s) {
        Session session = new Session(s);
        Log.i(TAG, "新连接 #" + session.id + " 来自 " + session.remote());
        try {
            session.handshake(deviceName, screen, decoders, MAX_BITRATE);
        } catch (IOException e) {
            Log.w(TAG, "#" + session.id + " 握手失败：" + e);
            try {
                s.close();
            } catch (IOException ignored) {
            }
            return;
        }
        Log.i(TAG, "#" + session.id + " 握手成功：" + session.senderName + " 模式=" + session.mode());
        MirrorHub.activate(session);
    }

    // ---------------- UDP 发现 ----------------

    private void udpLoop() {
        byte[] buf = new byte[1024];
        while (running) {
            try {
                DatagramSocket ds = new DatagramSocket(null);
                ds.setReuseAddress(true);
                ds.setBroadcast(true);
                ds.bind(new InetSocketAddress(Protocol.DISCOVERY_PORT));
                udpSocket = ds;
                Log.i(TAG, "UDP 发现监听 " + Protocol.DISCOVERY_PORT);
                byte[] resp = Discovery.buildResponse(deviceName, Protocol.DEFAULT_PORT);
                while (running) {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    ds.receive(p);
                    if (!Discovery.isRequest(p.getData(), p.getOffset(), p.getLength())) continue;
                    Log.i(TAG, "收到发现请求，来自 " + p.getAddress().getHostAddress() + ":" + p.getPort());
                    ds.send(new DatagramPacket(resp, resp.length, p.getAddress(), p.getPort()));
                }
            } catch (IOException e) {
                if (!running) break;
                Log.e(TAG, "UDP 发现出错，2 秒后重试", e);
                if (udpSocket != null) udpSocket.close();
                sleepQuietly(2000);
            }
        }
    }

    // ---------------- 连接事件：拉起/关闭播放页 ----------------

    @Override
    public void onSessionStarted(Session s) {
        Intent i = new Intent(this, PlayerActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(i);
    }

    @Override
    public void onSessionEnded(Session s, String reason) {
        // 播放页自己监听并回到等待页
    }

    @Override
    public void onVideoSize(int width, int height) {
    }

    @Override
    public void onChanged() {
    }

    private static void closeQuietly(ServerSocket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void onRecreateSurface() {
    }

    @Override
    public void onViewConfirmed(String fit) {
    }
}
