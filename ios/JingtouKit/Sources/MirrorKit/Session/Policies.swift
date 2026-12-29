import Foundation

/// 写线程在音频、视频两个队列之间选下一条：音频低延迟，视频不饿死。
/// 平常音频优先；视频排着时，音频连续插队最多约 100ms 或 64KB，到了就先发一条视频。
struct MediaScheduler {
    static let audioBurstUs: Int64 = 100_000
    static let audioBurstBytes = 64 << 10
    private var streakStartUs: Int64 = -1
    private var streakBytes = 0

    /// true 发音频、false 发视频。至少有一边非空时才调用。
    mutating func pickAudio(audioReady: Bool, videoReady: Bool, nowUs: Int64) -> Bool {
        if !videoReady || !audioReady {
            reset()
            return audioReady || !videoReady
        }
        if streakStartUs < 0 { streakStartUs = nowUs }
        if streakBytes >= Self.audioBurstBytes || nowUs - streakStartUs >= Self.audioBurstUs {
            reset()
            return false
        }
        return true
    }

    mutating func onAudioTaken(_ bytes: Int) {
        if streakStartUs >= 0 { streakBytes += bytes }
    }

    private mutating func reset() {
        streakStartUs = -1
        streakBytes = 0
    }
}

/// 声音在本机等了多久：最近一秒里排队最久、写出最久的各记一个，加起来超过 150ms 才值得写日志。
/// 声音断了的时候靠它分清是本机发不出去，还是路上或电视的事。
struct AudioWait {
    static let logUs: Int64 = 150_000
    private var waitUs: Int64 = 0
    private var writeUs: Int64 = 0

    mutating func add(waitUs: Int64, writeUs: Int64) {
        self.waitUs = max(self.waitUs, waitUs)
        self.writeUs = max(self.writeUs, writeUs)
    }

    /// 每秒取一次，取完清零；不到门槛返回 nil。
    mutating func take(netDelayMs: Int64) -> String? {
        defer { self = AudioWait() }
        if waitUs + writeUs <= Self.logUs { return nil }
        return "近 1 秒声音在本机最多排队 \(waitUs / 1000)ms、写出 \(writeUs / 1000)ms（网络积压 \(netDelayMs)ms）"
    }
}

/// 网络一停一停的次数：一条媒体排队加写出（或等到被丢掉）超过 150ms 算停了一次，和上一次隔不到 1 秒的并成一次。
struct StallCounter {
    static let stallUs = AudioWait.logUs
    static let mergeUs: Int64 = 1_000_000
    private(set) var count: Int64 = 0
    private var lastUs = Int64.min / 2

    mutating func add(spentUs: Int64, nowUs: Int64) {
        if spentUs <= Self.stallUs { return }
        if nowUs - lastUs >= Self.mergeUs { count += 1 }
        lastUs = nowUs
    }
}

/// 连接失败的分类。rawValue 就是界面用的 hint 代号。
enum ConnectFailure: String {
    /// 连接被拒：电视开着，接收端还没起来。
    case refused
    /// 超时、无路由、解析失败，也包括没给本地网络权限。
    case unreachable
    /// TCP 已连上，握手阶段出错。
    case handshake
    /// 电视正在投另一台手机，等电视上按确认。
    case needConfirm = "need_confirm"
    /// 电视正在处理别的请求。
    case busy
    /// 第一次来访，等电视上按确认。
    case firstVisit = "first_visit"
    case firstBusy = "first_busy"
    /// 第一次来访，电视不会来问，只能扫码。
    case firstScan = "first_scan"

    /// 等人在电视上按确认。
    var waitsForTv: Bool { self == .needConfirm || self == .firstVisit }
    /// 电视在忙别的请求，等它轮到自己。
    var waitsForTurn: Bool { self == .busy || self == .firstBusy || self == .firstScan }
    var retryEverySecond: Bool { waitsForTv || waitsForTurn }

    /// 可以重试的分类；明确拒绝或本地无法提交时为 nil。
    static func classify(_ e: Error) -> ConnectFailure? {
        switch e {
        case let failure as TvStore.AcceptanceFailure:
            return failure == .missingId ? .handshake : nil
        case let r as Rejected:
            if r.reason == Proto.reasonNeedConfirm { return r.firstVisit ? .firstVisit : .needConfirm }
            if r.reason == Proto.reasonBusy { return r.scanOnly ? .firstScan : r.firstVisit ? .firstBusy : .busy }
            return nil
        case SocketError.refused: return .refused
        case SocketError.unreachable, SocketError.connectTimeout: return .unreachable
        default: return .handshake
        }
    }
}

/// 电视拒绝（HELLO_ACK accepted=0，或握手时直接回 BYE）。
struct Rejected: Error {
    var reason: String
    /// denied：多久后再请求不会被直接拒绝；idle 为 0。
    var denial: ProtocolFields.Denial?
    var firstVisit = false
    var tvId: String?
    var scanOnly = false
    var mediaStuck = false
    var versionMismatch = false

    init(reason: String) { self.reason = reason }

    init(ack: KeyValues) {
        reason = ack.get("reason", "对端拒绝")
        firstVisit = TrustProof.isFirstVisit(ack)
        tvId = ProtocolFields.tvId(ack)
        if reason == Proto.reasonDenied {
            denial = ProtocolFields.denial(ack)
        } else {
            scanOnly = TrustProof.isScanOnly(ack)
            mediaStuck = ProtocolFields.isMediaStuck(ack)
        }
    }
}

/// 连接重试策略。首次连接总预算 120 秒、约每 2 秒一次；断线重连 30 秒、间隔 1、2、3、3… 秒；
/// 等电视确认或排队时约每 1 秒。加锁：控制队列写，界面读。
final class RetryPolicy: @unchecked Sendable {
    static let firstBudgetMs: Int64 = 120_000
    static let firstIntervalMs: Int64 = 2_000
    static let reconnectBudgetMs: Int64 = 30_000
    static let reconnectMaxDelayMs: Int64 = 3_000
    static let needConfirmIntervalMs: Int64 = 1_000
    static let minDelayMs: Int64 = 200
    static let reconnectFirstDelayMs: Int64 = 1_000

    private enum Confirmation { case none, waiting, withdrawn, sent }
    private let lock = NSLock()
    private var everConnected = false
    private var waitStartMs: Int64
    private var attemptStartMs: Int64
    private var attemptCount = 0
    private var confirmation = Confirmation.none
    private var round = newWaitId()

    private static func newWaitId() -> String {
        UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
    }

    var waitId: String { lock.withLock { round } }

    init(_ nowMs: Int64) {
        waitStartMs = nowMs
        attemptStartMs = nowMs
    }

    /// 本次投屏还没连上过。
    var firstConnection: Bool { lock.withLock { !everConnected } }
    var budgetMs: Int64 { firstConnection ? Self.firstBudgetMs : Self.reconnectBudgetMs }
    var attempts: Int { lock.withLock { attemptCount } }

    func waitedMs(_ nowMs: Int64) -> Int64 { lock.withLock { max(0, nowMs - waitStartMs) } }

    /// need_confirm 和 busy 都进入等待。取消和回复谁先到都只撤回一次。
    @discardableResult
    func sawConfirmationRequest(send: (String) -> Void = { _ in }) -> Bool {
        updateConfirmation(.waiting, firstOnly: false, send: send)
    }

    @discardableResult
    func withdrawConfirmationRequest(firstOnly: Bool = false, send: (String) -> Void = { _ in }) -> Bool {
        updateConfirmation(.withdrawn, firstOnly: firstOnly, send: send)
    }

    /// 决定撤回时一起取出轮次，锁外发送。即使稍后才执行，也不能读到重连后的编号。
    private func updateConfirmation(_ event: Confirmation, firstOnly: Bool, send: (String) -> Void) -> Bool {
        let id: String? = lock.withLock {
            // 改投决定可能晚于连接成功甚至下一次断线。只撤回最初那一轮。
            if firstOnly && everConnected { return nil }
            switch (confirmation, event) {
            case (.waiting, .withdrawn), (.withdrawn, .waiting):
                confirmation = .sent
                return round
            case (.none, _): confirmation = event
            default: break
            }
            return nil
        }
        guard let id else { return false }
        send(id)
        return true
    }

    func onAttemptStart(_ nowMs: Int64) {
        lock.withLock {
            // 没撤回的确认框跨重试保留；已经撤回或只等上一次回复的，到这里为止。
            if confirmation != .waiting { confirmation = .none }
            attemptStartMs = nowMs
        }
    }

    func onConnected() {
        lock.withLock {
            everConnected = true
            attemptCount = 0
            confirmation = .none
        }
    }

    /// 投屏中断线：开始新一轮等待，返回第一次重连前要等的毫秒数。
    func onLost(_ nowMs: Int64) -> Int64 {
        lock.withLock {
            confirmation = .none
            round = Self.newWaitId()
            waitStartMs = nowMs
            attemptStartMs = nowMs
            attemptCount = 0
            return Self.reconnectFirstDelayMs
        }
    }

    /// 一次尝试失败后：下一次尝试前要等的毫秒数；nil 表示预算用完。
    func onFailure(_ nowMs: Int64, _ failure: ConnectFailure? = nil) -> Int64? {
        lock.withLock {
            attemptCount += 1
            let elapsed = nowMs - waitStartMs
            let budget = everConnected ? Self.reconnectBudgetMs : Self.firstBudgetMs
            if elapsed >= budget { return nil }
            let delay: Int64
            if failure?.retryEverySecond == true {
                delay = max(Self.minDelayMs, Self.needConfirmIntervalMs - (nowMs - attemptStartMs))
            } else if everConnected {
                delay = min(Self.reconnectMaxDelayMs, 1000 * Int64(attemptCount))
            } else {
                delay = max(Self.minDelayMs, Self.firstIntervalMs - (nowMs - attemptStartMs))
            }
            return max(0, min(delay, budget - elapsed))
        }
    }
}

/// 电视端能力：按模式取 maxFps.<mode>、maxSize.<mode>，没有就用不分模式的，都没有时 30fps、1920×1080；
/// 再和用户选的清晰度取较小者。
struct Caps: Equatable, CustomStringConvertible {
    static let defaultFps = 30
    static let maxFps = 60
    var fps: Int
    var boxLong: Int
    var boxShort: Int

    init(_ kv: KeyValues, mode: CastMode, res: Int? = nil) {
        let f = kv.get("maxFps." + mode.rawValue) ?? kv.get("maxFps", "")
        fps = max(1, min(Self.maxFps, Int(f.javaTrimmed) ?? Self.defaultFps))
        (boxLong, boxShort) = Self.parseSize(kv.get("maxSize." + mode.rawValue) ?? kv.get("maxSize", ""))
        if let res = res {
            boxLong = min(boxLong, res == 720 ? 1280 : 1920)
            boxShort = min(boxShort, res == 720 ? 720 : 1080)
        }
    }

    /// "1920x1080" → 长边、短边；格式不对时 1920×1080。
    static func parseSize(_ s: String) -> (Int, Int) {
        let p = s.split(separator: "x", maxSplits: 1, omittingEmptySubsequences: false).map { Int(String($0).javaTrimmed) }
        guard p.count == 2, let a = p[0], let b = p[1], (16...8192).contains(a), (16...8192).contains(b) else { return (1920, 1080) }
        return (max(a, b), min(a, b))
    }

    static func defaultBitrates(_ kv: KeyValues, res: Int) -> (lowLatency: Int, quality: Int) {
        let l = Caps(kv, mode: .lowLatency, res: res), q = Caps(kv, mode: .quality, res: res)
        return (CongestionController.defaultVideoBps(lowLatency: true, fps: l.fps, boxLong: l.boxLong, boxShort: l.boxShort),
                CongestionController.defaultVideoBps(lowLatency: false, fps: q.fps, boxLong: q.boxLong, boxShort: q.boxShort))
    }

    var description: String { "\(fps)fps/\(boxLong)x\(boxShort)" }
}
