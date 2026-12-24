package com.jinyule.mirror.receiver;

/**
 * 电视对外的身份信息（HELLO_ACK、发现应答用）：名字（A33 不带前缀）、屏幕、解码器、tvId（P6，可为 null）、
 * 能不能显示配对二维码（P10 pairQr，DESIGN-qr-pairing §7.1）。
 */
final class TvIdentity {
    final String name;
    final String screen;
    final String decoders;
    final String tvId;
    /** 这台电视能显示配对二维码：发现应答和 HELLO_ACK 带 pairQr=1，握手时接受首条 PAIR_QR。 */
    final boolean pairQr;

    /** 换上读到的解码器清单（{@link MediaCheck}）。 */
    TvIdentity withDecoders(String decoders) {
        return new TvIdentity(name, screen, decoders, tvId, pairQr);
    }

    /** 换上现在的电视名：用户随时可能在电视上改名。 */
    TvIdentity withName(String name) {
        return new TvIdentity(name, screen, decoders, tvId, pairQr);
    }

    TvIdentity(String name, String screen, String decoders, String tvId) {
        this(name, screen, decoders, tvId, false);
    }

    TvIdentity(String name, String screen, String decoders, String tvId, boolean pairQr) {
        this.name = name == null ? "" : name;
        this.screen = screen == null ? "" : screen;
        this.decoders = decoders == null ? "" : decoders;
        this.tvId = tvId;
        this.pairQr = pairQr;
    }
}
