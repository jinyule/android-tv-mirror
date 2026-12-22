package com.jinyule.mirror.proto;

/**
 * 手机让电视在画面上写一段说明（{@link Protocol#TV_TIP}，S→R，DESIGN 第 5 节、BEHAVIOR-SPEC 第 60 节）。
 *
 * <p>只传约定的代号，字由电视自己写：对端不可信，不能让它往电视上写任意文字。除了认得的代号，
 * 其余一律当成「收起」——不认识的、空的、超长的、乱码都一样。proto 仍为 1，老电视忽略不认识的消息类型。
 */
public final class TvTip {
    private TvTip() {}

    /** 负载里的键。 */
    public static final String KEY = "tip";
    /** 投出来的画面全黑，手机判断是 App 不让录屏。 */
    public static final String BLACK = "black";
    /** 收起。 */
    public static final String NONE = "none";

    /** HELLO_ACK（R→S）：电视认得 TV_TIP。手机只对带了它的电视发。 */
    public static final String KEY_SUPPORT = "tvTip";
    public static final int VERSION = 1;

    /** 负载超过这么多字节就不解析，直接当成收起。 */
    public static final int MAX_BYTES = 256;

    /** 要一直写着，手机至少隔这么久重发一次。 */
    public static final long REPEAT_MS = 2_000;
    /** 电视这么久没再收到，就自己收起（手机没来得及说）。 */
    public static final long EXPIRE_MS = 6_000;

    public static KeyValues putSupport(KeyValues ack) {
        return ack.put(KEY_SUPPORT, VERSION);
    }

    /** 电视认不认得 TV_TIP：没带（老电视）、不是整数、小于 1 都算不认得。 */
    public static boolean supported(KeyValues ack) {
        return ack != null && ack.getLong(KEY_SUPPORT, 0) >= 1;
    }

    public static Message message(String code) {
        return Message.kv(Protocol.TV_TIP, new KeyValues().put(KEY, code));
    }

    /** 收到的是哪个代号：{@link #BLACK} 或 {@link #NONE}（可以用 == 比较）。 */
    public static String code(Message m) {
        if (m == null || m.type != Protocol.TV_TIP || m.length > MAX_BYTES) return NONE;
        return BLACK.equals(m.kv().get(KEY, "")) ? BLACK : NONE;
    }
}
