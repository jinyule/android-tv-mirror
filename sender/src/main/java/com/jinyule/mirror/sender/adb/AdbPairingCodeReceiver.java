/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）app/src/main/java/com/wangzan101/mika/cap/phone/setup/PairingCoordinator.kt@c1d5ff108
 * 里的 PairingCodeInput，Kotlin→Java。
 * 删去/改动：协程等待换成一个普通线程 Future.get；协调者改成 AdbPairingCoordinator 单例；加了 AdbLog 记录挂起结果；
 * P1 加「不配了」、会话编号核对端口（检视 m15）、配对成功后在窗口内起助手（协调者 12-19 决定 3）。
 *
 * Mika
 * Copyright 2026 wangzan101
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
package com.jinyule.mirror.sender.adb;

import android.app.RemoteInput;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.SystemClock;

import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 填码广播。系统在广播结束后可能马上冻结进程，8 秒预算包含配对和准备助手，距 ANR 留 2 秒。 */
public final class AdbPairingCodeReceiver extends BroadcastReceiver {
    private static final String TAG = "镜投.配对";
    static final long HOLD_MS = 8_000L;

    @Override public void onReceive(Context context, Intent intent) {
        long t0 = SystemClock.elapsedRealtime();
        dispatch(context, intent, t0, goAsync(), false);
    }

    static void dispatch(Context context, Intent intent, long t0, PendingResult pending, boolean qr) {
        Context app = AdbPairingEnv.application(context);
        String tag = qr ? "镜投.二维码" : TAG;
        Thread waiter = new Thread(() -> {
            String how = null;
            try {
                how = qr ? AdbQrPairReceiver.handle(app, intent, t0) : handle(app, intent, t0);
            } catch (RuntimeException e) {
                how = "出错：" + e;
                AdbLog.w(tag, qr ? "处理二维码通知的广播出错" : "处理配对通知的广播出错", e);
            } finally {
                pending.finish();
            }
            if (how != null) {
                String elapsed = AdbPairingCoordinator.sec(SystemClock.elapsedRealtime() - t0);
                AdbLog.i(tag, (qr ? "二维码通知" : "填码") + "广播挂了 " + elapsed + " 秒后结束：" + how);
            }
        }, qr ? "镜投-二维码广播" : "镜投-填码广播");
        waiter.setDaemon(true);
        waiter.start();
    }

    /** 在后台线程上处理；返回记日志用的结局（null = 不用记）。 */
    static String handle(Context app, Intent intent, long t0) {
        AdbPairingCoordinator coordinator = AdbPairingCoordinator.install(app);
        if (AdbPairingNotifier.ACTION_CANCEL.equals(intent.getAction())) {
            AdbLog.i(TAG, "通知上点了「不配了」");
            coordinator.end();
            return null;
        }
        Bundle results = RemoteInput.getResultsFromIntent(intent);
        CharSequence code = results == null ? null : results.getCharSequence(AdbPairingNotifier.KEY_CODE);
        if (code == null) {
            AdbLog.w(TAG, "通知输入框的广播里没有配对码");
            return null;
        }
        int p = intent.getIntExtra(AdbPairingNotifier.EXTRA_PORT, -1);
        Integer port = p > 0 ? p : null;
        int sid = intent.getIntExtra(AdbPairingNotifier.EXTRA_SESSION, -1);
        AdbLog.i(TAG, "通知输入框收到配对码（" + (port != null ? "带端口 " + port : "没带端口") + "，会话 " + sid + "）");
        // 集成复检 F5：广播的绝对截止时间一路传进配对（排锁、退避、再找、连接都按它算）；等不到就撤掉同一份
        AdbPairingDeadline deadline = new AdbPairingDeadline(t0 + HOLD_MS);
        Future<Boolean> job = coordinator.submit(code.toString(), port, sid, true, deadline);
        return job == null ? null : await(coordinator, job, deadline, false);
    }

    /** CODE 主动起助手；QR 已通过引擎回报触发准备，可能借用正在执行的前台任务。 */
    static String await(AdbPairingCoordinator coordinator, Future<Boolean> job, AdbPairingDeadline deadline, boolean qr) {
        try {
            if (!Boolean.TRUE.equals(job.get(Math.max(0, deadline.left()), TimeUnit.MILLISECONDS))) return "配对没成功";
            return "配对成功，助手 " + (qr ? coordinator.awaitQrHelper(job, deadline.left())
                    : coordinator.startHelperAfterPairing(job, deadline.at - SystemClock.elapsedRealtime()));
        } catch (TimeoutException e) {
            coordinator.abandon(job, deadline);
            return "等满 " + HOLD_MS / 1000 + " 秒还没配完，撤掉这次配对" + (qr ? "" : "、结束广播");
        } catch (CancellationException e) {
            return "配对被停止";
        } catch (ExecutionException e) {
            return "配对出错：" + e.getCause();
        } catch (InterruptedException e) {
            if (!qr) coordinator.abandon(job, deadline);
            Thread.currentThread().interrupt();
            return qr ? "等待被打断" : "等待被打断，撤掉这次配对";
        }
    }
}
