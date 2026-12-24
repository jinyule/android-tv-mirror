import Foundation

// 投着时的实时卡片（锁屏、通知中心、灵动岛）。只有会话跑在 App 里那一路用：
// 系统只让 App 自己更新卡片，直播扩展投着时 App 是睡着的，那一路照旧用通知。

/// 卡片上会变的内容，从会话快照来。
public struct CastCardState: Codable, Hashable, Sendable {
    public enum Phase: String, Codable, Sendable { case connecting, confirming, casting, reconnecting }

    public var phase: Phase
    /// 完整的电视名，带短号。
    public var tv: String
    /// `tv` 末尾的短号；没有就是 nil。上一版留下的卡片里没有这一项，照样读得出来。
    public var tvCode: String?
    public var mode: CastMode
    /// 开始出画面的时间，用来走表；还没开始就是 nil。
    public var startedAt: Date?

    public init(phase: Phase, tv: String, mode: CastMode, startedAt: Date? = nil) {
        self.phase = phase
        self.tv = tv
        self.mode = mode
        self.startedAt = startedAt
    }

    /// 没在投就没有卡片。
    public init?(_ s: SessionSnapshot) {
        switch s.phase {
        case .connecting: phase = .connecting
        case .waitingConfirm: phase = .confirming
        case .streaming: phase = .casting
        case .reconnecting: phase = .reconnecting
        case .idle, .denied, .ended: return nil
        }
        let name = s.tv?.shown ?? TvName(name: "电视")
        tv = name.full
        tvCode = name.code.isEmpty ? nil : name.code
        mode = s.settings.mode
        startedAt = s.startedAt
    }

    /// 一行字；里面有电视名的，名字单独一截，放不下时只截它。
    public struct Line: Equatable, Sendable {
        public var before: String
        public var tv: TvName?
        public var after: String
        public var text: String { before + (tv?.full ?? "") + after }

        public init(before: String, tv: TvName? = nil, after: String = "") {
            self.before = before
            self.tv = tv
            self.after = after
        }
    }

    private var name: TvName {
        guard let c = tvCode, tv.hasSuffix(c) else { return TvName(name: tv) }
        return TvName(name: String(tv.dropLast(c.count)), code: c)
    }

    public var title: Line {
        switch phase {
        case .connecting: return Line(before: "正在连接", tv: name)
        case .confirming: return Line(before: "等电视同意")
        case .casting: return Line(before: "正在投到", tv: name)
        case .reconnecting: return Line(before: "连接断了，正在重连")
        }
    }

    public var detail: Line {
        switch phase {
        case .connecting: return Line(before: "电视准备好就自动开始")
        case .confirming: return Line(before: "在", tv: name, after: "上按「确认」")
        case .casting, .reconnecting: return Line(before: mode == .lowLatency ? "跟手模式" : "观影模式")
        }
    }

    /// 换模式的按钮；还没投上时没有。
    public var switchTo: CastMode? {
        guard phase == .casting || phase == .reconnecting else { return nil }
        return mode == .lowLatency ? .quality : .lowLatency
    }
}

/// 真正放卡片的地方；单独列出来是为了测试时能换成假的。
@MainActor
public protocol CastCardBoard: AnyObject {
    /// 卡片还在不在：用户可以划掉，也可以在系统里关掉。
    var isShowing: Bool { get }
    /// 开一张；镜投不在前台、系统里没允许时开不成。
    func open(_ state: CastCardState, staleAt: Date) -> Bool
    func update(_ state: CastCardState, staleAt: Date)
    /// 收掉，上次被杀时留下的也一起收。
    func close()
}

/// 会话每报一次快照就叫一次，卡片该开、该换内容、该收由它判断。
@MainActor
public final class CastCardKeeper {
    /// 进程被系统杀掉时来不及收卡片：过了这个时间没人续，卡片自己改口说「中断了」。这时没有另发通知。
    static let staleAfter: TimeInterval = 60
    static let renewEvery: TimeInterval = 20

    private let board: CastCardBoard
    private let enabled: () -> Bool
    private let now: () -> Date
    private var active = false
    private var opened = false
    /// 用户划掉了，这次投屏不再开。
    private var dismissed = false
    /// 卡片上现在的内容；没开成时是上次拿去试的。
    private var shown: CastCardState?
    private var touched = Date.distantPast

    /// - Parameter enabled: 设置里的「投屏通知」开关，卡片也归它管。
    public init(board: CastCardBoard, enabled: @escaping () -> Bool = { CastNotifier.isEnabled }, now: @escaping () -> Date = { Date() }) {
        self.board = board
        self.enabled = enabled
        self.now = now
        board.close()
    }

    /// 返回卡片现在在不在；在的话就不用再发「正在投到」那条通知了。
    @discardableResult
    public func update(_ snapshot: SessionSnapshot) -> Bool {
        guard let state = CastCardState(snapshot), enabled() else {
            if opened { board.close() }
            active = false
            opened = false
            return false
        }
        if !active {
            active = true
            dismissed = false
            touched = .distantPast
            shown = nil
        }
        let t = now()
        if opened, !board.isShowing {
            opened = false
            dismissed = true
        }
        if dismissed { return false }
        let due = abs(t.timeIntervalSince(touched)) >= Self.renewEvery
        let staleAt = t.addingTimeInterval(Self.staleAfter)
        if !opened {
            // 开不成多半是镜投不在前台：状态变了就试，不然隔一阵再试
            guard due || state != shown else { return false }
            touched = t
            opened = board.open(state, staleAt: staleAt)
            shown = state
        } else if state != shown || due {
            touched = t
            shown = state
            board.update(state, staleAt: staleAt)
        }
        return opened
    }

    /// 镜投回到前台了，还没开成的下次 `update` 就试，不用等。
    func retrySoon() {
        if !opened { touched = .distantPast }
    }
}

/// 投着时放在外面给用户看的：有卡片用卡片，没有就用通知。
@MainActor
public final class CastSigns {
    private let card: CastCardKeeper
    private let notes: CastNotifier
    private var last: SessionSnapshot?

    public init(card: CastCardKeeper, notes: CastNotifier) {
        self.card = card
        self.notes = notes
    }

    public func update(_ snapshot: SessionSnapshot) {
        last = snapshot
        notes.update(snapshot, onCard: card.update(snapshot))
    }

    /// 镜投回到前台：系统只让前台的 App 开卡片，刚才没开成的现在补上。
    public func cameToFront() {
        guard let last, last.phase.isActive else { return }
        card.retrySoon()
        update(last)
    }
}
