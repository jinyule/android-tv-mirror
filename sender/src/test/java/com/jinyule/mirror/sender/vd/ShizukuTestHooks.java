package com.jinyule.mirror.sender.vd;

import android.content.Context;
import android.os.Bundle;
import android.os.IBinder;

import java.util.function.LongSupplier;

/** 给 com.jinyule.mirror.sender 包里的界面集成测试用的入口（ShizukuClient 的这些方法是包内可见的）。 */
public final class ShizukuTestHooks {
    private ShizukuTestHooks() {}

    public static void reset() {
        ShizukuClient.resetForTest();
    }

    public static ShizukuClient client(Context context, LongSupplier clock) {
        ShizukuClient c = ShizukuClient.get(context);
        c.setClock(clock);
        // 默认在调用线程上同步探活，结果照常经主线程监听回来（和线上一样不立刻改调用方手里的快照）
        c.setProbeExecutor(Runnable::run);
        return c;
    }

    /** 换探活线程（复检 R3 的阻塞用例用真的后台线程）。 */
    public static void probeOn(ShizukuClient c, java.util.concurrent.Executor e) {
        c.setProbeExecutor(e);
    }

    public static void deliver(ShizukuClient c, IBinder b) {
        c.onBinderReceived(b);
    }

    public static int generation(ShizukuClient c) {
        return c.generation();
    }

    /** 模拟当前代次的服务端回复握手（v13，是否已授权）。 */
    public static void bind(ShizukuClient c, int generation, boolean granted) {
        Bundle data = new Bundle();
        data.putInt(ShizukuClient.BIND_SERVER_VERSION, 13);
        data.putInt(ShizukuClient.BIND_SERVER_UID, 2000);
        data.putBoolean(ShizukuClient.BIND_PERMISSION_GRANTED, granted);
        c.onBindApplication(generation, data);
    }

    public static void bind(ShizukuClient c, boolean granted) {
        bind(c, c.generation(), granted);
    }
}
