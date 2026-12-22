package com.jinyule.mirror.proto;

/**
 * UDP 发现报文（同网段时可用；跨网段请手动输入 IP）。
 * 请求：MIRROR_DISCOVER\nproto=1\n
 * 应答：MIRROR_HERE\nproto=1\nname=...\nport=27183\n[tvId=...\n][pairQr=1\n]
 * 名字原样由调用方传入，这里不加任何前缀（BEHAVIOR-SPEC A33 / §5 P5）；tvId 可选（P6），pairQr 可选（P10），老手机忽略。
 * 跨网段时手机也可以向已知地址单播请求（A19），格式相同。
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
        return buildResponse(name, port, null);
    }

    /** tvId 为 null 或非法（见 {@link ProtocolFields#isValidTvId}）时不带这个字段。 */
    public static byte[] buildResponse(String name, int port, String tvId) {
        return buildResponse(name, port, tvId, false);
    }

    /** pairQr=true 时带 pairQr={@link Protocol#PAIR_QR_VERSION}（这台电视能显示配对二维码，DESIGN-qr-pairing §7.1）。 */
    public static byte[] buildResponse(String name, int port, String tvId, boolean pairQr) {
        KeyValues kv = new KeyValues().put("proto", Protocol.VERSION).put("name", name).put("port", port);
        ProtocolFields.putTvId(kv, tvId);
        if (pairQr) ProtocolFields.putPairQr(kv);
        return (RESPONSE_TAG + "\n" + new String(kv.encode(), Protocol.UTF8)).getBytes(Protocol.UTF8);
    }

    /** 解析应答，不是应答时返回 null。返回的 KV 含 proto、name、port，新电视还有 tvId（用 {@link ProtocolFields#tvId} 读）和 pairQr（用 {@link ProtocolFields#pairQrVersion} 读）。 */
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
