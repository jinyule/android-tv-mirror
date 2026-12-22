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

/**
 * 配对通知的落点：输入框（RemoteInput）填的码交给 {@link AdbPairingCoordinator#submit}；「不配了」结束会话。
 *
 * <p>为什么要 goAsync 挂着：OriginOS 的 fast_freezer 会冻结后台的镜投。收到这个广播时系统先把进程解冻，
 * 但广播一结束又可能马上冻住（B7 里 Shizuku 卡在「正在搜索」就是这样）。所以等配对做完再结束广播；
 * 配对成功后剩下的时间够的话，接着在这段时间里把镜投助手起完（协调者 12-19 决定 3，记录耗时），
 * 不够就等用户回到镜投时由引擎起（第 4 步，正常路径）。
 */
public final class AdbPairingCodeReceiver extends BroadcastReceiver {
    private static final String TAG = "镜投.配对";
    /**
     * 整个广播最多挂这么久（§12.10.5、BEHAVIOR §3A.3：最多 8 秒；检视 m3）：前台广播 10 秒不结束就算无响应（ANR），
     * 留 2 秒余量。从收到广播起算（含建协调者、落盘），配对（每个端口最多 5 秒，含再找 5 秒）+ 起助手都在这里面；
     * 这个截止时间传给配对本身（{@link AdbPairingDeadline}），到点没配完就撤掉（集成复检 F5）。
     */
    static final long HOLD_MS = 8_000L;

    @Override
    public void onReceive(Context context, Intent intent) {
        // 先挂起广播、记下起点，其余（建协调者、落盘、发通知、读系统服务）都到后台线程去做，不占主线程（检视 A7）
        long t0 = SystemClock.elapsedRealtime();
        PendingResult pending = goAsync();
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        Thread waiter = new Thread(() -> {
            String how = null;
            try {
                how = handle(app, intent, t0);
            } catch (RuntimeException e) {
                how = "出错：" + e;
                AdbLog.w(TAG, "处理配对通知的广播出错", e);
            } finally {
                pending.finish();
            }
            if (how != null) {
                AdbLog.i(TAG, "填码广播挂了 " + AdbPairingCoordinator.sec(SystemClock.elapsedRealtime() - t0) + " 秒后结束：" + how);
            }
        }, "镜投-填码广播");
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
        if (job == null) return null;
        try {
            Boolean ok = job.get(Math.max(0, deadline.left()), TimeUnit.MILLISECONDS);
            if (Boolean.TRUE.equals(ok)) {
                long left = HOLD_MS - (SystemClock.elapsedRealtime() - t0);
                AdbPairingHelperBridge.Stage st = coordinator.startHelperAfterPairing(job, left);
                return "配对成功，助手 " + st;
            }
            return "配对没成功";
        } catch (TimeoutException e) {
            coordinator.abandon(job, deadline);
            return "等满 " + HOLD_MS / 1000 + " 秒还没配完，撤掉这次配对、结束广播";
        } catch (CancellationException e) {
            return "配对被停止";
        } catch (ExecutionException e) {
            return "配对出错：" + e.getCause();
        } catch (InterruptedException e) {
            coordinator.abandon(job, deadline);
            Thread.currentThread().interrupt();
            return "等待被打断，撤掉这次配对";
        }
    }
}
