package com.local.mirror.receiver;

/** 电视对外的身份信息（HELLO_ACK、发现应答用）：名字（A33 不带前缀）、屏幕、解码器、tvId（P6，可为 null）。 */
final class TvIdentity {
    final String name;
    final String screen;
    final String decoders;
    final String tvId;

    TvIdentity(String name, String screen, String decoders, String tvId) {
        this.name = name == null ? "" : name;
        this.screen = screen == null ? "" : screen;
        this.decoders = decoders == null ? "" : decoders;
        this.tvId = tvId;
    }
}
