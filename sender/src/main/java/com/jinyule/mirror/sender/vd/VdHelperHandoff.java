/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/shell/HelperHandoff.kt@c1d5ff108，Kotlin→Java。
 * 删去/改动：删去 USB 启动脚本、root/su 启动命令、调用方类别诊断和 HandoffDiagnostics；authority 改为「包名.vdhelper」、
 * 进程名改为「包名:vdhelper」；启动命令加了可替换的 Variant（默认与 Mika 相同）；Reject 改成 Java 命名并加 WRONG_VERSION；
 * 新增参数解析、/proc cmdline 的 argv0、Binder 自报身份核对等纯函数（方便 JVM 单测）。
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
package com.jinyule.mirror.sender.vd;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * shell 助手（{@link VdHelperMain}）把 {@link VdShellService} 的 Binder 交给镜投时双方共用的约定：
 * provider 的方法名和 Bundle 键、助手的进程名、启动命令，以及镜投一侧收下之前要过的检查。
 */
public final class VdHelperHandoff {
    public static final int SHELL_UID = 2000;
    public static final int ROOT_UID = 0;
    static final int PER_USER_RANGE = 100_000;
    public static final String METHOD_ATTACH = "attach";
    /** 集成检视 A1：对端确认（shell 里 {@code content call} 回调，交回一次性确认口令）。 */
    public static final String METHOD_VERIFY = "verify";
    public static final String HELPER_CLASS = "com.jinyule.mirror.sender.vd.VdHelperMain";

    // 助手 → 镜投
    public static final String KEY_NONCE = "nonce";
    public static final String KEY_BINDER = "binder";
    public static final String KEY_UID = "uid";
    public static final String KEY_PID = "pid";
    public static final String KEY_APK = "apk";

    // 镜投 → 助手
    public static final String KEY_ACCEPTED = "accepted";
    public static final String KEY_NEXT = "next";
    public static final String KEY_TOKEN = "token";
    public static final String KEY_REASON = "reason";

    private VdHelperHandoff() {
    }

    /** 交接用的 provider（清单里登记的是 {@code ${applicationId}.vdhelper}）。 */
    public static String authority(String packageName) {
        return packageName + ".vdhelper";
    }

    /**
     * 对端确认命令（集成检视 A1）：在 adb 连接上执行，以 shell 身份回调镜投的 provider 交回确认口令。token 只含十六进制，
     * 不经过任何拼接风险。
     */
    public static String verifyCommand(String packageName, int userId, String token) {
        if (token == null || !token.matches("[0-9a-f]{16,128}")) throw new IllegalArgumentException("确认口令格式不对");
        return "content call --user " + userId + " --uri content://" + authority(packageName) + " --method "
                + METHOD_VERIFY + " --arg " + token;
    }

    /** 助手的进程名（app_process 的 --nice-name）；同时用来认出旧的助手实例。 */
    public static String processName(String packageName) {
        return packageName + ":vdhelper";
    }

    /**
     * 启动命令的变体。正式版只用 Mika 形态（检视 m11）；交接后流开着盯 2.5 秒、关连接、再盯 1 秒（M5 决定，
     * 时序在 HelperRound）。{@link #MIKA_CLOSE_ON_HANDOFF} 只给 debug 构建做对照，release 里连接器忽略切换。
     */
    public enum Variant {
        /** Mika 形态（EXP-R1 推荐）：交接到手后流先开着盯住，助手没死才关流。 */
        MIKA(true),
        /** 对照（只在 debug 构建可切）：Mika 命令，但交接一到手就关流（POC 第一版的做法）。 */
        MIKA_CLOSE_ON_HANDOFF(false);

        /** 交接到手后，是否在关 adb 连接之前先盯住助手。 */
        public final boolean verifyBeforeClose;

        Variant(boolean verifyBeforeClose) {
            this.verifyBeforeClose = verifyBeforeClose;
        }
    }

    /** 当前使用的启动命令变体（POC 可替换点）。 */
    public static final Variant DEFAULT_VARIANT = Variant.MIKA;

    /** 用 {@link #DEFAULT_VARIANT} 拼启动命令。 */
    public static String command(String apkPath, String packageName, int appUid, String certPin) {
        return command(DEFAULT_VARIANT, apkPath, packageName, appUid, certPin);
    }

    /**
     * 经 adbd 的 exec: 服务执行的命令（adbd 用 {@code sh -c} 跑它）。流一关，adbd 就把 sh 那一组进程都杀掉，
     * 所以助手用 setsid 另起会话；sh 再 {@code read} 等着，直到 App 收到交接后关流，
     * 免得 setsid 还没生效 sh 就退出、助手被连带杀掉。
     *
     * <p>口令不进命令行（同为 shell 的进程能读 /proc/&lt;pid&gt;/cmdline）：App 开流后写一行 {@link #stdinLine}，
     * sh 读进变量，再用内建 echo 经管道交给助手；助手的标准输入是这条管道，不是 adb 的流。
     * certPin 是镜投签名证书的指纹，不是秘密，放在参数里。
     */
    public static String command(Variant variant, String apkPath, String packageName, int appUid, String certPin) {
        return "read n; (echo \"$n\" | CLASSPATH=" + quote(apkPath) + " "
                + "setsid app_process /system/bin "
                + "--nice-name=" + quote(processName(packageName)) + " " + HELPER_CLASS + " "
                + quote(packageName) + " " + appUid + " " + quote(certPin)
                + " >/dev/null 2>&1 &); read _";
    }

    public static byte[] stdinLine(String nonce) {
        return (nonce + "\n").getBytes(StandardCharsets.UTF_8);
    }

    /** sh 单引号转义：整体用单引号包住，内部的 ' 写成 '\''。 */
    static String quote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    /** 签名证书（DER）的 SHA-256 指纹；多个签名者时排序后用逗号连起来。没有证书返回 null。 */
    public static String certPin(List<byte[]> certs) {
        if (certs == null || certs.isEmpty()) return null;
        List<String> pins = new ArrayList<>(certs.size());
        for (byte[] c : certs) pins.add(hex(sha256(c)));
        Collections.sort(pins);
        return String.join(",", pins);
    }

    private static byte[] sha256(byte[] data) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(data);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String hex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) {
            sb.append(Character.forDigit((x >> 4) & 0xf, 16)).append(Character.forDigit(x & 0xf, 16));
        }
        return sb.toString();
    }

    /** uid 所属的用户（安卓多用户：uid = userId·100000 + appId）。 */
    static int userId(int uid) {
        return uid / PER_USER_RANGE;
    }

    /** 助手以 root 跑着：建虚拟屏等接口核对「包名属于调用方 uid」，root 名下没有包；POC 不降权重起，直接退出。 */
    static boolean isRoot(int uid) {
        return uid == ROOT_UID;
    }

    /** 助手命令行参数：{@code <包名> <镜投 uid> <签名指纹>}。 */
    static final class Args {
        final String packageName;
        final int appUid;
        final String certPin;

        Args(String packageName, int appUid, String certPin) {
            this.packageName = packageName;
            this.appUid = appUid;
            this.certPin = certPin;
        }
    }

    /** 解析助手参数；个数不对、uid 不是数字或是负数、包名/指纹为空都返回 null。 */
    static Args parseArgs(String[] args) {
        if (args == null || args.length < 3) return null;
        int uid;
        try {
            uid = Integer.parseInt(args[1]);
        } catch (NumberFormatException e) {
            return null;
        }
        if (uid < 0 || args[0].isEmpty() || args[2].isEmpty()) return null;
        return new Args(args[0], uid, args[2]);
    }

    /** /proc/&lt;pid&gt;/cmdline 的第一个参数（以 \0 分隔）；--nice-name 改的就是它。 */
    static String argv0(byte[] cmdline) {
        if (cmdline == null) return "";
        int end = 0;
        while (end < cmdline.length && cmdline[end] != 0) end++;
        return new String(cmdline, 0, end, StandardCharsets.UTF_8);
    }

    public enum Reject {
        /** 调用方不是 shell（uid 2000）。 */
        NOT_SHELL,
        /** 助手自报的 uid/pid 和 Binder 看到的调用方对不上。 */
        ID_MISMATCH,
        /** 助手跑的不是当前安装的这份 APK（镜投更新过）：让它退出，重新起一个。 */
        STALE_APK,
        NO_BINDER,
        BAD_NONCE,
        /** Binder 所在的进程不是 shell 身份（IVdService.uid() 不是 2000）。 */
        BINDER_ELSEWHERE,
        /** Binder 的接口版本和本 APK 的 VdShellService.VERSION 不一致。 */
        WRONG_VERSION,
        /** 镜投不要这个助手了：用户停了、这一代已作废，或已有助手（集成检视 A6）。助手收到后退出。 */
        NOT_WANTED,
    }

    /** 不碰 Binder 就能做的检查；通过返回 null。口令另由 {@link VdHelperNonces} 核对。 */
    public static Reject check(int callingUid, int callingPid, int reportedUid, int reportedPid,
                               String helperApk, String appApk, boolean hasBinder) {
        if (callingUid != SHELL_UID) return Reject.NOT_SHELL;
        if (reportedUid != callingUid || reportedPid != callingPid) return Reject.ID_MISMATCH;
        if (!Objects.equals(helperApk, appApk)) return Reject.STALE_APK;
        if (!hasBinder) return Reject.NO_BINDER;
        return null;
    }

    /**
     * 调一次对方 Binder 之后的检查：版本要等于 {@code expectedVersion}、uid 要是 shell、pid 要等于调用方的 pid
     * （检视 m7：照 Mika 的 identity() 核对 Binder 所在进程就是来交接的这个进程）。调用失败（拿不到值）传 null。
     */
    public static Reject checkService(Integer version, Integer uid, Integer pid, int callingPid, int expectedVersion) {
        if (version == null || uid == null || pid == null) return Reject.BINDER_ELSEWHERE;
        if (version != expectedVersion) return Reject.WRONG_VERSION;
        if (uid != SHELL_UID || pid != callingPid) return Reject.BINDER_ELSEWHERE;
        return null;
    }
}
