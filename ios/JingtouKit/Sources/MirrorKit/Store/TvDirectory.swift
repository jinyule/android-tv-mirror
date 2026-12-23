import Foundation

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

    /// 名单、在线状态、searching、选中、access 变了都叫一次；扩展改了共享文件也算。
    public var onChange: (() -> Void)?
    /// 用过的在前（最近的最前），后面是这次搜到的新电视。online：true 在，false 搜过没应答，nil 还不知道。
    public private(set) var tvs: [TvRecord] = []
    public private(set) var searching = false
    /// 最近一次看到的本地网络情况；nil 是还没试过。blocked 时应拦住「开始投屏」：扩展里连电视系统会直接拒绝、不弹框。
    public private(set) var access: LocalNetworkAccess?

    private let store: TvStore
    private var signal: DarwinSignal?
    private var found: [FoundTv] = []
    private var searchedOnce = false
    private var lastSearchMs: Int64?
    private var watching = false
    /// 用户点过的那台。
    private var picked: TvRecord?
    /// 刚删掉的多半还开着、马上又会搜到：先不显示，直到用户自己搜、扫码或手填。
    private var hidden: [TvBook.Victim] = []
    private var undo: TvBook.Undo?

    public init(store: TvStore) {
        self.store = store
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
        if searching { return }
        let now = Proto.nowMs()
        if auto, let last = lastSearchMs, now - last < Self.autoGapMs { return }
        if !auto { hidden = [] }
        let nets = LanInterface.current()
        if nets.isEmpty {
            access = .noNetwork
            watchAccess()
            refresh(force: true)
            return
        }
        lastSearchMs = now
        searching = true
        // 删掉以后又自己搜的：原来的地址也问一声，别的网段的才找得回来
        let book = store.book()
        let hosts = book.history.map(\.host) + book.gone.filter { g in !hidden.contains { Self.same($0, g.host, g.port, g.tvId) } }.map(\.host)
        let store = store
        Task.detached(priority: .userInitiated) { [weak self] in
            let out = DeviceDiscovery.search(known: hosts, interfaces: nets, sweep: true, timeoutMs: Self.windowMs, onFound: { f in
                store.applyFound([f])
                Task { @MainActor in self?.heard(f) }
            })
            await self?.finish(out)
        }
        refresh(force: true)
    }

    private func heard(_ f: FoundTv) {
        guard searching else { return }
        found.removeAll { $0.tvId != nil && $0.tvId == f.tvId || TvBook.key($0.host, $0.port) == TvBook.key(f.host, f.port) }
        found.append(f)
        access = .allowed
        refresh()
    }

    private func finish(_ out: DeviceDiscovery.Outcome) {
        searching = false
        access = out.nothingSent ? .blocked : .allowed
        if out.nothingSent {
            lastSearchMs = nil
            watchAccess()
        } else {
            searchedOnce = true
            found = out.found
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
        store.scanned(info)
        let nets = LanInterface.current()
        // 码里有几个地址时，用和本机同一网段的
        let host = info.hosts.first { h in IPv4.value(h).map { ip in nets.contains { $0.contains(ip) } } ?? false } ?? info.hosts[0]
        for h in info.hosts { hidden.removeAll { Self.same($0, h, info.port, info.tvId) } }
        return insert(name: info.name, host: host, port: info.port, tvId: info.tvId, pin: false)
    }

    /// 手填的地址。格式不对抛 `AddressParser.Failure`；那里没有电视抛 `AddFailure.notFound`。
    public func add(host text: String, port: Int = Proto.defaultPort) async throws -> TvRecord {
        let address = try AddressParser.parse(text).get()
        guard DiscoveryQr.isValidPort(port) else { throw AddressParser.Failure.port }
        let typed = address.port != Proto.defaultPort ? address.port : port
        let nets = LanInterface.current()
        let answer = try await Task.detached(priority: .userInitiated) { () throws -> FoundTv? in
            if let f = DeviceDiscovery.search(known: [address.host], interfaces: nets, sweep: false, timeoutMs: 1_200, enough: { _ in true })
                .found.first { return f }
            // 有的路由器挡 UDP：端口连得上也算
            let s = TcpSocket()
            defer { s.cancel() }
            guard (try? s.connect(host: address.host, port: typed, timeoutMs: 2_000)) != nil else { throw AddFailure.notFound }
            return nil
        }.value
        let port = typed == Proto.defaultPort ? answer?.port ?? typed : typed
        hidden.removeAll { Self.same($0, address.host, port, answer?.tvId) }
        if let a = answer {
            found.removeAll { TvBook.key($0.host, $0.port) == TvBook.key(a.host, a.port) }
            found.append(a)
        }
        return insert(name: answer?.name, host: address.host, port: port, tvId: answer?.tvId, pin: true)
    }

    private func insert(name: String?, host: String, port: Int, tvId: String?, pin: Bool) -> TvRecord {
        let new = TvRecord(id: TvBook.recordId(tvId: tvId, host: host, port: port), tvId: tvId, name: name ?? host, host: host, port: port)
        store.remember(new, used: false, pin: pin)
        picked = new
        refresh(force: true)
        return tvs.first { Self.same($0, new) } ?? new
    }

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
            r.online = i != nil ? true : searched ? false : nil
            if let i = i { rest.remove(at: i) }
            out.append(r)
        }
        return out + rest.map {
            TvRecord(id: TvBook.recordId(tvId: $0.tvId, host: $0.host, port: $0.port), tvId: $0.tvId, name: $0.displayName,
                     customName: book.customName(host: $0.host, port: $0.port, tvId: $0.tvId), host: $0.host, port: $0.port, online: true)
        }
    }
}
