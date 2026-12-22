package com.jinyule.mirror.sender.adb;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Random;

/**
 * 无线调试「使用二维码配对设备」的二维码内容、服务名和密码（DESIGN-qr-pairing §8.1、§10.3；从 spike 的 debug 原型
 * {@code QrPairPayload} 正式化）。纯函数，JVM 单测见 AdbQrPayloadTest。
 *
 * <p>格式（AOSP Settings {@code wifi/dpp/AdbQrCode.java}、adb {@code docs/dev/adb_wifi.md}）：
 * {@code WIFI:T:ADB;S:<服务名>;P:<密码>;;}。手机系统扫到后按这个服务名注册 {@code _adb-tls-pairing._tcp}、
 * 用这个密码开配对服务；镜投按服务名找到它（只认本机地址），用同一个密码走 SPAKE2。
 *
 * <p>约束（比系统窄，免得撞上转义和厂商改动）：服务名 {@link #PREFIX} + 5 位 {@code [a-z0-9]}；
 * 密码 12 位 {@code [A-Za-z0-9]}（约 71 比特），不含要转义的字符。密码只用 {@code char[]}，用完调用方 {@link #wipe}。
 *
 * <p>长度（第 30 轮，远处好扫）：整串 {@link #CONTENT_LEN} = 42 字节，正好是版本 3（29 模块）纠错 M 字节模式的容量，
 * 电视按「同样版本里纠错能多高就多高」编成 3-M；原来服务名随机 10 位、共 47 字节，是 4-M（33 模块）。服务名不是秘密
 * （mDNS 里谁都看得见），只用来在本机冒出的配对服务里认出自己的那个，5 位约 26 比特足够；密码不动。
 */
public final class AdbQrPayload {
    /** 服务名前缀，照 Android Studio（防厂商有特判；改前缀只改这一个常量，真机待确认 #14）。 */
    public static final String PREFIX = "studio-";
    static final int NAME_RANDOM_LEN = 5;
    public static final int PASSWORD_LEN = 12;
    /** 我们生成的二维码内容的长度（不用转义）：13 + 7 + 5 + 3 + 12 + 2。 */
    static final int CONTENT_LEN = 42;
    static final int MAX_NAME_BYTES = 63;
    /** 配对码弹框（「使用配对码配对设备」）的服务名前缀：{@code adb-<序列号>-<随机>}（真机待确认 #15）。 */
    static final String CODE_DIALOG_PREFIX = "adb-";
    private static final String NAME_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789";
    private static final String PASSWORD_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";

    private AdbQrPayload() {
    }

    public static SecureRandom secureRandom() {
        return new SecureRandom();
    }

    /** 新服务名（不是秘密，可以进日志和持久化）。 */
    public static String newServiceName(Random r) {
        StringBuilder sb = new StringBuilder(PREFIX);
        for (int i = 0; i < NAME_RANDOM_LEN; i++) sb.append(NAME_CHARS.charAt(r.nextInt(NAME_CHARS.length())));
        return sb.toString();
    }

    /** 新密码（秘密：不进日志、不落盘、不进 Intent；用完 {@link #wipe}）。 */
    public static char[] newPassword(Random r) {
        char[] p = new char[PASSWORD_LEN];
        for (int i = 0; i < p.length; i++) p[i] = PASSWORD_CHARS.charAt(r.nextInt(PASSWORD_CHARS.length()));
        return p;
    }

    /** 清零；null 什么都不做。 */
    public static void wipe(char[] secret) {
        if (secret != null) Arrays.fill(secret, '\0');
    }

    /** 服务名能不能用：1–63 字节，只含字母、数字、连字符，不以连字符开头或结尾。 */
    public static boolean validName(String name) {
        if (name == null || name.isEmpty()) return false;
        if (name.getBytes(StandardCharsets.UTF_8).length > MAX_NAME_BYTES) return false;
        if (name.charAt(0) == '-' || name.charAt(name.length() - 1) == '-') return false;
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c == '-';
            if (!ok) return false;
        }
        return true;
    }

    /** 密码能不能用：6–64 位可打印 ASCII（系统只要求非空；下限 6 是我们自己定的）。 */
    public static boolean validPassword(char[] pwd) {
        if (pwd == null || pwd.length < 6 || pwd.length > 64) return false;
        for (char c : pwd) if (c < 0x21 || c > 0x7e) return false;
        return true;
    }

    /**
     * 二维码内容（含密码：只交给 {@code PairQr.show}，不进日志；O39：是 {@code char[]}，调用方用完 {@link #wipe}，
     * 中间不经过 String / StringBuilder）。{@code \ ; , : "} 按 ZXing 约定加反斜杠（AdbQrCode.removeBackSlash 会去掉；
     * 我们生成的名字和密码里本来没有）。
     */
    public static char[] content(String name, char[] pwd) {
        if (!validName(name)) throw new IllegalArgumentException("服务名不对");
        if (!validPassword(pwd)) throw new IllegalArgumentException("密码不对");
        int n = QR_HEAD.length() + escapedLength(name) + QR_PWD.length() + QR_TAIL.length();
        for (char c : pwd) n += needsEscape(c) ? 2 : 1;
        char[] out = new char[n];
        int i = put(out, 0, QR_HEAD);
        for (int k = 0; k < name.length(); k++) i = putEscaped(out, i, name.charAt(k));
        i = put(out, i, QR_PWD);
        for (char c : pwd) i = putEscaped(out, i, c);
        put(out, i, QR_TAIL);
        return out;
    }

    private static final String QR_HEAD = "WIFI:T:ADB;S:";
    private static final String QR_PWD = ";P:";
    private static final String QR_TAIL = ";;";

    private static int escapedLength(String s) {
        int n = 0;
        for (int i = 0; i < s.length(); i++) n += needsEscape(s.charAt(i)) ? 2 : 1;
        return n;
    }

    private static boolean needsEscape(char c) {
        return c == '\\' || c == ';' || c == ',' || c == ':' || c == '"';
    }

    private static int put(char[] out, int at, String s) {
        s.getChars(0, s.length(), out, at);
        return at + s.length();
    }

    private static int putEscaped(char[] out, int at, char c) {
        if (needsEscape(c)) out[at++] = '\\';
        out[at++] = c;
        return at;
    }

    /** SPAKE2 口令的字节（ASCII）；调用方用完清零。 */
    static byte[] secretBytes(char[] secret) {
        byte[] b = new byte[secret.length];
        for (int i = 0; i < secret.length; i++) b[i] = (byte) secret[i];
        return b;
    }

    /**
     * mDNS 查到的实例名是不是我们要的那个。重名时 mDNS 会改名成「名字 (2)」一类，也算。
     * 不认前缀匹配：别的客户端（例如电脑上的 Android Studio）的 studio- 服务不能误配。
     */
    public static boolean matches(String found, String wanted) {
        if (found == null || wanted == null || wanted.isEmpty()) return false;
        if (found.equals(wanted)) return true;
        if (!found.startsWith(wanted + " (") || !found.endsWith(")")) return false;
        String n = found.substring(wanted.length() + 2, found.length() - 1);
        if (n.isEmpty()) return false;
        for (int i = 0; i < n.length(); i++) {
            if (n.charAt(i) < '0' || n.charAt(i) > '9') return false;
        }
        return true;
    }

    /** 是系统「使用配对码配对设备」弹框的服务（{@code adb-…}），不是谁扫出来的二维码。 */
    public static boolean isCodeDialogService(String found) {
        return found != null && found.startsWith(CODE_DIALOG_PREFIX);
    }

    /**
     * 本机冒出的这个配对服务是不是「陌生的二维码服务」（§8.3）：不是自己的、也不是配对码弹框的。
     * 说明用户扫到的不是镜投的码。
     */
    public static boolean isForeign(String found, String wanted) {
        if (found == null || found.isEmpty()) return false;
        return !matches(found, wanted) && !isCodeDialogService(found);
    }
}
