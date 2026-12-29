package com.jinyule.mirror.receiver;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import android.util.Log;

import com.jinyule.mirror.proto.Discovery;
import com.jinyule.mirror.proto.MessageReader;
import com.jinyule.mirror.proto.Protocol;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.Semaphore;

/**
 * 常驻前台服务：监听 TCP 27183（连接）和 UDP 27183（发现应答）。
 * 新连接握手成功后交给 {@link MirrorHub}，并拉起播放页；首条是 PAIR_QR 的二维码配对连接交给 {@link QrPairHub}
 * （DESIGN-qr-pairing §7.2）。
 */
public class MirrorService extends Service implements MirrorHub.Listener {
    private static final String TAG = "MirrorService";
    private static final int NOTIFICATION_ID = 1;
    /** 建议手机端总码率上限（电视 2.4G 链路实测有效吞吐约 44Mbps，留余量）。 */
    static final long MAX_BITRATE = 24000000L;

    private static volatile boolean listening;
    /** 服务起来了，还没到开始监听那一步（在等解码器清单）。等待页这时照常出二维码。 */
    private static volatile boolean starting;
    private static volatile String listenError = "";
    /** 每次监听失败加一（A17：界面据此知道「重试之后仍失败」）。 */
    private static volatile int listenFailures;
    /** A17：立即重试——打断监听失败后的 2 秒等待。 */
    private static final Object retryLock = new Object();
    private static boolean retryNow;

    /** 监听哪里。只有单测改：换成本机回环的临时端口，不占真端口，也不在局域网里冒充电视。 */
    private static volatile InetSocketAddress tcpAddr = new InetSocketAddress(Protocol.DEFAULT_PORT);
    private static volatile InetSocketAddress udpAddr = new InetSocketAddress(Protocol.DISCOVERY_PORT);

    private volatile boolean running;
    private volatile ServerSocket serverSocket;
    private volatile DatagramSocket udpSocket;
    /** 名字以外的都不变；要名字时用 {@link #identity}。 */
    private TvIdentity tv;
    /** 读电视设置里的本机名称；两个入口都没有的电视上是 null。 */
    private TvOwnName ownName;

    static void start(Context ctx) {
        ctx.startService(new Intent(ctx, MirrorService.class));
    }

    /** 单测用；传 null 恢复成真端口。 */
    static void listenAtForTest(InetSocketAddress tcp, InetSocketAddress udp) {
        tcpAddr = tcp != null ? tcp : new InetSocketAddress(Protocol.DEFAULT_PORT);
        udpAddr = udp != null ? udp : new InetSocketAddress(Protocol.DISCOVERY_PORT);
    }

    static boolean isListening() {
        return listening;
    }

    static boolean isStarting() {
        return starting;
    }

    static String listenError() {
        return listenError;
    }

    static int listenFailures() {
        return listenFailures;
    }

    /**
     * A17：等待页上按确认重试。服务不在了就重新拉起；在的话打断 2 秒等待，立即重新绑定端口。
     * 自动重试（每 2 秒）保留。
     */
    static void retryListenNow(Context ctx) {
        start(ctx);
        synchronized (retryLock) {
            retryNow = true;
            retryLock.notifyAll();
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        if (BuildConfig.DEBUG) MirrorHub.setFilesDir(getFilesDir()); // 仅调试 PCM 录制使用
        // 二维码配对（DESIGN-qr-pairing §7）：二维码页在清单里注册了才宣称 pairQr=1、接受 PAIR_QR
        boolean pairQr = QrPairEnv.uiAvailable(this);
        if (pairQr && QrPairHub.get() == null) QrPairHub.install(new QrPairHub(new QrPairEnv(this)));
        // 解码器清单另外读：系统媒体服务死锁时读不回来，不能占主线程（第 58 节）
        starting = true;
        listenError = "";
        startMediaCheck();
        tv = new TvIdentity(DeviceInfo.deviceName(this), DeviceInfo.screen(this), "", DeviceInfo.tvId(this), pairQr);
        MirrorHub.useTrustStore(new TrustStore(new TextStorage.Prefs(this, "trusted_phones"), tv.tvId));
        DiscoveryScans.get().attach(new TextStorage.Prefs(this, "discovery_tokens"));
        Log.i(TAG, "服务启动 screen=" + tv.screen + " tvId=" + tv.tvId
                + " pairQr=" + pairQr);
        startForeground(NOTIFICATION_ID, buildNotification());
        ownName = TvOwnName.start(this);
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
        MirrorHub.notifyChanged();
    }

    /** 带上现在的电视名：和等待页同一个来源，改名后下一次应答就是新的（第 67 节）。 */
    private TvIdentity identity() {
        return tv.withName(DeviceInfo.deviceName(this));
    }

    private void startMediaCheck() {
        final int flags = getApplicationInfo().flags;
        MediaCheck.get().start(new MediaCheck.Source() {
            @Override
            public String read() throws Exception {
                if (!BuildConfig.DEBUG) return DeviceInfo.decoders();
                long delay = DebugExtras.mediaDelayMs(flags, VideoPipeline.sysProp(DebugExtras.PROP_MEDIA));
                if (delay != 0) Log.w(TAG, "调试：假装读不到解码器清单 " + (delay < 0 ? "（一直）" : delay + "ms"));
                if (delay > 0) Thread.sleep(delay);
                while (delay < 0) {
                    Thread.sleep(500);
                    delay = DebugExtras.mediaDelayMs(flags, VideoPipeline.sysProp(DebugExtras.PROP_MEDIA));
                }
                return DeviceInfo.decoders();
            }
        }, new Runnable() {
            @Override
            public void run() {
                MirrorHub.notifyChanged();
            }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        Log.i(TAG, "服务停止");
        running = false;
        starting = false;
        if (ownName != null) ownName.stop();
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
                .setContentText("正在等待手机投屏")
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

    /** 同时在握手的连接最多这么多个，超出直接关（DESIGN 第 7 节"27183 端口的防护"）。 */
    static final int MAX_HANDSHAKES = 4;
    private final Semaphore handshakeSlots = new Semaphore(MAX_HANDSHAKES);

    private void tcpLoop() {
        // 没读完解码器清单不接手机：这时来投，卡住的电视会黑着。手机这边看到的是「接收端还没启动」，会自己再试
        try {
            MediaCheck.get().awaitSettled();
        } catch (InterruptedException e) {
            return;
        }
        // 等的时候服务停了：别再往下走，免得把新服务的监听标志盖掉
        if (!running) return;
        while (running) {
            ServerSocket ss = null;
            try {
                ss = new ServerSocket();
                ss.setReuseAddress(true);
                ss.setReceiveBufferSize(512 * 1024);
                ss.bind(tcpAddr);
                serverSocket = ss;
                listening = true;
                starting = false;
                listenError = "";
                synchronized (retryLock) {
                    retryNow = false;
                }
                Log.i(TAG, "TCP 监听 " + ss.getLocalPort());
                MirrorHub.notifyChanged();
                while (running) {
                    final Socket s = ss.accept();
                    if (!handshakeSlots.tryAcquire()) {
                        Log.w(TAG, "同时握手的连接已有 " + MAX_HANDSHAKES + " 个，拒绝来自 "
                                + s.getInetAddress().getHostAddress() + " 的新连接");
                        closeQuietly(s);
                        continue;
                    }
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
                starting = false;
                listenError = "监听失败：" + e.getMessage();
                listenFailures++;
                Log.e(TAG, "TCP 监听 " + tcpAddr.getPort() + " 出错，2 秒后重试", e);
                MirrorHub.notifyChanged();
                // 关本次新建的 ss（bind 失败时它还没赋给 serverSocket，以前会泄漏）
                closeQuietly(ss);
                if (serverSocket == ss) serverSocket = null;
                waitForRetry(2000);
            }
        }
        listening = false;
    }

    /** 监听失败后等 ms 毫秒再重试；等待页按了「重试」（{@link #retryListenNow}）就立即返回。 */
    private static void waitForRetry(long ms) {
        long deadline = System.currentTimeMillis() + ms;
        synchronized (retryLock) {
            while (!retryNow) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) break;
                try {
                    retryLock.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (retryNow) Log.i(TAG, "等待页要求立即重试监听");
            retryNow = false;
        }
    }

    /**
     * 握手线程：读 HELLO，按"换手机要在电视上确认"决定接受/要确认/拒绝（{@link MirrorHub#admit}），接受则接管当前会话。
     * 任何异常（含 OutOfMemoryError）都只关这一条连接，不能让进程崩溃。
     */
    private void handleConnection(Socket s) {
        Session session = null;
        boolean admitted = false;
        try {
            session = new Session(s);
            Log.i(TAG, "新连接 #" + session.id + " 来自 " + session.remote());
            session.readHello(tv.pairQr && QrPairHub.get() != null);
            if (session.isPairQr()) {
                // 二维码配对连接：交给 QrPairHub 的单独读线程，释放握手槽位（finally），不进 admit、不拉起播放页
                acceptPairQr(session, s);
                return;
            }
            if (session.isCancelRequest()) {
                // P8：来取消换手机请求的连接，处理完直接关
                MirrorHub.cancelRequest(session);
                closeQuietly(s);
                return;
            }
            if (session.proto() != Protocol.VERSION) {
                session.rejectHello(identity(), MAX_BITRATE, "协议版本不支持: " + session.proto());
                throw new MessageReader.ProtocolException("协议版本不符 " + session.proto());
            }
            MediaCheck media = MediaCheck.get();
            String decoders = media.decodersIfReady();
            if (decoders == null) {
                Log.w(TAG, "#" + session.id + " " + session.senderName + " 不接：电视的播放功能卡住了");
                session.rejectMediaStuck(identity().withDecoders(DeviceInfo.DEFAULT_DECODERS), MAX_BITRATE);
                closeQuietly(s);
                // 等待页可能已经变暗：叫醒它，让人看到怎么办
                if (media.refused()) MirrorHub.notifyChanged();
                return;
            }
            TvIdentity tv = identity().withDecoders(decoders);
            TakeoverPolicy.Decision d = MirrorHub.admit(session);
            if (!d.accepted()) {
                Log.i(TAG, "#" + session.id + " " + session.senderName + " 暂不接受：" + d);
                // A15：denied 写出没有异常即视为送达，清掉「空闲时也拒绝」标记（写出失败抛异常，标记保留）
                MirrorHub.reject(session, tv, MAX_BITRATE, d);
                // P8：手机在等 HELLO_ACK 时已经取消（同一连接上发来了 BYE）
                if (session.byeAlreadySent()) MirrorHub.cancelRequest(session);
                closeQuietly(s);
                return;
            }
            admitted = true;
            session.acceptHello(tv, MAX_BITRATE);
        } catch (IOException e) {
            failHandshake(session, s, admitted, e.toString());
            return;
        } catch (RuntimeException e) {
            Log.e(TAG, "握手线程异常", e);
            failHandshake(session, s, admitted, e.toString());
            return;
        } catch (OutOfMemoryError e) {
            failHandshake(session, s, admitted, "内存不足");
            return;
        } finally {
            handshakeSlots.release();
        }
        Log.i(TAG, "#" + session.id + " 握手成功：" + session.senderName + " 模式=" + session.mode());
        try {
            // 接管/启动管线也可能抛异常（Fable 复检 N2）：只关这一条连接，activate 自己会让出待接管槽位
            MirrorHub.activate(session);
        } catch (RuntimeException e) {
            Log.e(TAG, "#" + session.id + " 启动失败", e);
            session.close("启动失败：" + e, true);
        } catch (OutOfMemoryError e) {
            Log.e(TAG, "#" + session.id + " 启动失败：内存不足");
            session.close("启动失败：内存不足", true);
        }
    }

    /** 同时最多 2 条二维码连接，多出来的直接关（§7.4）。 */
    private static void acceptPairQr(Session session, Socket s) {
        QrPairHub hub = QrPairHub.get();
        if (hub == null || !hub.openChannel()) {
            Log.w(TAG, "#" + session.id + " 二维码连接已满，直接关");
            closeQuietly(s);
            return;
        }
        session.newPairQrChannel(hub).start();
    }

    private static void failHandshake(Session session, Socket s, boolean admitted, String why) {
        Log.w(TAG, (session == null ? "" : "#" + session.id + " ") + "握手失败：" + why);
        if (admitted) MirrorHub.cancelAdmit(session);
        closeQuietly(s);
    }

    // ---------------- UDP 发现 ----------------

    private void udpLoop() {
        byte[] buf = new byte[1024];
        while (running) {
            try {
                DatagramSocket ds = new DatagramSocket(null);
                ds.setReuseAddress(true);
                ds.setBroadcast(true);
                ds.bind(udpAddr);
                udpSocket = ds;
                Log.i(TAG, "UDP 发现监听 " + ds.getLocalPort());
                while (running) {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    ds.receive(p);
                    if (!Discovery.isRequest(p.getData(), p.getOffset(), p.getLength())) continue;
                    Log.i(TAG, "收到发现请求，来自 " + p.getAddress().getHostAddress() + ":" + p.getPort());
                    byte[] resp = Discovery.buildResponse(identity().name, Protocol.DEFAULT_PORT, tv.tvId, tv.pairQr);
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
    public void onSessionEnded(Session s, EndReason reason) {
        // 播放页自己监听并回到等待页；这里只记 A18 的「上次」
        CastHistory.recordEnd(this, TakeoverPolicy.sanitizeName(s.senderName, ""), reason, System.currentTimeMillis());
    }

    @Override
    public void onFirstFrame(Session s) {
        // A18：第一次出首帧后才算「投过」
        CastHistory.markEverCast(this);
    }

    @Override
    public void onModeConfirmed(String mode) {
    }

    @Override
    public void onVideoSize(int width, int height) {
    }

    @Override
    public void onChanged() {
    }

    private static void closeQuietly(java.io.Closeable s) {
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
    public void onNewPlayer() {
    }

    @Override
    public void onRecreateSurface() {
    }

    @Override
    public void onViewConfirmed(String fit) {
    }

    @Override
    public void onTakeoverPrompt(String name) {
        // 换手机的提示由播放页显示；第一次来访时没有播放页，拉起确认页
        FirstVisitActivity.showIfNeeded(this);
    }
}
