package com.jinyule.mirror.receiver;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * 开机自启：收到广播后启动常驻服务（重复启动无副作用）。
 * 酷开系统会拦截 system_server 发出的广播（BOOT_COMPLETED 等）拉起第三方进程，
 * 实际起作用的是主页（系统应用）发的 coocaa.intent.action.MAINPAGE_RESUME，见 AndroidManifest.xml。
 */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        Log.i("MirrorBoot", "收到广播 " + intent.getAction() + "，启动服务");
        MirrorService.start(context);
    }
}
