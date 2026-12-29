import Combine
import CoreMedia
import Foundation

// 各模块之间的接口，别的模块都照它写。改这里会牵动它们，要一起改。

// MARK: - 取值

public enum CastMode: String, Codable, Sendable {
    case lowLatency = "low_latency"
    case quality
}

public enum FitMode: String, Codable, Sendable, CaseIterable {
    case contain, cover, stretch
}

public enum CaptureScope: String, Codable, Sendable {
    case wholeScreen, singleWindow
}

public struct CastSettings: Codable, Equatable, Sendable {
    public var mode: CastMode
    public var fit: FitMode
    /// 1080 或 720。
    public var maxHeight: Int
    public var cropBlackBars: Bool
    public var sendAudio: Bool

    public init(
        mode: CastMode = .lowLatency,
        fit: FitMode = .contain,
        maxHeight: Int = 1080,
        cropBlackBars: Bool = false,
        sendAudio: Bool = true
    ) {
        self.mode = mode
        self.fit = fit
        self.maxHeight = maxHeight
        self.cropBlackBars = cropBlackBars
        self.sendAudio = sendAudio
    }

    /// 只把 `old` 到 `new` 之间改了的几项搬过来。存设置用：正在用的里面可能有「只管这次投屏」的，不能一起存。
    public func taking(changesFrom old: CastSettings, to new: CastSettings) -> CastSettings {
        var s = self
        if new.mode != old.mode { s.mode = new.mode }
        if new.fit != old.fit { s.fit = new.fit }
        if new.maxHeight != old.maxHeight { s.maxHeight = new.maxHeight }
        if new.cropBlackBars != old.cropBlackBars { s.cropBlackBars = new.cropBlackBars }
        if new.sendAudio != old.sendAudio { s.sendAudio = new.sendAudio }
        return s
    }
}

public struct TvRecord: Codable, Hashable, Identifiable, Sendable {
    public var id: String
    public var tvId: String?
    public var name: String
    public var customName: String?
    public var host: String
    public var port: Int
    public var lastUsed: Date?
    public var online: Bool?

    public init(
        id: String,
        tvId: String? = nil,
        name: String,
        customName: String? = nil,
        host: String,
        port: Int,
        lastUsed: Date? = nil,
        online: Bool? = nil
    ) {
        self.id = id
        self.tvId = tvId
        self.name = name
        self.customName = customName
        self.host = host
        self.port = port
        self.lastUsed = lastUsed
        self.online = online
    }
}

/// 电视报来的能力，已按当前模式取好。
public struct TvCaps: Equatable, Sendable {
    public var maxBitrate: Int
    public var maxFps: Int
    public var maxWidth: Int
    public var maxHeight: Int
    public var pipeline: String?
    public var decoders: [String]
    public var tvTip: Bool

    public init(
        maxBitrate: Int,
        maxFps: Int,
        maxWidth: Int,
        maxHeight: Int,
        pipeline: String? = nil,
        decoders: [String] = [],
        tvTip: Bool = false
    ) {
        self.maxBitrate = maxBitrate
        self.maxFps = maxFps
        self.maxWidth = maxWidth
        self.maxHeight = maxHeight
        self.pipeline = pipeline
        self.decoders = decoders
        self.tvTip = tvTip
    }
}

// MARK: - 会话快照

/// 「网络有点慢」时建议换成什么。
public enum SlowTip: String, Codable, Sendable {
    /// 跟手 → 观影。
    case quality
    /// 1080p → 720p。
    case res720
}

/// 正在等用户回答的那条建议。
public struct SlowAdvice: Codable, Equatable, Sendable {
    public var tip: SlowTip
    /// 这次投屏该弹第几次通知了。比上次大才弹；一样是断线后放回来的，只有卡片。
    public var popup: Int

    public init(tip: SlowTip, popup: Int) {
        self.tip = tip
        self.popup = popup
    }
}

public enum SessionPhase: Codable, Equatable, Sendable {
    case idle, connecting, waitingConfirm, denied, streaming, reconnecting, ended
}

public struct SessionSnapshot: Codable, Equatable, Sendable {
    public var phase: SessionPhase
    public var tv: TvRecord?
    public var scope: CaptureScope
    public var startedAt: Date?
    public var phaseSince: Date
    public var waitLeftMs: Int?
    public var retryAfterMs: Int?
    /// 连接中、等确认、重连中：当前卡在哪。取值：
    /// `unreachable`、`refused`（电视开着但接收端没起来）、`handshake`、
    /// `need_confirm`（正在投别人，要按确认）、`busy`、`first_visit`（第一次投，要按确认）、
    /// `first_busy`、`first_scan`（只能扫码）。
    public var hint: String?
    /// 投屏中正在换过去的那台；接上或失败后变回 nil。
    public var switchingTo: TvRecord?
    /// 结束或失败的原因。取值：
    /// - 自己停 `stopped`；在系统框里取消 `cancelled`；电视发来的 BYE 原样：`user`、`tv_exit`、`replaced`。
    /// - `phase == .denied`：`denied_busy`、`denied_idle`、`first_visit`，`retryAfterMs` 给剩余毫秒。
    /// - 拒绝连接：`version`、`media_stuck`，其它原样。
    /// - 本机没能保存新授权 `trust_save_failed`，握手期间记录被删除 `record_deleted`。两者都不重试。
    /// - 等满 2 分钟：`timeout_` 加 `hint` 的值；断线没连上：`reconnect_failed`。
    /// - 用户在系统的录屏标志上点了停止、或者锁了屏（多半分不开）`projection_stopped`，停的那一刻就能确定是锁屏的 `screen_off`，系统自己停的、说不准为什么 `system_stopped`；编码出错 `encoder_error`。
    /// - 换电视失败但原来那台还在投：`phase` 仍是 `.streaming`，这里是 `switch_` 加原因
    ///   （`switch_denied`、`switch_timeout`、`switch_unreachable`、`switch_cancelled`、`switch_trust_save_failed`、`switch_record_deleted`）。
    public var endCode: String?
    public var settings: CastSettings
    public var pipeline: String?
    public var videoWidth: Int?
    public var videoHeight: Int?
    public var fps: Int?
    public var bitrateKbps: Int?
    public var rttMs: Int?
    public var latencyMs: Int?
    public var dropped: Int?
    public var audioOn: Bool
    /// 此刻网络慢，连接详情用；要不要提醒看 `slowAdvice`。
    public var networkSlow: Bool
    public var slowAdvice: SlowAdvice?
    public var blackScreen: Bool

    public init(
        phase: SessionPhase = .idle,
        tv: TvRecord? = nil,
        scope: CaptureScope = .wholeScreen,
        startedAt: Date? = nil,
        phaseSince: Date = Date(),
        waitLeftMs: Int? = nil,
        retryAfterMs: Int? = nil,
        hint: String? = nil,
        switchingTo: TvRecord? = nil,
        endCode: String? = nil,
        settings: CastSettings = CastSettings(),
        pipeline: String? = nil,
        videoWidth: Int? = nil,
        videoHeight: Int? = nil,
        fps: Int? = nil,
        bitrateKbps: Int? = nil,
        rttMs: Int? = nil,
        latencyMs: Int? = nil,
        dropped: Int? = nil,
        audioOn: Bool = false,
        networkSlow: Bool = false,
        slowAdvice: SlowAdvice? = nil,
        blackScreen: Bool = false
    ) {
        self.phase = phase
        self.tv = tv
        self.scope = scope
        self.startedAt = startedAt
        self.phaseSince = phaseSince
        self.waitLeftMs = waitLeftMs
        self.retryAfterMs = retryAfterMs
        self.hint = hint
        self.switchingTo = switchingTo
        self.endCode = endCode
        self.settings = settings
        self.pipeline = pipeline
        self.videoWidth = videoWidth
        self.videoHeight = videoHeight
        self.fps = fps
        self.bitrateKbps = bitrateKbps
        self.rttMs = rttMs
        self.latencyMs = latencyMs
        self.dropped = dropped
        self.audioOn = audioOn
        self.networkSlow = networkSlow
        self.slowAdvice = slowAdvice
        self.blackScreen = blackScreen
    }
}

// MARK: - 媒体

/// 媒体部分实现，会话引擎调用（任意线程）。
public protocol MediaPipeline: AnyObject, Sendable {
    func attach(_ sink: MediaSink)
    /// 之后先吐 format、参数集、关键帧。
    func start(caps: TvCaps, settings: CastSettings)
    /// 尺寸、模式、填充变了就重建编码器。
    func update(caps: TvCaps, settings: CastSettings)
    func setBitrate(_ bps: Int)
    func setVideoPaused(_ paused: Bool)
    func requestKeyFrame()
    func stop()
}

/// 会话部分实现，媒体回调。不能阻塞，内部是有界队列。
public protocol MediaSink: AnyObject, Sendable {
    func videoFormat(codec: String, width: Int, height: Int, fps: Int, bitrate: Int, rotation: Int)
    func videoConfig(_ annexB: Data)
    func videoFrame(_ annexB: Data, key: Bool, ptsUs: Int64)
    func audioFormat(rate: Int, channels: Int)
    func audio(_ pcmS16LE: Data, ptsUs: Int64)
    func blackScreenChanged(_ black: Bool)
    func captureStopped(reason: String)
}

/// 采集端把系统给的 CMSampleBuffer 喂给它；扩展的 processSampleBuffer 和 SCStream 回调共用。
public protocol SampleIngest: AnyObject, Sendable {
    func video(_ b: CMSampleBuffer, orientation: UInt32?)
    func appAudio(_ b: CMSampleBuffer)
}

// MARK: - 界面

/// 界面只认它。
@MainActor
public protocol CastControlling: AnyObject, ObservableObject {
    var snapshot: SessionSnapshot { get }
    var tvs: [TvRecord] { get }
    var selectedTvId: String? { get set }
    var searching: Bool { get }
    var canSingleWindow: Bool { get }
    var settings: CastSettings { get set }

    /// 用户自己点的搜索。
    func search()
    /// auto 为 true：打开、回到镜投或网络恢复时自动搜，刚搜过就不再搜，刚删掉的电视也不冒出来。
    func search(auto: Bool)
    func add(scanned: String) throws -> TvRecord
    func add(host: String, port: Int) async throws -> TvRecord
    func rename(_ id: String, to: String?)
    func remove(_ ids: Set<String>)
    func undoRemove()
    func start(scope: CaptureScope)
    func stop()
    /// 答「网络有点慢」。答应的只管这次投屏，不改存着的设置。
    func answerSlow(_ tip: SlowTip, accept: Bool)
    /// 传当前这台的 id 表示取消正在进行的换电视。
    func switchTv(to id: String)
}

public extension CastControlling {
    /// 不分自动和手动的实现（演示用的）不必另写。
    func search(auto: Bool) { search() }
}
