package com.jinyule.mirror.proto;

import java.nio.charset.Charset;

/** 协议常量，含义见 docs/DESIGN.md 第 5 节。 */
public final class Protocol {
    private Protocol() {}

    public static final int VERSION = 1;
    public static final int DEFAULT_PORT = 27183;
    public static final int DISCOVERY_PORT = 27183;

    /** 连接建立后双方各发一次的 8 字节前导。 */
    public static final byte[] PREAMBLE = {'M', 'I', 'R', 'R', 'O', 'R', '0', '1'};

    public static final int HEADER_SIZE = 16;
    public static final int MAX_PAYLOAD = 16 * 1024 * 1024;
    /** 按类型的负载上限（DESIGN 第 7 节"27183 端口的防护"）：控制类消息。 */
    public static final int MAX_CONTROL_PAYLOAD = 64 * 1024;
    /** AUDIO_DATA 的负载上限。 */
    public static final int MAX_AUDIO_PAYLOAD = 256 * 1024;
    /** 握手阶段（HELLO / HELLO_ACK）的负载上限。 */
    public static final int MAX_HANDSHAKE_PAYLOAD = 4 * 1024;

    /** 消息类型对应的负载上限：只有 VIDEO_DATA 可以到 {@link #MAX_PAYLOAD}，未知类型按控制消息算。 */
    public static int maxPayload(int type) {
        switch (type) {
            case VIDEO_DATA:
                return MAX_PAYLOAD;
            case AUDIO_DATA:
                return MAX_AUDIO_PAYLOAD;
            default:
                return MAX_CONTROL_PAYLOAD;
        }
    }

    public static final Charset UTF8 = Charset.forName("UTF-8");

    // 消息类型
    public static final int HELLO = 0x01;
    public static final int HELLO_ACK = 0x02;
    /** 接收端能力变化（如视频层管线退回 MediaCodec），KV 字段同 HELLO_ACK 的能力字段。 */
    public static final int CAPS = 0x03;
    public static final int VIDEO_FORMAT = 0x10;
    public static final int VIDEO_DATA = 0x11;
    public static final int AUDIO_FORMAT = 0x20;
    public static final int AUDIO_DATA = 0x21;
    public static final int PING = 0x30;
    public static final int PONG = 0x31;
    public static final int RECV_REPORT = 0x40;
    public static final int KEYFRAME_REQUEST = 0x41;
    public static final int MODE = 0x50;
    /** 画面填充方式（KV: fit=contain|cover|stretch）。S 是权威：R 发出是请求，S 应用后回发确认。 */
    public static final int VIEW = 0x51;
    /** 让电视在画面上写一段说明 / 收起（S→R，KV：tip=代号，见 {@link TvTip}）。只发给说自己认得的电视；老电视忽略。 */
    public static final int TV_TIP = 0x52;
    public static final int STATS = 0x60;
    /**
     * 让电视显示 / 撤掉无线调试配对二维码（S→R，KV，见 {@link PairQr}）。单独开一条连接、首条消息就是它（不发 HELLO），
     * 负载按握手上限 {@link #MAX_HANDSHAKE_PAYLOAD}。老电视按「第一条不是 HELLO」断开。DESIGN-qr-pairing §7、BEHAVIOR-SPEC §5 P11。
     */
    public static final int PAIR_QR = 0x70;
    /** 电视回的二维码状态（R→S，KV：shown / hidden / refused），只在 {@link #PAIR_QR} 那条连接上发。 */
    public static final int PAIR_QR_STATE = 0x71;
    public static final int BYE = 0x7F;

    // VIDEO_DATA 的 flags
    public static final int FLAG_KEY_FRAME = 0x01;
    public static final int FLAG_CODEC_CONFIG = 0x02;

    // 模式
    public static final String MODE_LOW_LATENCY = "low_latency";
    public static final String MODE_QUALITY = "quality";

    // 画面填充方式（只对横屏内容生效，竖屏内容始终完整显示）
    public static final String FIT_CONTAIN = "contain"; // 完整显示（默认）：等比，不足处黑边
    public static final String FIT_COVER = "cover";     // 放大铺满：等比放大到 16:9，裁掉超出部分
    public static final String FIT_STRETCH = "stretch"; // 拉伸铺满：非等比缩放到 16:9

    // HELLO_ACK accepted=0 的 reason，以及 R 发出的 BYE reason（见 DESIGN 第 4、5 节）
    public static final String REASON_NEED_CONFIRM = "need_confirm"; // 电视正在投另一台手机，等电视上按确认键；S 稍后重试
    public static final String REASON_DENIED = "denied";             // 电视上按了返回键拒绝；S 结束
    public static final String REASON_BUSY = "busy";                 // 电视正在为另一台手机显示确认提示；S 稍后重试
    public static final String BYE_REPLACED = "replaced";            // 被另一台手机接管；S 结束、不重连
    public static final String BYE_USER = "user";                    // 电视上按返回键断开
    public static final String BYE_TV_EXIT = "tv_exit";              // 电视离开播放页（主页键等）

    // S 发出的 BYE reason（S→R）。R 收到未知取值也要正常结束会话（老电视记成「对端结束：<reason>」）
    public static final String BYE_PROJECTION_STOPPED = "projection_stopped"; // 手机的屏幕采集被系统停止
    public static final String BYE_ENCODER_ERROR = "encoder_error";           // 手机编码出错
    /** 手机改投到另一台电视（A20 投屏中切换电视，新电视接受后发给旧电视）。S→R，BEHAVIOR-SPEC §5 P2。 */
    public static final String BYE_SWITCHED = "switched";
    /**
     * 虚拟屏模式的后台投屏服务（Shizuku / UserService）停止、重绑也失败，手机结束投屏（IMPL-SPEC §12，电视 T50）。S→R。
     * 老电视按未知取值处理（结束会话，原因按「其他」）。
     */
    public static final String BYE_VD_LOST = "vd_lost";

    // ---- UI 重设计新增的字段（BEHAVIOR-SPEC §5 P1–P6，proto 仍为 1；老版本忽略未知 key）----
    // 解析和钳范围请用 ProtocolFields，不要直接 getLong。

    /** HELLO（S→R）：本轮等待已经过去的毫秒数（相对时长），范围 [0, {@link #MAX_WAIT_MS}]。P1。 */
    public static final String KEY_WAIT_MS = "waitMs";
    /** HELLO（S→R）：本轮等待预算还剩多少毫秒（相对时长），范围 [0, {@link #MAX_WAIT_LEFT_MS}]。P1。 */
    public static final String KEY_WAIT_LEFT_MS = "waitLeftMs";
    /** P8：HELLO 和独立撤回 BYE 的可选轮次标识，不能用于授权。 */
    public static final String KEY_WAIT_ID = "waitId";
    public static final long MAX_WAIT_MS = 600_000L;
    public static final long MAX_WAIT_LEFT_MS = 120_000L;
    /** waitLeftMs ≤ 这个值表示手机这一轮的等待预算即将用完：R 照常回 need_confirm，但不弹 / 立即收起换手机提示（A6）。 */
    public static final long WAIT_ALMOST_OVER_MS = 1000L;

    /** HELLO_ACK、CAPS（R→S）：电视当前的播放管线，取值 {@link #PIPELINE_VO} / {@link #PIPELINE_CODEC}。P3。 */
    public static final String KEY_PIPELINE = "pipeline";
    /** 视频层管线（HiVo），本机 60fps。 */
    public static final String PIPELINE_VO = "vo";
    /** MediaCodec 管线（兼容播放），本机 30fps。 */
    public static final String PIPELINE_CODEC = "codec";

    /** HELLO_ACK accepted=0 reason=denied（R→S）：距离「再请求不会被直接拒绝」还有多少毫秒，范围 [0, {@link #MAX_RETRY_AFTER_MS}]。P4。 */
    public static final String KEY_RETRY_AFTER_MS = "retryAfterMs";
    public static final long MAX_RETRY_AFTER_MS = 60_000L;
    /** 老电视的 denied 不带字段：手机按 busy + 这个时长（= 电视的 60 秒拒绝窗口）倒数。 */
    public static final long LEGACY_DENY_RETRY_AFTER_MS = 60_000L;
    /** HELLO_ACK accepted=0 reason=denied（R→S）：拒绝的范围，取值 {@link #DENY_SCOPE_BUSY} / {@link #DENY_SCOPE_IDLE}；未知取值按 busy。P4。 */
    public static final String KEY_DENY_SCOPE = "denyScope";
    /** 只在电视投别的手机时拒（按返回键拒绝后的 60 秒窗口）。注意和 reason=busy 不是一回事。 */
    public static final String DENY_SCOPE_BUSY = "busy";
    /** 电视空闲也拒（A15：主页键离开时等待中的手机），送达一次即清除。 */
    public static final String DENY_SCOPE_IDLE = "idle";

    /** MIRROR_HERE、HELLO_ACK（R→S）：电视首次启动生成的持久标识（UUID），可选。P6。 */
    public static final String KEY_TV_ID = "tvId";
    /** tvId 的最大长度（UUID 是 36）；超长视为没带。 */
    public static final int MAX_TV_ID_LENGTH = 64;

    // ---- 二维码配对（DESIGN-qr-pairing §7，BEHAVIOR-SPEC §5 P10、P11；proto 仍为 1）----
    // 拼和解析请用 PairQr / ProtocolFields，不要手写键名。

    /** MIRROR_HERE、HELLO_ACK（R→S）：电视能显示配对二维码时带，值是二维码协议版本。P10。 */
    public static final String KEY_PAIR_QR = "pairQr";
    /** 二维码协议版本（pairQr 字段的值，也是 PAIR_QR / PAIR_QR_STATE 里 v 的值）。 */
    public static final int PAIR_QR_VERSION = 1;
    /** 手机发的显示期：5 分钟（用户 12-19 拍板 Q2-B）。 */
    public static final long PAIR_QR_TTL_MS = 300_000L;
    /** 电视把 ttlMs 钳到 [MIN, MAX]。MAX 不小于 {@link #PAIR_QR_TTL_MS}。 */
    public static final long PAIR_QR_TTL_MIN_MS = 30_000L;
    public static final long PAIR_QR_TTL_MAX_MS = 300_000L;
    /** 二维码内容（UTF-8 字节）的上限。 */
    public static final int PAIR_QR_MAX_BYTES = 256;

    /** PAIR_QR 的 op。 */
    public static final String PAIR_QR_OP_SHOW = "show";
    public static final String PAIR_QR_OP_HIDE = "hide";

    /** PAIR_QR_STATE 的 state。 */
    public static final String PAIR_QR_SHOWN = "shown";
    public static final String PAIR_QR_HIDDEN = "hidden";
    public static final String PAIR_QR_REFUSED = "refused";

    // PAIR_QR op=hide 的 why（S→R）。未知取值电视按 cancel。
    /** 配好了：电视显示 T54 后关页。 */
    public static final String PAIR_QR_WHY_PAIRED = "paired";
    /** 手机取消（不配了、页面停止、解除配对等）：电视直接关页。 */
    public static final String PAIR_QR_WHY_CANCEL = "cancel";
    /** 改用配对码：电视直接关页。 */
    public static final String PAIR_QR_WHY_FALLBACK = "fallback";
    /** 手机这边显示期到点：电视直接关页（电视自己的 ttl 多半已经先到）。 */
    public static final String PAIR_QR_WHY_TIMEOUT = "timeout";
    /** 这次没配上：电视显示 T55 failed 变体后关页。 */
    public static final String PAIR_QR_WHY_FAILED = "failed";

    // PAIR_QR_STATE 的 why（R→S）。手机收到未知取值按 error。
    /** refused：另一台手机的码在显示。hidden：换手机请求出现，二维码页自己关掉。 */
    public static final String PAIR_QR_WHY_BUSY = "busy";
    /** refused：电视正在显示换手机请求。 */
    public static final String PAIR_QR_WHY_PROMPT = "prompt";
    /** refused：限频。 */
    public static final String PAIR_QR_WHY_RATE = "rate";
    /** refused：字段不合法。 */
    public static final String PAIR_QR_WHY_BAD = "bad";
    /** refused：v 不支持。 */
    public static final String PAIR_QR_WHY_VERSION = "version";
    /** hidden：手机发了 hide。 */
    public static final String PAIR_QR_WHY_PHONE = "phone";
    /** hidden：遥控器返回键。 */
    public static final String PAIR_QR_WHY_USER = "user";
    /** hidden：二维码页被切走（主页键、别的 App、播放页盖上来等）。 */
    public static final String PAIR_QR_WHY_LEFT = "left";
    /** hidden：显示期到点。 */
    public static final String PAIR_QR_WHY_TTL = "ttl";
    /** hidden：同一台手机发了新码。 */
    public static final String PAIR_QR_WHY_REPLACED = "replaced";
    /** hidden：sid 不认识（已经撤了）。 */
    public static final String PAIR_QR_WHY_GONE = "gone";
    /** hidden / refused：页面拉不起来等。 */
    public static final String PAIR_QR_WHY_ERROR = "error";

    // ---- 电视播放功能卡住（BEHAVIOR-SPEC §5 P12、第 58 节；proto 仍为 1）----
    /**
     * HELLO_ACK accepted=0（R→S，可选）：为什么不接，给新手机认。{@code reason} 仍是一整句给人看的话：
     * 老手机不认识这个字段，会把那句话原样写在「电视拒绝了这次连接（…）」里。未知取值当没带。
     */
    public static final String KEY_REJECT_CODE = "rejectCode";
    /** 电视系统的播放功能卡住了，要关机、拔电源再开。S 结束，不重试。 */
    public static final String REJECT_MEDIA_STUCK = "media_stuck";

    // 编码
    public static final String CODEC_AVC = "avc";
    public static final String CODEC_HEVC = "hevc";
    public static final String AUDIO_PCM_S16LE = "pcm_s16le";

    /** 当前进程的单调时钟（微秒），双方时间戳统一用它。 */
    public static long nowUs() {
        return System.nanoTime() / 1000L;
    }

    public static String typeName(int type) {
        switch (type) {
            case HELLO: return "HELLO";
            case HELLO_ACK: return "HELLO_ACK";
            case CAPS: return "CAPS";
            case VIDEO_FORMAT: return "VIDEO_FORMAT";
            case VIDEO_DATA: return "VIDEO_DATA";
            case AUDIO_FORMAT: return "AUDIO_FORMAT";
            case AUDIO_DATA: return "AUDIO_DATA";
            case PING: return "PING";
            case PONG: return "PONG";
            case RECV_REPORT: return "RECV_REPORT";
            case KEYFRAME_REQUEST: return "KEYFRAME_REQUEST";
            case MODE: return "MODE";
            case VIEW: return "VIEW";
            case TV_TIP: return "TV_TIP";
            case STATS: return "STATS";
            case PAIR_QR: return "PAIR_QR";
            case PAIR_QR_STATE: return "PAIR_QR_STATE";
            case BYE: return "BYE";
            default: return "UNKNOWN(0x" + Integer.toHexString(type) + ")";
        }
    }
}
