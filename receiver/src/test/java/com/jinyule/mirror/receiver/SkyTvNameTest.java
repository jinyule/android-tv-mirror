package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.Build;
import android.os.Parcel;

import com.jinyule.mirror.proto.Discovery;
import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.MessageReader;
import com.jinyule.mirror.proto.MessageWriter;
import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.TvLabel;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.android.controller.ServiceController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

import java.io.ByteArrayOutputStream;
import java.io.ObjectOutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 第 66 节：和假的厂商服务真的说一遍（说了什么、回答不对怎么办），再接上真的 {@link MirrorService} 和等待页，
 * 改名后三处都变。服务只听本机回环的临时端口。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21, 33}, qualifiers = "w1920dp-h1080dp-land-mdpi")
public class SkyTvNameTest {
    private static final ComponentName IPC =
            new ComponentName("com.tianci.ipc", "com.skyworth.tvos.ipcservice.SkyIPCService");

    /** 假的中转服务：回答写死，记下别人都叫它干了什么。 */
    private static final class FakeIpc extends Binder {
        final List<String> calls = Collections.synchronizedList(new ArrayList<String>());
        volatile int target = 7;
        volatile byte[] body;
        volatile byte[] raw;
        volatile CountDownLatch hang;

        @Override
        protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
            data.enforceInterface("com.skyworth.framework.skysdk.ipc.IIPCConnector");
            if (code == 5) {
                calls.add("查编号 " + data.readString());
                reply.writeNoException();
                reply.writeInt(target);
                return true;
            }
            int to = data.readInt();
            Parcel h = Parcel.obtain();
            byte[] header = data.createByteArray();
            h.unmarshall(header, 0, header.length);
            h.setDataPosition(0);
            h.readString();
            String uri = h.readString();
            String cmd = h.readString();
            h.recycle();
            calls.add(code + " 给 " + to + " " + cmd + " " + new String(data.createByteArray(), Protocol.UTF8) + " " + uri);
            try {
                if (hang != null) hang.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            reply.writeNoException();
            reply.writeByteArray(raw != null ? raw : body == null ? new byte[0] : answer(body, 3));
            return true;
        }
    }

    private static byte[] answer(byte[] body, int headerBytes) {
        Parcel p = Parcel.obtain();
        p.writeInt(headerBytes);
        p.writeByteArray(new byte[headerBytes]);
        p.writeInt(body == null ? 0 : body.length);
        p.writeByteArray(body);
        byte[] b = p.marshall();
        p.recycle();
        return b;
    }

    private static byte[] named(String encoded) {
        return ("@str:enable=true;current=" + encoded + ";name=TVNAME;start=1;type=SKY_CONFIG_INFO;end=2;").getBytes(Protocol.UTF8);
    }

    private final Application app = RuntimeEnvironment.getApplication();
    private final FakeIpc ipc = new FakeIpc();
    private final CountDownLatch release = new CountDownLatch(1);
    private MediaCheck oldMedia;
    private QrPairHub oldHub;
    private ServiceController<MirrorService> service;
    private ActivityController<MainActivity> page;

    @Before
    public void setUp() {
        TvOwnName.resetForTest();
        ipc.body = named("示例电视");
        Shadows.shadowOf(app).setComponentNameAndServiceForBindService(IPC, ipc);
    }

    @After
    public void tearDown() {
        release.countDown();
        if (page != null) page.pause().stop().destroy();
        if (service != null) {
            service.destroy();
            MirrorService.listenAtForTest(null, null);
            FixedNics.restore();
            MediaCheck.installForTest(oldMedia);
            QrPairHub.install(oldHub);
        }
        TvOwnName.resetForTest();
    }

    private void install(boolean system, boolean exported) {
        PackageInfo p = new PackageInfo();
        p.packageName = IPC.getPackageName();
        p.applicationInfo = new ApplicationInfo();
        p.applicationInfo.packageName = p.packageName;
        p.applicationInfo.flags = system ? ApplicationInfo.FLAG_SYSTEM : 0;
        ServiceInfo s = new ServiceInfo();
        s.packageName = p.packageName;
        s.name = IPC.getClassName();
        s.exported = exported;
        s.applicationInfo = p.applicationInfo;
        p.services = new ServiceInfo[] {s};
        Shadows.shadowOf(app.getPackageManager()).installPackage(p);
    }

    /** 在别的线程上读一次，主线程照常转。 */
    private String read(long advanceMs) throws Exception {
        final AtomicReference<Object> out = new AtomicReference<>();
        Thread t = new Thread(() -> {
            try {
                out.set(String.valueOf(SkyTvName.read(app)));
            } catch (Throwable e) {
                out.set(e);
            }
        });
        t.start();
        for (int i = 0; i < 500 && t.isAlive(); i++) {
            ShadowLooper.idleMainLooper(advanceMs, TimeUnit.MILLISECONDS);
            t.join(20);
        }
        assertFalse("没读完", t.isAlive());
        if (out.get() instanceof Throwable) throw new AssertionError((Throwable) out.get());
        return (String) out.get();
    }

    private int bound() {
        return Shadows.shadowOf(app).getBoundServiceConnections().size();
    }

    @Test
    public void asksOnlyForTheNameThenUnbinds() throws Exception {
        assertEquals("示例电视", read(0));
        assertEquals(2, ipc.calls.size());
        assertEquals("查编号 com.tianci.system", ipc.calls.get(0));
        assertEquals("3 给 7 TC_SYSTEM_CMD_GET_CONFIG TVNAME "
                + "tianci://com.tianci.system/com.tianci.system.SystemService?cmd=TC_SYSTEM_CMD_GET_CONFIG", ipc.calls.get(1));
        assertEquals("用完就解绑", 0, bound());
    }

    @Test
    public void notReadyOrWrongAnswerIsNothing() throws Exception {
        ipc.target = 0;
        assertEquals("null", read(0));
        assertEquals("对方没登记就不发命令", 1, ipc.calls.size());
        ipc.target = 7;
        ipc.body = null;
        assertEquals("null", read(0));
        // 没有正文、正文不是约定的样子、长得离谱
        ipc.raw = answer(null, 3);
        assertEquals("null", read(0));
        ipc.raw = answer("示例电视".getBytes(Protocol.UTF8), 3);
        assertEquals("null", read(0));
        ipc.raw = answer(named("示例电视"), 9000);
        assertEquals("null", read(0));
        ipc.raw = null;
        assertEquals(0, bound());
        Shadows.shadowOf(app).declareComponentUnbindable(IPC);
        assertEquals("null", read(0));
        assertEquals(0, bound());
    }

    /** 对方一直不回答：到时间先解绑。 */
    @Test(timeout = 30000)
    public void hungAnswerStillReleases() throws Exception {
        ipc.hang = release;
        Thread t = new Thread(() -> {
            try {
                SkyTvName.read(app);
            } catch (Exception ignored) {
                // 只看有没有解绑
            }
        });
        t.start();
        for (int i = 0; i < 500 && ipc.calls.size() < 2; i++) {
            ShadowLooper.idleMainLooper();
            Thread.sleep(10);
        }
        assertEquals(1, bound());
        ShadowLooper.idleMainLooper(SkyTvName.RELEASE_AFTER_MS, TimeUnit.MILLISECONDS);
        assertEquals(0, bound());
        release.countDown();
        t.join(5000);
        assertFalse(t.isAlive());
    }

    @Test
    public void parse() {
        assertEquals("示例电视", SkyTvName.parse(named("示例电视")));
        assertEquals("", SkyTvName.parse(named("")));
        assertEquals("a;b=c%d[e],%3B", SkyTvName.parse(named("a%3Bb%3Dc%25d%5Be%5D%2C%253B")));
        for (String bad : new String[] {"", "@str:", "@str:name=TVNAME;", "@str:current=示例;", "@str:name=OTHER;current=示例;",
                "name=TVNAME;current=示例;", "@str:;;=;name", "{\"current\":\"示例\"}"}) {
            assertNull(bad, SkyTvName.parse(bad.getBytes(Protocol.UTF8)));
        }
        assertNull(SkyTvName.parse(null));
    }

    @Test(timeout = 60000)
    public void onlySystemServiceCounts() {
        assertFalse("没有这个服务", SkyTvName.available(app));
        assertNull(TvOwnName.start(app));
        install(false, true);
        assertFalse("别的应用占了名字", SkyTvName.available(app));
        install(true, false);
        assertFalse(SkyTvName.available(app));
        install(true, true);
        assertTrue(SkyTvName.available(app));
    }

    private static Intent changed(String key) throws Exception {
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        ObjectOutputStream oo = new ObjectOutputStream(bo);
        oo.writeObject(key);
        oo.close();
        // 电视就是这么写的
        return new Intent(SkyTvName.ACTION_CHANGED).putExtra(SkyTvName.EXTRA_BODY, bo.toByteArray());
    }

    @Test
    public void onlyTheNameBroadcastCounts() throws Exception {
        assertTrue(SkyTvName.isNameChanged(changed("TVNAME")));
        assertFalse(SkyTvName.isNameChanged(changed("SKY_CFG_OTHER")));
        assertFalse(SkyTvName.isNameChanged(changed("TVNAME2")));
        assertFalse(SkyTvName.isNameChanged(new Intent(SkyTvName.ACTION_CHANGED)));
        assertFalse(SkyTvName.isNameChanged(new Intent(SkyTvName.ACTION_CHANGED).putExtra(SkyTvName.EXTRA_BODY, "TVNAME")));
        assertFalse(SkyTvName.isNameChanged(changed("TVNAME").setAction("other")));
        assertFalse(SkyTvName.isNameChanged(null));
    }

    // ---------------- 接上真的服务和等待页 ----------------

    private void up() throws Exception {
        MirrorHub.resetTakeoverForTest();
        oldHub = QrPairHub.get();
        QrPairHub.install(new QrPairHub(new QrPairHubTest.FakeEnv()));
        FixedNics.wifi();
        MediaCheck media = new MediaCheck(new MediaCheckTest.FakeClock(3_600_000));
        oldMedia = MediaCheck.installForTest(media);
        media.start(() -> "avc", () -> { });
        InetSocketAddress any = new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0);
        MirrorService.listenAtForTest(any, any);
        service = Robolectric.buildService(MirrorService.class).create();
        page = Robolectric.buildActivity(MainActivity.class).setup();
    }

    private void awaitOwnName(String want) throws Exception {
        for (int i = 0; i < 500 && !want.equals(TvOwnName.get(app)); i++) {
            ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS);
            Thread.sleep(10);
        }
        assertEquals(want, TvOwnName.get(app));
    }

    private <T> T awaitField(String name) throws Exception {
        T v = null;
        for (int i = 0; i < 200 && v == null; i++) {
            v = ReflectionHelpers.getField(service.get(), name);
            Thread.sleep(20);
        }
        return v;
    }

    private String discoveryName() throws Exception {
        DatagramSocket tv = awaitField("udpSocket");
        // 明确绑回环：不写的话偶尔会分到和「电视」一样的端口号，请求就绕回给自己了
        try (DatagramSocket s = new DatagramSocket(0, InetAddress.getByName("127.0.0.1"))) {
            s.setSoTimeout(5000);
            byte[] q = Discovery.buildRequest();
            s.send(new DatagramPacket(q, q.length, InetAddress.getByName("127.0.0.1"), tv.getLocalPort()));
            DatagramPacket p = new DatagramPacket(new byte[1500], 1500);
            s.receive(p);
            return Discovery.parseResponse(p.getData(), p.getOffset(), p.getLength()).get("name", "");
        }
    }

    /** 第一次来的手机，电视要先问，连接应答一样带名字。 */
    private String ackName() throws Exception {
        ServerSocket ss = awaitField("serverSocket");
        try (Socket s = new Socket("127.0.0.1", ss.getLocalPort())) {
            s.setSoTimeout(5000);
            MessageWriter w = new MessageWriter(s.getOutputStream());
            MessageReader r = new MessageReader(s.getInputStream());
            w.writePreamble();
            w.write(Message.kv(Protocol.HELLO, new KeyValues().put("proto", Protocol.VERSION).put("name", "测试手机")
                    .put("id", "tv-name-1")));
            r.readPreamble();
            Message m = r.read();
            assertEquals(Protocol.HELLO_ACK, m.type);
            return m.kv().get("name", "");
        }
    }

    private String pageName() {
        ShadowLooper.idleMainLooper(2100, TimeUnit.MILLISECONDS);
        StringBuilder sb = new StringBuilder();
        texts(((WaitingView) ReflectionHelpers.getField(page.get(), "view")).content, sb);
        return sb.toString();
    }

    private static void texts(android.view.View v, StringBuilder out) {
        if (v instanceof android.view.ViewGroup) {
            android.view.ViewGroup g = (android.view.ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) texts(g.getChildAt(i), out);
        } else if (v instanceof android.widget.TextView) {
            out.append(((android.widget.TextView) v).getText()).append('\n');
        }
    }

    private void everywhere(String name) throws Exception {
        assertEquals(name, discoveryName());
        assertEquals(name, ackName());
        String t = pageName();
        assertTrue(t, t.contains(name + "-" + TvLabel.code(DeviceInfo.tvId(app))));
    }

    @Test(timeout = 60000)
    public void renameReachesAllThreePlaces() throws Exception {
        install(true, true);
        up();
        awaitOwnName("示例电视");
        everywhere("示例电视");
        // 改名不惊动投屏：不发任何通知，播放页和正在投的手机都不知道
        AtomicInteger events = new AtomicInteger();
        MirrorHub.Listener l = (MirrorHub.Listener) java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[] {MirrorHub.Listener.class}, (p, m, a) -> {
                    if (m.getDeclaringClass() == MirrorHub.Listener.class) events.incrementAndGet();
                    return m.getName().equals("equals") ? (Object) (p == a[0]) : m.getName().equals("hashCode") ? (Object) 1 : null;
                });
        ShadowLooper.idleMainLooper();
        MirrorHub.addListener(l);
        try {
            // 等待页打开时补读的那一次先读完
            for (int i = 0; i < 200 && (ipc.calls.size() < 4 || readers() > 0); i++) {
                ShadowLooper.idleMainLooper(50, TimeUnit.MILLISECONDS);
                Thread.sleep(10);
            }
            ipc.body = named("新名字");
            int asked = ipc.calls.size();
            app.sendBroadcast(changed("SKY_CFG_OTHER"));
            ShadowLooper.idleMainLooper(3000, TimeUnit.MILLISECONDS);
            Thread.sleep(100);
            assertEquals("别的设置变了不去问", asked, ipc.calls.size());
            app.sendBroadcast(changed("TVNAME"));
            app.sendBroadcast(changed("TVNAME"));
            awaitOwnName("新名字");
            assertEquals("两条只问一次", asked + 2, ipc.calls.size());
            assertEquals(0, events.get());
        } finally {
            MirrorHub.removeListener(l);
        }
        everywhere("新名字");
    }

    /** 电视一直不回答：等待页、搜索、连接都照常，用原来的取法。 */
    @Test(timeout = 60000)
    public void hungTvDoesNotHoldAnythingUp() throws Exception {
        install(true, true);
        ipc.hang = release;
        up();
        for (int i = 0; i < 200 && ipc.calls.size() < 2; i++) {
            ShadowLooper.idleMainLooper();
            Thread.sleep(10);
        }
        assertEquals("已经在问了", 2, ipc.calls.size());
        everywhere(MODEL);
        app.sendBroadcast(changed("TVNAME"));
        ShadowLooper.idleMainLooper(60_000, TimeUnit.MILLISECONDS);
        assertEquals("卡着时不再多问", 2, ipc.calls.size());
        assertNull(TvOwnName.get(app));
    }

    /** 不是创维 / 酷开：什么都不绑、不听，名字照旧。 */
    @Test(timeout = 60000)
    public void otherTvsUnchanged() throws Exception {
        up();
        everywhere(MODEL);
        assertNull(ReflectionHelpers.getField(service.get(), "ownName"));
        assertTrue(ipc.calls.isEmpty());
        for (org.robolectric.shadows.ShadowApplication.Wrapper w : Shadows.shadowOf(app).getRegisteredReceivers()) {
            assertFalse(w.intentFilter.hasAction(SkyTvName.ACTION_CHANGED));
        }
    }

    @Test(timeout = 60000)
    public void stopsListeningWithTheService() throws Exception {
        install(true, true);
        up();
        awaitOwnName("示例电视");
        service.destroy();
        int asked = ipc.calls.size();
        app.sendBroadcast(changed("TVNAME"));
        ShadowLooper.idleMainLooper(5000, TimeUnit.MILLISECONDS);
        Thread.sleep(100);
        assertEquals(asked, ipc.calls.size());
        service = Robolectric.buildService(MirrorService.class).create();
        awaitOwnName("示例电视");
    }

    // ---------------- 进程重来、一直不回答、别的牌子 ----------------

    private static final String MODEL = (Build.MANUFACTURER + " " + Build.MODEL).trim();

    /** 镜投进程没了再起来：先开等待页，服务随后才建，和真的一样。 */
    private void restartProcess() throws Exception {
        page.pause().stop().destroy();
        page = null;
        service.destroy();
        TvOwnName.resetForTest();
        page = Robolectric.buildActivity(MainActivity.class).setup();
    }

    private String pageNow() {
        StringBuilder sb = new StringBuilder();
        texts(((WaitingView) ReflectionHelpers.getField(page.get(), "view")).content, sb);
        return sb.toString();
    }

    private String shown(String name) {
        return name + "-" + TvLabel.code(DeviceInfo.tvId(app));
    }

    private void startService() {
        service = Robolectric.buildService(MirrorService.class).create();
    }

    /** 上次读到过：第一屏、头几次应答就是它，一次型号都不出；读到新的再换。 */
    @Test(timeout = 60000)
    public void coldStartShowsTheLastNameFirst() throws Exception {
        install(true, true);
        up();
        awaitOwnName("示例电视");
        ipc.target = 0;
        restartProcess();
        String t = pageNow();
        assertTrue("第一屏：" + t, t.contains(shown("示例电视")) && !t.contains(shown(MODEL)));
        startService();
        everywhere("示例电视");
        // 一直连不上，重试完了也还是它
        ShadowLooper.idleMainLooper(10 * 60_000, TimeUnit.MILLISECONDS);
        everywhere("示例电视");
        ipc.target = 7;
        ipc.body = named("新名字");
        app.sendBroadcast(changed("TVNAME"));
        for (int i = 0; i < 300 && !"新名字".equals(discoveryName()); i++) {
            ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS);
            Thread.sleep(10);
        }
        everywhere("新名字");
        restartProcess();
        assertTrue(pageNow(), pageNow().contains(shown("新名字")));
        startService();
    }

    /** 存的坏了：当作没存过，不崩；读到新的盖掉。 */
    @Test(timeout = 60000)
    public void brokenSaveIsIgnoredAndReplaced() throws Exception {
        android.content.SharedPreferences sp = app.getSharedPreferences(TvOwnName.FILE, 0);
        sp.edit().putString("text", " \n\uD83D").commit();
        assertEquals(MODEL, DeviceInfo.deviceName(app));
        TvOwnName.resetForTest();
        sp.edit().remove("text").putInt("text", 7).commit();
        assertEquals(MODEL, DeviceInfo.deviceName(app));
        install(true, true);
        up();
        awaitOwnName("示例电视");
        for (int i = 0; i < 100 && !"示例电视".equals(sp.getAll().get("text")); i++) Thread.sleep(10);
        TvOwnName.resetForTest();
        assertEquals("示例电视", DeviceInfo.deviceName(app));
    }

    /** 明确说没有名字：存的也不要了，下次启动也不冒出来。 */
    @Test(timeout = 60000)
    public void clearedNameIsForgotten() throws Exception {
        install(true, true);
        up();
        awaitOwnName("示例电视");
        ipc.body = named("");
        app.sendBroadcast(changed("TVNAME"));
        for (int i = 0; i < 300 && !MODEL.equals(discoveryName()); i++) {
            ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS);
            Thread.sleep(10);
        }
        everywhere(MODEL);
        restartProcess();
        assertTrue(pageNow(), pageNow().contains(shown(MODEL)));
        startService();
    }

    private static int readers() {
        int n = 0;
        for (Thread t : Thread.getAllStackTraces().keySet()) if (t.isAlive() && t.getName().startsWith("镜投-读电视名")) n++;
        return n;
    }

    /** 电视一直不回答，服务重建多少次都只有一个线程卡着；很久以后电视说改名了，还能再问。 */
    @Test(timeout = 60000)
    public void hungTvKeepsOneThreadHoweverOftenRebuilt() throws Exception {
        install(true, true);
        ipc.hang = release;
        up();
        for (int i = 0; i < 200 && ipc.calls.size() < 2; i++) {
            ShadowLooper.idleMainLooper();
            Thread.sleep(10);
        }
        for (int i = 0; i < 5; i++) {
            service.destroy();
            startService();
            ShadowLooper.idleMainLooper(5_000, TimeUnit.MILLISECONDS);
            Thread.sleep(50);
        }
        assertEquals("只问过一次", 2, ipc.calls.size());
        assertEquals(1, readers());
        ShadowLooper.idleMainLooper(20 * 60_000, TimeUnit.MILLISECONDS);
        ipc.hang = null;
        app.sendBroadcast(changed("TVNAME"));
        for (int i = 0; i < 300 && !"示例电视".equals(discoveryName()); i++) {
            ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS);
            Thread.sleep(10);
        }
        assertEquals("示例电视", discoveryName());
    }

    private static Thread reader() {
        for (Thread t : Thread.getAllStackTraces().keySet()) if (t.isAlive() && t.getName().startsWith("镜投-读电视名")) return t;
        return null;
    }

    /**
     * 反复重建，每次都让读正好在重建到一半时回来：谁也不等谁，限时内都要结束。
     * 重建中途会去查有没有这个服务，就停在那里等读的线程走完，或者被锁挡住。
     */
    @Test(timeout = 60000)
    public void answerArrivingDuringRebuildNeverDeadlocks() throws Exception {
        install(true, true);
        final AtomicReference<Runnable> midway = new AtomicReference<>();
        android.content.Context ctx = new android.content.ContextWrapper(app) {
            @Override
            public android.content.Context getApplicationContext() {
                return this;
            }

            @Override
            public android.content.pm.PackageManager getPackageManager() {
                Runnable r = midway.getAndSet(null);
                if (r != null) r.run();
                return super.getPackageManager();
            }
        };
        for (int round = 0; round < 10; round++) {
            TvOwnName.resetForTest();
            ipc.calls.clear();
            CountDownLatch answer = new CountDownLatch(1);
            ipc.hang = answer;
            ipc.body = named("示例电视" + round);
            TvOwnName.start(ctx);
            for (int i = 0; i < 500 && ipc.calls.size() < 2; i++) {
                ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS);
                Thread.sleep(5);
            }
            assertEquals("正在读", 2, ipc.calls.size());
            midway.set(() -> {
                answer.countDown();
                try {
                    for (int i = 0; i < 600; i++) {
                        Thread t = reader();
                        if (t == null || t.getState() == Thread.State.BLOCKED) return;
                        Thread.sleep(5);
                    }
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
            });
            AtomicReference<TvOwnName> again = new AtomicReference<>();
            Thread rebuild = new Thread(() -> again.set(TvOwnName.start(ctx)), "重建");
            rebuild.setDaemon(true);
            rebuild.start();
            rebuild.join(5_000);
            assertFalse("第 " + round + " 次重建和读的线程互相等住了", rebuild.isAlive());
            for (int i = 0; i < 500 && reader() != null; i++) Thread.sleep(5);
            assertNull("读的线程也走完了", reader());
            assertEquals("示例电视" + round, TvOwnName.get(app));
            again.get().stop();
        }
    }

    /** 改名的广播没来（别的固件可能不一样）：从电视设置回到等待页也会重读。 */
    @Test(timeout = 60000)
    public void comingBackToThePageRereads() throws Exception {
        install(true, true);
        up();
        awaitOwnName("示例电视");
        ShadowLooper.idleMainLooper(5_000, TimeUnit.MILLISECONDS);
        page.pause();
        ipc.body = named("新名字");
        page.resume();
        for (int i = 0; i < 100 && !"新名字".equals(discoveryName()); i++) {
            ShadowLooper.idleMainLooper(20, TimeUnit.MILLISECONDS);
            Thread.sleep(10);
        }
        everywhere("新名字");
    }

    private void deviceName(String n) {
        android.provider.Settings.Global.putString(app.getContentResolver(), "device_name", n);
    }

    /** 别的牌子和 0.1.7 一样：写什么就显示什么，只去首尾空白。 */
    @Test
    public void otherBrandsShowDeviceNameAsBefore() {
        String longName = "A Very Long Television Name 0123456789";
        for (String n : new String[] {Build.MODEL, MODEL, longName, "未命名", "Untitled", "Living Room 1_0000", "a  b"}) {
            deviceName(" " + n + " ");
            assertEquals(n, DeviceInfo.deviceName(app));
        }
        for (String n : new String[] {null, "", "  "}) {
            deviceName(n);
            assertEquals(MODEL, DeviceInfo.deviceName(app));
        }
    }

    /** 创维 / 酷开还没读到本机名称时：只有系统自动填的那种不算，别的照旧。 */
    @Test
    public void onlyTheAutoNameIsSkippedOnSkyTvs() {
        install(true, true);
        for (String n : new String[] {"Living Room 1_0", "Living Room 1_0000"}) {
            deviceName(n);
            assertEquals(MODEL, DeviceInfo.deviceName(app));
        }
        for (String n : new String[] {Build.MODEL, "Living Room 1_", "Living Room 1_00000", "Living Room", "Untitled"}) {
            deviceName(n);
            assertEquals(n, DeviceInfo.deviceName(app));
        }
    }
}
