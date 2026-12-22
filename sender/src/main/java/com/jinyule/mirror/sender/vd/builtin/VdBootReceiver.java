package com.jinyule.mirror.sender.vd.builtin;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import com.jinyule.mirror.sender.adb.AdbLog;

/**
 * 开机 / 镜投更新后恢复（IMPL-SPEC §12.10.13 #28、§12.10.2「什么时候自动启动」第 1 行）：BOOT_COMPLETED、MY_PACKAGE_REPLACED。
 * goAsync 挂住最多 50 秒（后台广播 60 秒才 ANR）在广播窗口里尽力准备好镜投助手；结果只记录、不发通知。
 * 做不完（OriginOS 上镜投可能收不到广播或马上被冻，POC-4 待测）就等用户打开镜投时由界面的 prepare(FOREGROUND) 接着做。
 */
public final class VdBootReceiver extends BroadcastReceiver {
    private static final String TAG = "镜投.开机恢复";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        VdBuiltinSnapshot.BootTrigger trigger;
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)) trigger = VdBuiltinSnapshot.BootTrigger.BOOT;
        else if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) trigger = VdBuiltinSnapshot.BootTrigger.PACKAGE_REPLACED;
        else return;
        Context app = context.getApplicationContext();
        // 50 秒从广播入口算起（集成检视 A3）
        long receivedAt = android.os.SystemClock.elapsedRealtime();
        PendingResult pending = goAsync();
        AdbLog.i(TAG, "收到 " + trigger);
        new Thread(() -> {
            try {
                VdBuiltin.get(app);
                VdBuiltinEngine.get(app).recoverAfterBoot(trigger, receivedAt);
            } catch (RuntimeException e) {
                AdbLog.w(TAG, "开机恢复出错", e);
            } finally {
                pending.finish();
            }
        }, "镜投-开机恢复").start();
    }
}
