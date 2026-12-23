import Foundation

/// 电视记录、名字、信任凭据和画面设置，App 和直播扩展两个进程共用一个文件。
///
/// 读、改、写在同一把文件锁里：两边同时连电视，信任计数也不会撞。
/// 改完发一个 Darwin 通知，另一边收到后重新读。
public final class TvStore: @unchecked Sendable {
    private let file: URL
    private let lockFile: URL
    let secrets: SecretStore
    /// 另一边（或自己）改过以后收到的通知名。
    public let changedSignal: String

    /// - Parameter directory: 共享组目录；单测用临时目录
    public init(directory: URL, secrets: SecretStore, signal: String = "com.jinyule.mirror.tvs") {
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        file = directory.appendingPathComponent("tvs.json")
        lockFile = directory.appendingPathComponent("tvs.lock")
        self.secrets = secrets
        changedSignal = signal
    }

    /// 真机上用：共享组目录 + 钥匙串。拿不到共享组（签名没配好）时退到自己的目录，扩展就看不到 App 的记录。
    public convenience init(appGroup: String) {
        let shared = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: appGroup)
        if shared == nil { Log.warn("拿不到共享组目录，电视记录只存在自己这边") }
        let base = shared ?? FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        self.init(directory: base.appendingPathComponent("Jingtou", isDirectory: true),
                  secrets: KeychainSecrets(accessGroup: shared == nil ? nil : appGroup), signal: appGroup + ".tvs")
    }

    // MARK: 读写

    private func locked<T>(_ body: () -> T) -> T {
        let fd = open(lockFile.path, O_CREAT | O_RDWR | O_CLOEXEC, 0o600)
        if fd >= 0 { while flock(fd, LOCK_EX) != 0 && errno == EINTR {} }
        defer { if fd >= 0 { close(fd) } }
        return body()
    }

    private func load() -> TvBook? {
        guard let d = try? Data(contentsOf: file) else { return nil }
        return try? JSONDecoder().decode(TvBook.self, from: d)
    }

    @discardableResult
    func change<T>(_ body: (inout TvBook) -> T) -> T {
        let (result, wrote): (T, Bool) = locked {
            let before = load()
            var book = before ?? TvBook()
            let r = body(&book)
            if book == before { return (r, false) }
            do {
                var options: Data.WritingOptions = .atomic
                #if os(iOS)
                options.insert(.completeFileProtectionUntilFirstUserAuthentication)
                #endif
                try JSONEncoder().encode(book).write(to: file, options: options)
            } catch {
                Log.warn("电视记录写不进：\(error)")
            }
            return (r, true)
        }
        if wrote { DarwinSignal.post(changedSignal) }
        return result
    }

    /// 只读。写是整个文件换掉的，读不用锁。
    func book() -> TvBook { load() ?? change { $0 } }

    private func key(_ t: TvBook.Trust) -> String? { t.key ?? secrets.get(t.tvId) }

    // MARK: 给界面和会话用

    public var phoneId: String { change { $0.phoneId } }

    public var settings: CastSettings {
        get { book().settings ?? CastSettings() }
        set { change { $0.settings = newValue } }
    }

    /// 用过的电视，最近的在前；online 都是 nil。
    public func records() -> [TvRecord] {
        let b = book()
        return b.history.map { b.record($0) }
    }

    func isKnown(_ id: String) -> Bool { book().history.contains { $0.id == id } }

    /// 补上用户起的名字和记录里的最新地址。
    func refreshed(_ tv: TvRecord) -> TvRecord {
        let b = book()
        if let e = b.history.first(where: { $0.id == tv.id }) {
            var r = b.record(e)
            r.online = tv.online
            return r
        }
        var r = tv
        r.customName = b.customName(host: tv.host, port: tv.port, tvId: tv.tvId)
        return r
    }

    func scanned(_ info: DiscoveryQr.Info) {
        change { $0.scanned(hosts: info.hosts, port: info.port, tvId: info.tvId, token: info.token, wallMs: Proto.wallMs()) }
    }

    /// 往 HELLO 里加信任字段，返回现在删到第几次了（交给 accepted / rejected / remember）。
    func sign(_ hello: inout KeyValues, host: String, port: Int) -> Int {
        change {
            $0.sign(&hello, host: host, port: port, wallMs: Proto.wallMs(), key: key)
            return $0.seq
        }
    }

    func accepted(host: String, port: Int, ack: KeyValues, since: Int) {
        change {
            if $0.deletedSince(since, host: host, port: port, tvId: ProtocolFields.tvId(ack)) { return }
            $0.accepted(host: host, port: port, ack: ack, storeKey: secrets.set)
        }
    }

    func rejected(host: String, port: Int, tvId: String?, firstVisit: Bool, since: Int) {
        change {
            if $0.deletedSince(since, host: host, port: port, tvId: tvId) { return }
            $0.rejected(host: host, port: port, tvId: tvId, firstVisit: firstVisit)
        }
    }

    /// 放到「最近使用」最前。since 之后用户把这台删了就不写回来。
    /// - Parameters:
    ///   - used: 真的投上了；只是添加进来的传 false
    ///   - pin: 手填的地址，以后搜到它也不改写
    func remember(_ tv: TvRecord, since: Int? = nil, used: Bool = true, pin: Bool = false) {
        change {
            if let s = since, $0.deletedSince(s, host: tv.host, port: tv.port, tvId: tv.tvId) { return }
            let name = tv.name == tv.host || tv.name == TvBook.addressText(tv.host, tv.port) ? nil : tv.name
            $0.remember(id: tv.id, name: name, host: tv.host, port: tv.port, tvId: tv.tvId, at: used ? Date() : nil)
            if pin { $0.pinned = TvBook.key(tv.host, tv.port) }
        }
    }

    func rename(_ tv: TvRecord, to name: String?) {
        change { $0.setCustomName(host: tv.host, port: tv.port, tvId: tv.tvId, name) }
    }

    func applyFound(_ found: [FoundTv]) {
        change {
            for f in found {
                $0.applyDiscovery(host: f.host, port: f.port, tvId: f.tvId, name: f.name)
                $0.learnName(host: f.host, port: f.port, tvId: f.tvId)
            }
        }
    }

    func delete(_ victims: [TvBook.Victim]) -> TvBook.Undo {
        let (undo, drop): (TvBook.Undo, [String]) = change { b in
            let before = b.trust
            var u = b.delete(victims)
            u.takeKeys(key)
            let left = Set(b.trust.map(\.tvId))
            return (u, before.filter { $0.hasKey && !left.contains($0.tvId) }.map(\.tvId))
        }
        drop.forEach(secrets.remove)
        return undo
    }

    func restore(_ u: TvBook.Undo) {
        change {
            $0.restore(u)
            // 撤销时密钥在内存里，放回钥匙串；放不进就留在文件里
            for i in $0.trust.indices {
                if let k = $0.trust[i].key, secrets.set($0.trust[i].tvId, k) { $0.trust[i].key = nil }
            }
        }
    }
}

extension TvBook {
    func record(_ e: Entry) -> TvRecord {
        TvRecord(id: e.id, tvId: e.tvId, name: e.name == e.host ? Self.addressText(e.host, e.port) : e.name,
                 customName: customName(host: e.host, port: e.port, tvId: e.tvId), host: e.host, port: e.port, lastUsed: e.lastUsed)
    }
}

extension TvBook.Undo {
    /// 钥匙串里的密钥马上要删，先拿到手里。
    mutating func takeKeys(_ key: (TvBook.Trust) -> String?) {
        for i in trust.indices where trust[i].trust.hasKey { trust[i].trust.key = key(trust[i].trust) }
    }
}

/// 跨进程的「有变化」信号（Darwin 通知），不带内容，收到后自己去共享组里读。
public final class DarwinSignal: @unchecked Sendable {
    private let name: String
    private let handler: @Sendable () -> Void

    /// 对象活着就一直收。回调在主线程。
    public init(_ name: String, _ handler: @escaping @Sendable () -> Void) {
        self.name = name
        self.handler = handler
        CFNotificationCenterAddObserver(CFNotificationCenterGetDarwinNotifyCenter(), Unmanaged.passUnretained(self).toOpaque(), { _, me, _, _, _ in
            guard let me = me else { return }
            Unmanaged<DarwinSignal>.fromOpaque(me).takeUnretainedValue().handler()
        }, name as CFString, nil, .deliverImmediately)
    }

    deinit {
        CFNotificationCenterRemoveEveryObserver(CFNotificationCenterGetDarwinNotifyCenter(), Unmanaged.passUnretained(self).toOpaque())
    }

    public static func post(_ name: String) {
        CFNotificationCenterPostNotification(CFNotificationCenterGetDarwinNotifyCenter(), CFNotificationName(name as CFString), nil, nil, true)
    }
}
