package com.jinyule.mirror.proto;

/** 一条协议消息：16 字节头 + 负载。 */
public final class Message {
    private static final byte[] EMPTY = new byte[0];

    public final int type;
    public final int flags;
    public final long ptsUs;
    public final byte[] payload;
    /** 负载在 payload 数组里的起止，便于直接复用编码器输出缓冲。 */
    public final int offset;
    public final int length;

    public Message(int type, int flags, long ptsUs, byte[] payload, int offset, int length) {
        if (type < 0 || type > 0xFF) throw new IllegalArgumentException("type 越界: " + type);
        if (flags < 0 || flags > 0xFF) throw new IllegalArgumentException("flags 越界: " + flags);
        if (payload == null) payload = EMPTY;
        if (offset < 0 || length < 0 || offset + length > payload.length) {
            throw new IllegalArgumentException("负载范围越界");
        }
        if (length > Protocol.MAX_PAYLOAD) throw new IllegalArgumentException("负载过大: " + length);
        this.type = type;
        this.flags = flags;
        this.ptsUs = ptsUs;
        this.payload = payload;
        this.offset = offset;
        this.length = length;
    }

    public Message(int type, int flags, long ptsUs, byte[] payload) {
        this(type, flags, ptsUs, payload, 0, payload == null ? 0 : payload.length);
    }

    public static Message empty(int type) {
        return new Message(type, 0, 0L, EMPTY, 0, 0);
    }

    public static Message kv(int type, KeyValues kv) {
        return new Message(type, 0, 0L, kv.encode());
    }

    public boolean hasFlag(int flag) {
        return (flags & flag) != 0;
    }

    /** 负载按 KV 解析（仅适用于 KV 类消息）。 */
    public KeyValues kv() {
        return KeyValues.decode(payload, offset, length);
    }

    /** 拷贝出独立的负载数组。 */
    public byte[] payloadCopy() {
        byte[] out = new byte[length];
        System.arraycopy(payload, offset, out, 0, length);
        return out;
    }

    /** 线路上的总字节数（头 + 负载）。 */
    public int wireSize() {
        return Protocol.HEADER_SIZE + length;
    }

    @Override
    public String toString() {
        return Protocol.typeName(type) + "{flags=" + flags + ", ptsUs=" + ptsUs + ", len=" + length + "}";
    }
}
