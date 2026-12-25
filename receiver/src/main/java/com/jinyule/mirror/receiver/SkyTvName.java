package com.jinyule.mirror.receiver;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentProviderClient;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;

import java.nio.charset.Charset;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 读创维 / 酷开电视设置里的「本机名称」（BEHAVIOR-SPEC 第 67 节）。名字在系统应用的私有文件里，只能去问：老系统经厂商的中转服务，
 * 新系统没有中转服务，直接问系统应用的内容提供者。有中转服务就只用它。
 *
 * <p><b>只许读电视名。</b>两个入口都不只能读名字，所以命令、方法、参数都写死成常量，不留能传别的内容进来的口子；
 * 以后也不要往这里加。用完马上放开。这是厂商内部接口，没有公开文档：不对就当没有。
 */
final class SkyTvName {
    private static final String IPC_PACKAGE = "com.tianci.ipc";
    private static final String IPC_SERVICE = "com.skyworth.tvos.ipcservice.SkyIPCService";
    private static final String IPC_DESCRIPTOR = "com.skyworth.framework.skysdk.ipc.IIPCConnector";
    /** 中转服务的两个调用：转给对方并等回答；按包名查对方的编号。 */
    private static final int TX_SEND_WITH_ACK = 3;
    private static final int TX_GET_TARGET_ID = 5;

    private static final String SYSTEM_PACKAGE = "com.tianci.system";
    private static final String CMD_GET = "TC_SYSTEM_CMD_GET_CONFIG";
    private static final String KEY = "TVNAME";

    /** 新系统的入口，在 {@link #SYSTEM_PACKAGE} 里。附加内容一律不带。 */
    private static final String PROVIDER = "com.tianci.provider";
    private static final String PROVIDER_METHOD = "COMMON";
    private static final String PROVIDER_ARG = "get_tv_name";
    private static final String PROVIDER_RESULT = "ret";

    /** 老系统的设置变了就发的广播，谁都能发：只当「该重读了」的信号。 */
    static final String ACTION_CHANGED = "com.skyworth.tianci.servicebroadcast";
    static final String EXTRA_BODY = "cmdbody";
    /** 新系统改名后发的，同样谁都能发。里面带着新名字，不看也不用。 */
    static final String ACTION_NAME_CHANGED = "TVNAME_CHANGE";

    static final long CONNECT_TIMEOUT_MS = 5_000;
    /** 对方一直不回答时，到这时候也先放开。 */
    static final long RELEASE_AFTER_MS = 10_000;
    /** 正常的回答一两百字节。 */
    private static final int MAX_ANSWER_BYTES = 8 * 1024;
    /** 提供者直接回名字，比这还长的不对。 */
    private static final int MAX_ANSWER_CHARS = 1024;

    private static final Charset UTF_8 = Charset.forName("UTF-8");
    /** 「TVNAME 变了」的广播内容：Java 序列化的字符串。整段比对，不反序列化外面来的东西。 */
    private static final byte[] CHANGED_BODY = changedBody();

    private SkyTvName() {}

    /** 这台电视能不能问到名字。只认系统自带的，别的应用占了这个名字不算。 */
    static boolean available(Context ctx) {
        return hasService(ctx) || hasProvider(ctx);
    }

    /** 老系统的中转服务。 */
    private static boolean hasService(Context ctx) {
        try {
            ServiceInfo si = ctx.getPackageManager().getServiceInfo(component(), 0);
            return si.exported && (si.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** 新系统的提供者。谁都能注册这个名字，所以包名也要对。 */
    private static boolean hasProvider(Context ctx) {
        try {
            ProviderInfo pi = ctx.getPackageManager().resolveContentProvider(PROVIDER, 0);
            return pi != null && pi.exported && SYSTEM_PACKAGE.equals(pi.packageName)
                    && (pi.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static ComponentName component() {
        return new ComponentName(IPC_PACKAGE, IPC_SERVICE);
    }

    /**
     * 问一次，会等，不能在主线程上调。
     *
     * @return 电视回答的名字，原样没清理；没连上、对方没准备好、回答不对都是 null
     */
    static String read(Context ctx) throws Exception {
        if (hasService(ctx)) return readService(ctx);
        return hasProvider(ctx) ? readProvider(ctx) : null;
    }

    private static String readProvider(Context ctx) throws Exception {
        // 用 unstable 的：对方进程没了只是这次读不到；用普通的，系统会把镜投一起杀掉
        final ContentProviderClient client = ctx.getContentResolver().acquireUnstableContentProviderClient(PROVIDER);
        if (client == null) return null;
        final AtomicBoolean released = new AtomicBoolean();
        final Runnable release = new Runnable() {
            @Override
            public void run() {
                if (released.compareAndSet(false, true)) client.release();
            }
        };
        Handler main = new Handler(Looper.getMainLooper());
        main.postDelayed(release, RELEASE_AFTER_MS);
        try {
            Bundle answer = client.call(PROVIDER_METHOD, PROVIDER_ARG, null);
            String name = answer == null ? null : answer.getString(PROVIDER_RESULT);
            return name == null || name.length() > MAX_ANSWER_CHARS ? null : name;
        } finally {
            main.removeCallbacks(release);
            release.run();
        }
    }

    private static String readService(final Context ctx) throws Exception {
        final IBinder[] got = new IBinder[1];
        final CountDownLatch connected = new CountDownLatch(1);
        final ServiceConnection conn = new ServiceConnection() {
            @Override
            public void onServiceConnected(ComponentName name, IBinder service) {
                got[0] = service;
                connected.countDown();
            }

            @Override
            public void onServiceDisconnected(ComponentName name) {
            }
        };
        final AtomicBoolean released = new AtomicBoolean();
        final Runnable release = new Runnable() {
            @Override
            public void run() {
                if (!released.compareAndSet(false, true)) return;
                try {
                    ctx.unbindService(conn);
                } catch (RuntimeException ignored) {
                    // 没绑上
                }
            }
        };
        Handler main = new Handler(Looper.getMainLooper());
        main.postDelayed(release, RELEASE_AFTER_MS);
        try {
            // 不带 BIND_AUTO_CREATE：服务还没起来就算没准备好，不替电视提前拉起它
            if (!ctx.bindService(new Intent().setComponent(component()), conn, 0)) return null;
            if (!connected.await(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS) || got[0] == null) return null;
            return ask(got[0], ctx.getPackageName());
        } finally {
            main.removeCallbacks(release);
            release.run();
        }
    }

    private static String ask(IBinder ipc, String self) throws Exception {
        int target;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IPC_DESCRIPTOR);
            data.writeString(SYSTEM_PACKAGE);
            if (!ipc.transact(TX_GET_TARGET_ID, data, reply, 0)) return null;
            reply.readException();
            target = reply.readInt();
        } finally {
            reply.recycle();
            data.recycle();
        }
        // 0：系统服务还没来登记（刚开机）
        if (target == 0) return null;
        data = Parcel.obtain();
        reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(IPC_DESCRIPTOR);
            data.writeInt(target);
            data.writeByteArray(header(self));
            data.writeByteArray(KEY.getBytes(UTF_8));
            if (!ipc.transact(TX_SEND_WITH_ACK, data, reply, 0)) return null;
            reply.readException();
            return parse(body(reply.createByteArray()));
        } finally {
            reply.recycle();
            data.recycle();
        }
    }

    /** 命令头：从哪来、到哪去、命令、优先级、编号、要不要另外回执、要不要顶掉同名命令、来源编号、回执编号。 */
    private static byte[] header(String self) {
        Parcel p = Parcel.obtain();
        try {
            p.writeString("tianci://" + self + "/MirrorService");
            p.writeString("tianci://" + SYSTEM_PACKAGE + "/com.tianci.system.SystemService?cmd=" + CMD_GET);
            p.writeString(CMD_GET);
            p.writeString("MID");
            p.writeString("");
            p.writeByte((byte) 0);
            p.writeByte((byte) 0);
            p.writeString("0");
            p.writeString("");
            return p.marshall();
        } finally {
            p.recycle();
        }
    }

    /** 回答是「长度、头、长度、正文」，只要正文。 */
    static byte[] body(byte[] answer) {
        if (answer == null || answer.length == 0 || answer.length > MAX_ANSWER_BYTES) return null;
        Parcel p = Parcel.obtain();
        try {
            p.unmarshall(answer, 0, answer.length);
            p.setDataPosition(0);
            p.readInt();
            p.createByteArray();
            p.readInt();
            return p.createByteArray();
        } catch (RuntimeException e) {
            return null;
        } finally {
            p.recycle();
        }
    }

    /** 正文形如 {@code @str:name=TVNAME;current=示例电视;…}，值里的特殊字符换成了 %XX。不是这个样子就返回 null。 */
    static String parse(byte[] body) {
        if (body == null) return null;
        String s = new String(body, UTF_8);
        if (!s.startsWith("@str:")) return null;
        String name = null;
        String current = null;
        for (String pair : s.substring(5).split(";")) {
            int eq = pair.indexOf('=');
            if (eq < 0) continue;
            String k = pair.substring(0, eq).trim();
            if ("name".equals(k)) name = decode(pair.substring(eq + 1));
            else if ("current".equals(k)) current = decode(pair.substring(eq + 1));
        }
        return KEY.equals(name) ? current : null;
    }

    /** 和电视那边的写法对应：% 要最后换回来。 */
    private static String decode(String v) {
        return v.replace("%3D", "=").replace("%3B", ";").replace("%5D", "]").replace("%2C", ",")
                .replace("%5B", "[").replace("%25", "%");
    }

    /** 这条广播说的是不是电视名变了。 */
    static boolean isNameChanged(Intent i) {
        if (i == null) return false;
        if (ACTION_NAME_CHANGED.equals(i.getAction())) return true;
        if (!ACTION_CHANGED.equals(i.getAction())) return false;
        try {
            return Arrays.equals(CHANGED_BODY, i.getByteArrayExtra(EXTRA_BODY));
        } catch (RuntimeException e) {
            return false;
        }
    }

    static byte[] changedBody() {
        byte[] key = KEY.getBytes(UTF_8);
        byte[] b = new byte[7 + key.length];
        b[0] = (byte) 0xAC;
        b[1] = (byte) 0xED;
        b[3] = 5;
        b[4] = 0x74;
        b[6] = (byte) key.length;
        System.arraycopy(key, 0, b, 7, key.length);
        return b;
    }

    @SuppressLint("UnspecifiedRegisterReceiverFlag") // 老系统没有这个标记，动态注册的本来就对外开放
    static void register(Context ctx, BroadcastReceiver r) {
        IntentFilter f = new IntentFilter(ACTION_CHANGED);
        f.addAction(ACTION_NAME_CHANGED);
        if (Build.VERSION.SDK_INT >= 33) Api33.register(ctx, r, f);
        else ctx.registerReceiver(r, f);
    }

    /** 广播是电视的系统应用发的，不是本应用发的，要声明对外开放。 */
    @SuppressLint("NewApi") // 只在 33 及以上才进来
    private static final class Api33 {
        static void register(Context ctx, BroadcastReceiver r, IntentFilter f) {
            ctx.registerReceiver(r, f, Context.RECEIVER_EXPORTED);
        }
    }
}
