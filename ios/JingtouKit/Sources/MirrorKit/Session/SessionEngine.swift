import Darwin
import Foundation
import Network

/// 握手时报给电视的本机信息。
public struct SenderInfo: Sendable {
    /// 电视上显示的名字。
    public var name: String
    public var model: String

    /// 不给名字时用「iPhone」「iPad」：系统不让 App 读用户起的设备名。
    public init(name: String? = nil) {
        var u = utsname()
        uname(&u)
        model = withUnsafeBytes(of: &u.machine) { String(decoding: $0.prefix { $0 != 0 }, as: UTF8.self) }
        self.name = name ?? ["iPad", "iPhone"].first(where: model.hasPrefix) ?? "Mac"
    }
}

/// 一次投屏会话，对应安卓端 MirrorSession：等电视、握手、断线重连、投屏中换电视、改设置、结束。
/// App 和直播扩展都用它；一次投屏新建一个，结束后不能再用。
///
/// - 「控制」队列：连接、提交、关闭和所有状态变化都在这里串行执行（当前电视的握手也在这里，最长约 8 秒）。
/// - 「切换」队列：换过去的那台在这里握手，成功后回控制队列提交。先接上新的，再断旧的。
/// - 「通知」队列：状态一变就回调 `onChange`，投屏期间至少每秒一次；上面两个卡在握手里时也不停。
public final class SessionEngine: MediaSink, Connection.Listener, @unchecked Sendable {
    private struct Ending {
        var phase = SessionPhase.ended
        var code: String
        var retryAfterMs: Int?
    }

    /// 投屏中换电视：正在连的那台。
    private final class Switch {
        let to: TvRecord
        let retry: RetryPolicy
        let s = Locked(Live())

        struct Live {
            var cancelled = false
            var socket: TcpSocket?
            var failure: ConnectFailure?
            /// 旧电视已经没了。候选也失败时沿用这个原因，唯独本机保存新授权失败要单独提示。
            var oldGone: Ending?
        }

        init(to: TvRecord) {
            self.to = to
            retry = RetryPolicy(Proto.nowMs())
        }

        /// 任意线程：立刻打断。
        func cancel() {
            s.cancelled = true
            s.socket?.cancel()
        }
    }

    private struct State {
        var tv: TvRecord
        var settings: CastSettings
        var retry = RetryPolicy(Proto.nowMs())
        var current: Connection?
        /// 当前连接上已经发过格式；之前的画面、声音都是旧编码器剩下的，不发。
        var videoReady = false
        var audioReady = false
        /// 上一块声音什么时候来的。
        var audioAtMs = Int64.min / 2
        var failure: ConnectFailure?
        /// 当前电视正在握手的 socket。
        var pending: TcpSocket?
        /// 换过去的那台已握手成功：当前电视正在进行的这次尝试作废，不记失败、不排重试。
        var supersededBy: Switch?
        /// 还没连上时改投别的：同上。
        var retargeting = false
        var sw: Switch?
        var stopped = false
        var ending: Ending?
        var startedAt: Date?
        var shownPhase = SessionPhase.connecting
        var phaseSince = Date()
        /// 换电视没成的原因，给界面弹一次提示。
        var switchCode: (code: String, atMs: Int64)?
        var pipeline: String?
        var width: Int?
        var height: Int?
        var fps: Double = 0
        var frames = 0
        /// 画面从什么时候起是纯黑的。
        var blackSinceMs: Int64?
        /// 黑着的时候最近一次听到声音。
        var heardMs = Int64.min / 2
        /// 该提醒「电视上是黑的」了。
        var blackTip = false
        var netSlow = false
        var slowAdvice: SlowAdvice?
        /// 每个地址最近一次连接开始时删到第几次了：之后删掉的，结果不写回。
        var since: [String: Int] = [:]
        /// 这一场里连过、接的却是另一台的：地址键 + 要投的编号。
        var misled: Set<String> = []
        /// 按编号连着找了几次还没连上：要投的编号 → 次数。
        var looks: [String: Int] = [:]
    }

    private static let switchCodeMs: Int64 = 10_000

    private let media: MediaPipeline
    private let store: TvStore
    private let info: SenderInfo
    private let phoneId: String
    private let scope: CaptureScope
    private let lowMemory: Bool
    private let onChange: @Sendable (SessionSnapshot) -> Void
    private let s: Locked<State>

    private let ctl = DispatchQueue(label: "镜投-控制", qos: .userInitiated)
    private let swQ = DispatchQueue(label: "镜投-切换", qos: .userInitiated)
    private let pub = DispatchQueue(label: "镜投-通知", qos: .userInitiated)
    /// 还没做完的收尾：断开、撤回请求、最后一次通知。
    private let closing = DispatchGroup()
    private let ended = DispatchSemaphore(value: 0)
    private let monitor = NWPathMonitor()
    /// 本机现在有的地址；测试里换成假的，用来模拟换 Wi-Fi。
    var ownAddresses: @Sendable () -> Set<String> = { SessionEngine.localAddresses() }
    /// 两种提示用的钟和网络停顿次数；测试里换成假的，不用真等。
    var tipClock: @Sendable () -> Int64 = { Proto.nowMs() }
    var stallsSeen: @Sendable (Connection) -> Int64 = { $0.stalls }
    /// 测试可在候选握手成功和抢占旧握手之间挂起切换队列。
    var beforeCandidateCommit: (@Sendable () -> Void)?
    /// 要投的那台不一定还在这个地址上时，按编号找它：先问这几个地址，sweep 时再问整个网段，找到就停。测试里换成假的。
    var look: @Sendable (_ hosts: [String], _ tvId: String, _ sweep: Bool, _ cancelled: () -> Bool) -> [FoundTv] = { hosts, tvId, sweep, cancelled in
        DeviceDiscovery.search(known: hosts, interfaces: LanInterface.current(), sweep: sweep, timeoutMs: sweep ? 1_500 : 800,
                               cancelled: cancelled, enough: { $0.tvId == tvId }).found
    }
    /// 一直找不到时，每这么多次才把整个网段问一遍，别的几次只问记着的地址：那台一直没开，网上不能一直吵。
    private static let sweepEvery = 3

    // 只在控制队列用
    private var applied: CastSettings
    private var caps = KeyValues()
    private var linkGen = 0
    private var retryItem: DispatchWorkItem?
    private var ticker: DispatchSourceTimer?
    private var tips = CastTips()
    private var tvTip = TvTipSender()
    private var audioComing: Bool?
    private var lastTickMs = Proto.nowMs()
    // 只在通知队列用
    private var heartbeat: DispatchSourceTimer?
    private var finished = false

    /// - Parameters:
    ///   - lowMemory: 直播扩展里传 true，发送队列压小
    ///   - onChange: 在引擎自己的队列上调用，别在里面等引擎
    public init(media: MediaPipeline, store: TvStore, tv: TvRecord, settings: CastSettings, scope: CaptureScope = .wholeScreen,
                info: SenderInfo = SenderInfo(), lowMemory: Bool = false, onChange: @escaping @Sendable (SessionSnapshot) -> Void) {
        self.media = media
        self.store = store
        self.info = info
        self.scope = scope
        self.lowMemory = lowMemory
        self.onChange = onChange
        phoneId = store.phoneId
        applied = settings
        s = Locked(State(tv: store.refreshed(tv), settings: settings))
    }

    // MARK: - 对外操作（任意线程，不阻塞）

    public func start() {
        media.attach(self)
        s.with {
            $0.retry = RetryPolicy(Proto.nowMs())
            $0.phaseSince = Date()
        }
        ctl.async { [self] in connect(linkGen) }
        pub.async { [self] in
            let t = DispatchSource.makeTimerSource(queue: pub)
            t.schedule(deadline: .now(), repeating: 1)
            t.setEventHandler { [weak self] in self?.publish() }
            t.resume()
            heartbeat = t
        }
        monitor.pathUpdateHandler = { [weak self] path in
            if path.status == .satisfied { self?.networkChanged() }
        }
        monitor.start(queue: ctl)
    }

    /// 停止投屏。正在进行的握手会被立刻打断。
    /// - Parameter code: 结束原因，取值同 `SessionSnapshot.endCode`；在系统界面里停的传 `cancelled` / `projection_stopped` / `screen_off`
    public func stop(_ code: String = "stopped") {
        if let gone = s.sw?.s.oldGone, code == "stopped" {
            end(gone, bye: Proto.byeUser) // 旧电视已经没了，只是在等新的：结束原因是旧电视那边的
            return
        }
        let bye: String
        switch code {
        case "stopped", "cancelled": bye = Proto.byeUser
        case "encoder_error": bye = Proto.byeEncoderError
        default: bye = Proto.byeProjectionStopped
        }
        end(Ending(code: code), bye: bye)
    }

    /// 等会话收完尾（BYE 发出、采集停掉、最后一次 `onChange` 回调完）。扩展退出前调用，不要在 `onChange` 里调。
    @discardableResult
    public func waitUntilEnded(timeout: TimeInterval) -> Bool {
        let deadline = DispatchTime.now() + timeout
        guard ended.wait(timeout: deadline) == .success else { return false }
        ended.signal()
        return closing.wait(timeout: deadline) == .success
    }

    public func update(settings: CastSettings) {
        s.settings = settings
        ctl.async { [self] in applySettings() }
        changed()
    }

    /// 答「网络有点慢」。答应的走换模式、换清晰度的同一条路，只管这次投屏，不存。
    public func answerSlow(_ tip: SlowTip, accept: Bool) {
        ctl.async { [self] in
            // 提示每秒才跟一次，这一秒里用户或电视遥控器可能刚自己换过：没用了就只收起
            let fits = tip == advice(s.settings)
            guard !s.stopped, tips.answerSlow(tip, accept: accept) else { return }
            Log.info("网络慢的提醒：\(tip.rawValue) \(!accept ? "不用" : fits ? "改用" : "已经不用换了")")
            if accept, fits {
                s.with {
                    switch tip {
                    case .quality: $0.settings.mode = .quality
                    case .res720: $0.settings.maxHeight = 720
                    }
                }
                applySettings(save: false)
            }
            showTips()
            changed()
        }
    }

    /// 换到另一台。还没连上过 → 直接改连它；已经在投 → 先接上新的再断旧的。传当前这台 = 取消正在进行的切换。
    public func switchTv(to record: TvRecord) {
        let to = store.refreshed(record)
        let (stopped, tv, old, retry) = s.with { ($0.stopped, $0.tv, $0.sw, $0.retry) }
        if stopped { return }
        let same = Self.same(to, tv)
        if same {
            guard let old = old else { return }
            if old.s.oldGone == nil {
                cancelSwitch(old)
                return
            }
        }
        if let old = old, !Self.same(old.to, to) {
            old.cancel()
            withdraw(old.to, old.retry, firstOnly: true)
        }
        // 界面读完状态后可能已经连上、甚至又断了。只打断原来的首次尝试。
        let retarget = s.with { state in
            guard !same, !state.stopped, state.current == nil, state.retry === retry, retry.firstConnection else { return false }
            state.retargeting = true
            state.pending?.cancel()
            return true
        }
        if retarget { withdraw(tv, retry, firstOnly: true) }
        ctl.async { [self] in doSwitch(to) }
    }

    /// 任意线程随时可读。
    public var snapshot: SessionSnapshot {
        let now = Proto.nowMs()
        return s.with { s in
            let phase: SessionPhase = s.ending?.phase ?? (s.current != nil ? .streaming
                : !s.retry.firstConnection ? .reconnecting
                : s.failure?.retryEverySecond == true ? .waitingConfirm : .connecting)
            if phase != s.shownPhase {
                s.shownPhase = phase
                s.phaseSince = Date()
            }
            var out = SessionSnapshot(phase: phase, tv: s.tv, scope: scope, startedAt: s.startedAt, phaseSince: s.phaseSince,
                                      settings: s.settings)
            if let e = s.ending {
                out.endCode = e.code
                out.retryAfterMs = e.retryAfterMs
                return out
            }
            // 换电视时，等多久、卡在哪说的是换过去的那台
            let waiting = s.sw.map { ($0.retry, $0.s.failure) } ?? (s.current == nil ? (s.retry, s.failure) : nil)
            if let (retry, failure) = waiting {
                out.waitLeftMs = Int(max(0, retry.budgetMs - retry.waitedMs(now)))
                out.hint = failure?.rawValue
            }
            out.switchingTo = s.sw?.to
            if let c = s.switchCode, now - c.atMs < Self.switchCodeMs { out.endCode = c.code }
            guard let c = s.current else { return out }
            let cc = c.cc.snapshot()
            out.pipeline = s.pipeline
            out.videoWidth = s.width
            out.videoHeight = s.height
            out.fps = Int(s.fps.rounded())
            out.bitrateKbps = Int(c.sendBps / 1000)
            out.rttMs = c.bestRttMs
            out.latencyMs = c.tvLatencyMs
            out.dropped = Int(cc.droppedVideo)
            out.audioOn = s.audioReady && s.settings.sendAudio
            out.networkSlow = s.netSlow
            out.slowAdvice = s.slowAdvice.flatMap { $0.tip.fits(s.settings) ? $0 : nil }
            out.blackScreen = s.blackTip
            return out
        }
    }

    // MARK: - 通知

    private func changed() { pub.async { [self] in publish() } }

    private func publish() {
        if finished { return }
        let snap = snapshot
        if snap.phase == .ended || snap.phase == .denied {
            finished = true
            heartbeat?.cancel()
        }
        onChange(snap)
    }

    // MARK: - 当前电视的连接（控制队列）

    private func schedule(_ delayMs: Int64) {
        retryItem?.cancel()
        let gen = linkGen
        let item = DispatchWorkItem { [weak self] in self?.connect(gen) }
        retryItem = item
        ctl.asyncAfter(deadline: .now() + .milliseconds(Int(max(0, delayMs))), execute: item)
    }

    private func hello(_ to: TvRecord, _ settings: CastSettings, _ retry: RetryPolicy) -> KeyValues {
        var kv = KeyValues()
        kv.put("proto", Proto.version)
        kv.put("name", "")
        kv.put("model", "")
        kv.put("sdk", ProcessInfo.processInfo.operatingSystemVersion.majorVersion)
        kv.put("id", phoneId)
        kv.put(Proto.keyWaitId, retry.waitId)
        kv.put("mode", settings.mode.rawValue)
        kv.put("fit", settings.fit.rawValue)
        let since = store.sign(&kv, host: to.host, port: to.port, tvId: to.tvId)
        s.with { $0.since[TvBook.key(to.host, to.port)] = since }
        // 电视按这个决定确认框亮多久
        let waited = retry.waitedMs(Proto.nowMs())
        ProtocolFields.putWait(&kv, waitMs: waited, waitLeftMs: retry.budgetMs - waited)
        // 先给协议、等待和信任字段留出空间。只有超过 4 KiB 才按完整 UTF-8 码点截短显示信息。
        func label(_ text: String, limit: Int) -> String {
            guard text.utf8.count > limit else { return text }
            var end = text.utf8.index(text.startIndex, offsetBy: limit)
            while end.samePosition(in: text.unicodeScalars) == nil { end = text.utf8.index(before: end) }
            return String(text.unicodeScalars[..<end])
        }
        let room = max(0, Proto.maxHandshakePayload - kv.encode().count)
        let name = label(info.name, limit: max(room / 2, room - info.model.utf8.count))
        kv.put("name", name)
        kv.put("model", label(info.model, limit: room - name.utf8.count))
        return kv
    }

    private func since(_ host: String, _ port: Int) -> Int { s.with { $0.since[TvBook.key(host, port)] ?? .max } }

    // MARK: 不投错：电视的地址会对调、会被别的电视占

    private static func misledKey(_ tv: TvRecord) -> String { TvBook.key(tv.host, tv.port) + " " + (tv.tvId ?? "") }

    /// 这台现在在哪。那个地址上现在是另一台时当作连不上，等它自己出现。
    private func locate(_ tv: TvRecord, _ sock: TcpSocket) throws -> TvRecord {
        var to = store.located(tv)
        guard let id = to.tvId else { return to }
        let misled = s.with { $0.misled.contains(Self.misledKey(to)) }
        let book = store.book()
        if !misled && book.others(at: to.host, to.port, than: id).isEmpty { return to }
        var hosts = [to.host]
        // 主机名要先解析，可能卡很久，不问
        for h in book.history.map(\.host).filter({ IPv4.value($0) != nil }) + book.vacated() where !hosts.contains(h) { hosts.append(h) }
        let n = s.with { st -> Int in
            defer { st.looks[id, default: 0] += 1 }
            return st.looks[id] ?? 0
        }
        let found = look(hosts, id, n % Self.sweepEvery == 0) { sock.isCancelled }
        if sock.isCancelled { throw SocketError.cancelled }
        store.applyFound(found, settled: false)
        if let f = found.first(where: { $0.tvId == id }) {
            to.host = f.host
            to.port = f.port
            return to
        }
        // 谁都没答、也没连错过：可能只是搜索包被挡了，连上再看编号
        if misled || found.contains(where: { TvBook.key($0.host, $0.port) == TvBook.key(to.host, to.port) }) {
            Log.info("\(to.host) 上现在是另一台电视，不连")
            throw SocketError.unreachable(EHOSTUNREACH)
        }
        return to
    }

    /// 接的是记录里的另一台：记下它在这个地址上，返回 true。没见过的编号不算，那是要投的这台换了编号。
    private func isAnother(_ tvId: String?, _ name: String?, _ to: TvRecord) -> Bool {
        guard let want = to.tvId, let id = tvId, id != want, store.book().history.contains(where: { $0.tvId == id }) else { return false }
        Log.info("\(to.host) 上接的是另一台电视，不投")
        s.with { _ = $0.misled.insert(Self.misledKey(to)) }
        store.applyFound([FoundTv(name: name, host: to.host, port: to.port, tvId: id)], settled: false)
        return true
    }

    private func open(_ sock: TcpSocket, _ tv: TvRecord, _ settings: CastSettings, _ retry: RetryPolicy) throws -> Connection {
        let to = try locate(tv, sock)
        let actions = EncoderActions(self)
        do {
            let c = try Connection.open(sock, host: to.host, port: to.port, hello: hello(to, settings, retry), mode: settings.mode,
                                        res: settings.maxHeight, audioOn: settings.sendAudio, smallMemory: lowMemory,
                                        actions: actions, listener: self)
            actions.owner = c
            // 先认清是哪台，再记凭证
            let another = isAnother(ProtocolFields.tvId(c.helloAck), c.helloAck.get("name"), to)
            // 电视收到 HELLO 后的第一条消息（哪怕是 PONG 或 BYE）就会认定我们收到了密钥。
            // 本地没存成，直接断开，让电视下次重发。
            let failure = store.accepted(host: to.host, port: to.port, ack: c.helloAck, since: since(to.host, to.port), another: another)
            if sock.isCancelled { throw SocketError.cancelled }
            if let failure {
                sock.cancel()
                throw failure
            }
            c.start()
            if another {
                c.closeAsync(bye: Proto.byeUser, waitMs: 300)
                throw SocketError.unreachable(EHOSTUNREACH)
            }
            if let id = to.tvId { s.with { $0.looks[id] = nil } }
            return c
        } catch let r as Rejected {
            let waiting = r.reason == Proto.reasonNeedConfirm || r.reason == Proto.reasonBusy
            if isAnother(r.tvId, nil, to) {
                if waiting { sendWithdrawal(to, retry.waitId) }
                throw SocketError.unreachable(EHOSTUNREACH)
            }
            store.rejected(host: to.host, port: to.port, tvId: r.tvId, firstVisit: r.firstVisit, since: since(to.host, to.port))
            if waiting { retry.sawConfirmationRequest { sendWithdrawal(to, $0) } }
            throw r
        }
    }

    private func connect(_ gen: Int) {
        retryItem = nil
        let sock = TcpSocket()
        let (go, tv, settings, retry): (Bool, TvRecord, CastSettings, RetryPolicy) = s.with {
            let go = !$0.stopped && gen == linkGen && $0.current == nil && $0.supersededBy == nil && !$0.retargeting
            if go { $0.pending = sock }
            return (go, $0.tv, $0.settings, $0.retry)
        }
        if !go { return }
        defer { s.pending = nil }
        retry.onAttemptStart(Proto.nowMs())
        Log.info("连接 \(tv.host)（\(retry.firstConnection ? "首次" : "重连")），已等 \(retry.waitedMs(Proto.nowMs()) / 1000) 秒，第 \(retry.attempts + 1) 次")
        do {
            let c = try open(sock, tv, settings, retry)
            if s.stopped {
                c.closeAsync(bye: Proto.byeUser, waitMs: 500)
                return
            }
            onConnected(c, hello: settings)
        } catch {
            if s.with({ $0.stopped || $0.supersededBy != nil || $0.retargeting }) { return }
            guard let f = ConnectFailure.classify(error) else {
                currentGone(Self.ending(error))
                return
            }
            s.failure = f
            guard let delay = retry.onFailure(Proto.nowMs(), f) else {
                currentGone(Self.timeout(retry, f))
                return
            }
            Log.info("没连上（\(f.rawValue)），\(delay) 毫秒后再试")
            schedule(delay)
            changed()
        }
    }

    private static func timeout(_ retry: RetryPolicy, _ f: ConnectFailure) -> Ending {
        Ending(code: retry.firstConnection ? "timeout_" + f.rawValue : "reconnect_failed")
    }

    private static func ending(_ e: Error) -> Ending {
        if let failure = e as? TvStore.AcceptanceFailure { return Ending(code: failure.rawValue) }
        guard let r = e as? Rejected else { return Ending(code: "timeout_handshake") }
        if let d = r.denial {
            return Ending(phase: .denied, code: r.firstVisit ? "first_visit" : d.idle ? "denied_idle" : "denied_busy",
                          retryAfterMs: d.idle ? 0 : Int(d.retryAfterMs))
        }
        return Ending(code: r.versionMismatch ? "version" : r.mediaStuck ? "media_stuck" : r.reason)
    }

    /// 当前电视没了（拒绝、等满、BYE）。正在换电视就只剩那一台，等它的结果；否则会话结束。
    private func currentGone(_ e: Ending) {
        if let sw = s.sw, !s.stopped {
            retryItem?.cancel()
            retryItem = nil
            linkGen += 1
            sw.s.oldGone = e
            Log.info("换电视途中旧电视没了（\(e.code)）")
            changed()
            return
        }
        shutdown(e, bye: nil)
    }

    private func onConnected(_ c: Connection, hello sent: CastSettings) {
        Log.info("已连接，HELLO_ACK \(TrustProof.redact(c.helloAck))")
        caps = c.helloAck
        let (tv, settings): (TvRecord, CastSettings) = s.with {
            $0.current = c
            $0.videoReady = false
            $0.audioReady = false
            $0.failure = nil
            $0.startedAt = $0.startedAt ?? Date()
            $0.pipeline = ProtocolFields.pipeline(caps)
            if let n = TvBook.displayName(caps.get("name")) { $0.tv.name = n }
            $0.tv.tvId = ProtocolFields.tvId(caps) ?? $0.tv.tvId
            $0.tv.online = true
            $0.tv.host = c.host
            $0.tv.port = c.port
            return ($0.tv, $0.settings)
        }
        s.retry.onConnected()
        store.remember(tv, since: since(c.host, c.port))
        c.setStatsSource { [weak self] in
            guard let v = self?.s.with({ ($0.fps, $0.width ?? 0, $0.height ?? 0, $0.audioReady) }) else { return [] }
            return [("fps", String(format: "%.1f", v.0)), ("size", "\(v.1)x\(v.2)"), ("audio", v.3 ? "1" : "0")]
        }
        // 模式以本端为准：握手之后又改过的，补告诉电视
        applied = settings
        c.cc.setAudioOn(settings.sendAudio)
        if settings.mode != sent.mode {
            c.cc.setMode(settings.mode, nowUs: Proto.nowUs())
            c.sendMode(settings.mode)
        }
        if settings.maxHeight != sent.maxHeight { updateBitrateCaps(c) }
        if settings.fit != sent.fit { c.sendView(settings.fit) }
        if let kv = c.lastCaps { mergeCaps(c, kv) }
        media.start(caps: tvCaps(c), settings: settings)
        media.setBitrate(c.cc.bitrate)
        tips.netChanged(tipClock())
        startTicker()
        changed()
    }

    private func detach(_ c: Connection) {
        let was: Bool = s.with {
            guard $0.current === c else { return false }
            $0.current = nil
            return true
        }
        if was { media.setVideoPaused(true) }
    }

    /// Wi-Fi 换了：旧地址已经不在本机上的连接不等超时，等着重试的马上再试。
    func networkChanged() {
        if s.stopped { return }
        if let c = s.current {
            if let a = c.localAddress, !ownAddresses().contains(a) {
                Log.info("网络换了，重新连接")
                c.abort(SocketError.unreachable(ENETDOWN))
            }
        } else if retryItem != nil, !s.retry.firstConnection, s.failure?.retryEverySecond != true {
            schedule(0)
        }
    }

    private static func localAddresses() -> Set<String> {
        var list: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&list) == 0 else { return [] }
        defer { freeifaddrs(list) }
        var out = Set<String>()
        var p = list
        while let i = p?.pointee {
            p = i.ifa_next
            guard let a = i.ifa_addr, a.pointee.sa_family == UInt8(AF_INET) else { continue }
            out.insert(a.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { IPv4.text(UInt32(bigEndian: $0.pointee.sin_addr.s_addr)) })
        }
        return out
    }

    // MARK: - 设置和电视能力（控制队列）

    private func tvCaps(_ c: Connection) -> TvCaps {
        let box = Caps(caps, mode: applied.mode, res: applied.maxHeight)
        return TvCaps(maxBitrate: Int(max(0, min(caps.getLong("maxBitrate", 0), 1 << 40))), maxFps: box.fps, maxWidth: box.boxLong,
                      maxHeight: box.boxShort, pipeline: s.pipeline,
                      decoders: caps.get("decoders", "").split(separator: ",").map { String($0).javaTrimmed },
                      tvTip: TvTip.supported(c.helloAck))
    }

    private func updateBitrateCaps(_ c: Connection) {
        let bps = Caps.defaultBitrates(caps, res: s.settings.maxHeight)
        c.cc.setCaps(maxBitrate: max(0, min(caps.getLong("maxBitrate", 0), 1 << 40)), lowLatencyDefaultBps: bps.lowLatency,
                     qualityDefaultBps: bps.quality, nowUs: Proto.nowUs())
    }

    /// 把 `settings` 里和上次不同的用上。电视请求的（confirm）就算没变也要回一条，它等着确认。
    private func applySettings(confirmMode: Bool = false, confirmFit: Bool = false, save: Bool = true) {
        let new = s.settings
        let old = applied
        applied = new
        if save, new != old { store.settings = store.settings.taking(changesFrom: old, to: new) }
        guard !s.stopped, let c = s.current else { return }
        // MODE 要赶在重建编码器之前：电视先按新模式准备好，再收新的格式和关键帧
        if new.mode != old.mode { c.cc.setMode(new.mode, nowUs: Proto.nowUs()) }
        if new.mode != old.mode || confirmMode { c.sendMode(new.mode) }
        if new.fit != old.fit || confirmFit { c.sendView(new.fit) }
        if new.maxHeight != old.maxHeight { updateBitrateCaps(c) }
        if new.sendAudio != old.sendAudio { c.cc.setAudioOn(new.sendAudio) }
        if new != old {
            media.update(caps: tvCaps(c), settings: new)
            media.setBitrate(c.cc.bitrate)
        }
        if new.mode != old.mode || new.maxHeight != old.maxHeight { tips.netChanged(tipClock(), mode: new.mode != old.mode) }
        changed()
    }

    /// CAPS 整体替换能力字段；没给 maxBitrate 时沿用旧值。
    private func mergeCaps(_ c: Connection, _ kv: KeyValues) {
        var next = kv
        for k in ["maxBitrate", "decoders"] where !next.has(k) {
            if let v = caps.get(k) { next.put(k, v) }
        }
        caps = next
        if let p = ProtocolFields.pipeline(kv) { s.pipeline = p }
        Log.info("电视能力变了：\(Caps(caps, mode: applied.mode, res: applied.maxHeight))")
        updateBitrateCaps(c)
    }

    // MARK: - 每秒看一次

    private func startTicker() {
        if ticker != nil { return }
        lastTickMs = Proto.nowMs()
        let t = DispatchSource.makeTimerSource(queue: ctl)
        t.schedule(deadline: .now() + 1, repeating: 1)
        t.setEventHandler { [weak self] in self?.tick() }
        t.resume()
        ticker = t
    }

    private func tick() {
        let now = Proto.nowMs()
        let dt = Double(max(1, now - lastTickMs)) / 1000
        lastTickMs = now
        s.with {
            $0.fps = Double($0.frames) / dt
            $0.frames = 0
        }
        let (current, switching, blackSince, heard) = s.with { ($0.current, $0.sw != nil, $0.blackSinceMs, $0.heardMs) }
        var i = CastTips.Input()
        i.wholeScreen = scope == .wholeScreen
        i.lowLatency = applied.mode == .lowLatency
        i.above720 = above720(applied)
        if let c = current, !switching {
            let q = c.cc.snapshot()
            i.steady = true
            i.blackForMs = blackSince.map { max(1, now - $0) } ?? 0
            i.sound = now - heard <= 2_000
            i.net = .init(mode: q.mode, bitrate: q.bitrate, maxBitrate: c.cc.modeMaxBps, sendBps: c.sendBps, audio: c.cc.audioOn,
                          delayMs: q.netDelayMs, rttMs: q.rttMs, congested: q.congested, congestionEvents: q.congestionEvents, stalls: stallsSeen(c))
        }
        logAudio(now)
        let turned = tips.tick(tipClock(), i)
        showTips()
        if turned { changed() }
        syncTvTip()
    }

    /// 系统给不给声音样本，变了才记一行：没在放东西时也可能一块都不给。
    private func logAudio(_ now: Int64) {
        let coming = now - s.audioAtMs <= 2_000
        guard applied.sendAudio, coming != audioComing else { return }
        audioComing = coming
        Log.numbers(coming ? "系统在给声音样本" : "系统没有给声音样本")
    }

    private func above720(_ s: CastSettings) -> Bool { Caps(caps, mode: s.mode, res: s.maxHeight).boxShort > 720 }

    /// 网络慢时按这份设置该建议什么。
    private func advice(_ s: CastSettings) -> SlowTip? { CastTips.advice(lowLatency: s.mode == .lowLatency, above720: above720(s)) }

    private func showTips() {
        s.with {
            $0.netSlow = tips.netSlow && tips.show != .black
            $0.blackTip = tips.show == .black
            if case .slow(let t) = tips.show { $0.slowAdvice = SlowAdvice(tip: t, popup: tips.slowPopups) } else { $0.slowAdvice = nil }
        }
    }

    /// 电视上该写黑屏说明就写；画面一亮马上收。
    private func syncTvTip() {
        let now = Proto.nowMs()
        let (c, black) = s.with { ($0.current, $0.blackSinceMs != nil) }
        if let code = tvTip.next(now, link: c, supported: TvTip.supported(c?.helloAck), want: black && tips.blackOnTv(tipClock())) {
            c?.sendTvTip(code)
        }
    }

    /// s16le 里有没有超过约 -54dBFS 的采样。
    static func audible(_ pcm: Data) -> Bool {
        pcm.withUnsafeBytes { b in
            stride(from: 0, to: b.count - 1, by: 2).contains {
                abs(Int(Int16(littleEndian: b.loadUnaligned(fromByteOffset: $0, as: Int16.self)))) > 64
            }
        }
    }

    // MARK: - 换电视

    private static func same(_ a: TvRecord, _ b: TvRecord) -> Bool {
        a.id == b.id || TvBook.same(a.host, a.port, a.tvId, b.host, b.port, b.tvId)
    }

    private func cancelSwitch(_ sw: Switch) {
        sw.cancel()
        withdraw(sw.to, sw.retry, firstOnly: true)
        ctl.async { [self] in endSwitch(sw, "switch_cancelled") }
    }

    private func doSwitch(_ to: TvRecord) {
        if s.stopped { return }
        let retargeted: Bool = s.with {
            defer { $0.retargeting = false }
            return $0.retargeting
        }
        let (tv, old, current, retry) = s.with { ($0.tv, $0.sw, $0.current, $0.retry) }
        let backToGone = Self.same(to, tv) && old?.s.oldGone != nil
        if Self.same(to, tv) && !backToGone {
            if let old = old { endSwitch(old, "switch_cancelled") }
            if retargeted { resumeOldIfIdle() }
            return
        }
        if current == nil && retry.firstConnection && !backToGone {
            // 电视上还没有画面：放弃它，直接连新的
            linkGen += 1
            s.with {
                $0.tv = to
                $0.retry = RetryPolicy(Proto.nowMs())
                $0.failure = nil
                $0.phaseSince = Date()
            }
            schedule(0)
            changed()
            return
        }
        if retargeted { resumeOldIfIdle() }
        if let old = old, Self.same(old.to, to), !old.s.cancelled { return }
        let gone = old?.s.oldGone
        if let old = old { abandon(old) }
        let sw = Switch(to: to)
        sw.s.oldGone = gone
        s.with {
            $0.sw = sw
            $0.switchCode = nil
        }
        Log.info("开始换电视：\(tv.host) → \(to.host)")
        swQ.async { [self] in attempt(sw) }
        changed()
    }

    /// 切换队列：连一次新电视。
    private func attempt(_ sw: Switch) {
        closing.enter()
        defer { closing.leave() }
        let sock = TcpSocket()
        let go: Bool = sw.s.with {
            if !$0.cancelled { $0.socket = sock }
            return !$0.cancelled
        }
        if !go || s.stopped { return }
        sw.retry.onAttemptStart(Proto.nowMs())
        let settings = s.settings
        do {
            let c = try open(sock, sw.to, settings, sw.retry)
            sw.s.socket = nil // 已握手，取消时由连接发 BYE
            beforeCandidateCommit?()
            // 与发布 X 握手、取消和换代互斥。只允许还有效的候选打断此刻的 X。
            let (valid, pending): (Bool, TcpSocket?) = s.with { state in
                sw.s.with { live in
                    guard !state.stopped, state.sw === sw, !live.cancelled else { return (false, nil) }
                    state.supersededBy = sw
                    return (true, state.pending)
                }
            }
            guard valid else {
                c.closeAsync(bye: Proto.byeUser, waitMs: 300)
                return
            }
            pending?.cancel()
            ctl.async { [self] in accepted(sw, c, settings) }
        } catch {
            sw.s.socket = nil
            if s.stopped || sw.s.cancelled { return }
            if let f = ConnectFailure.classify(error) {
                failed(sw, f)
            } else {
                ctl.async { [self] in endSwitch(sw, "switch_denied", failure: error) }
            }
        }
    }

    private func failed(_ sw: Switch, _ f: ConnectFailure) {
        if s.stopped || sw.s.cancelled { return }
        sw.s.failure = f
        guard let delay = sw.retry.onFailure(Proto.nowMs(), f) else {
            ctl.async { [self] in endSwitch(sw, f == .unreachable || f == .refused ? "switch_unreachable" : "switch_timeout") }
            return
        }
        changed()
        swQ.asyncAfter(deadline: .now() + .milliseconds(Int(delay))) { [self] in attempt(sw) }
    }

    private func accepted(_ sw: Switch, _ c: Connection, _ sent: CastSettings) {
        if s.stopped || sw.s.cancelled || s.sw !== sw {
            c.closeAsync(bye: Proto.byeUser, waitMs: 300)
            afterNoCommit(sw)
            return
        }
        if c.isClosed {
            // 断开的回调比这里先到，已经被丢掉了，在这里补处理
            afterNoCommit(sw)
            if c.remoteBye != nil {
                endSwitch(sw, "switch_denied")
            } else {
                failed(sw, c.lostError.flatMap(ConnectFailure.classify) ?? .handshake)
            }
            return
        }
        linkGen += 1
        retryItem?.cancel()
        retryItem = nil
        let (x, old, retry) = s.with { ($0.current, $0.tv, $0.retry) }
        if let x = x {
            detach(x)
            x.closeAsync(bye: Proto.byeSwitched, waitMs: 300)
        } else if !Self.same(old, sw.to) {
            withdraw(old, retry) // 重连旧电视时它可能正弹着确认框
        }
        s.with {
            $0.supersededBy = nil
            $0.tv = sw.to
            $0.retry = sw.retry
            $0.sw = nil
        }
        Log.info("换到 \(sw.to.host)")
        onConnected(c, hello: sent)
    }

    private func afterNoCommit(_ sw: Switch) {
        // 迟到的提交不能清掉新候选对旧握手的抢占。
        s.with { if $0.supersededBy === sw { $0.supersededBy = nil } }
        resumeOldIfIdle()
    }

    /// 旧电视没连着、也没在等重试：接着重连，等满了就算没了。
    private func resumeOldIfIdle(failedSwitch: Bool = false) {
        let (busy, retry, failure) = s.with {
            ($0.stopped || $0.current != nil || $0.supersededBy != nil || $0.retargeting || $0.sw?.s.oldGone != nil, $0.retry, $0.failure)
        }
        if busy || retryItem != nil { return }
        if retry.waitedMs(Proto.nowMs()) < retry.budgetMs {
            schedule(0)
        } else {
            currentGone(Self.timeout(retry, failure ?? .unreachable))
        }
    }

    private func abandon(_ sw: Switch) {
        sw.cancel()
        s.with { if $0.sw === sw { $0.sw = nil } }
    }

    /// 没换成。旧电视还在就接着投、弹个提示；旧电视也没了会话就结束。
    private func endSwitch(_ sw: Switch, _ fallback: String, failure: Error? = nil) {
        guard s.sw === sw, !s.stopped else { return }
        abandon(sw)
        let local = failure as? TvStore.AcceptanceFailure
        if let gone = sw.s.oldGone {
            // 只认本机写入失败，电视返回的同名 reason 仍是普通拒绝。
            let reason = local == .saveFailed ? Ending(code: TvStore.AcceptanceFailure.saveFailed.rawValue) : gone
            shutdown(reason, bye: nil)
            return
        }
        let code = local.map { "switch_" + $0.rawValue } ?? fallback
        s.switchCode = (code, Proto.nowMs())
        Log.info("没换成：\(code) \(failure.map(Self.ending)?.code ?? "")")
        afterNoCommit(sw)
        changed()
    }

    // MARK: - 撤回确认请求

    private func withdraw(_ tv: TvRecord, _ retry: RetryPolicy, firstOnly: Bool = false) {
        retry.withdrawConfirmationRequest(firstOnly: firstOnly) { sendWithdrawal(store.located(tv), $0) }
    }

    /// 电视上正问「要不要接」，本端不投了：让它马上收起。
    private func sendWithdrawal(_ tv: TvRecord, _ waitId: String) {
        DispatchQueue.global(qos: .userInitiated).async(group: closing) { [phoneId] in
            do {
                try Connection.withdrawConfirmation(host: tv.host, port: tv.port, phoneId: phoneId, waitId: waitId)
            } catch {
                Log.info("撤回确认请求没送到：\(error)")
            }
        }
    }

    // MARK: - 结束

    private func end(_ e: Ending, bye: String) {
        let (first, tv, retry, current, pending, sw) = s.with {
            defer { $0.stopped = true }
            return (!$0.stopped, $0.tv, $0.retry, $0.current, $0.pending, $0.sw)
        }
        if !first { return }
        if current == nil { withdraw(tv, retry) }
        pending?.cancel()
        if let sw = sw {
            sw.cancel()
            withdraw(sw.to, sw.retry)
        }
        ctl.async { [self] in shutdown(e, bye: bye) }
    }

    private func shutdown(_ e: Ending, bye: String?) {
        let (first, current, sw) = s.with {
            defer {
                $0.stopped = true
                $0.ending = $0.ending ?? e
            }
            return ($0.ending == nil, $0.current, $0.sw)
        }
        if !first { return }
        Log.info("投屏结束：\(e.code)")
        monitor.cancel()
        retryItem?.cancel()
        ticker?.cancel()
        if let sw = sw { abandon(sw) }
        if let c = current {
            detach(c)
            c.close(bye: bye, waitMs: 800)
        }
        media.stop()
        pub.async(group: closing) { [self] in publish() }
        ended.signal()
    }

    // MARK: - MediaSink（媒体线程，不阻塞）

    public func videoFormat(codec: String, width: Int, height: Int, fps: Int, bitrate: Int, rotation: Int) {
        let c: Connection? = s.with {
            $0.width = width
            $0.height = height
            $0.videoReady = $0.current != nil
            return $0.current
        }
        guard let c = c else { return }
        c.cc.expectKeyFrame()
        var kv = KeyValues()
        kv.put("codec", codec)
        kv.put("width", width)
        kv.put("height", height)
        kv.put("fps", fps)
        kv.put("bitrate", bitrate)
        kv.put("rotation", rotation)
        c.sendVideoFormat(kv)
        changed()
    }

    public func videoConfig(_ annexB: Data) {
        s.with { $0.videoReady ? $0.current : nil }?.sendVideo(annexB, flags: Proto.flagCodecConfig, ptsUs: 0)
    }

    public func videoFrame(_ annexB: Data, key: Bool, ptsUs: Int64) {
        let c: Connection? = s.with {
            guard $0.videoReady, let c = $0.current else { return nil }
            $0.frames += 1
            return c
        }
        c?.sendVideo(annexB, flags: key ? Proto.flagKeyFrame : 0, ptsUs: ptsUs)
    }

    public func audioFormat(rate: Int, channels: Int) {
        let c: Connection? = s.with {
            $0.audioReady = $0.current != nil
            return $0.current
        }
        var kv = KeyValues()
        kv.put("encoding", Proto.audioPcmS16le)
        kv.put("rate", rate)
        kv.put("channels", channels)
        c?.sendAudioFormat(kv)
    }

    public func audio(_ pcmS16LE: Data, ptsUs: Int64) {
        if s.blackSinceMs != nil && Self.audible(pcmS16LE) { s.heardMs = Proto.nowMs() }
        let c: Connection? = s.with {
            $0.audioAtMs = Proto.nowMs()
            return $0.audioReady ? $0.current : nil
        }
        c?.sendAudio(pcmS16LE, ptsUs: ptsUs)
    }

    public func blackScreenChanged(_ black: Bool) {
        s.with { $0.blackSinceMs = black ? $0.blackSinceMs ?? Proto.nowMs() : nil }
        ctl.async { [self] in syncTvTip() }
    }

    public func captureStopped(reason: String) {
        Log.info("采集停了：\(reason)")
        stop(reason)
    }

    // MARK: - Connection.Listener（读写线程，转到控制队列）

    func connectionWantsKeyFrame(_ c: Connection) {
        if s.current === c { media.requestKeyFrame() }
    }

    func connection(_ c: Connection, wantsMode mode: String) {
        guard let m = CastMode(rawValue: mode) else { return }
        ctl.async { [self] in
            guard s.current === c else { return }
            s.with { $0.settings.mode = m }
            applySettings(confirmMode: true)
        }
    }

    func connection(_ c: Connection, wantsFit fit: String) {
        guard let f = FitMode(rawValue: fit) else { return }
        ctl.async { [self] in
            guard s.current === c else { return }
            s.with { $0.settings.fit = f }
            applySettings(confirmFit: true)
        }
    }

    func connection(_ c: Connection, caps kv: KeyValues) {
        // 还没提交的连接由 lastCaps 记着，接上时补用
        ctl.async { [self] in
            guard s.current === c else { return }
            mergeCaps(c, kv)
            tips.netChanged(tipClock())
            media.update(caps: tvCaps(c), settings: applied)
            media.setBitrate(c.cc.bitrate)
            changed()
        }
    }

    func connection(_ c: Connection, bye reason: String) {
        ctl.async { [self] in
            guard s.current === c else { return } // 还没提交的连接在 accepted 里处理
            Log.info("电视结束了投屏：\(reason)")
            detach(c)
            currentGone(Ending(code: reason.isEmpty ? Proto.byeTvExit : reason))
        }
    }

    func connection(_ c: Connection, lost error: Error) {
        ctl.async { [self] in
            guard s.current === c else { return }
            detach(c)
            if s.stopped { return }
            s.failure = nil
            schedule(s.retry.onLost(Proto.nowMs()))
            changed()
        }
    }

    // MARK: - 拥塞控制对编码器的操作

    /// 每条连接一份，只在这条连接是当前连接时才管用：换电视时两条连接同时在，只能有一条说了算。
    private final class EncoderActions: CongestionController.Actions {
        private weak var engine: SessionEngine?
        weak var owner: Connection?

        init(_ e: SessionEngine) { engine = e }

        func setVideoBitrate(_ bps: Int) {
            guard let e = engine, let o = owner, e.s.current === o else { return }
            e.media.setBitrate(bps)
            // 刚判断完就换了连接：再按新连接对齐一次
            if let now = e.s.current, now !== o { e.media.setBitrate(now.cc.bitrate) }
        }

        func requestKeyFrame() {
            guard let e = engine, let o = owner, e.s.current === o else { return }
            e.media.requestKeyFrame()
        }

        func onEvent(_ msg: String) { Log.info(msg) }
    }
}
