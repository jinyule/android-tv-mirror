package com.jinyule.mirror.proto;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Map;
import java.util.Random;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * 「电视记住的手机」用的信任字段（BEHAVIOR-SPEC 第 51 节），两端共用。全部可选，proto 仍为 1，老版本忽略。
 *
 * <p>手机 id 是明文，局域网里能被抄走；原样带一个随机凭据同样能被抄走。所以密钥只在第一次信任时由电视传一次
 * （HELLO_ACK 的 {@link #KEY_KEY}），之后手机每次只带证明：递增计数 {@link #KEY_CTR} 和
 * {@link #KEY_MAC} = HMAC-SHA256(密钥, 前缀 | tvId | 手机 id | 计数)。电视只认比上次大的计数，录下来重放没有用。
 *
 * <p>防不住的：第一次信任那一刻的监听（密钥是明文传的）、中途改包（整条连接没有加密）。
 *
 * <p>安全：密钥、证明、扫码令牌、手机 id 和等待轮次 都不能进日志，打 HELLO / HELLO_ACK 一律用 {@link #redact}。
 */
public final class TrustProof {
    private TrustProof() {}

    /** HELLO：手机认识信任字段的版本；HELLO_ACK accepted=1：电视认识。 */
    public static final String KEY_V = "trustV";
    /** HELLO：递增计数（正整数）。 */
    public static final String KEY_CTR = "trustCtr";
    /** HELLO：证明，64 位小写十六进制。 */
    public static final String KEY_MAC = "trustMac";
    /** HELLO_ACK accepted=1：新发的密钥，32 位小写十六进制。 */
    public static final String KEY_KEY = "trustKey";
    /** HELLO_ACK accepted=0：在等什么确认。{@link #CONFIRM_FIRST} = 第一次来访；没带 = 换手机（老说法）。 */
    public static final String KEY_CONFIRM_FOR = "confirmFor";
    public static final String CONFIRM_FIRST = "first";
    /**
     * HELLO_ACK accepted=0 reason=busy、第一次来访：{@link #WAIT_QUEUE} = 在排队，等一会儿就会问到；
     * {@link #WAIT_SCAN} = 等到手机放弃也不会问，只能扫码。没带（老电视）、不认识的都按排队。
     */
    public static final String KEY_FIRST_WAIT = "firstWait";
    public static final String WAIT_QUEUE = "queue";
    public static final String WAIT_SCAN = "scan";
    /** HELLO / BYE 里的手机 id：老手机只靠它认，不能进日志。 */
    private static final String KEY_ID = "id";

    public static final int VERSION = 1;
    static final int KEY_BYTES = 16;
    private static final int MAC_BYTES = 32;
    private static final String CONTEXT = "jingtou-trust-1";
    private static final String HIDDEN = "***";

    /** HELLO 里的证明（没校验）。 */
    public static final class Proof {
        static final Proof NONE = new Proof(0, 0, null);
        /** 0 = 老手机。 */
        public final int version;
        public final long ctr;
        final byte[] mac;

        Proof(int version, long ctr, byte[] mac) {
            this.version = version;
            this.ctr = ctr;
            this.mac = mac;
        }

        /** 不含证明内容。 */
        @Override
        public String toString() {
            return version == 0 ? "老手机" : mac == null ? "没有证明" : "有证明";
        }
    }

    public static String newKey(Random random) {
        byte[] b = new byte[KEY_BYTES];
        random.nextBytes(b);
        return hex(b);
    }

    public static boolean isValidKey(String key) {
        return unhex(key, KEY_BYTES) != null;
    }

    /** 手机写 HELLO：总是写 {@link #KEY_V}；有这台电视的密钥时再写计数和证明。 */
    public static KeyValues putProof(KeyValues hello, String key, String tvId, String phoneId, long ctr) {
        hello.put(KEY_V, VERSION);
        if (isValidKey(key) && tvId != null && phoneId != null) {
            hello.put(KEY_CTR, ctr).put(KEY_MAC, mac(key, tvId, phoneId, ctr));
        }
        return hello;
    }

    /** 电视读 HELLO。不合法的一律当作没带。 */
    public static Proof read(KeyValues hello) {
        if (hello == null) return Proof.NONE;
        int v = hello.getInt(KEY_V, 0);
        if (v <= 0) return Proof.NONE;
        return new Proof(v, hello.getLong(KEY_CTR, 0), unhex(hello.get(KEY_MAC, ""), MAC_BYTES));
    }

    /** 证明对不对（不管计数用没用过，调用方另查）。固定时间比较。 */
    public static boolean verify(Proof p, String key, String tvId, String phoneId) {
        if (p == null || p.mac == null || p.ctr <= 0 || !isValidKey(key) || tvId == null || phoneId == null) return false;
        return MessageDigest.isEqual(p.mac, macBytes(key, tvId, phoneId, p.ctr));
    }

    static String mac(String key, String tvId, String phoneId, long ctr) {
        return hex(macBytes(key, tvId, phoneId, ctr));
    }

    private static byte[] macBytes(String key, String tvId, String phoneId, long ctr) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(unhex(key, KEY_BYTES), "HmacSHA256"));
            // KV 的值里不会有换行，拼起来没有歧义
            return m.doFinal((CONTEXT + "\n" + tvId + "\n" + phoneId + "\n" + ctr).getBytes(Protocol.UTF8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("没有 HmacSHA256", e);
        }
    }

    /** 电视写 HELLO_ACK accepted=1：总是写 {@link #KEY_V}；key 为 null 时不发新密钥。 */
    public static KeyValues putKey(KeyValues ack, String key) {
        ack.put(KEY_V, VERSION);
        if (isValidKey(key)) ack.put(KEY_KEY, key);
        return ack;
    }

    /** 手机读新密钥；没发或不合法返回 null。 */
    public static String key(KeyValues ack) {
        String k = ack == null ? null : ack.get(KEY_KEY, null);
        return isValidKey(k) ? k : null;
    }

    /** 对端认识信任字段。 */
    public static boolean supported(KeyValues kv) {
        return kv != null && kv.getInt(KEY_V, 0) >= 1;
    }

    /** 电视写 HELLO_ACK accepted=0：这台手机是第一次来访。 */
    public static KeyValues putFirstVisit(KeyValues ack) {
        return ack.put(KEY_CONFIRM_FOR, CONFIRM_FIRST);
    }

    /** 同上；busy 时另说清是在排队还是只能扫码。 */
    public static KeyValues putFirstVisit(KeyValues ack, boolean busy, boolean scanOnly) {
        putFirstVisit(ack);
        return busy ? ack.put(KEY_FIRST_WAIT, scanOnly ? WAIT_SCAN : WAIT_QUEUE) : ack;
    }

    /** 手机：电视说现在只能扫码。 */
    public static boolean isScanOnly(KeyValues ack) {
        return isFirstVisit(ack) && WAIT_SCAN.equals(ack.get(KEY_FIRST_WAIT, "").trim());
    }

    public static boolean isFirstVisit(KeyValues ack) {
        return ack != null && CONFIRM_FIRST.equals(ack.get(KEY_CONFIRM_FOR, "").trim());
    }

    /** 写日志用：密钥、证明、扫码令牌、手机 id 和等待轮次 只写「带了」，其余字段照旧。 */
    public static String redact(KeyValues kv) {
        if (kv == null) return "null";
        KeyValues out = new KeyValues();
        for (Map.Entry<String, String> e : kv.asMap().entrySet()) {
            String k = e.getKey();
            boolean secret = KEY_KEY.equals(k) || KEY_MAC.equals(k) || KEY_ID.equals(k)
                    || Protocol.KEY_WAIT_ID.equals(k) || DiscoveryQr.KEY_QR_TOKEN.equals(k);
            out.put(k, secret ? HIDDEN : e.getValue());
        }
        return out.toString();
    }

    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private static String hex(byte[] b) {
        char[] c = new char[b.length * 2];
        for (int i = 0; i < b.length; i++) {
            c[2 * i] = HEX[(b[i] >> 4) & 0xF];
            c[2 * i + 1] = HEX[b[i] & 0xF];
        }
        return new String(c);
    }

    /** 正好 n 字节的十六进制，否则 null。 */
    private static byte[] unhex(String s, int n) {
        if (s == null || s.length() != 2 * n) return null;
        byte[] b = new byte[n];
        for (int i = 0; i < n; i++) {
            int hi = digit(s.charAt(2 * i));
            int lo = digit(s.charAt(2 * i + 1));
            if (hi < 0 || lo < 0) return null;
            b[i] = (byte) ((hi << 4) | lo);
        }
        return b;
    }

    private static int digit(char c) {
        if (c >= '0' && c <= '9') return c - '0';
        return c >= 'a' && c <= 'f' ? c - 'a' + 10 : -1;
    }
}
