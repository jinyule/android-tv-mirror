import Foundation

/// 协议常量，含义见 docs/DESIGN.md 第 5 节；和 common/ 的 Protocol.java 一一对应。
public enum Proto {
    public static let version = 1
    public static let defaultPort = 27183
    public static let discoveryPort = 27183
    /// 连接建立后双方各发一次的 8 字节前导。
    public static let preamble = Data("MIRROR01".utf8)
    public static let headerSize = 16
    public static let maxPayload = 16 * 1024 * 1024
    /// 控制类消息的负载上限。
    public static let maxControlPayload = 64 * 1024
    public static let maxAudioPayload = 256 * 1024
    /// 握手阶段（HELLO / HELLO_ACK）的负载上限。
    public static let maxHandshakePayload = 4 * 1024

    /// 只有 VIDEO_DATA 可以到 maxPayload，未知类型按控制消息算。
    public static func maxPayload(type: UInt8) -> Int {
        switch type {
        case MsgType.videoData: return maxPayload
        case MsgType.audioData: return maxAudioPayload
        default: return maxControlPayload
        }
    }

    // VIDEO_DATA 的 flags
    public static let flagKeyFrame: UInt8 = 0x01
    public static let flagCodecConfig: UInt8 = 0x02

    public static let modeLowLatency = "low_latency"
    public static let modeQuality = "quality"

    // HELLO_ACK accepted=0 的 reason，以及电视发出的 BYE reason
    public static let reasonNeedConfirm = "need_confirm"
    public static let reasonDenied = "denied"
    public static let reasonBusy = "busy"
    public static let byeReplaced = "replaced"
    public static let byeUser = "user"
    public static let byeTvExit = "tv_exit"
    // 手机发出的 BYE reason
    public static let byeProjectionStopped = "projection_stopped"
    public static let byeEncoderError = "encoder_error"
    public static let byeSwitched = "switched"

    /// 可选。仅关联同一轮 HELLO 和独立撤回 BYE，不参与信任证明。
    static let keyWaitId = "waitId"
    public static let keyWaitMs = "waitMs"
    public static let keyWaitLeftMs = "waitLeftMs"
    public static let maxWaitMs: Int64 = 600_000
    public static let maxWaitLeftMs: Int64 = 120_000
    public static let waitAlmostOverMs: Int64 = 1000

    public static let keyPipeline = "pipeline"
    /// 视频层管线，本机 60fps。
    public static let pipelineVo = "vo"
    /// MediaCodec 管线（兼容播放），本机 30fps。
    public static let pipelineCodec = "codec"

    public static let keyRetryAfterMs = "retryAfterMs"
    public static let maxRetryAfterMs: Int64 = 60_000
    /// 老电视的 denied 不带字段：按 60 秒倒数。
    public static let legacyDenyRetryAfterMs: Int64 = 60_000
    public static let keyDenyScope = "denyScope"
    public static let denyScopeBusy = "busy"
    public static let denyScopeIdle = "idle"

    public static let keyTvId = "tvId"
    public static let maxTvIdLength = 64

    public static let keyPairQr = "pairQr"
    public static let pairQrVersion = 1

    public static let keyRejectCode = "rejectCode"
    /// 电视系统的播放功能卡住了，要关机、拔电源再开。
    public static let rejectMediaStuck = "media_stuck"

    public static let codecAvc = "avc"
    public static let codecHevc = "hevc"
    public static let audioPcmS16le = "pcm_s16le"

    /// 主机时钟（mach，微秒），和 CMSampleBuffer 的主机时间同一个时钟。
    public static func nowUs() -> Int64 {
        Int64(clock_gettime_nsec_np(CLOCK_UPTIME_RAW) / 1000)
    }

    /// 等待、倒数、重连用的毫秒时钟：设备睡着时也走。
    static func nowMs() -> Int64 {
        Int64(clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW) / 1_000_000)
    }

    static func wallMs() -> Int64 {
        Int64(Date().timeIntervalSince1970 * 1000)
    }
}

/// 消息类型。
public enum MsgType {
    public static let hello: UInt8 = 0x01
    public static let helloAck: UInt8 = 0x02
    public static let caps: UInt8 = 0x03
    public static let videoFormat: UInt8 = 0x10
    public static let videoData: UInt8 = 0x11
    public static let audioFormat: UInt8 = 0x20
    public static let audioData: UInt8 = 0x21
    public static let ping: UInt8 = 0x30
    public static let pong: UInt8 = 0x31
    public static let recvReport: UInt8 = 0x40
    public static let keyframeRequest: UInt8 = 0x41
    public static let mode: UInt8 = 0x50
    public static let view: UInt8 = 0x51
    public static let tvTip: UInt8 = 0x52
    public static let stats: UInt8 = 0x60
    public static let pairQr: UInt8 = 0x70
    public static let pairQrState: UInt8 = 0x71
    public static let bye: UInt8 = 0x7F

    public static func name(_ type: UInt8) -> String {
        switch type {
        case hello: return "HELLO"
        case helloAck: return "HELLO_ACK"
        case caps: return "CAPS"
        case videoFormat: return "VIDEO_FORMAT"
        case videoData: return "VIDEO_DATA"
        case audioFormat: return "AUDIO_FORMAT"
        case audioData: return "AUDIO_DATA"
        case ping: return "PING"
        case pong: return "PONG"
        case recvReport: return "RECV_REPORT"
        case keyframeRequest: return "KEYFRAME_REQUEST"
        case mode: return "MODE"
        case view: return "VIEW"
        case tvTip: return "TV_TIP"
        case stats: return "STATS"
        case pairQr: return "PAIR_QR"
        case pairQrState: return "PAIR_QR_STATE"
        case bye: return "BYE"
        default: return "UNKNOWN(0x" + String(type, radix: 16) + ")"
        }
    }
}

extension String {
    /// 和 Java 的 String.trim() 一样：去掉首尾 U+0020 及以下的字符。
    var javaTrimmed: String {
        let u = unicodeScalars
        guard let first = u.firstIndex(where: { $0.value > 0x20 }),
              let last = u.lastIndex(where: { $0.value > 0x20 }) else { return "" }
        return String(u[first...last])
    }

    /// 只把 ASCII 字母变小写：主机名、网址前缀用，长度不变。
    var asciiLowercased: String {
        String(decoding: utf8.map { $0 >= 0x41 && $0 <= 0x5A ? $0 + 0x20 : $0 }, as: UTF8.self)
    }
}
