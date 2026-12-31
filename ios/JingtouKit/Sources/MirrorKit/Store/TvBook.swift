import Foundation

/// 同一文件原子保存历史、名字和凭据，删除与撤销也一并提交。
struct TvBook: Codable, Equatable {
    static let maxHistory = 8, maxTrust = 12, maxAddrs = 6, maxNameChars = 12
    static let tokenKeepMs: Int64 = 24 * 3600 * 1000 // 扫到的令牌留多久。电视那边 25 小时内都认。
    static let legacyNamePrefix = "镜投-"
    /// 用过的一台电视。
    struct Entry: Codable, Equatable {
        var id, name, host: String // id 是稳定的界面身份，即使编号或地址改变。
        var port: Int
        var tvId: String?
        var lastUsed: Date?
        /// 手填时局域网里连不上、只有默认网络（VPN、代理）连得上：在不在线说不准，搜不到也不写「没找到」。
        var offLan: Bool?
        /// 编号、地址、端口都是记着的这一台。没有编号的认不准，不算。
        func isAt(_ host: String, _ port: Int, _ tvId: String?) -> Bool {
            self.tvId != nil && self.tvId == tvId && TvBook.key(self.host, self.port) == TvBook.key(host, port)
        }
    }
    /// 哪些电视认得这台设备。
    struct Trust: Codable, Equatable {
        var tvId = ""
        var addrs: [String] = [] // host:port，最近的在前。
        var token = ""
        var tokenWallMs: Int64 = 0
        var useToken = false // 还要靠令牌：刚扫的、或电视说不认识。
        var hasKey = false // 有没有密钥；内容在钥匙串里（按 tvId），钥匙串用不了时在 `key`。
        var key: String?
        var ctr: Int64 = 0
    }
    /// 删过的：连接开始以后才删的，晚到的结果不能把它写回来。
    struct Gone: Codable, Equatable {
        var host: String
        var port: Int
        var tvId: String?
        var seq: Int
    }

    var phoneId = UUID().uuidString.lowercased() // 这台设备的持久随机标识，放在 HELLO.id 里。
    var history: [Entry] = [] // 最近用过的在前。
    var names: [String: String] = [:] // 用户起的名字：键是 tvId，或 "addr/" + 地址键。
    var trust: [Trust] = []
    var pinned: String? // 上次手填的地址键：搜索结果不改写它。
    var settings: CastSettings?
    var gone: [Gone] = []
    var seq = 0

    init() {}

    init(from decoder: Decoder) throws {
        // 每一项单独读：某一项坏了或以后加了新的，别的照样能用
        let c = try decoder.container(keyedBy: CodingKeys.self)
        func read<T: Decodable>(_ k: CodingKeys, _ def: T) -> T { (try? c.decodeIfPresent(T.self, forKey: k)) ?? def }
        let id = read(.phoneId, "")
        if UUID(uuidString: id) != nil { phoneId = id }
        history = read(.history, [])
        names = read(.names, [:])
        trust = read(.trust, [])
        pinned = read(.pinned, nil)
        settings = read(.settings, nil)
        gone = read(.gone, [])
        seq = read(.seq, 0)
    }

    // MARK: 小工具
    static func key(_ host: String, _ port: Int) -> String { "\(host.asciiLowercased):\(port)" }
    static func sameHost(_ a: String, _ b: String) -> Bool { a.asciiLowercased == b.asciiLowercased }
    /// 老电视的名字带「镜投-」前缀，去掉；结果为空返回 nil（调用方用地址代替）。
    static func displayName(_ name: String?) -> String? {
        guard var n = name?.javaTrimmed else { return nil }
        if n.hasPrefix(legacyNamePrefix) { n = String(n.dropFirst(legacyNamePrefix.count)).javaTrimmed }
        n = DiscoveryQr.cleanName(n.replacingOccurrences(of: "\t", with: " ").replacingOccurrences(of: "\n", with: " "))
        return n.isEmpty ? nil : n
    }
    /// 有没有看得见的字；空白、控制字符、零宽字符都不算。
    static func isVisible(_ s: String) -> Bool {
        s.unicodeScalars.contains {
            switch $0.properties.generalCategory {
            case .spaceSeparator, .lineSeparator, .paragraphSeparator, .control, .format, .surrogate: return false
            default: return true
            }
        }
    }
    /// 默认端口时只写 host。
    static func addressText(_ host: String, _ port: Int) -> String { port == Proto.defaultPort ? host : "\(host):\(port)" }
    static func recordId(tvId: String?, host: String, port: Int) -> String { tvId ?? "addr/" + key(host, port) }
    /// 两边都知道 tvId 就只看 tvId，否则看地址。
    static func same(_ aHost: String, _ aPort: Int, _ aId: String?, _ bHost: String, _ bPort: Int, _ bId: String?) -> Bool {
        if let a = aId, let b = bId { return a == b }
        return key(aHost, aPort) == key(bHost, bPort)
    }
    /// 起的名字：空白并成一个空格，最多 12 个字。
    static func cleanCustomName(_ s: String) -> String {
        var out = String.UnicodeScalarView()
        var gap = false
        for u in s.unicodeScalars {
            if u.properties.isWhitespace || [0x200B, 0x2060, 0xFEFF].contains(u.value) {
                gap = true
                continue
            }
            if gap && !out.isEmpty { out.append(" ") }
            gap = false
            out.append(u)
        }
        return String(String(out).prefix(maxNameChars)).javaTrimmed
    }

    // MARK: 历史
    private func freeId(_ want: String) -> String { history.contains { $0.id == want } ? UUID().uuidString : want }
    /// 这个地址上记着几台有编号的，不算 `tvId` 这台。电视的地址会对调、会被别的电视占，几条记录可以是同一个地址。
    func others(at host: String, _ port: Int, than tvId: String?) -> [Entry] {
        history.filter { $0.tvId != nil && $0.tvId != tvId && $0.port == port && Self.sameHost($0.host, host) }
    }
    /// 多台共址时，单独探测凭据里已从历史消失的旧 IPv4 地址，以便跨路由找回未答的电视。
    func vacated() -> [String] {
        guard history.contains(where: { $0.tvId != nil && !others(at: $0.host, $0.port, than: $0.tvId).isEmpty }) else { return [] }
        var out: [String] = []
        for t in trust where history.contains(where: { $0.tvId == t.tvId }) {
            for a in t.addrs {
                let h = String(a[..<(a.lastIndex(of: ":") ?? a.endIndex)])
                if IPv4.value(h) != nil, !out.contains(h), !history.contains(where: { $0.host == h }) { out.append(h) }
            }
        }
        return out
    }
    /// 记一次投屏目标：同 tvId 或同地址去重、放到最前、名字为空时沿用旧名字。
    /// 同地址、编号不同的是另一台，留着；只有正投的就是它（`id`）、连上后报了个没见过的编号，才算它换了编号。
    mutating func remember(id: String? = nil, name: String?, host: String, port: Int, tvId: String?, at: Date? = nil) {
        guard !host.isEmpty, DiscoveryQr.isValidPort(port) else { return }
        let tv = ProtocolFields.isValidTvId(tvId) ? tvId : nil
        var keepName = Self.displayName(name), keepTv = tv, keepId: String?
        var keepUsed = at, keepOff: Bool?
        let isNew = tv != nil && !history.contains { $0.tvId == tv }
        // 没报编号、这个地址上又记着几台：算最近用过的那台
        let latest = others(at: host, port, than: nil).first?.tvId
        for i in history.indices.reversed() {
            let e = history[i]
            let sameAddr = Self.sameHost(e.host, host) && e.port == port
            let sameTv = tv != nil && e.tvId == tv
            guard sameTv || sameAddr && (e.tvId == nil || (tv == nil ? e.tvId == latest : isNew && e.id == id)) else { continue }
            if keepName == nil && e.name != e.host { keepName = e.name }
            if keepTv == nil && sameAddr { keepTv = e.tvId }
            if keepId == nil || sameTv { keepId = e.id }
            keepUsed = keepUsed ?? e.lastUsed
            if sameAddr { keepOff = e.offLan }
            history.remove(at: i)
        }
        let newId = keepId ?? freeId(id ?? Self.recordId(tvId: keepTv, host: host, port: port))
        history.insert(Entry(id: newId, name: keepName ?? host, host: host, port: port, tvId: keepTv, lastUsed: keepUsed, offLan: keepOff), at: 0)
        if history.count > Self.maxHistory { history.removeLast(history.count - Self.maxHistory) }
        learnNames()
    }
    /// 这个地址在局域网里连不连得上。从别的地址答话的不算：记着的还是那个只有 VPN 连得到的地址。
    mutating func setOffLan(_ off: Bool, host: String, port: Int, tvId: String?) {
        for i in history.indices where Self.key(history[i].host, history[i].port) == Self.key(host, port) {
            if let a = tvId, let b = history[i].tvId, a != b { continue }
            history[i].offLan = off ? true : nil
        }
    }
    /// 按编号迁移地址和端口，手填地址只补编号与名字，保留同址其他电视。
    /// settled 为 false 时不推断换号，原机可能即将从新地址应答。
    mutating func applyDiscovery(host: String, port: Int, tvId: String?, name: String?, settled: Bool = true) {
        guard let tv = tvId, ProtocolFields.isValidTvId(tv), DiscoveryQr.isValidPort(port) else { return }
        let sameHosts = history.indices.filter { Self.sameHost(history[$0].host, host) }
        let here = sameHosts.filter { history[$0].port == port }
        // 记着几台有编号的，分不清是哪台换了编号，都不改
        let byAddr = here.first { history[$0].tvId == nil } ?? (settled && here.count == 1 ? here[0] : nil)
        let byId = history.indices.first { history[$0].tvId == tv }
        // 同 host 的历史只有一条、又没有 tvId：老历史用的是别的端口，补上
        let legacy = sameHosts.count == 1 && history[sameHosts[0]].tvId == nil ? sameHosts[0] : nil
        guard let i = byId ?? byAddr ?? legacy else { return }
        let old = Self.key(history[i].host, history[i].port), new = Self.key(host, port)
        // 手填的地址上现在是另一台：不用再守着它
        let keep = pinned == old && others(at: history[i].host, history[i].port, than: tv).isEmpty
        if !keep, old != new, pinned == new, !others(at: host, port, than: tv).isEmpty { pinned = nil }
        history[i].name = Self.displayName(name) ?? history[i].name
        // 端口也变了的话，起的名字还按旧地址记着：趁现在知道旧地址，先转过去
        if history[i].tvId == nil { learnName(host: history[i].host, port: history[i].port, tvId: tv) }
        history[i].tvId = tv
        if !keep {
            history[i].host = host
            history[i].port = port
        }
        if let a = byAddr, byId != nil, a != i, history[a].tvId == nil { history.remove(at: a) }
        learnNames()
    }
    /// 悄悄问的时候，记着的这台说了自己的名字：只换名字，别的一样不动，不新增。没说的、说的只是地址、全是看不见的字的不换。
    mutating func takeName(_ name: String?, host: String, port: Int, tvId: String?) {
        guard let n = Self.displayName(name), Self.isVisible(n), n != host, n != Self.addressText(host, port),
              let i = history.firstIndex(where: { $0.isAt(host, port, tvId) }) else { return }
        history[i].name = n
    }

    // MARK: 名字
    static func nameKey(_ host: String, _ port: Int, _ tvId: String?) -> String { recordId(tvId: tvId, host: host, port: port) }
    /// 以前只能按地址记的名字，知道 tvId 以后转过去；已经按 tvId 起过的以那个为准。
    mutating func learnName(host: String, port: Int, tvId: String?) {
        guard let tv = tvId, let old = names.removeValue(forKey: Self.nameKey(host, port, nil)) else { return }
        if names[tv] == nil { names[tv] = old }
    }

    private mutating func learnNames() {
        for e in history { learnName(host: e.host, port: e.port, tvId: e.tvId) }
    }

    func customName(host: String, port: Int, tvId: String?) -> String? { names[Self.nameKey(host, port, tvId)] }

    mutating func setCustomName(host: String, port: Int, tvId: String?, _ name: String?) {
        let n = Self.cleanCustomName(name ?? "")
        names[Self.nameKey(host, port, tvId)] = n.isEmpty ? nil : n
    }

    // MARK: 信任
    /// 存盘的地址键；怪地址不记。
    static func trustAddr(_ host: String, _ port: Int) -> String? {
        host.isEmpty || host.utf8.contains { $0 <= 0x20 || $0 == 0x2C } ? nil : key(host, port)
    }

    private func trustIndex(tvId: String?) -> Int? {
        guard let tv = tvId, !tv.isEmpty else { return nil }
        return trust.firstIndex { $0.tvId == tv }
    }

    private func trustIndex(addr: String?) -> Int? { addr.flatMap { a in trust.firstIndex { $0.addrs.contains(a) } } }
    /// 有编号时只认同编号或无主的地址凭证，不能拿同址另一台的授权。
    private func trustIndex(tvId: String?, addr: String?) -> Int? {
        trustIndex(tvId: tvId) ?? trustIndex(addr: addr).flatMap { tvId == nil || trust[$0].tvId.isEmpty ? $0 : nil }
    }

    private mutating func takeTrust(_ i: Int?) -> Trust { i.map { trust.remove(at: $0) } ?? Trust() }
    /// 地址归 t；别的条目里去掉，既没地址也没 tvId 的条目删掉。
    private mutating func claim(_ t: inout Trust, _ addr: String?) {
        guard let a = addr else { return }
        for i in trust.indices.reversed() where trust[i].addrs.contains(a) {
            trust[i].addrs.removeAll { $0 == a }
            if trust[i].addrs.isEmpty && trust[i].tvId.isEmpty { trust.remove(at: i) }
        }
        t.addrs.removeAll { $0 == a }
        t.addrs.insert(a, at: 0)
        if t.addrs.count > Self.maxAddrs { t.addrs.removeLast(t.addrs.count - Self.maxAddrs) }
    }

    private mutating func putTrust(_ t: Trust, at i: Int) {
        trust.insert(t, at: min(i, trust.count))
        if trust.count > Self.maxTrust { trust.removeLast(trust.count - Self.maxTrust) }
    }
    /// 扫到码：码里的几个地址都算这台，令牌一天内都带着。
    mutating func scanned(hosts: [String], port: Int, tvId: String?, token: String?, wallMs: Int64) {
        guard let token = token, DiscoveryQr.isValidToken(token), let first = hosts.first else { return }
        let id = ProtocolFields.isValidTvId(tvId) ? tvId : nil
        // 码里没有编号的，算这个地址上记着的那台的。这个地址的凭证却是另一台的：那是人家的，不动
        let want = id ?? hosts.compactMap { others(at: $0, port, than: nil).first?.tvId }.first
        var t = takeTrust(trustIndex(tvId: want, addr: Self.trustAddr(first, port)))
        if let id { t.tvId = id }
        for h in hosts.reversed() { claim(&t, Self.trustAddr(h, port)) }
        if t.addrs.isEmpty && t.tvId.isEmpty { return }
        (t.token, t.tokenWallMs, t.useToken) = (token, wallMs, true)
        putTrust(t, at: 0)
    }
    /// 按扫码前的 before 恢复误记令牌的电视，然后由 scanned 记给正确的电视。
    mutating func unscan(_ token: String, tvId: String, before: [Trust]) {
        for i in trust.indices where !trust[i].tvId.isEmpty && trust[i].tvId != tvId && trust[i].token == token {
            let old = before.first { $0.tvId == trust[i].tvId }
            if let o = old { trust[i].addrs = o.addrs }
            // 以前就是这个令牌：同一张码扫过一次、那次没问出来，也不是它的
            let mine = old.flatMap { $0.token == token ? nil : $0 }
            trust[i].token = mine?.token ?? ""
            trust[i].tokenWallMs = mine?.tokenWallMs ?? 0
            trust[i].useToken = mine?.useToken ?? false
        }
    }
    /// HELLO 按目标编号签名，缺编号时查地址。计数以系统时间打底，避免上次未存盘导致倒退。
    mutating func sign(_ hello: inout KeyValues, host: String, port: Int, tvId: String? = nil, wallMs: Int64, key: (Trust) -> String?) {
        let known = tvId ?? history.first { $0.port == port && Self.sameHost($0.host, host) }?.tvId
        guard let i = trustIndex(tvId: known, addr: Self.trustAddr(host, port)) else {
            TrustProof.putProof(&hello, key: nil, tvId: nil, phoneId: nil, ctr: 0)
            return
        }
        if trust[i].hasKey, !trust[i].tvId.isEmpty, let k = key(trust[i]) {
            trust[i].ctr = max(trust[i].ctr + 1, wallMs)
            TrustProof.putProof(&hello, key: k, tvId: trust[i].tvId, phoneId: hello.get("id"), ctr: trust[i].ctr)
        } else { TrustProof.putProof(&hello, key: nil, tvId: nil, phoneId: nil, ctr: 0) }
        let t = trust[i]
        if t.useToken, wallMs >= t.tokenWallMs, wallMs - t.tokenWallMs <= Self.tokenKeepMs {
            DiscoveryQr.putQrToken(&hello, t.token)
        }
    }
    /// 这个地址上现在是 tvId 这台：地址归它。取出来改，返回它和原来排第几；没有 tvId（老电视）时不记。
    private mutating func seen(host: String, port: Int, tvId: String?) -> (Trust, Int)? {
        guard let tv = tvId, ProtocolFields.isValidTvId(tv) else { return nil }
        let a = Self.trustAddr(host, port)
        let at = trustIndex(tvId: tv, addr: a)
        var t = takeTrust(at)
        t.tvId = tv
        if let o = trustIndex(addr: a), trust[o].useToken {
            // 码是在这个地址上扫的，令牌跟着地址走
            (t.token, t.tokenWallMs, t.useToken) = (trust[o].token, trust[o].tokenWallMs, true)
            trust[o].token = ""
            trust[o].useToken = false
        }
        claim(&t, a)
        return (t, at ?? 0)
    }
    /// 电视接受了。storeKey 把新密钥存进钥匙串，返回 false 就存在这里。
    mutating func accepted(host: String, port: Int, ack: KeyValues, storeKey: (String, String) -> Bool) {
        guard var (t, _) = seen(host: host, port: port, tvId: ProtocolFields.tvId(ack)) else { return }
        if let k = TrustProof.key(ack) {
            t.key = storeKey(t.tvId, k) ? nil : k
            t.hasKey = true
        }
        // 电视记住了；老电视不认识这些字段，令牌留到过期
        if TrustProof.supported(ack) && t.hasKey { (t.useToken, t.token, t.tokenWallMs) = (false, "", 0) }
        putTrust(t, at: 0)
    }
    /// 要投的是别的电视，却是 ack 里这台接受了：它的密钥只发这一次，记在它自己名下；地址和令牌是要投的那台的，不动。
    mutating func keepKey(ack: KeyValues, storeKey: (String, String) -> Bool) {
        guard let id = ProtocolFields.tvId(ack), ProtocolFields.isValidTvId(id), let k = TrustProof.key(ack) else { return }
        let i = trustIndex(tvId: id)
        var t = takeTrust(i)
        t.tvId = id
        t.key = storeKey(id, k) ? nil : k
        t.hasKey = true
        putTrust(t, at: i ?? 0)
    }
    /// 电视说「第一次来」：有令牌就重新带上；密钥留着，等电视发新的再换——冒充的电视回一句「不认识」不能把真凭据弄丢。
    mutating func rejected(host: String, port: Int, tvId: String?, firstVisit: Bool) {
        guard case (var t, let at)? = seen(host: host, port: port, tvId: tvId) else { return }
        if firstVisit { t.useToken = !t.token.isEmpty }
        putTrust(t, at: at)
    }

    // MARK: 删除和撤销
    /// 撤销要写回去的东西。
    struct Undo {
        fileprivate(set) var entries: [(at: Int, entry: Entry)] = []
        fileprivate var names: [String: String] = [:]
        var trust: [(at: Int, trust: Trust)] = []
        fileprivate var pinned: String?
        fileprivate(set) var seq = 0
        var isEmpty: Bool { entries.isEmpty && names.isEmpty && trust.isEmpty }
    }
    /// 要删的一台：可以是历史里的，也可以是只搜到 / 扫到的。
    struct Victim {
        var host: String
        var port: Int
        var tvId: String?
    }

    mutating func delete(_ victims: [Victim]) -> Undo {
        var u = Undo()
        var known = victims
        for (i, e) in history.enumerated() {
            guard let v = victims.firstIndex(where: { Self.same(e.host, e.port, e.tvId, $0.host, $0.port, $0.tvId) }) else { continue }
            u.entries.append((i, e))
            if known[v].tvId == nil { known[v].tvId = e.tvId }
            known.append(Victim(host: e.host, port: e.port, tvId: e.tvId ?? known[v].tvId))
        }
        for victim in u.entries.reversed() { history.remove(at: victim.at) }
        seq += 1
        u.seq = seq
        gone.removeAll { g in known.contains { Self.same(g.host, g.port, g.tvId, $0.host, $0.port, $0.tvId) } }
        gone += known.map { Gone(host: $0.host, port: $0.port, tvId: $0.tvId, seq: seq) }
        if gone.count > 32 { gone.removeFirst(gone.count - 32) }
        if let p = pinned, known.contains(where: { Self.key($0.host, $0.port) == p }) {
            u.pinned = p
            pinned = nil
        }
        for v in known {
            for k in [v.tvId, Self.nameKey(v.host, v.port, nil)] {
                if let k = k, let n = names.removeValue(forKey: k) { u.names[k] = n }
            }
        }
        // 凭据上有 tvId 的只按 tvId 认：同一个地址先后有过两台时，宁可少删
        let remaining = Set(history.compactMap { Self.trustAddr($0.host, $0.port) })
        for (i, t) in trust.enumerated() {
            if t.tvId.isEmpty {
                // 没归属的扫码令牌，留下来的电视还有可能靠它连接。
                guard remaining.isDisjoint(with: t.addrs),
                      known.contains(where: { Self.trustAddr($0.host, $0.port).map(t.addrs.contains) ?? false }) else { continue }
            } else if !known.contains(where: { $0.tvId == t.tvId }) { continue }
            u.trust.append((i, t))
        }
        for victim in u.trust.reversed() { trust.remove(at: victim.at) }
        return u
    }
    /// 写回去。这期间又加回来的以新的为准；新凭据只有令牌时把密钥补回去（电视只发一次）。
    mutating func restore(_ u: Undo) {
        let now = history
        for (at, e) in u.entries where !now.contains(where: { Self.same($0.host, $0.port, $0.tvId, e.host, e.port, e.tvId) }) {
            history.insert(e, at: min(at, history.count))
        }
        if history.count > Self.maxHistory { history.removeLast(history.count - Self.maxHistory) }
        names.merge(u.names) { new, _ in new }
        learnNames()
        pinned = pinned ?? u.pinned
        for (at, old) in u.trust {
            if let i = trustIndex(tvId: old.tvId) {
                guard !trust[i].hasKey else { continue }
                trust[i].hasKey = old.hasKey
                trust[i].key = old.key
                trust[i].ctr = max(trust[i].ctr, old.ctr)
                continue
            }
            var t = old
            t.addrs.removeAll { trustIndex(addr: $0) != nil }
            if t.addrs.isEmpty && t.tvId.isEmpty { continue }
            putTrust(t, at: at)
        }
        gone.removeAll { $0.seq == u.seq }
    }
    /// 这台电视在 since 之后被删过。
    func deletedSince(_ since: Int, host: String, port: Int, tvId: String?) -> Bool {
        gone.contains { $0.seq > since && Self.same($0.host, $0.port, $0.tvId, host, port, tvId) }
    }
}
