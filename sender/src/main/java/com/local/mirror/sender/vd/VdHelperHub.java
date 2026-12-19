/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）app/src/main/java/com/wangzan101/mika/cap/phone/shell/HelperHub.kt@c1d5ff108，Kotlin→Java。
 * 删去/改动：只保留 offer（交接核对）、issueLaunchNonce、forget 和死亡清理；删去设备文件策略、Shizuku attach/detach、
 * 「用电脑启动」口令、恢复记录和诊断；StateFlow 换成字段 + 通知 VdHelperConnector；Binder 身份核对从 identity()（uid+pid）
 * 改成 IVdService 的 version()、uid()、pid()；PrefsNonceStore 移到 VdHelperNonces.PrefsStore。P1：跨进程调用放到锁外
 * （检视 m6），不再自己保存「当前助手」，只把核对通过的交接转给连接器（检视 M2：只留一份真相）。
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
 * 镜投进程里镜投助手 Binder 的落点。助手经 {@link VdHelperProvider} 交来 Binder，在这里核对后收下，再转给
 * {@link VdHelperConnector}（包括镜投被杀重启后、助手用 resume 口令主动来的重新交接）。每个进程一份。
 *
 * <p>核对顺序：调用方 uid 2000、自报 uid/pid 与调用方一致、跑的是当前这份 APK、带了 Binder → 口令对（不碰对方 Binder）
 * → <b>锁外</b>调一次对方 Binder 拿版本、uid、pid（检视 m6：跨进程调用没有超时，不能拿着锁调）→ 回锁里用掉口令、换发下一枚。
 * 「当前助手」只在连接器里记一份（检视 M2）。
 */
public final class VdHelperHub {
    private static final String TAG = "镜投.助手交接";
    /** 只存 Application Context，不会泄漏 Activity。 */
    @SuppressLint("StaticFieldLeak")
    private static VdHelperHub instance;

    /** 交接结果的去处（正式是连接器；单测换成假的）。 */
    interface Sink {
        /**
         * 核对通过的一次交接。resumed：用的是 resume 口令（镜投重启后助手主动来）还是启动口令。返回 false = 不收
         * （集成检视 A6：用户停了、这一代已作废、已有助手），hub 回拒绝，助手退出。
         */
        boolean onHandoff(IVdService service, int pid, int uid, boolean resumed);
    }

    /** 调对方 Binder 拿身份（单测可替换）。 */
    interface Probe {
        /** 返回 {version, uid, pid}；调用失败返回 null。 */
        int[] identity(IVdService service);
    }

    static final Probe BINDER_PROBE = service -> {
        try {
            return new int[]{service.version(), service.uid(), service.pid()};
        } catch (Exception e) {
            AdbLog.w(TAG, "调助手 Binder 失败", e);
            return null;
        }
    };

    private final Context app;
    /** 交给助手的本进程令牌：镜投进程一死，助手就从它的死亡通知得知。 */
    private final Binder token = new Binder();
    private final VdHelperNonces nonces;
    private final Probe probe;
    private Sink sink;
    private final String appApk;
    /** 单调时钟（确认口令的截止时间用；单测可换）。 */
    private java.util.function.LongSupplier clock = SystemClock::elapsedRealtime;

    public static synchronized VdHelperHub get(Context context) {
        if (instance == null) instance = new VdHelperHub(context);
        return instance;
    }

    private VdHelperHub(Context context) {
        app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        nonces = new VdHelperNonces(new VdHelperNonces.PrefsStore(app), SystemClock::elapsedRealtime);
        probe = BINDER_PROBE;
        appApk = app.getApplicationInfo().sourceDir;
    }

    /** 单测用：换时钟。 */
    void setClock(java.util.function.LongSupplier c) {
        clock = c;
    }

    /** 单测用。 */
    VdHelperHub(VdHelperNonces nonces, Probe probe, Sink sink, String appApk) {
        this.app = null;
        this.nonces = nonces;
        this.probe = probe;
        this.sink = sink;
        this.appApk = appApk;
    }

    /** 经 adbd 起新助手前调：这个一次性口令经 exec 流的标准输入交给助手。 */
    public String issueLaunchNonce() {
        return nonces.issueLaunch();
    }

    /** 有发出去的 resume 口令：可能有助手还活着、镜投刚起来时它会来重新交接（M2 的宽限）。 */
    public boolean mayResume() {
        return nonces.hasResume();
    }

    /** 口令全部作废：还活着的助手下次来交接会被拒绝并自己退出（检视 M3：停止和解除配对都要调）。 */
    public void forget() {
        nonces.clear();
    }

    private synchronized Sink sink() {
        if (sink == null) sink = VdHelperConnector.get(app);
        return sink;
    }

    /** 助手来交接（provider 的 binder 线程）。 */
    public Bundle offer(Bundle extras, int callingUid, int callingPid) {
        IBinder binder = extras == null ? null : extras.getBinder(VdHelperHandoff.KEY_BINDER);
        String nonce = extras == null ? null : extras.getString(VdHelperHandoff.KEY_NONCE);
        Boolean resumed;
        synchronized (this) {
            VdHelperHandoff.Reject why = VdHelperHandoff.check(callingUid, callingPid,
                    extras == null ? -1 : extras.getInt(VdHelperHandoff.KEY_UID, -1),
                    extras == null ? -1 : extras.getInt(VdHelperHandoff.KEY_PID, -1),
                    extras == null ? null : extras.getString(VdHelperHandoff.KEY_APK),
                    appApk, binder != null);
            if (why != null) return reject(callingUid, callingPid, why);
            // 口令不对就不碰对方给的 Binder
            resumed = nonces.isResume(nonce);
            if (resumed == null) return reject(callingUid, callingPid, VdHelperHandoff.Reject.BAD_NONCE);
        }
        IVdService service = IVdService.Stub.asInterface(binder);
        int[] id = probe.identity(service);
        VdHelperHandoff.Reject why = VdHelperHandoff.checkService(id == null ? null : id[0], id == null ? null : id[1],
                id == null ? null : id[2], callingPid, VdShellService.VERSION);
        if (why != null) return reject(callingUid, callingPid, why);
        String next;
        synchronized (this) {
            // 锁外那段时间里口令可能已被别的交接用掉，或者被 forget 作废：这里再核一次
            next = nonces.accept(nonce);
        }
        if (next == null) return reject(callingUid, callingPid, VdHelperHandoff.Reject.BAD_NONCE);
        // 集成检视 A6：连接器还要这一代才回成功（先问连接器，再回复）
        if (!sink().onHandoff(service, callingPid, callingUid, resumed)) {
            synchronized (this) {
                nonces.revokeResume(next);
            }
            return reject(callingUid, callingPid, VdHelperHandoff.Reject.NOT_WANTED);
        }
        Bundle reply = new Bundle();
        reply.putBoolean(VdHelperHandoff.KEY_ACCEPTED, true);
        reply.putString(VdHelperHandoff.KEY_NEXT, next);
        reply.putBinder(VdHelperHandoff.KEY_TOKEN, token);
        AdbLog.i(TAG, "收下助手：pid " + callingPid + " uid " + callingUid + (resumed ? "（重新交接）" : ""));
        return reply;
    }

    // ---- 集成检视 A1：对端确认 ----

    /** 确认口令的有效期（待答和已答用同一个截止时间，复检 F3）。 */
    static final long CHALLENGE_TTL_MS = 15_000;
    /** 口令 → 截止时间（单调时钟）：待答的。 */
    private final java.util.Map<String, Long> challenges = new java.util.HashMap<>();
    /** 口令 → 截止时间：已被 shell 答上、还没被取走的。 */
    private final java.util.Map<String, Long> answered = new java.util.HashMap<>();

    private void purgeLocked(long now) {
        challenges.values().removeIf(until -> now >= until);
        answered.values().removeIf(until -> now >= until);
    }

    /** 发一枚确认口令（16 字节随机数的十六进制）。 */
    public synchronized String issueChallenge() {
        long now = clock.getAsLong();
        purgeLocked(now);
        byte[] b = new byte[16];
        new java.security.SecureRandom().nextBytes(b);
        String t = VdHelperHandoff.hex(b);
        challenges.put(t, now + CHALLENGE_TTL_MS);
        return t;
    }

    /**
     * provider 的 verify：只认 shell 身份（uid 2000）、口令在有效期内且只用一次。复检 F3：先核 uid，不是 shell 就什么都不动
     * （不能让别的调用方把口令消耗掉）；答上的记录沿用同一个截止时间。
     */
    public Bundle verify(String token, int callingUid) {
        boolean ok = false;
        if (callingUid == VdHelperHandoff.SHELL_UID && token != null) {
            synchronized (this) {
                long now = clock.getAsLong();
                purgeLocked(now);
                Long until = challenges.remove(token);
                if (until != null && now < until) {
                    answered.put(token, until);
                    ok = true;
                }
            }
        }
        AdbLog.i(TAG, "对端确认：uid " + callingUid + (ok ? "，通过" : "，不通过"));
        Bundle b = new Bundle();
        b.putBoolean(VdHelperHandoff.KEY_ACCEPTED, ok);
        return b;
    }

    /** 这枚确认口令有没有在截止之前被 shell 答上（查到就用掉）。 */
    public synchronized boolean challengeAnswered(String token) {
        if (token == null) return false;
        long now = clock.getAsLong();
        purgeLocked(now);
        Long until = answered.get(token);
        if (until == null || now >= until) return false;
        answered.remove(token);
        return true;
    }

    /** 调用方不等了（超时、被中断、放弃）：待答和已答的记录一起清掉（复检 F3）。 */
    public synchronized void cancelChallenge(String token) {
        if (token == null) return;
        challenges.remove(token);
        answered.remove(token);
    }

    /** 单测用：还挂着几条记录。 */
    synchronized int challengeRecords() {
        return challenges.size() + answered.size();
    }

    private static Bundle reject(int callingUid, int callingPid, VdHelperHandoff.Reject why) {
        AdbLog.w(TAG, "拒绝交接：" + why.name() + "（调用方 uid " + callingUid + " pid " + callingPid + "）");
        Bundle b = new Bundle();
        b.putBoolean(VdHelperHandoff.KEY_ACCEPTED, false);
        b.putString(VdHelperHandoff.KEY_REASON, why.name());
        return b;
    }
}
