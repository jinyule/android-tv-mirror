/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）app/src/main/java/com/wangzan101/mika/cap/phone/shell/HelperProcess.kt
 * 和 app/src/main/java/com/wangzan101/mika/cap/phone/shell/ShellContext.kt@c1d5ff108，Kotlin→Java。
 * 删去/改动：删去 root 降权重起（relaunchAsShell，POC 遇到 root 直接退出）、无障碍恢复与「拉起 App」策略（HelperRestorePolicy/RestoreWish）、
 * 静音恢复和 releaseAll（镜投的收尾由 VdShellService 自己做）；特权服务换成镜投的 VdShellService，
 * 它的 Context 改用 system context 的 createPackageContext 得到的镜投包 Context；自建 ActivityThread 时不再预填
 * mBoundApplication（由 ShellEnv 填）；日志改中文、每一步都打，文件队列仅在 debug 构建启用。
 *
 * Mika
 * Copyright 2026 wangzan101
 *
 * Portions adapted from scrcpy (https://github.com/Genymobile/scrcpy): Copyright (C) 2018 Genymobile; Copyright (C) 2018-2024 Romain Vimont
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.jinyule.mirror.sender.vd;

import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.content.AttributionSource;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;
import android.os.UserHandle;

import com.jinyule.mirror.sender.BuildConfig;
import com.jinyule.mirror.sender.LogFile;


import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/**
 * 内置 shell 助手进程的入口。镜投经本机无线调试（adbd 的 exec: 服务）以 shell 身份启动它：
 * {@code CLASSPATH=<base.apk> setsid app_process /system/bin --nice-name=<包名>:vdhelper com.jinyule.mirror.sender.vd.VdHelperMain <包名> <镜投 uid> <签名指纹>}，
 * 一次性口令从标准输入读一行（见 {@link VdHelperHandoff#command}）。
 *
 * <p>特权逻辑全在 {@link VdShellService}；这里只负责把它的 Binder 经 {@link VdHelperProvider} 交给镜投，
 * 并且在镜投进程结束后不退出：等镜投的 uid 再出现时用 resume 口令重新交接。
 *
 * <p>常驻（设计决策 9）：VdShellService 以常驻模式构造，镜投主进程死了只按 StopPlan 收尾（暂停、释放虚拟屏、撤音频
 * 策略）、清掉回调，进程留着；镜投再起来时用 resume 口令重新交接（镜投那边核对口令、uid、pid、APK，这边先核对签名）。
 */
public final class VdHelperMain {
    static final String TAG = "镜投.助手";
    private static final long[] RETRY_DELAYS_MS = {0, 1_000, 3_000, 10_000};
    /** 镜投死后多久复查一次它的 uid（集成检视 A4）。 */
    static final long RECHECK_AFTER_DEATH_MS = 500;

    /** uid 现在这个状态算不算「镜投进程在」（在就该重新交接）。查不到（null）不算。 */
    static boolean redeliverAfterDeath(Integer importance) {
        return importance != null && importance > 0
                && importance != ActivityManager.RunningAppProcessInfo.IMPORTANCE_GONE;
    }

    private VdHelperMain() {
    }

    /** Looper.prepareMainLooper 自 API 30 标为弃用，但裸 app_process 里没有别人替我们建主线程 Looper。 */
    @SuppressWarnings("deprecation")
    public static void main(String[] args) {
        VdHelperHandoff.Args a = VdHelperHandoff.parseArgs(args);
        // 先排队、拿到包信息再决定写不写（只 debug 构建写）；logcat 照常
        LogFile logFile = !BuildConfig.DEBUG || a == null ? null
                : HelperLogFile.begin(HelperLogFile.DIR, a.packageName, Process.myPid(), System.currentTimeMillis(),
                ZoneId.systemDefault());
        Log.i(TAG, "助手进程起来了：pid " + Process.myPid() + " uid " + Process.myUid() + " SDK " + Build.VERSION.SDK_INT);
        if (a == null) {
            Log.e(TAG, "参数不对：要 <包名> <uid> <签名指纹>（口令走标准输入），退出");
            System.exit(2);
            return;
        }
        // 读完就关：标准输入只用来递口令
        String launchNonce = readNonce();
        if (launchNonce == null || launchNonce.isEmpty()) {
            Log.e(TAG, "标准输入没有口令，退出");
            System.exit(2);
            return;
        }
        if (VdHelperHandoff.isRoot(Process.myUid())) {
            // Mika 在这里降成 shell 再另起一个；POC 不做
            Log.e(TAG, "助手以 root 身份起来了（adbd 是 root？），POC 不支持，退出");
            System.exit(1);
            return;
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            // 带 AttributionSource 的 provider 调用从 Android 12 起才有
            Log.e(TAG, "交接要 Android 12 及以上，当前 SDK " + Build.VERSION.SDK_INT + "，退出");
            System.exit(1);
            return;
        }
        // 自建 ActivityThread 时要有主线程 Looper（ActivityThread 构造时建 Handler）
        Looper.prepareMainLooper();
        Context system;
        Context appContext;
        try {
            system = Boot.systemContext();
            appContext = Boot.packageContext(system, a.packageName, VdHelperHandoff.userId(a.appUid));
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.e(TAG, "准备 Context 失败，退出", e);
            System.exit(1);
            return;
        }
        int ctxUid = appContext.getApplicationInfo().uid;
        if (ctxUid != a.appUid) {
            // VdShellService 拿这个 uid 当唯一允许的调用方；对不上说明包被换过
            Log.e(TAG, "包 Context 的 uid " + ctxUid + " 和参数里的 " + a.appUid + " 不一致，退出");
            System.exit(1);
            return;
        }
        Log.i(TAG, "镜投包 Context 就绪：" + a.packageName + " uid " + ctxUid);
        if (BuildConfig.DEBUG && HelperLogFile.decide(logFile,
                (appContext.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0)) {
            Log.i(TAG, "助手日志另写一份到 " + logFile.file());
        }
        VdShellService service = new VdShellService(appContext, true);
        Helper helper = new Helper(service, new ShellEnv.ShellContext(system), a.packageName, a.appUid, a.certPin);
        helper.start(launchNonce);
        Log.i(TAG, "进入主循环");
        Looper.loop();
        Log.w(TAG, "主循环意外结束，退出");
        System.exit(1);
    }

    private static String readNonce() {
        InputStream in = System.in;
        try {
            BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            String line = r.readLine();
            return line == null ? null : line.trim();
        } catch (IOException e) {
            Log.w(TAG, "读标准输入失败", e);
            return null;
        } finally {
            try {
                in.close();
            } catch (IOException ignored) {
            }
        }
    }

    /** 裸 app_process 里的 ActivityThread 和 Context（仿 scrcpy 的 Workarounds，经 Mika 的 ShellContext）。 */
    @SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi", "BlockedPrivateApi"})
    static final class Boot {
        private Boot() {
        }

        /** 取 system context；currentActivityThread() 为空（裸 app_process）时先自建一个 ActivityThread。 */
        static Context systemContext() throws ReflectiveOperationException {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("currentActivityThread").invoke(null);
            if (thread == null) {
                Log.i(TAG, "currentActivityThread 为空，自建 ActivityThread");
                thread = newActivityThread(at);
            } else {
                Log.i(TAG, "已有 ActivityThread，直接用");
            }
            Context system = (Context) at.getMethod("getSystemContext").invoke(thread);
            if (system == null) throw new IllegalStateException("getSystemContext 返回 null");
            Log.i(TAG, "system context 就绪");
            return system;
        }

        /**
         * 隐藏 API：ActivityThread 的无参构造、静态字段 sCurrentActivityThread、字段 mSystemThread，
         * Android 12 起还要 mConfigurationController（不然取资源配置时空指针）。scrcpy 同样做法。
         * 不预填 mBoundApplication：ShellEnv 构造时会以 shell 身份填上（只在它为空时填）。
         */
        private static Object newActivityThread(Class<?> at) throws ReflectiveOperationException {
            Constructor<?> ctor = at.getDeclaredConstructor();
            ctor.setAccessible(true);
            Object thread = ctor.newInstance();
            Field current = at.getDeclaredField("sCurrentActivityThread");
            current.setAccessible(true);
            current.set(null, thread);
            Field systemThread = at.getDeclaredField("mSystemThread");
            systemThread.setAccessible(true);
            systemThread.setBoolean(thread, true);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    Class<?> cc = Class.forName("android.app.ConfigurationController");
                    Class<?> internal = Class.forName("android.app.ActivityThreadInternal");
                    Constructor<?> c = cc.getDeclaredConstructor(internal);
                    c.setAccessible(true);
                    Object controller = c.newInstance(thread);
                    Field f = at.getDeclaredField("mConfigurationController");
                    f.setAccessible(true);
                    f.set(thread, controller);
                } catch (ReflectiveOperationException | RuntimeException e) {
                    Log.w(TAG, "填 mConfigurationController 失败（继续）", e);
                }
            }
            Log.i(TAG, "ActivityThread 自建完成");
            return thread;
        }

        /**
         * 镜投的包 Context（getApplicationInfo().uid 是镜投的 uid，VdShellService 拿它当允许的调用方）。
         * 带 CONTEXT_INCLUDE_CODE 时 uid 不同会被当作安全违规，所以同时带 CONTEXT_IGNORE_SECURITY（Shizuku 起 UserService 也这样）。
         * 非主用户走隐藏的 createPackageContextAsUser。
         */
        static Context packageContext(Context system, String packageName, int userId) throws ReflectiveOperationException {
            int flags = Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY;
            try {
                if (userId == 0) return system.createPackageContext(packageName, flags);
                Method m = Context.class.getMethod("createPackageContextAsUser", String.class, int.class, UserHandle.class);
                return (Context) m.invoke(system, packageName, flags, UserHandle.getUserHandleForUid(userId * VdHelperHandoff.PER_USER_RANGE));
            } catch (PackageManager.NameNotFoundException e) {
                throw new IllegalStateException("找不到包 " + packageName, e);
            }
        }
    }

    private enum Outcome { ACCEPTED, REJECTED, FAILED }

    private static final class Helper {
        private final VdShellService service;
        /** 包名为 com.android.shell 的 system context：查包、建 ActivityManager 用。 */
        private final Context context;
        private final String packageName;
        private final int appUid;
        private final String certPin;
        private final String authority;
        private final int userId;
        /** 交接、App 死亡处理都排在这一条线程上，彼此不交错，也不堵主线程。 */
        private final Handler worker;
        /** 下次交接用的口令（镜投上次收下时换发的）。 */
        private String nonce;
        /** 镜投进程交给我们的令牌；为 null 表示镜投现在不在。 */
        private IBinder appToken;
        private boolean retrying;
        private boolean watching;
        private int handoffs;
        /** watchUid 建的 ActivityManager（死亡后复查 uid 状态用）。 */
        private ActivityManager manager;

        Helper(VdShellService service, Context context, String packageName, int appUid, String certPin) {
            this.service = service;
            this.context = context;
            this.packageName = packageName;
            this.appUid = appUid;
            this.certPin = certPin;
            this.authority = VdHelperHandoff.authority(packageName);
            this.userId = VdHelperHandoff.userId(appUid);
            HandlerThread t = new HandlerThread("vdhelper-handoff");
            t.start();
            worker = new Handler(t.getLooper());
        }

        void start(String launchNonce) {
            worker.post(() -> {
                Log.i(TAG, "首次交接：" + authority);
                switch (deliver(launchNonce)) {
                    case ACCEPTED:
                        // 镜投收下了这一个：之前起的（或残留的）助手实例都该走了
                        killOtherInstances();
                        watchUid();
                        break;
                    case REJECTED:
                        quit(0, "首次交接被镜投拒绝");
                        break;
                    default:
                        quit(1, "首次交接失败");
                        break;
                }
            });
        }

        /** 经 ActivityManager 拿镜投的 provider（同 `content call` 的做法），把 Binder 和自报的 uid/pid 交过去。 */
        @SuppressLint({"PrivateApi", "DiscouragedPrivateApi"})
        private Outcome deliver(String n) {
            if (n == null) {
                Log.w(TAG, "没有可用的口令，不交接");
                return Outcome.REJECTED;
            }
            // 包名和 uid 可能被重装的别的 App 占用：签名对不上就不交 Binder，退出
            if (!signedAsPinned()) {
                quit(0, packageName + " 不在了或签名和启动时的指纹对不上");
                return Outcome.REJECTED;
            }
            long t0 = android.os.SystemClock.elapsedRealtime();
            Object am;
            Object holder;
            IBinder token = new Binder();
            try {
                // 隐藏 API：ActivityManager.getService() 返回 IActivityManager；
                // IActivityManager.getContentProviderExternal(String name, int userId, IBinder token, String tag)（Android 10 起带 tag）
                am = Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
                holder = am.getClass().getMethod("getContentProviderExternal",
                        String.class, int.class, IBinder.class, String.class).invoke(am, authority, userId, token, TAG);
            } catch (ReflectiveOperationException | RuntimeException e) {
                Log.w(TAG, "交接失败：getContentProviderExternal 出错", unwrap(e));
                return Outcome.FAILED;
            }
            if (holder == null) {
                Log.w(TAG, "交接失败：拿不到 provider " + authority + "（镜投没装或起不来）");
                return Outcome.FAILED;
            }
            try {
                // 隐藏类 ContentProviderHolder 的公开字段 info（ProviderInfo）和 provider（IContentProvider）
                ProviderInfo info = (ProviderInfo) holder.getClass().getField("info").get(holder);
                // 同名 authority 只可能属于一个包；还是核对一下，不把 Binder 交给镜投以外的 App
                if (info == null || !packageName.equals(info.packageName)
                        || info.applicationInfo == null || info.applicationInfo.uid != appUid) {
                    Log.e(TAG, "provider " + authority + " 不属于 " + packageName + "/" + appUid);
                    return Outcome.REJECTED;
                }
                Object provider = holder.getClass().getField("provider").get(holder);
                Bundle extras = new Bundle();
                extras.putString(VdHelperHandoff.KEY_NONCE, n);
                extras.putBinder(VdHelperHandoff.KEY_BINDER, service);
                extras.putInt(VdHelperHandoff.KEY_UID, Process.myUid());
                extras.putInt(VdHelperHandoff.KEY_PID, Process.myPid());
                extras.putString(VdHelperHandoff.KEY_APK, System.getProperty("java.class.path"));
                Bundle result = callProvider(provider, authority, extras);
                if (result == null || !result.getBoolean(VdHelperHandoff.KEY_ACCEPTED)) {
                    Log.w(TAG, "交接被拒绝：" + (result == null ? "没有返回" : result.getString(VdHelperHandoff.KEY_REASON)));
                    return Outcome.REJECTED;
                }
                IBinder appBinder = result.getBinder(VdHelperHandoff.KEY_TOKEN);
                if (appBinder == null) {
                    Log.w(TAG, "交接被拒绝：镜投没给令牌");
                    return Outcome.REJECTED;
                }
                nonce = result.getString(VdHelperHandoff.KEY_NEXT);
                appToken = appBinder;
                try {
                    appBinder.linkToDeath(() -> worker.post(() -> onAppDied(appBinder)), 0);
                } catch (Exception e) {
                    worker.post(() -> onAppDied(appBinder));
                }
                handoffs++;
                Log.i(TAG, "交接成功（第 " + handoffs + " 次），用时 " + (android.os.SystemClock.elapsedRealtime() - t0) + " ms");
                return Outcome.ACCEPTED;
            } catch (ReflectiveOperationException | RuntimeException e) {
                Log.w(TAG, "交接失败：调用 provider 出错", unwrap(e));
                return Outcome.FAILED;
            } finally {
                try {
                    // 隐藏 API：IActivityManager.removeContentProviderExternalAsUser(String name, IBinder token, int userId)
                    am.getClass().getMethod("removeContentProviderExternalAsUser", String.class, IBinder.class, int.class)
                            .invoke(am, authority, token, userId);
                } catch (ReflectiveOperationException | RuntimeException e) {
                    Log.w(TAG, "释放 provider 引用失败（不致命）", unwrap(e));
                }
            }
        }

        /**
         * 隐藏 API：Android 12 起 IContentProvider.call(AttributionSource, String authority, String method, String arg, Bundle extras)。
         * 按 Mika 的做法按形状找这个 5 参数方法，调用方报 shell 身份。
         */
        private static Bundle callProvider(Object provider, String authority, Bundle extras) throws ReflectiveOperationException {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) throw new NoSuchMethodException("交接要 Android 12 及以上");
            Method call = null;
            for (Method m : provider.getClass().getMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (m.getName().equals("call") && p.length == 5 && p[0] == AttributionSource.class) {
                    call = m;
                    break;
                }
            }
            if (call == null) throw new NoSuchMethodException("IContentProvider.call(AttributionSource, …) 不存在");
            AttributionSource caller = new AttributionSource.Builder(Process.myUid())
                    .setPackageName(ShellEnv.SHELL_PACKAGE).build();
            return (Bundle) call.invoke(provider, caller, authority, VdHelperHandoff.METHOD_ATTACH, null, extras);
        }

        /** 镜投进程没了：助手留着，等镜投的 uid 再出现时重新交接。包被卸载就退出。 */
        private void onAppDied(IBinder token) {
            if (appToken != token) return;
            appToken = null;
            if (!installed()) {
                quit(0, packageName + " 已卸载");
                return;
            }
            Log.i(TAG, "镜投进程死了，助手收尾后留着等它回来");
            // 集成检视 A4：镜投很快重启时，「uid 又出现」的通知可能早于这条死亡通知到（那时 appToken 还在，被跳过），
            // 之后就再也没人重新交接。过一小会儿主动查一次 uid 现在的状态，已经起来了就自己重新交接。
            worker.postDelayed(() -> {
                if (appToken != null || retrying) return;
                Integer importance = uidImportance();
                if (redeliverAfterDeath(importance)) {
                    Log.i(TAG, "镜投已经重新起来了（importance " + importance + "），重新交接");
                    retrying = true;
                    redeliver(0);
                }
            }, RECHECK_AFTER_DEATH_MS);
        }

        /** 隐藏 / SystemApi：ActivityManager.getUidImportance(int)（要 PACKAGE_USAGE_STATS，shell 有）。查不了返回 null。 */
        private Integer uidImportance() {
            ActivityManager m = manager;
            if (m == null) return null;
            try {
                return (Integer) ActivityManager.class.getMethod("getUidImportance", int.class).invoke(m, appUid);
            } catch (ReflectiveOperationException | RuntimeException e) {
                Log.w(TAG, "查不了镜投 uid 的状态", unwrap(e));
                return null;
            }
        }

        /**
         * 盯着镜投的 uid：进程重新起来时（从不存在变成任一状态）系统会报一次，这时把 Binder 再交过去。
         * 用的是 ActivityManager 的 uid 重要性监听（SystemApi，要 PACKAGE_USAGE_STATS，shell 有），回调在 worker 线程。
         */
        @SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi"})
        private void watchUid() {
            if (watching) return;
            try {
                // 隐藏构造 ActivityManager(Context, Handler)：用 shell 包名的 Context 建，注册时系统按调用方包名核对权限
                Constructor<ActivityManager> ctor = ActivityManager.class.getDeclaredConstructor(Context.class, Handler.class);
                ctor.setAccessible(true);
                ActivityManager manager = ctor.newInstance(context, worker);
                this.manager = manager;
                Class<?> listenerClass = Class.forName("android.app.ActivityManager$OnUidImportanceListener");
                Object listener = Proxy.newProxyInstance(VdHelperMain.class.getClassLoader(), new Class<?>[]{listenerClass},
                        (proxy, method, a) -> {
                            switch (method.getName()) {
                                case "onUidImportance":
                                    onUidImportance((Integer) a[0], (Integer) a[1]);
                                    return null;
                                case "hashCode":
                                    return System.identityHashCode(proxy);
                                case "equals":
                                    return a != null && a.length > 0 && proxy == a[0];
                                case "toString":
                                    return "VdHelperUidListener";
                                default:
                                    return null;
                            }
                        });
                // SystemApi：addOnUidImportanceListener(OnUidImportanceListener, int importanceCutpoint)
                ActivityManager.class.getMethod("addOnUidImportanceListener", listenerClass, int.class)
                        .invoke(manager, listener, ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED);
                watching = true;
                Log.i(TAG, "开始盯镜投的 uid " + appUid);
            } catch (ReflectiveOperationException | RuntimeException e) {
                Log.w(TAG, "盯不了镜投的 uid，镜投死后只能由它另起助手", unwrap(e));
            }
        }

        private void onUidImportance(int uid, int importance) {
            if (uid != appUid || !redeliverAfterDeath(importance)) return;
            worker.post(() -> {
                if (appToken == null && !retrying) {
                    Log.i(TAG, "镜投的 uid 又出现了（importance " + importance + "），重新交接");
                    retrying = true;
                    redeliver(0);
                }
            });
        }

        /** 重新交接；provider 暂时不可用时按 0/1/3/10 秒再试几次，还不行就等下一次镜投起来。 */
        private void redeliver(int attempt) {
            if (appToken != null) {
                retrying = false;
                return;
            }
            Log.i(TAG, "重新交接，第 " + (attempt + 1) + " 次");
            switch (deliver(nonce)) {
                case ACCEPTED:
                    retrying = false;
                    break;
                case REJECTED:
                    // 镜投不认这个助手了（重装过、清了数据、或者已经换了新的）：退出
                    quit(0, "重新交接被拒绝");
                    break;
                default:
                    retrying = attempt + 1 < RETRY_DELAYS_MS.length;
                    if (retrying) {
                        worker.postDelayed(() -> redeliver(attempt + 1), RETRY_DELAYS_MS[attempt + 1]);
                    } else {
                        Log.w(TAG, "重新交接几次都失败，等镜投下次起来");
                    }
                    break;
            }
        }

        /** 现在装着的包仍是这个 uid、签名证书指纹与启动时镜投给的一致。看不清一律当不一致。 */
        @SuppressLint("DiscouragedPrivateApi")
        @SuppressWarnings("deprecation")
        private boolean signedAsPinned() {
            try {
                PackageManager pm = context.getPackageManager();
                int flags = PackageManager.GET_SIGNING_CERTIFICATES;
                PackageInfo info;
                if (userId == 0) {
                    info = pm.getPackageInfo(packageName, flags);
                } else {
                    // 隐藏 API：PackageManager.getPackageInfoAsUser(String, int, int)
                    info = (PackageInfo) pm.getClass().getMethod("getPackageInfoAsUser", String.class, int.class, int.class)
                            .invoke(pm, packageName, flags, userId);
                }
                SigningInfo si = info.signingInfo;
                List<byte[]> signers = new ArrayList<>();
                if (si != null && si.getApkContentsSigners() != null) {
                    for (Signature s : si.getApkContentsSigners()) signers.add(s.toByteArray());
                }
                boolean ok = info.applicationInfo != null && info.applicationInfo.uid == appUid
                        && certPin.equals(VdHelperHandoff.certPin(signers));
                if (!ok) Log.w(TAG, "签名核对不通过");
                return ok;
            } catch (PackageManager.NameNotFoundException e) {
                Log.w(TAG, "签名核对：找不到 " + packageName);
                return false;
            } catch (ReflectiveOperationException | RuntimeException e) {
                Log.w(TAG, "读不出 " + packageName + " 的签名", unwrap(e));
                return false;
            }
        }

        /** 包还在不在；反射不可用时看不清，当作还在。 */
        @SuppressLint("DiscouragedPrivateApi")
        private boolean installed() {
            try {
                // 隐藏 API：PackageManager.getPackageUidAsUser(String, int flags, int userId)
                PackageManager pm = context.getPackageManager();
                pm.getClass().getMethod("getPackageUidAsUser", String.class, int.class, int.class)
                        .invoke(pm, packageName, 0, userId);
                return true;
            } catch (InvocationTargetException e) {
                return !(e.getTargetException() instanceof PackageManager.NameNotFoundException);
            } catch (ReflectiveOperationException | RuntimeException e) {
                return true;
            }
        }

        /** 只认 /proc/&lt;pid&gt;/cmdline 的 argv0 和本助手进程名完全相同的进程：别的 app_process 不能误伤。 */
        private void killOtherInstances() {
            int me = Process.myPid();
            String name = VdHelperHandoff.processName(packageName);
            File[] dirs = new File("/proc").listFiles();
            if (dirs == null) return;
            for (File dir : dirs) {
                int pid;
                try {
                    pid = Integer.parseInt(dir.getName());
                } catch (NumberFormatException e) {
                    continue;
                }
                if (pid == me) continue;
                byte[] cmdline = readAll(new File(dir, "cmdline"));
                if (cmdline == null) continue;
                if (name.equals(VdHelperHandoff.argv0(cmdline))) {
                    Log.i(TAG, "结束旧的助手实例 pid " + pid);
                    Process.killProcess(pid);
                }
            }
        }

        private static byte[] readAll(File f) {
            try (FileInputStream in = new FileInputStream(f)) {
                byte[] buf = new byte[512];
                int n = in.read(buf);
                if (n <= 0) return null;
                byte[] out = new byte[n];
                System.arraycopy(buf, 0, out, 0, n);
                return out;
            } catch (IOException | RuntimeException e) {
                return null;
            }
        }

        /** 退出助手。已经交接过的（镜投可能用过虚拟屏）走 VdShellService.destroy 收尾，它最后自己 System.exit(0)。 */
        private void quit(int code, String reason) {
            Log.i(TAG, "助手退出：" + reason + "（退出码 " + code + "）");
            if (handoffs > 0) {
                service.destroy();
            }
            System.exit(code);
        }

        private static Throwable unwrap(Throwable t) {
            return t instanceof InvocationTargetException && ((InvocationTargetException) t).getTargetException() != null
                    ? ((InvocationTargetException) t).getTargetException() : t;
        }
    }
}
