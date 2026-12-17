package com.local.mirror.receiver;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 开机自启：收到 BOOT_COMPLETED 后启动常驻服务。
 * 另外也监听网络变化广播作为兜底（部分电视 ROM 会拦截第三方应用的开机广播）。
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        Log.i("MirrorBoot", "收到广播 " + intent.getAction() + "，启动服务");
        MirrorService.start(context);
    }
}
