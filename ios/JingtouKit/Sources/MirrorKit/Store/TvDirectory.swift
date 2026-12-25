import Foundation

/// 怎么问电视在不在。都会阻塞，放后台线程；单测换成假的。
struct TvProbe: Sendable {
    typealias Heard = (FoundTv) -> Void
    var nets: @Sendable () -> [LanInterface] = { LanInterface.current() }
    /// 问这几个地址；sweep 时连本网段一起问。
    var ask: @Sendable (_ known: [String], _ nets: [LanInterface], _ sweep: Bool, _ timeoutMs: Int64, _ heard: Heard) -> DeviceDiscovery.Outcome = {
        known, nets, sweep, timeout, heard in
        var left = known.count
        return DeviceDiscovery.search(known: known, interfaces: nets, sweep: sweep, timeoutMs: timeout, enough: { _ in
            left -= 1
            return !sweep && left <= 0
        }, onFound: heard)
    }
    /// 搜索开始这么久还没答的，就去连它的端口，不等搜完。
    var knockAfterMs: Int64 = 1_000
    var clock: @Sendable () -> Int64 = { Proto.nowMs() }
    /// 给这几个地址各发一个搜索包，最多等 1.2 秒，都答了就不等；cancelled 时马上停。
    /// nil 是包发不出去（没给本地网络权限、断网），这时没答不说明电视不在。
    var nudge: @Sendable (_ hosts: [String], _ nets: [LanInterface], _ cancelled: () -> Bool) -> [FoundTv]? = { hosts, nets, cancelled in
        let out = DeviceDiscovery.ask(hosts, interfaces: nets, timeoutMs: 1_200, cancelled: cancelled)
        return out.nothingSent && out.refused && !nets.contains(where: DeviceDiscovery.probe) ? nil : out.found
    }
    /// 有的路由器挡搜索用的 UDP：端口连得上也算在。只走搜索包走的那几个接口；nets 为 nil 走默认网络，和投屏一样。
    var connects: @Sendable (_ host: String, _ port: Int, _ nets: [LanInterface]?, _ timeoutMs: Int64) -> Bool = { host, port, nets, timeout in
        let s = TcpSocket()
        defer { s.cancel() }
        return (try? s.connect(host: host, port: port, timeoutMs: timeout, lan: nets)) != nil
    }
}

/// 首页的电视名单：用过的加上这次搜到的，对应安卓端的 TvList、TvDelete 和首页里的搜索流程。
@MainActor
public final class TvDirectory {
    public enum AddFailure: Error, Equatable, Sendable {
        /// 不是镜投电视上的码。
        case notTvCode
        /// 是镜投的码，但这一版不认识：多半要更新镜投。
        case unsupportedCode
        /// 安卓系统的无线调试配对码。
        case adbPairingCode
        /// 手填的地址上没有电视应答。
        case notFound
    }

    private nonisolated static let windowMs: Int64 = 3_000
    private static let autoGapMs: Int64 = 10_000
    /// 没答搜索的，连端口最多等这么久。
    private nonisolated static let knockMs: Int64 = 800
    /// 写着在线的，连着这么多轮没答，才去连一次端口。
    private nonisolated static let maxMisses = 3
    /// 端口连得上、只是不答搜索包的，这么久以内不再连。
    private static let knockGapMs: Int64 = 30_000
    /// 比这还旧的「在线」不算数：镜投在后台待久了再回来，先写「正在找」。
    private static let staleMs: Int64 = 120_000

    /// 名单、在线状态、searching、选中、access 变了都叫一次；扩展改了共享文件也算。
    public var onChange: (() -> Void)?
    /// 刚扫的码问清楚了：那里不是 `add(scanned:)` 先给的那台，是另一台，已经在名单里了。
    public var onScannedAnother: ((_ first: TvRecord, _ real: TvRecord) -> Void)?
    /// 用过的在前（最近的最前），后面是这次搜到的新电视。online：true 在，false 搜过没应答，nil 还不知道。
    public private(set) var tvs: [TvRecord] = []
    public private(set) var searching = false
    /// 最近一次看到的本地网络情况；nil 是还没试过。blocked 时应拦住「开始投屏」：扩展里连电视系统会直接拒绝、不弹框。
    public private(set) var access: LocalNetworkAccess?

    /// 镜投露在前台没有。后台不搜索、不连端口。
    public var inFront: @MainActor () -> Bool = { true }

    private let store: TvStore
    private let probe: TvProbe
    private var signal: DarwinSignal?
    /// 在线的：最近一次搜到的，加上之后确认过在的。
    private var found: [FoundTv] = []
    /// 这一轮搜索开始以后才确认的：这一轮没听到它也不算没了。
    private var fresh: [FoundTv] = []
    /// 最近一次有电视答话、或者确认过在。
    private var lastHeardMs: Int64 = 0
    private var searchedOnce = false
    private var lastSearchMs: Int64?
    private var watching = false
    private var asking: Task<Void, Never>?
    /// 首页开着时没答的那几台，见 `watchTvs`。
    private var quiet: [String: Quiet] = [:]
    /// 上一轮用的网络；nil 是还没问过。
    private var quietNets: [LanInterface]?
    /// 用户点过的那台。
    private var picked: TvRecord?
    /// 刚删掉的多半还开着、马上又会搜到：先不显示，直到用户自己搜、扫码或手填。
    private var hidden: [TvBook.Victim] = []
    private var undo: TvBook.Undo?

    public convenience init(store: TvStore) { self.init(store: store, probe: TvProbe()) }

    init(store: TvStore, probe: TvProbe) {
        self.store = store
        self.probe = probe
        signal = DarwinSignal(store.changedSignal) { [weak self] in
            Task { @MainActor in self?.refresh() }
        }
        tvs = build()
    }

    /// 没点过时：上次用的那台；没有用过的、又只搜到一台时是那台。
    public var selectedId: String? {
        get {
            if let p = picked, let tv = tvs.first(where: { Self.same($0, p) }) { return tv.id }
            if let first = tvs.first, store.isKnown(first.id) { return first.id }
            return tvs.count == 1 ? tvs[0].id : nil
        }
        set {
            picked = tvs.first { $0.id == newValue }
            onChange?()
        }
    }

    // MARK: 搜索

    /// - Parameter auto: 打开或回到镜投时自动搜的传 true：10 秒内搜过就不再搜，刚删掉的也不冒出来
    public func search(auto: Bool = false) {
        if searching || !inFront() { return }
        let now = probe.clock()
        if auto, let last = lastSearchMs, now - last < Self.autoGapMs { return }
        if !auto { hidden = [] }
        let nets = probe.nets()
        if nets.isEmpty {
            access = .noNetwork
            watchAccess()
            refresh(force: true)
            return
        }
        lastSearchMs = now
        searching = true
        forgetMisses()
        fresh = []
        // 删掉以后又自己搜的：原来的地址也问一声，别的网段的才找得回来
        let book = store.book()
        let hosts = book.history.map(\.host) + book.vacated() + book.gone.filter { g in !hidden.contains { Self.same($0, g.host, g.port, g.tvId) } }.map(\.host)
        let store = store, probe = probe
        if now - lastHeardMs > Self.staleMs { found = [] }
        Task.detached(priority: .userInitiated) { [weak self] in
            let (out, open) = Self.oneRound(hosts, nets, store, probe, mayKnock: {
                DispatchQueue.main.sync { MainActor.assumeIsolated { self?.inFront() == true } }
            }, heard: { f in
                Task { @MainActor in self?.heard(f) }
            })
            await self?.finish(out, open)
        }
        refresh(force: true)
    }

    /// 搜一轮，阻塞到完。发搜索包的同时，过 `knockAfterMs` 还没答的那几台去连一下端口：有的路由器挡搜索包，偶尔也会丢。
    /// 每轮每台只连一次，连上就断，不发 HELLO。两样都是听到一台说一台；返回搜索包的结果和端口连得上的。
    private nonisolated static func oneRound(_ hosts: [String], _ nets: [LanInterface], _ store: TvStore, _ probe: TvProbe,
                                             mayKnock: @escaping () -> Bool, heard: @escaping (FoundTv) -> Void) -> (DeviceDiscovery.Outcome, [FoundTv]) {
        let answered = Locked<[FoundTv]>([]), open = Locked<[FoundTv]>([])
        let asked = DispatchSemaphore(value: 0), knocking = DispatchGroup()
        DispatchQueue.global(qos: .userInitiated).async(group: knocking) {
            _ = asked.wait(timeout: .now() + .milliseconds(Int(probe.knockAfterMs)))
            guard mayKnock() else { return }
            // 地址上已经有别的电视答了、或者记着不止一台的，端口连得上也分不出是谁，不连
            let book = store.book()
            let quiet = book.history.filter { book.others(at: $0.host, $0.port, than: $0.tvId).isEmpty }
                .map { FoundTv(name: $0.name, host: $0.host, port: $0.port, tvId: $0.tvId) }
                .filter { t in !answered.with { $0.contains { same($0, t) || TvBook.key($0.host, $0.port) == TvBook.key(t.host, t.port) } } }
            DispatchQueue.concurrentPerform(iterations: quiet.count) { i in
                guard probe.connects(quiet[i].host, quiet[i].port, nets, knockMs) else { return }
                open.with { $0.append(quiet[i]) }
                heard(quiet[i])
            }
        }
        let out = probe.ask(hosts, nets, true, windowMs) { f in
            answered.with { $0.append(f) }
            store.applyFound([f], settled: false)
            heard(f)
        }
        if !out.found.isEmpty { store.applyFound(out.found) }
        asked.signal()
        knocking.wait()
        return (out, open.with { $0 })
    }

    /// 刚扫了它的码、按地址连上了它、正投着：它就在。之后关了，由下一轮搜索改回来。
    private func confirm(_ f: FoundTv) {
        Self.put(f, in: &fresh)
        Self.put(f, in: &found)
        heardNow()
    }

    /// 电视答话了：正投着，或者在等它点头。每次快照都可以叫。
    public func connected(_ tv: TvRecord) {
        heardNow()
        if tvs.contains(where: { $0.online == true && Self.same($0, tv) }) { return }
        confirm(FoundTv(name: tv.name, host: tv.host, port: tv.port, tvId: tv.tvId))
        refresh()
    }

    private func heard(_ f: FoundTv) {
        guard searching else { return }
        Self.put(f, in: &found)
        heardNow()
        access = .allowed
        refresh()
    }

    private func heardNow() { lastHeardMs = probe.clock() }

    private static func put(_ f: FoundTv, in list: inout [FoundTv]) {
        list.removeAll { $0.tvId != nil && $0.tvId == f.tvId || TvBook.key($0.host, $0.port) == TvBook.key(f.host, f.port) }
        list.append(f)
    }

    private func finish(_ out: DeviceDiscovery.Outcome, _ open: [FoundTv]) {
        searching = false
        access = out.nothingSent ? .blocked : .allowed
        if out.nothingSent {
            lastSearchMs = nil
            watchAccess()
        } else {
            searchedOnce = true
            found = out.found
            // 连端口在前、答话在后：那个地址上答话的是另一台，连得上的就不是它
            let mine = open.filter { o in !found.contains { TvBook.key($0.host, $0.port) == TvBook.key(o.host, o.port) } }
            store.heardOnLan(out.found + mine)
            for f in mine + fresh where !found.contains(where: { Self.same($0, f) }) { found.append(f) }
            if !found.isEmpty { heardNow() }
            Log.numbers("搜电视：\(out.found.count) 台答了，另有 \(found.count - out.found.count) 台确认在线")
        }
        refresh(force: true)
    }

    /// 系统询问框还没点、或者还没连上 Wi-Fi：每 2 秒看一眼，一通就自动搜。
    private func watchAccess() {
        if watching { return }
        watching = true
        Task { [weak self] in
            while true {
                try? await Task.sleep(nanoseconds: 2_000_000_000)
                guard let self = self else { return }
                if !self.inFront() { continue }
                let now = LocalNetworkAccess.check()
                if now != self.access {
                    self.access = now
                    self.onChange?()
                }
                if now == .allowed {
                    self.watching = false
                    self.search(auto: true)
                    return
                }
            }
        }
    }

    // MARK: 首页开着时，悄悄问用过的电视

    /// 这会儿能不能问：首页露在前台，没有别的页面、对话框盖着，没在投，也没在准备投。
    public nonisolated static func mayWatch(inFront: Bool, covered: Bool, preparing: Bool, phase: SessionPhase) -> Bool {
        inFront && !covered && !preparing && !phase.isActive
    }

    /// 写着在线、问了没答的一台。
    private struct Quiet {
        var misses = 0
        /// 那个地址上答话的是别的电视：端口连得上也不是它。
        var taken = false
        /// 端口连得上是什么时候。
        var knockedMs: Int64?
    }

    /// 要问的一台：用过的、有编号的，和列表里搜到但没投过的。
    private struct Target {
        /// 列表里那一行的。
        var id: String
        var tv: FoundTv
        var recorded: Bool
        var online: Bool?
        var key: String { (tv.tvId ?? "") + "/" + TvBook.key(tv.host, tv.port) }

        /// 编号对得上、又是从记着的地址答的才算：地址可能已经换给另一台；搬了家的写成在线，照旧地址也连不上。
        func answered(_ f: FoundTv) -> Bool { f.tvId == tv.tvId && atAddress(f) }
        func atAddress(_ f: FoundTv) -> Bool { TvBook.key(f.host, f.port) == TvBook.key(tv.host, tv.port) }
    }

    /// `mayWatch` 时打开，不是了就关，那时晚到的应答不要。每隔 `every` 秒给每台各发一个搜索包：
    /// 写着「没找到」的答了，改成在线；用过的自己的名字变了，跟着换。
    /// 写着在线的没答，隔五分之二（2 秒）就单独再问它；连着 3 轮没答，端口也连不上，才改成「没找到」：丢一两个包不来回跳。
    public func watchTvs(_ on: Bool, every seconds: Double = 5) {
        if on == (asking != nil) { return }
        asking?.cancel()
        forgetMisses()
        asking = !on ? nil : Task { [weak self] in
            let gap = Int64(seconds * 1_000)
            var wait = gap, allAt = Proto.nowMs() + gap
            while true {
                try? await Task.sleep(nanoseconds: UInt64(wait) * 1_000_000)
                guard !Task.isCancelled, let self else { return }
                let start = Proto.nowMs(), all = start >= allAt
                if all { allAt = start + gap }
                let again = await self.askTvs(all: all)
                // 解析主机名可能卡很久、不算在 1.2 秒里：一轮再长，也要歇够五分之一（1 秒）才问下一轮
                wait = max(gap / 5, min(allAt, again ? start + gap * 2 / 5 : allAt) - Proto.nowMs())
            }
        }
    }

    private func forgetMisses() {
        for k in quiet.keys { quiet[k]?.misses = 0; quiet[k]?.taken = false }
    }

    /// 刚连上过端口的，这会儿再没答也不能连，不用赶着问。
    private func resting(_ q: Quiet) -> Bool { q.knockedMs.map { probe.clock() - $0 < Self.knockGapMs } ?? false }

    private func targets() -> [Target] {
        let history = store.book().history
        // 没有编号的认不准是谁答的，不问
        return history.filter { $0.tvId != nil }.map { e in
            Target(id: e.id, tv: FoundTv(name: e.name, host: e.host, port: e.port, tvId: e.tvId), recorded: true,
                   online: tvs.first { $0.id == e.id }?.online)
        } + tvs.filter { tv in !history.contains { $0.id == tv.id } }.map {
            Target(id: $0.id, tv: FoundTv(name: $0.name, host: $0.host, port: $0.port, tvId: $0.tvId), recorded: false, online: $0.online)
        }
    }

    /// - Parameter all: false 时只问上一轮没答的
    /// - Returns: 有没有要赶着再问的
    private func askTvs(all: Bool) async -> Bool {
        let nets = probe.nets(), probe = probe
        // 还没放行「本地网络」时不发，免得弹出系统的询问框
        guard access == .allowed, !searching, !nets.isEmpty else {
            forgetMisses()
            if nets.isEmpty { quietNets = [] }
            return false
        }
        // 换了网络、断了又回来：以前没答的不算，先正常搜一轮（10 秒内搜过就不搜）
        if nets != quietNets {
            forgetMisses()
            let was = quietNets
            quietNets = nets
            if was != nil { search(auto: true) }
            if searching { return false }
        }
        let asked = targets().filter { t in all || quiet[t.key].map { $0.misses > 0 && !resting($0) } ?? false }
        var hosts: [String] = []
        for t in asked where !hosts.contains(t.tv.host) { hosts.append(t.tv.host) }
        if hosts.isEmpty { return false }
        let work = Task.detached(priority: .utility) { [hosts] in probe.nudge(hosts, nets) { Task.isCancelled } }
        let answers = await withTaskCancellationHandler { await work.value } onCancel: { work.cancel() }
        // 等的时候又开始搜了：以搜到的为准，它更新
        if Task.isCancelled || searching { return false }
        guard let answers, probe.nets() == nets else {
            forgetMisses()
            return false
        }
        // 等的时候删掉了的，这里也对不上
        let now = targets().filter { t in asked.contains { $0.key == t.key } }
        let mine = now.compactMap { t in answers.first(where: t.answered).map { (t, $0) } }
        // 本来就在线的不算重新确认：别的电视的「在线」新不新，不能靠它
        for (t, f) in mine where t.online == false { confirm(f) }
        store.takeNames(mine.filter { $0.0.recorded }.map(\.1))
        for (t, _) in mine { quiet[t.key]?.misses = 0; quiet[t.key]?.taken = false }

        var gone: [Target] = [], knock: [Target] = []
        let book = store.book()
        for t in now where t.online == true && !answers.contains(where: t.answered) {
            var q = quiet[t.key] ?? Quiet()
            q.misses += 1
            if answers.contains(where: t.atAddress) { q.taken = true }
            quiet[t.key] = q
            if q.misses < Self.maxMisses { continue }
            if q.taken || !book.others(at: t.tv.host, t.tv.port, than: t.tv.tvId).isEmpty { gone.append(t) } else if !resting(q) { knock.append(t) }
        }
        if !knock.isEmpty {
            let open = await Task.detached(priority: .utility) { [knock] in Self.knock(knock.map(\.tv), nets, probe) }.value
            if Task.isCancelled || searching { return false }
            guard probe.nets() == nets else {
                forgetMisses()
                return false
            }
            for (t, ok) in zip(knock, open) {
                // 端口连得上：是路由器挡了搜索包
                if ok { quiet[t.key] = Quiet(knockedMs: probe.clock()) } else { gone.append(t) }
            }
        }
        for t in gone { lost(t) }
        refresh()
        return targets().contains { t in t.online == true && quiet[t.key].map { $0.misses > 0 && !resting($0) } ?? false }
    }

    /// 同时去连这几台的端口，连上就断，什么都不发。阻塞。
    private nonisolated static func knock(_ list: [FoundTv], _ nets: [LanInterface], _ probe: TvProbe) -> [Bool] {
        let open = Locked([Bool](repeating: false, count: list.count))
        DispatchQueue.concurrentPerform(iterations: list.count) { i in
            let ok = probe.connects(list[i].host, list[i].port, nets, knockMs)
            open.with { $0[i] = ok }
        }
        return open.with { $0 }
    }

    /// 不在了。用过的留着写「没找到」；没投过的收掉，正选中着的也留着。
    private func lost(_ t: Target) {
        quiet[t.key] = nil
        // 只有这一台时没点过也算选中
        if !t.recorded, selectedId == t.id { picked = tvs.first { $0.id == t.id } }
        found.removeAll { Self.same($0, t.tv) }
        fresh.removeAll { Self.same($0, t.tv) }
    }

    // MARK: 增删改名

    /// 扫到的内容；加进名单并选中。扫过码的电视第一次投不用在电视上确认。
    public func add(scanned text: String) throws -> TvRecord {
        guard let info = DiscoveryQr.parse(text) else {
            switch DiscoveryQr.kind(of: text) {
            case .adbPairing: throw AddFailure.adbPairingCode
            case .discoveryUnsupported: throw AddFailure.unsupportedCode
            case .discovery, .other: throw AddFailure.notTvCode
            }
        }
        let nets = probe.nets()
        // 码里有几个地址时，用和本机同一网段的
        let host = info.hosts.first { h in IPv4.value(h).map { ip in nets.contains { $0.contains(ip) } } ?? false } ?? info.hosts[0]
        for h in info.hosts { hidden.removeAll { Self.same($0, h, info.port, info.tvId) } }
        // 现在的码不带编号，光看地址会认成原来在那里的另一台，也没有名字：先用刚搜到的，再去问一声
        let atHost = { (h: String, p: Int) in TvBook.key(h, p) == TvBook.key(host, info.port) }
        let book = store.book()
        let seen = info.tvId == nil ? found.first { $0.tvId != nil && atHost($0.host, $0.port) } : nil
        var f = FoundTv(name: info.name ?? seen?.name, host: host, port: info.port, tvId: info.tvId ?? seen?.tvId)
        // 编号没见过：多半是原来那台换了编号，先选中那台、令牌也先记给它，问清楚再改
        let maybeNewId = Self.mayHaveNewId(f, book)
        if maybeNewId { f = FoundTv(name: nil, host: host, port: info.port, tvId: nil) }
        let before = store.scanned(DiscoveryQr.Info(hosts: info.hosts, port: info.port, tvId: f.tvId, name: nil, token: info.token))
        let tv = insert(name: f.name, host: host, port: info.port, tvId: f.tvId, pin: false, offLan: false)
        if info.tvId == nil || maybeNewId { askWho(info, host, tv, before) }
        return tv
    }

    /// 那个地址上只记着一台，答的却是没见过的编号：可能是那台重装过、换了编号。
    private nonisolated static func mayHaveNewId(_ f: FoundTv, _ book: TvBook) -> Bool {
        f.tvId != nil && !book.history.contains { $0.tvId == f.tvId } && book.others(at: f.host, f.port, than: f.tvId).count == 1
    }

    /// 扫码、手填时听到了没见过的编号，规矩和搜索一样：先问一轮，原来那台没从别处答，就当成它换了编号，改它的记录。阻塞。
    /// - Parameter known: 问完了、改记录以前叫一次；不用问的马上叫
    private nonisolated static func settle(_ f: FoundTv, _ nets: [LanInterface], _ store: TvStore, _ probe: TvProbe, known: () -> Void = {}) {
        let book = store.book()
        let out = mayHaveNewId(f, book) ? probe.ask(book.history.map(\.host), nets, true, windowMs) { _ in } : nil
        known()
        // 没问出去，说不准：另记一条
        if let out, !out.nothingSent { store.applyFound(out.found + [f]) }
    }

    /// 刚扫的码指的是哪台：编号和 `tv` 不一样，就换成那台，`tv` 的记录留着；编号没见过的先 `settle`。没答的照旧。
    /// 令牌和记录挨着改：问的那几秒里开始投，按 `tv` 还找得到令牌。
    private func askWho(_ info: DiscoveryQr.Info, _ host: String, _ tv: TvRecord, _ before: [TvBook.Trust]) {
        let nets = probe.nets(), probe = probe
        Task { [weak self] in
            let known = info.tvId.map { [FoundTv(name: info.name, host: host, port: info.port, tvId: $0)] }
            let answers = await Task.detached(priority: .userInitiated) { known ?? probe.nudge([host], nets) { false } ?? [] }.value
            guard let self, let f = answers.first(where: { $0.host == host && $0.port == info.port && $0.tvId != nil }), f.tvId != tv.tvId,
                  self.isRecorded(tv.id) else { return }
            let store = self.store
            await Task.detached(priority: .userInitiated) {
                Self.settle(f, nets, store, probe) { store.scanned(info, tvId: f.tvId, before: before) }
            }.value
            guard self.isRecorded(tv.id) else { return }
            // 这会儿又点了别的：只加进来，不去抢选中
            let pick = self.picked.map { Self.same($0, tv) } ?? false
            let real = self.insert(name: f.name, host: host, port: f.port, tvId: f.tvId, pin: false, offLan: false, pick: pick)
            // 只是换了编号的，还是那条记录
            if real.id != tv.id { self.onScannedAnother?(tv, real) }
        }
    }

    /// 手填的地址。格式不对抛 `AddressParser.Failure`；那里没有电视抛 `AddFailure.notFound`。
    /// 用户自己要连的，默认网络连得上就能加，和投屏走同一张网：有的电视要靠 VPN 才连得到。写不写在线只看局域网。
    public func add(host text: String, port: Int = Proto.defaultPort) async throws -> TvRecord {
        let address = try AddressParser.parse(text).get()
        guard DiscoveryQr.isValidPort(port) else { throw AddressParser.Failure.port }
        let typed = address.port != Proto.defaultPort ? address.port : port
        let nets = probe.nets(), probe = probe, store = store
        let (answer, onLan) = try await Task.detached(priority: .userInitiated) { () throws -> (FoundTv?, Bool) in
            // 没有局域网接口时，搜索包走的也是默认网络，答了不算在局域网里
            if let f = probe.ask([address.host], nets, false, 1_200, { _ in }).found.first {
                Self.settle(FoundTv(name: f.name, host: address.host, port: typed == Proto.defaultPort ? f.port : typed, tvId: f.tvId), nets, store, probe)
                return (f, !nets.isEmpty)
            }
            if probe.connects(address.host, typed, nets, Self.knockMs) { return (nil, true) }
            guard probe.connects(address.host, typed, nil, 2_000) else { throw AddFailure.notFound }
            return (nil, false)
        }.value
        let port = typed == Proto.defaultPort ? answer?.port ?? typed : typed
        hidden.removeAll { Self.same($0, address.host, port, answer?.tvId) }
        return insert(name: answer?.name, host: address.host, port: port, tvId: answer?.tvId, pin: true, offLan: !onLan)
    }

    /// - Parameter offLan: 手填的、只有默认网络连得上
    private func insert(name: String?, host: String, port: Int, tvId: String?, pin: Bool, offLan: Bool, pick: Bool = true) -> TvRecord {
        let new = TvRecord(id: TvBook.recordId(tvId: tvId, host: host, port: port), tvId: tvId, name: name ?? host, host: host, port: port)
        store.remember(new, used: false, pin: pin, offLan: offLan)
        if pick { picked = new }
        let f = FoundTv(name: name, host: host, port: port, tvId: tvId)
        if offLan {
            // 刚试过，局域网里没有它：以前搜到的不算了
            found.removeAll { Self.same($0, f) }
            fresh.removeAll { Self.same($0, f) }
        } else {
            confirm(f)
        }
        refresh(force: true)
        return tvs.first { Self.same($0, new) } ?? new
    }

    /// 名单里有记录的（投过、扫过、手动加的）；只是搜到的没有。
    public func isRecorded(_ id: String) -> Bool { store.isKnown(id) }

    /// 手填的、只有默认网络（VPN、代理）连得上的：搜索找不到它，不用等搜到再开始。
    public func isOffLan(_ id: String) -> Bool { store.book().history.contains { $0.id == id && $0.offLan == true } }

    /// 传 nil 或空恢复电视自己的名字。
    public func rename(_ id: String, to name: String?) {
        guard let tv = tvs.first(where: { $0.id == id }) else { return }
        store.rename(tv, to: name)
        refresh()
    }

    /// 删掉记录、起的名字和信任凭证。能撤销最近一次。
    public func remove(_ ids: Set<String>) {
        let victims = tvs.filter { ids.contains($0.id) }.map { TvBook.Victim(host: $0.host, port: $0.port, tvId: $0.tvId) }
        if victims.isEmpty { return }
        undo = store.delete(victims)
        hidden += victims
        refresh()
    }

    public func undoRemove() {
        guard let u = undo else { return }
        undo = nil
        store.restore(u)
        hidden = []
        refresh()
    }

    // MARK: 合成名单

    private static func same(_ v: TvBook.Victim, _ host: String, _ port: Int, _ tvId: String?) -> Bool {
        TvBook.same(v.host, v.port, v.tvId, host, port, tvId)
    }

    private nonisolated static func same(_ a: FoundTv, _ b: FoundTv) -> Bool {
        TvBook.same(a.host, a.port, a.tvId, b.host, b.port, b.tvId)
    }

    private static func same(_ a: TvRecord, _ b: TvRecord) -> Bool {
        TvBook.same(a.host, a.port, a.tvId, b.host, b.port, b.tvId)
    }

    private func refresh(force: Bool = false) {
        let next = build()
        if !force && next == tvs { return }
        tvs = next
        onChange?()
    }

    private func build() -> [TvRecord] {
        let book = store.book()
        var out = Self.merge(book, found.filter { f in !hidden.contains { Self.same($0, f.host, f.port, f.tvId) } }, searched: searchedOnce)
        // 点过的那台这次没应答也留着，选择不会悄悄换掉
        if var p = picked, !out.contains(where: { Self.same($0, p) }), !hidden.contains(where: { Self.same($0, p.host, p.port, p.tvId) }) {
            p.online = searchedOnce ? false : nil
            out.append(p)
        }
        return out
    }

    /// 合并规则同安卓 TvList：先认 tvId，再认地址；老电视没有 tvId 而且同一个地址只有一条记录时，端口不同也算同一台。
    nonisolated static func merge(_ book: TvBook, _ found: [FoundTv], searched: Bool) -> [TvRecord] {
        var rest = found
        var out: [TvRecord] = []
        for e in book.history {
            let sameHost = { (f: FoundTv) in TvBook.sameHost(e.host, f.host) }
            let alone = book.history.filter { TvBook.sameHost($0.host, e.host) }.count == 1 && found.filter(sameHost).count == 1
            let i = rest.firstIndex { TvBook.same(e.host, e.port, e.tvId, $0.host, $0.port, $0.tvId) }
                ?? (alone ? rest.firstIndex { sameHost($0) && (e.tvId == nil || $0.tvId == nil) } : nil)
            var r = book.record(e)
            r.online = i != nil ? true : searched && e.offLan != true ? false : nil
            if let i = i { rest.remove(at: i) }
            out.append(r)
        }
        return out + rest.map { f in
            // 有条记录以前是它、后来换了编号：身份不能撞上，不然点它选到的是那一条
            let own = TvBook.recordId(tvId: f.tvId, host: f.host, port: f.port)
            let id = book.history.contains { $0.id == own } ? TvBook.recordId(tvId: nil, host: f.host, port: f.port) : own
            return TvRecord(id: id, tvId: f.tvId, name: f.displayName,
                            customName: book.customName(host: f.host, port: f.port, tvId: f.tvId), host: f.host, port: f.port, online: true)
        }
    }
}
