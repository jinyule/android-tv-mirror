/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）app/src/main/java/com/wangzan101/mika/cap/phone/setup/PairingCoordinator.kt@c1d5ff108
 * 里的 PairingCodeInput，Kotlin→Java。
 * 删去/改动：协程等待换成一个普通线程 Future.get(8 秒)；协调者改成 AdbPairingCoordinator 单例；加了 AdbLog 记录挂起结果。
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
package com.local.mirror.sender.adb;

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
 * 通知输入框（RemoteInput）的落点：取出填的码交给 {@link AdbPairingCoordinator#submit}。
 *
 * <p>为什么要 goAsync 挂着：OriginOS 的 fast_freezer 会冻结后台的镜投。收到这个广播时系统先把进程解冻，
 * 但广播一结束又可能马上冻住，配对就停在半路（B7 里 Shizuku 卡在「正在搜索」就是这样）。所以等配对做完
 * （或最多 {@link #HOLD_MS}）再结束广播：这段时间进程算在处理广播，不会被当成后台冻住。
 */
public final class AdbPairingCodeReceiver extends BroadcastReceiver {
    private static final String TAG = "镜投.配对";
    /**
     * 后台广播最短 10 秒不结束就算无响应（ANR），留余量。够再找配对端口（5 秒）再配对；
     * 之后的事（启动助手）被冻住也只是晚一点，配对已经记下了。
     */
    static final long HOLD_MS = 8_000L;

    @Override
    public void onReceive(Context context, Intent intent) {
        Bundle results = RemoteInput.getResultsFromIntent(intent);
        CharSequence code = results == null ? null : results.getCharSequence(AdbPairingNotifier.KEY_CODE);
        if (code == null) {
            AdbLog.w(TAG, "通知输入框的广播里没有配对码");
            return;
        }
        int p = intent.getIntExtra(AdbPairingNotifier.EXTRA_PORT, -1);
        Integer port = p > 0 ? p : null;
        AdbLog.i(TAG, "通知输入框收到配对码（" + (port != null ? "带端口 " + port : "没带端口") + "）");
        Future<Boolean> job = AdbPairingCoordinator.get(context).submit(code.toString(), port);
        if (job == null) return;
        PendingResult pending = goAsync();
        long t0 = SystemClock.elapsedRealtime();
        Thread waiter = new Thread(() -> {
            String how;
            try {
                Boolean ok = job.get(HOLD_MS, TimeUnit.MILLISECONDS);
                how = Boolean.TRUE.equals(ok) ? "配对成功" : "配对没成功";
            } catch (TimeoutException e) {
                how = "等满 " + HOLD_MS / 1000 + " 秒还没配完，先结束广播（配对在后台继续）";
            } catch (CancellationException e) {
                how = "配对被停止";
            } catch (ExecutionException e) {
                how = "配对出错：" + e.getCause();
            } catch (InterruptedException e) {
                how = "等待被打断";
                Thread.currentThread().interrupt();
            } finally {
                pending.finish();
            }
            AdbLog.i(TAG, "填码广播挂了 " + AdbPairingCoordinator.sec(SystemClock.elapsedRealtime() - t0) + " 秒后结束：" + how);
        }, "镜投-填码广播");
        waiter.setDaemon(true);
        waiter.start();
    }
}
