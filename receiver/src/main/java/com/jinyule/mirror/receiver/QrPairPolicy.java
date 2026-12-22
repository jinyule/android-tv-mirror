package com.jinyule.mirror.receiver;

import com.jinyule.mirror.proto.PairQr;
import com.jinyule.mirror.proto.Protocol;

import java.util.ArrayDeque;

/**
 * 二维码配对的电视端判定（DESIGN-qr-pairing §7.4，用户 12-19 拍板 Q3-A），纯逻辑，不碰线程和界面，调用方加锁。
 * <ul>
 *   <li>家里任何一台装了镜投的手机都能让电视显示二维码（不要求投过屏）；</li>
 *   <li>同一时间只显示一个码：正在显示时同一个 {@code id} 的新 {@code show} 替换旧码，
 *       别的 {@code id} 一律 {@code refused busy}（先到先得，别的手机换不掉当前的码）；</li>
 *   <li>换手机提示正在显示时 {@code refused prompt}；</li>
 *   <li>限频：整台电视每分钟最多 {@link #MAX_SHOWS_PER_WINDOW} 次被接受的 {@code show}（含替换），
 *       多出的 {@code refused rate}；被拒的请求不占名额（否则别的设备一直发就能把真主人的「再显示一次」挤掉）；</li>
 *   <li>同时最多 {@link #MAX_CHANNELS} 条二维码连接，多出的直接关；</li>
 *   <li>显示期：手机给的 {@code ttlMs} 钳到 [30 秒, 5 分钟]。</li>
 * </ul>
 * 时间一律是调用方给的单调毫秒时钟。
 */
final class QrPairPolicy {
    static final int MAX_SHOWS_PER_WINDOW = 5;
    static final long RATE_WINDOW_MS = 60_000L;
    static final int MAX_CHANNELS = 2;
    /**
     * 二维码版本超过这个视为不合法（refused bad）。镜投的内容 42 字节，是版本 3（第 30 轮之前 47 字节，版本 4）；
     * 纠错从 L 起时版本 10 能放 271 字节，比协议上限 256 字节大，所以合法内容都放得下。
     */
    static final int MAX_QR_VERSION = 10;

    enum Kind {
        /** 没有正在显示的码：显示新码。 */
        SHOW,
        /** 同一台手机的新码替换旧码（旧 sid 收 hidden replaced）。 */
        REPLACE,
        /** 拒绝，原因见 {@link Decision#why}。 */
        REFUSE
    }

    static final class Decision {
        final Kind kind;
        /** REFUSE 时：{@link Protocol#PAIR_QR_WHY_BUSY} / {@code _PROMPT} / {@code _RATE}。 */
        final String why;
        /** REPLACE 时被替换的旧 sid。 */
        final String replacedSid;
        /** 钳过的显示期。 */
        final long ttlMs;

        private Decision(Kind kind, String why, String replacedSid, long ttlMs) {
            this.kind = kind;
            this.why = why;
            this.replacedSid = replacedSid;
            this.ttlMs = ttlMs;
        }

        static Decision refuse(String why) {
            return new Decision(Kind.REFUSE, why, null, 0);
        }

        boolean accepted() {
            return kind != Kind.REFUSE;
        }

        @Override
        public String toString() {
            return kind + (why != null ? " " + why : "") + (replacedSid != null ? " 替换 " + replacedSid : "")
                    + (ttlMs > 0 ? " ttl=" + ttlMs : "");
        }
    }

    // 当前的码（没有时 sid 为 null）
    private String sid;
    private String id;
    private long deadlineMs;
    /** 最近被接受的 show 的时刻（限频窗口）。 */
    private final ArrayDeque<Long> accepted = new ArrayDeque<Long>();
    private int channels;

    /**
     * 判定一个已经通过字段校验的 {@code show}。接受时立即记为当前的码，显示期从 nowMs 起算
     * （真的显示出来时调用方再用 {@link #restartTtl} 从显示时刻重新起算）。
     */
    Decision onShow(PairQr.Show s, long nowMs, boolean takeoverPromptVisible) {
        if (takeoverPromptVisible) return Decision.refuse(Protocol.PAIR_QR_WHY_PROMPT);
        boolean showing = isShowing(nowMs);
        if (showing && !id.equals(s.id)) return Decision.refuse(Protocol.PAIR_QR_WHY_BUSY);
        prune(nowMs);
        if (accepted.size() >= MAX_SHOWS_PER_WINDOW) return Decision.refuse(Protocol.PAIR_QR_WHY_RATE);
        accepted.addLast(nowMs);
        long ttl = PairQr.clampTtl(s.ttlMs);
        String old = showing ? sid : null;
        sid = s.sid;
        id = s.id;
        deadlineMs = nowMs + ttl;
        return new Decision(old != null ? Kind.REPLACE : Kind.SHOW, null, old, ttl);
    }

    /** 当前的码真的显示出来了：显示期从这一刻重新起算（手机按收到 shown 的时刻 + ttlMs 算到点，两边对齐）。 */
    void restartTtl(String forSid, long ttlMs, long nowMs) {
        if (forSid != null && forSid.equals(sid)) deadlineMs = nowMs + ttlMs;
    }

    /** hide 是否对得上当前的码（sid 和 id 都要对上；猜不到 sid 的设备什么都做不了）。 */
    boolean matches(String hideSid, String hideId) {
        return sid != null && sid.equals(hideSid) && id.equals(hideId);
    }

    /** 撤掉当前的码（sid 对得上才撤）。返回是否撤了。 */
    boolean clear(String forSid) {
        if (sid == null || !sid.equals(forSid)) return false;
        sid = null;
        id = null;
        deadlineMs = 0;
        return true;
    }

    /** 有没有正在显示（且没过显示期）的码。 */
    boolean isShowing(long nowMs) {
        return sid != null && nowMs < deadlineMs;
    }

    String currentSid() {
        return sid;
    }

    String currentId() {
        return id;
    }

    long deadlineMs() {
        return deadlineMs;
    }

    /** 新的二维码连接：已有 {@link #MAX_CHANNELS} 条时返回 false（调用方直接关）。 */
    boolean openChannel() {
        if (channels >= MAX_CHANNELS) return false;
        channels++;
        return true;
    }

    void closeChannel() {
        if (channels > 0) channels--;
    }

    int channels() {
        return channels;
    }

    private void prune(long nowMs) {
        while (!accepted.isEmpty() && nowMs - accepted.peekFirst() >= RATE_WINDOW_MS) accepted.removeFirst();
    }
}
