import Foundation

/// 电视记录、名字、信任凭据和画面设置，App 和直播扩展两个进程共用一个文件。
///
/// 读、改、写在同一把文件锁里：两边同时连电视，信任计数也不会撞。
/// 改完发一个 Darwin 通知，另一边收到后重新读。
public final class TvStore: @unchecked Sendable {
    private let file: URL
    private let lockFile: URL
    /// 最近一次读到或改成的内容，文件坏了时用它接着写，手机标识和凭据不丢。
    private let lastGood = Locked<TvBook?>(nil)
    let secrets: SecretStore
    /// 另一边（或自己）改过以后收到的通知名。
    public let changedSignal: String

    /// - Parameter directory: 共享组目录；单测用临时目录
    public init(directory: URL, secrets: SecretStore, signal: String = "com.jinyule.mirror.tvs") {
        try? FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        // 不进备份：密钥只留在本机，手机标识跟着备份到了另一台设备，电视会把两台当成一台
        var dir = directory
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        do { try dir.setResourceValues(values) } catch { Log.warn("电视记录没能设成不备份：\(error)") }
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

    /// 平时持锁只有几毫秒；等这么久还拿不到，多半是另一边拿着锁被系统挂起了。
    static let lockWaitMs: Int64 = 500

    /// 拿不到锁也照做：会话不能一直卡在这里，信任计数用系统时间打底，撞上的机会极小。
    private func locked<T>(_ body: () -> T) -> T {
        let fd = open(lockFile.path, O_CREAT | O_RDWR | O_CLOEXEC, 0o600)
        defer { if fd >= 0 { close(fd) } }
        let end = Proto.nowMs() + Self.lockWaitMs
        while fd >= 0, flock(fd, LOCK_EX | LOCK_NB) != 0 {
            guard errno == EWOULDBLOCK || errno == EINTR, Proto.nowMs() < end else {
                Log.warn("电视记录的文件锁拿不到（\(errno)），不等了")
                break
            }
            usleep(1000)
        }
        return body()
    }

    private enum Loaded {
        case book(TvBook)
        /// 还没有文件。
        case none
        /// 有文件，这会儿读不了（比如开机后还没解锁过）。
        case unreadable(Error)
        /// 读到了，但内容坏了。
        case damaged(Error)
    }

    private func load() -> Loaded {
        let d: Data
        do { d = try Data(contentsOf: file) } catch {
            return (error as? CocoaError)?.code == .fileReadNoSuchFile ? .none : .unreadable(error)
        }
        do {
            let b = try JSONDecoder().decode(TvBook.self, from: d)
            lastGood.with { $0 = b }
            return .book(b)
        } catch { return .damaged(error) }
    }

    /// 坏文件改名留底。留不下来时返回 false，调用方不能去覆盖它。
    private func setAside(_ why: Error) -> Bool {
        let kept = file.deletingLastPathComponent().appendingPathComponent("tvs.damaged-\(Proto.wallMs()).json")
        do {
            try FileManager.default.moveItem(at: file, to: kept)
            Log.warn("电视记录坏了，已改名留底：\(why)")
            return true
        } catch {
            Log.warn("电视记录坏了，也没能改名留底：\(error)")
            return false
        }
    }

    @discardableResult
    func change<T>(_ body: (inout TvBook) -> T) -> T {
        commit(body).result
    }

    /// 本地已有相同内容也算提交成功。只记在内存里的临时回退不能用来确认电视发来的新密钥。
    private func commit<T>(keepUnsaved: Bool = true, _ body: (inout TvBook) -> T) -> (result: T, saved: Bool) {
        let (result, saved, wrote): (T, Bool, Bool) = locked {
            var before: TvBook?
            var canWrite = true
            switch load() {
            case .book(let b): before = b
            case .none: break
            case .unreadable(let e):
                Log.warn("电视记录这会儿读不了，这次的改动不存：\(e)")
                canWrite = false
            case .damaged(let e): canWrite = setAside(e)
            }
            var book = before ?? lastGood.with { $0 } ?? TvBook()
            let r = body(&book)
            // 通常保留内存回退，免得手机标识变化。未提交的新授权不能被下次 HELLO 拿来签名。
            var persisted = book == before
            defer {
                if persisted || keepUnsaved { lastGood.with { $0 = book } }
            }
            if persisted { return (r, true, false) }
            if !canWrite { return (r, false, false) }
            do {
                var options: Data.WritingOptions = .atomic
                #if os(iOS)
                options.insert(.completeFileProtectionUntilFirstUserAuthentication)
                #endif
                try JSONEncoder().encode(book).write(to: file, options: options)
            } catch {
                Log.warn("电视记录写不进：\(error)")
                return (r, false, false)
            }
            persisted = true
            return (r, true, true)
        }
        if wrote { DarwinSignal.post(changedSignal) }
        return (result, saved)
    }

    /// 只读。写是整个文件换掉的，读不用锁。
    func book() -> TvBook {
        if case .book(let b) = load() { return b }
        return change { $0 }
    }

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

    /// 在局域网里听到了这几台。
    func heardOnLan(_ found: [FoundTv]) {
        guard book().history.contains(where: { $0.offLan == true }) else { return }
        change { b in found.forEach { b.setOffLan(false, host: $0.host, port: $0.port, tvId: $0.tvId) } }
    }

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

    /// 记录里这台现在的地址；没有编号的、没有记录的照旧。
    func located(_ tv: TvRecord) -> TvRecord {
        guard let id = tv.tvId, let e = book().history.first(where: { $0.tvId == id }) else { return tv }
        var r = tv
        r.host = e.host
        r.port = e.port
        return r
    }

    /// 返回扫码以前的凭证。
    /// - Parameters:
    ///   - tvId: 码里没有编号、问出来的
    ///   - before: 这张码先记到了别的电视上，现在才问出来：那次返回的，用来恢复
    @discardableResult
    func scanned(_ info: DiscoveryQr.Info, tvId: String? = nil, before: [TvBook.Trust]? = nil) -> [TvBook.Trust] {
        change {
            let old = $0.trust
            if let b = before, let id = tvId, let token = info.token { $0.unscan(token, tvId: id, before: b) }
            $0.scanned(hosts: info.hosts, port: info.port, tvId: info.tvId ?? tvId, token: info.token, wallMs: Proto.wallMs())
            return old
        }
    }

    /// 往 HELLO 里加信任字段，返回现在删到第几次了（交给 accepted / rejected / remember）。
    func sign(_ hello: inout KeyValues, host: String, port: Int, tvId: String? = nil) -> Int {
        change {
            $0.sign(&hello, host: host, port: port, tvId: tvId, wallMs: Proto.wallMs(), key: key)
            return $0.seq
        }
    }

    enum AcceptanceFailure: String, Error {
        case deleted = "record_deleted"
        case saveFailed = "trust_save_failed"
        case missingId // 新密钥没有对应的电视编号，属于握手错误
    }

    /// - Parameter another: 接的不是要投的那台，是记录里的另一台
    @discardableResult
    func accepted(host: String, port: Int, ack: KeyValues, since: Int, another: Bool = false) -> AcceptanceFailure? {
        let id = ProtocolFields.tvId(ack)
        let newKey = TrustProof.key(ack) != nil
        let (kept, saved) = commit(keepUnsaved: !newKey) { b in
            if b.deletedSince(since, host: host, port: port, tvId: id) { return false }
            if another { b.keepKey(ack: ack, storeKey: secrets.set) }
            else { b.accepted(host: host, port: port, ack: ack, storeKey: secrets.set) }
            return true
        }
        // 老电视、没有发新密钥时仍可在存储不可用时投屏。
        guard kept else { return .deleted }
        guard newKey else { return nil }
        guard id != nil else { return .missingId }
        return saved ? nil : .saveFailed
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
    ///   - offLan: 手填的、只有默认网络连得上的传 true；扫了码的传 false；nil 照旧
    func remember(_ tv: TvRecord, since: Int? = nil, used: Bool = true, pin: Bool = false, offLan: Bool? = nil) {
        change {
            if let s = since, $0.deletedSince(s, host: tv.host, port: tv.port, tvId: tv.tvId) { return }
            let name = tv.name == tv.host || tv.name == TvBook.addressText(tv.host, tv.port) ? nil : tv.name
            $0.remember(id: tv.id, name: name, host: tv.host, port: tv.port, tvId: tv.tvId, at: used ? Date() : nil)
            if pin { $0.pinned = TvBook.key(tv.host, tv.port) }
            if let off = offLan { $0.setOffLan(off, host: tv.host, port: tv.port, tvId: tv.tvId) }
        }
    }

    func rename(_ tv: TvRecord, to name: String?) {
        change { $0.setCustomName(host: tv.host, port: tv.port, tvId: tv.tvId, name) }
    }

    /// - Parameter settled: 一轮搜完了、`found` 是这一轮的全部；一台一台边搜边写时传 false
    func applyFound(_ found: [FoundTv], settled: Bool = true) {
        change { b in
            // 记着的先认完，各自搬到新地址，剩下的才可能是换了编号
            let known = Set(b.history.compactMap(\.tvId))
            let familiar = { (f: FoundTv) in f.tvId.map(known.contains) == true }
            // 同一轮中原来的电视在别处答了，手填的地址也有另一台答，不能再守着它。
            if let pin = b.pinned, let id = b.history.first(where: { TvBook.key($0.host, $0.port) == pin })?.tvId,
               found.contains(where: { $0.tvId == id }),
               found.contains(where: { $0.tvId != nil && $0.tvId != id && TvBook.key($0.host, $0.port) == pin }) {
                b.pinned = nil
            }
            for f in settled ? found.filter(familiar) + found.filter({ !familiar($0) }) : found {
                b.applyDiscovery(host: f.host, port: f.port, tvId: f.tvId, name: f.name, settled: settled)
                b.learnName(host: f.host, port: f.port, tvId: f.tvId)
            }
        }
    }

    /// 几秒就来一次：名字都没变时只读一遍，不去拿锁，也不写。
    func takeNames(_ found: [FoundTv]) {
        func take(_ b: inout TvBook) { for f in found { b.takeName(f.name, host: f.host, port: f.port, tvId: f.tvId) } }
        let old = book()
        var new = old
        take(&new)
        if new != old { change(take) }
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
