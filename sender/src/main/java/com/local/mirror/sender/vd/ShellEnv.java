// 部分写法参照 scrcpy v5.1（Copyright (C) 2018 Genymobile，Copyright (C) 2018-2026 Romain Vimont，Apache-2.0）
// https://github.com/Genymobile/scrcpy/tree/v5.1 的 server/src/main/java/com/genymobile/scrcpy/FakeContext.java、Workarounds.java，按镜投需要重新编写、有修改；详见仓库根目录 THIRD_PARTY_NOTICES.md。
package com.local.mirror.sender.vd;

import android.annotation.SuppressLint;
import android.app.Application;
import android.app.Instrumentation;
import android.content.AttributionSource;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.ApplicationInfo;
import android.os.Build;
import android.util.Log;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * shell 进程里的运行环境（只在 {@link VdShellService} 所在的 UserService 进程里用）。
 *
 * <p>系统服务会核对「调用方包名属于调用方 uid」：本进程 uid 是 2000，Shizuku 给的 Context 包名却是镜投，
 * 直接用会被拒。做法照 scrcpy（FakeContext / Workarounds，Apache-2.0）：包一个包名为 com.android.shell、
 * AttributionSource 为 uid 2000 的 Context，并把 ActivityThread 的当前应用换成它（AudioRecord 等从那里取身份；
 * vivo 改过 AudioRecord 构造，要求真实的应用环境）。
 */
@SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "SoonBlockedPrivateApi", "BlockedPrivateApi"})
final class ShellEnv {
    private static final String TAG = "镜投.虚拟屏服务";
    static final String SHELL_PACKAGE = "com.android.shell";
    static final int SHELL_UID = 2000;

    final Context context;

    ShellEnv(Context base) {
        Context sys = systemContext();
        context = new ShellContext(sys != null ? sys : base);
        fillActivityThread(context);
    }

    /** 包名是 com.android.shell 的 Context。 */
    static final class ShellContext extends ContextWrapper {
        ShellContext(Context base) {
            super(base);
        }

        @Override
        public String getPackageName() {
            return SHELL_PACKAGE;
        }

        @Override
        public String getOpPackageName() {
            return SHELL_PACKAGE;
        }

        @SuppressLint("NewApi")
        @Override
        public AttributionSource getAttributionSource() {
            return new AttributionSource.Builder(android.os.Process.myUid()).setPackageName(SHELL_PACKAGE).build();
        }

        @Override
        public Context getApplicationContext() {
            return this;
        }
    }

    private static Context systemContext() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("currentActivityThread").invoke(null);
            if (thread == null) return null;
            return (Context) at.getMethod("getSystemContext").invoke(thread);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "取 system context 失败", e);
            return null;
        }
    }

    /** ActivityThread.mBoundApplication.appInfo / mInitialApplication 换成 shell 身份（失败不致命）。 */
    private static void fillActivityThread(Context ctx) {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("currentActivityThread").invoke(null);
            if (thread == null) return;
            try {
                Class<?> bindData = Class.forName("android.app.ActivityThread$AppBindData");
                Constructor<?> c = bindData.getDeclaredConstructor();
                c.setAccessible(true);
                Object data = c.newInstance();
                ApplicationInfo ai = new ApplicationInfo();
                ai.packageName = SHELL_PACKAGE;
                ai.uid = android.os.Process.myUid();
                Field appInfo = bindData.getDeclaredField("appInfo");
                appInfo.setAccessible(true);
                appInfo.set(data, ai);
                Field bound = at.getDeclaredField("mBoundApplication");
                bound.setAccessible(true);
                if (bound.get(thread) == null) bound.set(thread, data);
            } catch (ReflectiveOperationException | RuntimeException e) {
                Log.i(TAG, "填 mBoundApplication 失败（不致命）: " + e);
            }
            try {
                Application app = Instrumentation.newApplication(Application.class, ctx);
                Field initial = at.getDeclaredField("mInitialApplication");
                initial.setAccessible(true);
                initial.set(thread, app);
            } catch (ReflectiveOperationException | RuntimeException e) {
                Log.i(TAG, "填 mInitialApplication 失败（不致命）: " + e);
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "ActivityThread 不可用", e);
        }
    }

    /** 调隐藏方法（找不到时抛 ReflectiveOperationException，由调用方归为 HIDDEN_API）。 */
    static Object invoke(Object target, Class<?> cls, String name, Class<?>[] types, Object... args)
            throws ReflectiveOperationException {
        Method m = cls.getMethod(name, types);
        m.setAccessible(true);
        return m.invoke(target, args);
    }

    static boolean atLeast(int sdk) {
        return Build.VERSION.SDK_INT >= sdk;
    }
}
