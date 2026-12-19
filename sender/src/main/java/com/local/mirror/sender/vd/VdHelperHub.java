/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）app/src/main/java/com/wangzan101/mika/cap/phone/shell/HelperHub.kt@c1d5ff108，Kotlin→Java。
 * 删去/改动：只保留 offer（交接核对）、issueLaunchNonce、forget 和死亡清理；删去设备文件策略、Shizuku attach/detach、
 * 「用电脑启动」口令、恢复记录和诊断；StateFlow 换成字段 + 通知 VdHelperConnector；Binder 身份核对从 identity()（uid+pid）
 * 改成 IVdService 的 version() 和 uid()（IVdService 没有 pid 接口）；PrefsNonceStore 移到 VdHelperNonces.PrefsStore。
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
package com.local.mirror.sender.vd;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;

import com.local.mirror.sender.adb.AdbLog;

/**
 * 镜投进程里 shell 助手 Binder 的落点。助手经 {@link VdHelperProvider} 交来 Binder，在这里核对后收下，
 * 再通知 {@link VdHelperConnector}（包括镜投被杀重启后、助手主动来的重新交接）。每个进程一份。
 */
public final class VdHelperHub {
    private static final String TAG = "镜投.助手交接";
    /** 只存 Application Context，不会泄漏 Activity。 */
    @SuppressLint("StaticFieldLeak")
    private static VdHelperHub instance;

    private final Context app;
    /** 交给助手的本进程令牌：镜投进程一死，助手就从它的死亡通知得知。 */
    private final Binder token = new Binder();
    private final VdHelperNonces nonces;
    private IVdService current;

    public static synchronized VdHelperHub get(Context context) {
        if (instance == null) instance = new VdHelperHub(context);
        return instance;
    }

    private VdHelperHub(Context context) {
        app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        nonces = new VdHelperNonces(new VdHelperNonces.PrefsStore(app), SystemClock::elapsedRealtime);
    }

    /** 经 adbd 起新助手前调：这个一次性口令经 exec 流的标准输入交给助手。 */
    public String issueLaunchNonce() {
        return nonces.issueLaunch();
    }

    /** 现在手里的助手接口；助手进程死了就变回 null。 */
    public synchronized IVdService current() {
        return current;
    }

    /** 口令全部作废（还活着的助手下次交接会被拒绝并退出），手里的接口也放掉。 */
    public void forget() {
        nonces.clear();
        synchronized (this) {
            current = null;
        }
    }

    /**
     * 助手来交接。只收 shell（uid 2000）、自报 uid/pid 与调用方一致、跑的是当前这份 APK、口令对的；
     * 再调一次 Binder 确认版本和身份，最后才用掉口令并换发下一枚。在 provider 的 binder 线程上调用。
     */
    public Bundle offer(Bundle extras, int callingUid, int callingPid) {
        IVdService accepted;
        Bundle reply;
        synchronized (this) {
            IBinder binder = extras == null ? null : extras.getBinder(VdHelperHandoff.KEY_BINDER);
            VdHelperHandoff.Reject why = VdHelperHandoff.check(callingUid, callingPid,
                    extras == null ? -1 : extras.getInt(VdHelperHandoff.KEY_UID, -1),
                    extras == null ? -1 : extras.getInt(VdHelperHandoff.KEY_PID, -1),
                    extras == null ? null : extras.getString(VdHelperHandoff.KEY_APK),
                    app.getApplicationInfo().sourceDir,
                    binder != null);
            if (why != null) return reject(callingUid, callingPid, why);
            String nonce = extras.getString(VdHelperHandoff.KEY_NONCE);
            // 口令不对就不碰对方给的 Binder
            if (!nonces.matches(nonce)) return reject(callingUid, callingPid, VdHelperHandoff.Reject.BAD_NONCE);
            IVdService service = IVdService.Stub.asInterface(binder);
            Integer version = null;
            Integer uid = null;
            try {
                version = service.version();
                uid = service.uid();
            } catch (Exception e) {
                AdbLog.w(TAG, "调助手 Binder 失败", e);
            }
            // Mika 在这里用 identity() 核对 Binder 所在进程的 uid 和 pid；IVdService 没有 pid 接口，只核对版本和 uid
            why = VdHelperHandoff.checkService(version, uid, VdShellService.VERSION);
            if (why != null) return reject(callingUid, callingPid, why);
            String next = nonces.accept(nonce);
            if (next == null) return reject(callingUid, callingPid, VdHelperHandoff.Reject.BAD_NONCE);
            try {
                binder.linkToDeath(() -> onDied(service), 0);
            } catch (Exception e) {
                return reject(callingUid, callingPid, VdHelperHandoff.Reject.NO_BINDER);
            }
            // 换了新的助手：旧的随后会被新的结束，它的死亡通知因为不是当前这个而被忽略
            current = service;
            accepted = service;
            reply = new Bundle();
            reply.putBoolean(VdHelperHandoff.KEY_ACCEPTED, true);
            reply.putString(VdHelperHandoff.KEY_NEXT, next);
            reply.putBinder(VdHelperHandoff.KEY_TOKEN, token);
        }
        AdbLog.i(TAG, "收下助手：pid " + callingPid + " uid " + callingUid);
        // 锁外通知，免得和 connector 的锁交错
        VdHelperConnector.get(app).onHandoff(accepted, callingPid, callingUid);
        return reply;
    }

    private void onDied(IVdService service) {
        synchronized (this) {
            if (current == service) current = null;
        }
        AdbLog.i(TAG, "助手 Binder 死亡");
    }

    private static Bundle reject(int callingUid, int callingPid, VdHelperHandoff.Reject why) {
        AdbLog.w(TAG, "拒绝交接：" + why.name() + "（调用方 uid " + callingUid + " pid " + callingPid + "）");
        Bundle b = new Bundle();
        b.putBoolean(VdHelperHandoff.KEY_ACCEPTED, false);
        b.putString(VdHelperHandoff.KEY_REASON, why.name());
        return b;
    }
}
