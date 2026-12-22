package com.jinyule.mirror.proto;

import java.util.Map;
import java.util.Random;

/**
 * 二维码配对消息 {@link Protocol#PAIR_QR} / {@link Protocol#PAIR_QR_STATE} 的拼装、解析和校验（纯函数，两端共用）。
 * 线上格式见 docs/DESIGN.md 第 5 节和 DESIGN-qr-pairing §7.3。
 *
 * <p>约定：对端给的东西不可信。解析失败（缺必填字段、取值不合法、v 不支持）一律返回 null；
 * 数值超范围钳住；未知的 why 按约定归一（hide → cancel，state → error）。
 *
 * <p>安全：{@code qr} 里含无线调试配对密码。<b>任何日志都不能直接打 KV 或 {@code qr}</b>，
 * 用 {@link #redact(KeyValues)}；{@link Show#toString()} 也已打码。
 *
 * <p>清零（O39）：手机端拼 show 用 {@link #show(String, String, String, char[], long)}，二维码内容从 {@code char[]} 直接写进
 * 消息负载，中间不经过 String / StringBuilder；调用方用完自己的数组清零，负载由发送方写完清零。
 * String 版只给命令行工具和单测用（内容本来就是命令行参数 / 常量）。电视端解析出的 {@link Show#qr} 仍是 String：
 * KV 解码本身就出 String，二维码要显示在屏幕上、线路上是明文，清不清内存意义不大，不改。
 */
public final class PairQr {
    private PairQr() {}

    // KV 键名（两端都用这里的常量，不手写）
    public static final String KEY_V = "v";
    public static final String KEY_OP = "op";
    public static final String KEY_SID = "sid";
    public static final String KEY_ID = "id";
    public static final String KEY_NAME = "name";
    public static final String KEY_QR = "qr";
    public static final String KEY_TTL_MS = "ttlMs";
    public static final String KEY_WHY = "why";
    public static final String KEY_STATE = "state";

    /** AOSP {@code AdbQrCode} 的格式：{@code WIFI:T:ADB;S:<服务名>;P:<密码>;;}。 */
    public static final String QR_PREFIX = "WIFI:T:ADB;S:";
    public static final String QR_PASSWORD_MARK = ";P:";
    public static final String QR_SUFFIX = ";;";

    public static final int SID_MIN_LENGTH = 8;
    public static final int SID_MAX_LENGTH = 16;
    /** {@link #newSid} 生成的长度。 */
    public static final int SID_LENGTH = 12;
    /** 手机 id 的最大长度（UUID 是 36）。 */
    public static final int MAX_ID_LENGTH = 64;

    private static final String SID_CHARS = "0123456789abcdefghijklmnopqrstuvwxyz";

    // ---------------- 解析结果 ----------------

    /** op=show。字段都已校验；ttlMs 已钳到 [MIN, MAX]；name 已去首尾空白，可能为空（电视用 _noname 文案）。 */
    public static final class Show {
        public final String sid;
        public final String id;
        public final String name;
        /**
         * 二维码内容，含密码：不进日志、不进 Intent。电视端的边界（O39）：KV 解码出来就是 String，要编码成屏幕上的
         * 二维码，所以这里不用 char[]。
         */
        public final String qr;
        public final long ttlMs;

        public Show(String sid, String id, String name, String qr, long ttlMs) {
            this.sid = sid;
            this.id = id;
            this.name = name;
            this.qr = qr;
            this.ttlMs = ttlMs;
        }

        /** 不含 qr。 */
        @Override
        public String toString() {
            return "Show{sid=" + sid + ", id=***, name=" + name + ", qr=" + redactedQr(qr) + ", ttlMs=" + ttlMs + "}";
        }
    }

    /** op=hide。why 已归一成 §7.3 的五个取值之一（未知、没带 → cancel）。 */
    public static final class Hide {
        public final String sid;
        public final String id;
        public final String why;

        public Hide(String sid, String id, String why) {
            this.sid = sid;
            this.id = id;
            this.why = why;
        }

        @Override
        public String toString() {
            return "Hide{sid=" + sid + ", id=***, why=" + why + "}";
        }
    }

    /**
     * PAIR_QR_STATE。state 是 shown / hidden / refused 之一（可以用 == 比较 Protocol 常量）；
     * shown 时 why 为 null、ttlMs 已钳到 [MIN, MAX]；hidden / refused 时 why 已归一（未知、没带 → error）、ttlMs 为 0。
     */
    public static final class State {
        public final String sid;
        public final String state;
        public final String why;
        public final long ttlMs;

        public State(String sid, String state, String why, long ttlMs) {
            this.sid = sid;
            this.state = state;
            this.why = why;
            this.ttlMs = ttlMs;
        }

        public boolean isShown() {
            return state == Protocol.PAIR_QR_SHOWN;
        }

        public boolean isHidden() {
            return state == Protocol.PAIR_QR_HIDDEN;
        }

        public boolean isRefused() {
            return state == Protocol.PAIR_QR_REFUSED;
        }

        @Override
        public String toString() {
            return "State{sid=" + sid + ", " + state + (why != null ? ", why=" + why : "")
                    + (ttlMs > 0 ? ", ttlMs=" + ttlMs : "") + "}";
        }
    }

    // ---------------- 拼消息 ----------------

    /**
     * 手机发 op=show。ttlMs 先钳到 [MIN, MAX]。参数不合法（sid / id / qr 不符合 §7.3）抛 IllegalArgumentException：
     * 这是调用方的错，不该发出去。name 为 null 当空串。
     */
    public static Message show(String sid, String id, String name, char[] qr, long ttlMs) {
        requireSid(sid);
        requireId(id);
        if (!isValidQr(qr)) throw new IllegalArgumentException("qr 格式不对（长度 " + (qr == null ? 0 : qr.length) + "）");
        // 负载和 KeyValues 拼出来的逐字节相同（键的顺序 v、op、sid、id、name、qr、ttlMs）；qr 那一行从 char[] 直接写字节
        // （已校验只含可打印 ASCII：一个字符一个字节，不用转义换行）
        byte[] head = new KeyValues()
                .put(KEY_V, Protocol.PAIR_QR_VERSION)
                .put(KEY_OP, Protocol.PAIR_QR_OP_SHOW)
                .put(KEY_SID, sid)
                .put(KEY_ID, id)
                .put(KEY_NAME, name == null ? "" : name)
                .encode();
        byte[] tail = new KeyValues().put(KEY_TTL_MS, clampTtl(ttlMs)).encode();
        int qrStart = head.length + KEY_QR.length() + 1;
        byte[] payload = new byte[qrStart + qr.length + 1 + tail.length];
        System.arraycopy(head, 0, payload, 0, head.length);
        int i = head.length;
        for (int k = 0; k < KEY_QR.length(); k++) payload[i++] = (byte) KEY_QR.charAt(k);
        payload[i++] = '=';
        for (char c : qr) payload[i++] = (byte) c;
        payload[i++] = '\n';
        System.arraycopy(tail, 0, payload, i, tail.length);
        return new Message(Protocol.PAIR_QR, 0, 0L, payload);
    }

    /**
     * 同上，二维码内容是 String。只给命令行工具（testsender：内容来自命令行参数）和单测用，这里的 String 是那一侧的边界，
     * 清不掉；手机 App 用 char[] 版（O39）。临时转出的数组用完清零。
     */
    public static Message show(String sid, String id, String name, String qr, long ttlMs) {
        char[] c = qr == null ? null : qr.toCharArray();
        try {
            return show(sid, id, name, c, ttlMs);
        } finally {
            if (c != null) java.util.Arrays.fill(c, '\0');
        }
    }

    /** 手机发 op=hide。why 必须是 §7.3 hide 的五个取值之一，否则抛 IllegalArgumentException。 */
    public static Message hide(String sid, String id, String why) {
        requireSid(sid);
        requireId(id);
        if (why == null || !normalizeHideWhy(why).equals(why)) {
            throw new IllegalArgumentException("未知 hide why: " + why);
        }
        KeyValues kv = new KeyValues()
                .put(KEY_V, Protocol.PAIR_QR_VERSION)
                .put(KEY_OP, Protocol.PAIR_QR_OP_HIDE)
                .put(KEY_SID, sid)
                .put(KEY_ID, id)
                .put(KEY_WHY, why);
        return Message.kv(Protocol.PAIR_QR, kv);
    }

    /**
     * 电视发 PAIR_QR_STATE。state 必须是 shown / hidden / refused；shown 时写钳过的 ttlMs、不写 why；
     * 其余写 why（null 时按 error）、不写 ttlMs（调用方传 0）。sid 不合法时照样回（手机发来的 sid 本身就坏，
     * 例如 refused bad），写空串。
     */
    public static Message state(String sid, String state, String why, long ttlMs) {
        String st = normalizeState(state);
        if (st == null) throw new IllegalArgumentException("未知 state: " + state);
        KeyValues kv = new KeyValues()
                .put(KEY_V, Protocol.PAIR_QR_VERSION)
                .put(KEY_SID, isValidSid(sid) ? sid : "")
                .put(KEY_STATE, st);
        if (st == Protocol.PAIR_QR_SHOWN) {
            kv.put(KEY_TTL_MS, clampTtl(ttlMs));
        } else {
            kv.put(KEY_WHY, why == null || why.isEmpty() ? Protocol.PAIR_QR_WHY_ERROR : why);
        }
        return Message.kv(Protocol.PAIR_QR_STATE, kv);
    }

    // ---------------- 解析 ----------------

    /** 消息里的 v：没带、不是整数、≤ 0 → 0。电视用它区分 refused version（v 不支持）和 refused bad。 */
    public static int version(KeyValues kv) {
        if (kv == null || !kv.has(KEY_V)) return 0;
        long n;
        try {
            n = Long.parseLong(kv.get(KEY_V, "").trim());
        } catch (NumberFormatException e) {
            return 0;
        }
        if (n <= 0) return 0;
        return n > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) n;
    }

    /** v 是本端支持的版本（现在只有 1）。 */
    public static boolean isSupportedVersion(KeyValues kv) {
        return version(kv) == Protocol.PAIR_QR_VERSION;
    }

    /** 消息里的 op：返回 {@link Protocol#PAIR_QR_OP_SHOW} / {@link Protocol#PAIR_QR_OP_HIDE}（可以用 == 比较）；没带或未知 → null。 */
    public static String op(KeyValues kv) {
        if (kv == null) return null;
        String v = kv.get(KEY_OP, "").trim();
        if (Protocol.PAIR_QR_OP_SHOW.equals(v)) return Protocol.PAIR_QR_OP_SHOW;
        if (Protocol.PAIR_QR_OP_HIDE.equals(v)) return Protocol.PAIR_QR_OP_HIDE;
        return null;
    }

    /** 解析 op=show；v 不支持、op 不是 show、sid / id / qr / ttlMs 缺或不合法 → null。 */
    public static Show parseShow(KeyValues kv) {
        if (!isSupportedVersion(kv) || op(kv) != Protocol.PAIR_QR_OP_SHOW) return null;
        String sid = kv.get(KEY_SID, "").trim();
        String id = kv.get(KEY_ID, "").trim();
        String qr = kv.get(KEY_QR, null);
        if (!isValidSid(sid) || !isValidId(id) || !isValidQr(qr)) return null;
        long ttl = readLong(kv, KEY_TTL_MS);
        if (ttl == Long.MIN_VALUE) return null;
        String name = kv.get(KEY_NAME, "").trim();
        return new Show(sid, id, name, qr, clampTtl(ttl));
    }

    /** 解析 op=hide；v 不支持、op 不是 hide、sid / id 缺或不合法 → null。why 未知或没带按 cancel。 */
    public static Hide parseHide(KeyValues kv) {
        if (!isSupportedVersion(kv) || op(kv) != Protocol.PAIR_QR_OP_HIDE) return null;
        String sid = kv.get(KEY_SID, "").trim();
        String id = kv.get(KEY_ID, "").trim();
        if (!isValidSid(sid) || !isValidId(id)) return null;
        return new Hide(sid, id, normalizeHideWhy(kv.get(KEY_WHY, "").trim()));
    }

    /**
     * 解析 PAIR_QR_STATE；v 不支持、state 缺或未知 → null。sid 可以为空（电视对坏请求回的 refused bad），否则必须合法。
     * shown 必须带合法的 ttlMs（钳到 [MIN, MAX]），否则 null。
     */
    public static State parseState(KeyValues kv) {
        if (!isSupportedVersion(kv)) return null;
        String st = normalizeState(kv.get(KEY_STATE, "").trim());
        if (st == null) return null;
        String sid = kv.get(KEY_SID, "").trim();
        if (!sid.isEmpty() && !isValidSid(sid)) return null;
        if (st == Protocol.PAIR_QR_SHOWN) {
            long ttl = readLong(kv, KEY_TTL_MS);
            if (ttl == Long.MIN_VALUE) return null;
            return new State(sid, st, null, clampTtl(ttl));
        }
        return new State(sid, st, normalizeStateWhy(st, kv.get(KEY_WHY, "").trim()), 0L);
    }

    // ---------------- 校验和工具 ----------------

    /**
     * 二维码内容是否可用：非空，UTF-8 不超过 {@link Protocol#PAIR_QR_MAX_BYTES} 字节，只含可打印 ASCII（0x20–0x7E），
     * 以 {@code WIFI:T:ADB;S:} 开头、{@code ;;} 结尾，中间有 {@code ;P:}。
     */
    public static boolean isValidQr(String qr) {
        return qr != null && validQr(qr);
    }

    /** 同上，内容在 char[] 里（CharBuffer.wrap 不复制、不转 String；O39）。 */
    public static boolean isValidQr(char[] qr) {
        return qr != null && validQr(java.nio.CharBuffer.wrap(qr));
    }

    private static boolean validQr(CharSequence qr) {
        int len = qr.length();
        if (len > Protocol.PAIR_QR_MAX_BYTES) return false; // 全是 ASCII 时字符数 = 字节数
        for (int i = 0; i < len; i++) {
            char c = qr.charAt(i);
            if (c < 0x20 || c > 0x7E) return false;
        }
        if (len < QR_PREFIX.length() + QR_SUFFIX.length()) return false;
        if (!regionIs(qr, 0, QR_PREFIX) || !regionIs(qr, len - QR_SUFFIX.length(), QR_SUFFIX)) return false;
        // 同 String.indexOf：前缀之后第一个 ;P:，要在前缀之后至少隔一个字符（服务名非空），且不压到结尾的 ;;
        int last = len - QR_SUFFIX.length() - QR_PASSWORD_MARK.length();
        for (int p = QR_PREFIX.length(); p + QR_PASSWORD_MARK.length() <= len; p++) {
            if (regionIs(qr, p, QR_PASSWORD_MARK)) return p > QR_PREFIX.length() && p <= last;
        }
        return false;
    }

    private static boolean regionIs(CharSequence s, int from, String what) {
        for (int k = 0; k < what.length(); k++) {
            if (s.charAt(from + k) != what.charAt(k)) return false;
        }
        return true;
    }

    /** 显示期钳到 [{@link Protocol#PAIR_QR_TTL_MIN_MS}, {@link Protocol#PAIR_QR_TTL_MAX_MS}]。 */
    public static long clampTtl(long ttlMs) {
        return ProtocolFields.clamp(ttlMs, Protocol.PAIR_QR_TTL_MIN_MS, Protocol.PAIR_QR_TTL_MAX_MS);
    }

    /** sid：8–16 位 [0-9a-z]。 */
    public static boolean isValidSid(String sid) {
        if (sid == null || sid.length() < SID_MIN_LENGTH || sid.length() > SID_MAX_LENGTH) return false;
        for (int i = 0; i < sid.length(); i++) {
            char c = sid.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'z'))) return false;
        }
        return true;
    }

    /** 手机 id（和 HELLO 的 id 同一个值，UUID）：1–64 个字符，只含字母、数字、'-'、'_'、'.'。不是认证。 */
    public static boolean isValidId(String id) {
        if (id == null || id.isEmpty() || id.length() > MAX_ID_LENGTH) return false;
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.';
            if (!ok) return false;
        }
        return true;
    }

    /** 生成一个新的 sid（{@link #SID_LENGTH} 位 [0-9a-z]）。手机传 SecureRandom。 */
    public static String newSid(Random rnd) {
        char[] c = new char[SID_LENGTH];
        for (int i = 0; i < c.length; i++) c[i] = SID_CHARS.charAt(rnd.nextInt(SID_CHARS.length()));
        return new String(c);
    }

    /**
     * 日志用：把 KV 打成文本，{@code qr} 换成「（已隐去，长度 N）」，手机 id 换成 ***。null → "null"。
     * 记 PAIR_QR 的 KV 只能用它（Session.readHello 对 BYE 的原样打印不能照抄）。
     */
    public static String redact(KeyValues kv) {
        if (kv == null) return "null";
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (Map.Entry<String, String> e : kv.asMap().entrySet()) {
            if (!first) sb.append(", ");
            first = false;
            sb.append(e.getKey()).append('=');
            sb.append(KEY_QR.equals(e.getKey()) ? redactedQr(e.getValue()) : KEY_ID.equals(e.getKey()) ? "***" : e.getValue());
        }
        return sb.append('}').toString();
    }

    static String redactedQr(String qr) {
        return "（已隐去，长度 " + (qr == null ? 0 : qr.length()) + "）";
    }

    /** hide 的 why：已知取值返回对应常量（可以用 == 比较）；未知、空 → cancel。 */
    public static String normalizeHideWhy(String why) {
        if (Protocol.PAIR_QR_WHY_PAIRED.equals(why)) return Protocol.PAIR_QR_WHY_PAIRED;
        if (Protocol.PAIR_QR_WHY_FALLBACK.equals(why)) return Protocol.PAIR_QR_WHY_FALLBACK;
        if (Protocol.PAIR_QR_WHY_TIMEOUT.equals(why)) return Protocol.PAIR_QR_WHY_TIMEOUT;
        if (Protocol.PAIR_QR_WHY_FAILED.equals(why)) return Protocol.PAIR_QR_WHY_FAILED;
        return Protocol.PAIR_QR_WHY_CANCEL;
    }

    private static String normalizeState(String state) {
        if (Protocol.PAIR_QR_SHOWN.equals(state)) return Protocol.PAIR_QR_SHOWN;
        if (Protocol.PAIR_QR_HIDDEN.equals(state)) return Protocol.PAIR_QR_HIDDEN;
        if (Protocol.PAIR_QR_REFUSED.equals(state)) return Protocol.PAIR_QR_REFUSED;
        return null;
    }

    private static final String[] REFUSED_WHYS = {
            Protocol.PAIR_QR_WHY_BUSY, Protocol.PAIR_QR_WHY_PROMPT, Protocol.PAIR_QR_WHY_RATE,
            Protocol.PAIR_QR_WHY_BAD, Protocol.PAIR_QR_WHY_VERSION, Protocol.PAIR_QR_WHY_ERROR,
    };
    private static final String[] HIDDEN_WHYS = {
            Protocol.PAIR_QR_WHY_PHONE, Protocol.PAIR_QR_WHY_USER, Protocol.PAIR_QR_WHY_LEFT,
            Protocol.PAIR_QR_WHY_BUSY, Protocol.PAIR_QR_WHY_TTL, Protocol.PAIR_QR_WHY_REPLACED,
            Protocol.PAIR_QR_WHY_GONE, Protocol.PAIR_QR_WHY_ERROR,
    };

    /** state 的 why：按 state 的取值表归一（返回常量，可以用 == 比较）；不在表里 → error。 */
    static String normalizeStateWhy(String state, String why) {
        String[] table = state == Protocol.PAIR_QR_REFUSED ? REFUSED_WHYS : HIDDEN_WHYS;
        for (String w : table) {
            if (w.equals(why)) return w;
        }
        return Protocol.PAIR_QR_WHY_ERROR;
    }

    /** 读整数字段；没带或不是整数 → Long.MIN_VALUE。 */
    private static long readLong(KeyValues kv, String key) {
        if (!kv.has(key)) return Long.MIN_VALUE;
        try {
            return Long.parseLong(kv.get(key, "").trim());
        } catch (NumberFormatException e) {
            return Long.MIN_VALUE;
        }
    }

    private static void requireSid(String sid) {
        if (!isValidSid(sid)) throw new IllegalArgumentException("sid 不合法: " + sid);
    }

    private static void requireId(String id) {
        if (!isValidId(id)) throw new IllegalArgumentException("id 不合法: " + id);
    }
}
