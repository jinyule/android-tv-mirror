package com.local.mirror.proto;

/**
 * UDP 发现报文（同网段时可用；跨网段请手动输入 IP）。
 * 请求：MIRROR_DISCOVER\nproto=1\n
 * 应答：MIRROR_HERE\nproto=1\nname=...\nport=27183\n
 */
public final class Discovery {
    private Discovery() {}

    public static final String REQUEST_TAG = "MIRROR_DISCOVER";
    public static final String RESPONSE_TAG = "MIRROR_HERE";

    public static byte[] buildRequest() {
        return (REQUEST_TAG + "\n" + new String(new KeyValues().put("proto", Protocol.VERSION).encode(), Protocol.UTF8))
                .getBytes(Protocol.UTF8);
    }

    public static boolean isRequest(byte[] data, int offset, int length) {
        return firstLine(data, offset, length).equals(REQUEST_TAG);
    }

    public static byte[] buildResponse(String name, int port) {
        KeyValues kv = new KeyValues().put("proto", Protocol.VERSION).put("name", name).put("port", port);
        return (RESPONSE_TAG + "\n" + new String(kv.encode(), Protocol.UTF8)).getBytes(Protocol.UTF8);
    }

    /** 解析应答，不是应答时返回 null。返回的 KV 含 proto、name、port。 */
    public static KeyValues parseResponse(byte[] data, int offset, int length) {
        String s = new String(data, offset, length, Protocol.UTF8);
        int nl = s.indexOf('\n');
        if (nl < 0 || !s.substring(0, nl).trim().equals(RESPONSE_TAG)) return null;
        byte[] rest = s.substring(nl + 1).getBytes(Protocol.UTF8);
        return KeyValues.decode(rest, 0, rest.length);
    }

    private static String firstLine(byte[] data, int offset, int length) {
        String s = new String(data, offset, length, Protocol.UTF8);
        int nl = s.indexOf('\n');
        return (nl < 0 ? s : s.substring(0, nl)).trim();
    }
}
