package com.jinyule.mirror.sender;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.ProtocolFields;

/**
 * 电视端能力（HELLO_ACK / CAPS，DESIGN 第 5 节）：按模式取 {@code maxFps.<mode>}、{@code maxSize.<mode>}，
 * 没有分模式字段时用 {@code maxFps}/{@code maxSize}，都没有时 30fps、1920×1080。
 * 实际编码的框再和用户在界面上选的清晰度（1080p 默认 / 720p）取较小者。
 */
final class Caps {
    final int fps;
    /** 分辨率框 {长边, 短边}。 */
    final int boxLong;
    final int boxShort;

    private Caps(int fps, int boxLong, int boxShort) {
        this.fps = fps;
        this.boxLong = boxLong;
        this.boxShort = boxShort;
    }

    /** 用户选的清晰度对应的框 {长边, 短边}：1080 → 1920×1080，720 → 1280×720。 */
    static int[] userBox(int res) {
        return res == 720 ? new int[] {1280, 720} : new int[] {1920, 1080};
    }

    /** 电视当前模式的能力，框再和用户选的清晰度取较小者。 */
    static Caps forMode(KeyValues kv, String mode, int res) {
        Caps c = forMode(kv, mode);
        int[] u = userBox(res);
        return new Caps(c.fps, Math.min(c.boxLong, u[0]), Math.min(c.boxShort, u[1]));
    }

    static Caps forMode(KeyValues kv, String mode) {
        String fpsText = kv.get("maxFps." + mode, kv.get("maxFps", ""));
        int fps;
        try {
            fps = Integer.parseInt(fpsText.trim());
        } catch (NumberFormatException e) {
            fps = VideoPipeline.DEFAULT_FPS;
        }
        fps = Math.max(1, Math.min(VideoPipeline.MAX_FPS, fps));
        int[] box = parseSize(kv.get("maxSize." + mode, kv.get("maxSize", "")));
        return new Caps(fps, box[0], box[1]);
    }

    /** 两种模式的默认视频码率 {low_latency, quality}，按各自模式实际的编码框和帧率换算。 */
    static int[] defaultBitrates(KeyValues kv, int res) {
        Caps ll = forMode(kv, Protocol.MODE_LOW_LATENCY, res);
        Caps q = forMode(kv, Protocol.MODE_QUALITY, res);
        return new int[] {
                CongestionController.defaultVideoBps(true, ll.fps, ll.boxLong, ll.boxShort),
                CongestionController.defaultVideoBps(false, q.fps, q.boxLong, q.boxShort),
        };
    }

    /** 解析 "1920x1080"，返回 {长边, 短边}；格式不对时用缺省 1920×1080。 */
    static int[] parseSize(String s) {
        try {
            int x = s.indexOf('x');
            int a = Integer.parseInt(s.substring(0, x).trim());
            int b = Integer.parseInt(s.substring(x + 1).trim());
            if (a >= 16 && b >= 16) return new int[] {Math.max(a, b), Math.min(a, b)};
        } catch (RuntimeException ignored) {
        }
        return new int[] {VideoPipeline.DEFAULT_BOX_LONG, VideoPipeline.DEFAULT_BOX_SHORT};
    }

    /**
     * A13：收到 CAPS 时判断电视是不是改用了兼容播放（MediaCodec）。
     * <ol>
     *   <li>CAPS 带 pipeline（P3）：是 codec、且之前（HELLO_ACK 或上一条 CAPS）不是 codec → 是退回；</li>
     *   <li>CAPS 没带 pipeline（老电视）：当前模式的 maxFps 比之前低且 ≤30 → 推断为退回。</li>
     * </ol>
     * HELLO_ACK 一开始就是 codec 的不算「改用」（调用方不用这个函数判断）。
     */
    static boolean fellBackToCodec(KeyValues before, String prevPipeline, KeyValues capsMsg, String mode) {
        String p = ProtocolFields.pipeline(capsMsg);
        if (p != null) return Protocol.PIPELINE_CODEC.equals(p) && !Protocol.PIPELINE_CODEC.equals(prevPipeline);
        if (Protocol.PIPELINE_CODEC.equals(prevPipeline)) return false;
        int oldFps = forMode(before, mode).fps;
        int newFps = forMode(capsMsg, mode).fps;
        return newFps < oldFps && newFps <= 30;
    }

    boolean sameAs(Caps o) {
        return o != null && fps == o.fps && boxLong == o.boxLong && boxShort == o.boxShort;
    }

    @Override
    public String toString() {
        return fps + "fps/" + boxLong + "x" + boxShort;
    }
}
