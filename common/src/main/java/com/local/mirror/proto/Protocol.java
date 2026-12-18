package com.local.mirror.proto;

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
    public static final int STATS = 0x60;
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
            case STATS: return "STATS";
            case BYE: return "BYE";
            default: return "UNKNOWN(0x" + Integer.toHexString(type) + ")";
        }
    }
}
