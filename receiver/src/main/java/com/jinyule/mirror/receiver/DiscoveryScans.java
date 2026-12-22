package com.jinyule.mirror.receiver;

import android.util.Log;

import com.jinyule.mirror.proto.DiscoveryQr;

import java.util.ArrayDeque;
import java.util.Iterator;

/**
 * 发现二维码的令牌登记和「刚被某某手机扫码添加」提示（扫码添加电视，协调者规则 3）。
 * 带着有效令牌连上来的手机就是在电视前扫过码的，不用在电视上确认（BEHAVIOR-SPEC 第 51 节）。没带、过期、不认得的照常处理，
 * 只是会被当成不认识的手机。
 * <ul>
 *   <li>令牌从生成起 {@link #TOKEN_TTL_MS} 内有效：手机保证扫码后 24 小时内都带着它，再加一个换码周期和余量；</li>
 *   <li>存盘，接收端重启后仍认。同一次运行里按单调时钟算年龄；重启后只能按系统时间算，系统时间不可信时不认；</li>
 *   <li>最多记 {@link #KEEP} 个（3 分钟换一个，一整天亮着也够）。</li>
 * </ul>
 * 等待页、确认页（主线程）登记新令牌，接入线程报 HELLO 里的令牌，所以方法都加锁。nowMs 用 elapsedRealtime，wallMs 用系统时间。
 */
final class DiscoveryScans {
    private static final String TAG = "DiscoveryScans";
    /** 提示显示多久。 */
    static final long NOTICE_MS = 5000L;
    static final long TOKEN_TTL_MS = 25L * 3600 * 1000;
    static final int KEEP = 512;

    private static final class Token {
        final String text;
        /** 这次运行里生成的时刻；-1 = 从盘上读回来的。 */
        final long atMs;
        /** 生成时的系统时间；0 = 当时不可信。 */
        final long wallMs;

        Token(String text, long atMs, long wallMs) {
            this.text = text;
            this.atMs = atMs;
            this.wallMs = wallMs;
        }

        boolean valid(long nowMs, long nowWallMs) {
            long age;
            if (atMs >= 0) age = nowMs - atMs;
            else if (wallMs > 0 && trusted(nowWallMs)) age = nowWallMs - wallMs;
            else return false;
            return age >= 0 && age <= TOKEN_TTL_MS;
        }
    }

    /** 新的在前。 */
    private final ArrayDeque<Token> tokens = new ArrayDeque<Token>();
    private TextStorage storage = new TextStorage.Memory();
    private String noticeName;
    private long noticeAt;

    private static final DiscoveryScans INSTANCE = new DiscoveryScans();

    static DiscoveryScans get() {
        return INSTANCE;
    }

    private static boolean trusted(long wallMs) {
        return wallMs >= WaitingPage.MIN_TRUSTED_WALL_MS;
    }

    /** 服务启动时接上存盘；这次运行里已经登记的保留。 */
    synchronized void attach(TextStorage s) {
        storage = s;
        String text = s.load();
        if (text == null) return;
        for (String line : text.split("\n")) {
            int at = line.indexOf(' ');
            if (at < 0 || tokens.size() >= KEEP) continue;
            String t = line.substring(0, at);
            if (!DiscoveryQr.isValidToken(t) || find(t) != null) continue;
            try {
                tokens.addLast(new Token(t, -1, Long.parseLong(line.substring(at + 1))));
            } catch (NumberFormatException ignored) {
                // 坏的一行，不要
            }
        }
    }

    /** 电视上生成了新码。 */
    synchronized void issued(String token, long nowMs, long wallMs) {
        if (token == null) return;
        Token old = find(token);
        if (old != null) tokens.remove(old);
        tokens.addFirst(new Token(token, nowMs, trusted(wallMs) ? wallMs : 0));
        for (Iterator<Token> it = tokens.iterator(); it.hasNext(); ) {
            Token t = it.next();
            // 从盘上读回来、现在还算不出年龄的（没校时）先留着
            boolean unknownAge = t.atMs < 0 && t.wallMs > 0 && !trusted(wallMs);
            if (!unknownAge && !t.valid(nowMs, wallMs)) it.remove();
        }
        while (tokens.size() > KEEP) tokens.removeLast();
        save();
    }

    private void save() {
        StringBuilder sb = new StringBuilder();
        for (Token t : tokens) if (t.wallMs > 0) sb.append(t.text).append(' ').append(t.wallMs).append('\n');
        storage.save(sb.toString());
    }

    private Token find(String token) {
        for (Token t : tokens) if (t.text.equals(token)) return t;
        return null;
    }

    /**
     * 手机的 HELLO 到了（接入线程）。token 为 null（老手机、没扫码）时什么都不做。
     * 有效的令牌：登记「扫码添加」提示；过期、不认得（清空过、别的电视的码）：只记日志。日志里不写令牌本身。
     *
     * @return 这台手机是不是扫过这台电视的码
     */
    synchronized boolean onHello(String token, String phoneName, long nowMs, long wallMs) {
        if (token == null) return false;
        Token t = find(token);
        boolean known = t != null && t.valid(nowMs, wallMs);
        if (known) {
            noticeName = phoneName == null ? "" : phoneName;
            noticeAt = nowMs;
            Log.i(TAG, "手机扫码添加：" + noticeName);
        } else {
            Log.i(TAG, "手机带的令牌" + (t == null ? "不认得" : "过期了") + "，当作没扫码");
        }
        return known;
    }

    /** 令牌这一刻还算不算（不登记提示）。 */
    synchronized boolean valid(String token, long nowMs, long wallMs) {
        Token t = token == null ? null : find(token);
        return t != null && t.valid(nowMs, wallMs);
    }

    /** 忘掉手机（一台或全部）：以前显示过的码全部作废，不知道忘掉的那台拍过哪一张。调用方随后要换新码。 */
    synchronized void forgetTokens() {
        tokens.clear();
        save();
    }

    /** 这一刻要显示的提示里的手机名；没有提示（没扫过、超过 5 秒）时为 null。名字为空串时由调用方用通用说法。 */
    synchronized String notice(long nowMs) {
        if (noticeName == null || nowMs < noticeAt || nowMs - noticeAt >= NOTICE_MS) return null;
        return noticeName;
    }

    /** 测试用。 */
    synchronized void reset() {
        tokens.clear();
        storage = new TextStorage.Memory();
        noticeName = null;
        noticeAt = 0;
    }
}
