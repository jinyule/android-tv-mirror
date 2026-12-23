import Foundation
import notify

// 直播扩展和 App 是两个进程，靠共享组里的几个小文件加 Darwin 通知来往。
// App 写「投到哪台、什么设置」和指令；扩展写会话快照。两边都不直接碰对方的文件。

/// App 让扩展投什么。扩展在 broadcastStarted 里读。
public struct CastRequest: Codable, Equatable, Sendable {
    public var tv: TvRecord
    public var settings: CastSettings
    public var createdAt: Date

    public init(tv: TvRecord, settings: CastSettings, createdAt: Date = Date()) {
        self.tv = tv
        self.settings = settings
        self.createdAt = createdAt
    }
}

/// App 发给正在投屏的扩展的指令。
public enum CastCommand: Codable, Equatable, Sendable {
    case stop
    case settings(CastSettings)
    /// 传当前这台表示取消正在进行的换电视。
    case switchTv(TvRecord)
    /// 答「网络有点慢」。
    case answerSlow(SlowTip, accept: Bool)
}

public final class CastLink: @unchecked Sendable {
    public enum Signal: String, Sendable {
        case snapshot, command
    }

    /// 收到通知后回调；返回的对象释放时自动退订。
    public final class Observation: @unchecked Sendable {
        private let token: Int32
        fileprivate init(token: Int32) { self.token = token }
        deinit { notify_cancel(token) }
    }

    /// 扩展至少每秒写一次快照；超过这么久没更新，就当扩展已经没了（被系统杀掉时来不及写结束）。
    public static let staleAfter: TimeInterval = 5

    private struct Stamped: Codable {
        var snapshot: SessionSnapshot
        var writtenAt: Date
    }

    private let dir: URL
    private let prefix: String
    private let lock = NSLock()
    private var lastSeq: UInt64 = 0

    /// - Parameters:
    ///   - container: 共享组的目录。
    ///   - group: 共享组名，用作通知名的前缀。
    public init(container: URL, group: String) throws {
        dir = container.appendingPathComponent("CastLink", isDirectory: true)
        prefix = group
        try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    }

    /// 用共享组名直接打开；没有这个共享组的权限时返回 nil。
    public convenience init?(group: String) {
        guard let url = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: group) else { return nil }
        try? self.init(container: url, group: group)
    }

    // MARK: App 写、扩展读

    /// 开始前写好目标；顺带清掉上一次没被取走的指令。
    public func writeRequest(_ request: CastRequest) throws {
        for url in commandFiles() { try? FileManager.default.removeItem(at: url) }
        try write(request, to: "request.json")
    }

    public func readRequest() -> CastRequest? { read("request.json") }

    /// 没有选中的电视了：扩展读不到目标，会请用户先回 App 选。
    public func clearRequest() {
        try? FileManager.default.removeItem(at: dir.appendingPathComponent("request.json"))
    }

    public func send(_ command: CastCommand) throws {
        lock.lock()
        // 用时间打底，App 重启后序号也不会倒退。
        lastSeq = max(lastSeq + 1, UInt64(Date().timeIntervalSince1970 * 1_000_000))
        let seq = lastSeq
        lock.unlock()
        try write(command, to: String(format: "cmd-%020llu.json", seq))
        post(.command)
    }

    /// 按先后取走全部指令，取走就删。
    public func takeCommands() -> [CastCommand] {
        lock.lock()
        defer { lock.unlock() }
        return commandFiles().compactMap { url in
            defer { try? FileManager.default.removeItem(at: url) }
            return read(url.lastPathComponent)
        }
    }

    /// 会话跑在 App 里时每报一次快照就写一次，停了就删：直播扩展看到就不再投第二路，控制中心按钮也看它。
    public func writeInApp(_ snapshot: SessionSnapshot?, now: Date = Date()) {
        if let snapshot, snapshot.phase.isActive {
            try? write(Stamped(snapshot: snapshot, writtenAt: now), to: "inapp.json")
        } else {
            try? FileManager.default.removeItem(at: dir.appendingPathComponent("inapp.json"))
        }
    }

    /// App 里正在投的那次。App 被杀时来不及清，太久没报就当没有。
    private func readInApp(now: Date) -> SessionSnapshot? {
        guard let s: Stamped = read("inapp.json"), abs(now.timeIntervalSince(s.writtenAt)) <= Self.staleAfter else { return nil }
        return s.snapshot
    }

    public func isInAppCasting(now: Date = Date()) -> Bool { readInApp(now: now) != nil }

    /// 不管会话跑在哪个进程，正在进行的那次投屏；没有就是 nil。
    public func current(now: Date = Date()) -> SessionSnapshot? {
        readInApp(now: now) ?? readSnapshot(now: now).flatMap { $0.phase.isActive ? $0 : nil }
    }

    // MARK: 扩展写、App 读

    public func writeSnapshot(_ snapshot: SessionSnapshot, now: Date = Date()) throws {
        try write(Stamped(snapshot: snapshot, writtenAt: now), to: "snapshot.json")
        post(.snapshot)
    }

    /// 扩展已经没动静时，把还在进行的快照改写成「系统停了投屏」。
    public func readSnapshot(now: Date = Date()) -> SessionSnapshot? {
        guard let s: Stamped = read("snapshot.json") else { return nil }
        var snap = s.snapshot
        switch snap.phase {
        case .connecting, .waitingConfirm, .streaming, .reconnecting:
            // 系统时间可能往回调过，所以看相差多少，不看先后
            if abs(now.timeIntervalSince(s.writtenAt)) > Self.staleAfter {
                snap.phase = .ended
                snap.endCode = "projection_stopped"
                snap.phaseSince = s.writtenAt
                snap.switchingTo = nil
            }
        case .idle, .denied, .ended:
            break
        }
        return snap
    }

    /// 界面看过结束页以后清掉，免得下次打开又出现。
    public func clearSnapshot() {
        try? FileManager.default.removeItem(at: dir.appendingPathComponent("snapshot.json"))
    }

    // MARK: 通知

    public func observe(_ signal: Signal, queue: DispatchQueue = .main, _ handler: @escaping @Sendable () -> Void) -> Observation? {
        var token: Int32 = 0
        let r = notify_register_dispatch(name(signal), &token, queue) { _ in handler() }
        return r == UInt32(NOTIFY_STATUS_OK) ? Observation(token: token) : nil
    }

    private func post(_ signal: Signal) { notify_post(name(signal)) }
    private func name(_ signal: Signal) -> String { "\(prefix).castlink.\(signal.rawValue)" }

    // MARK: 文件

    private func commandFiles() -> [URL] {
        let all = (try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil)) ?? []
        return all.filter { $0.lastPathComponent.hasPrefix("cmd-") }
            .sorted { $0.lastPathComponent < $1.lastPathComponent }
    }

    private func write<T: Encodable>(_ value: T, to file: String) throws {
        try JSONEncoder().encode(value).write(to: dir.appendingPathComponent(file), options: .atomic)
    }

    private func read<T: Decodable>(_ file: String) -> T? {
        guard let data = try? Data(contentsOf: dir.appendingPathComponent(file)) else { return nil }
        return try? JSONDecoder().decode(T.self, from: data)
    }
}
