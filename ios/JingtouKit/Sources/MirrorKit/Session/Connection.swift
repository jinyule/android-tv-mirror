import Foundation

/// 与电视的一条 TCP 连接，对应安卓端 Connection.java。
///
/// - 调用方线程：`open` 里同步完成前导和 HELLO / HELLO_ACK。
/// - 读线程：处理 PING、RECV_REPORT、KEYFRAME_REQUEST、MODE、VIEW、CAPS、BYE。
/// - 写线程：唯一写 socket 的线程。控制消息 > 媒体；媒体里音频插到排队的视频前面，但视频不饿死（`MediaScheduler`）。
///   媒体队列有上限，满了按拥塞规则丢；编码、采集线程只做非阻塞入队。
///
/// 发送缓冲限制到约 50ms 的码率（不小于带宽 × 2 倍 RTT）：不限的话视频一冲高积压全堆在内核里，后写的音频只能排在后面。
final class Connection: @unchecked Sendable {
    protocol Listener: AnyObject {
        func connectionWantsKeyFrame(_ c: Connection)
        func connection(_ c: Connection, wantsMode mode: String)
        func connection(_ c: Connection, wantsFit fit: String)
        func connection(_ c: Connection, caps: KeyValues)
        func connection(_ c: Connection, bye reason: String)
        func connection(_ c: Connection, lost error: Error)
    }

    static let connectTimeoutMs: Int64 = 3000
    static let withdrawTimeoutMs: Int64 = 1000
    static let readTimeoutMs = 5000
    static let llQueueLimit = 1 << 20
    static let qQueueLimit = 8 << 20
    /// 直播扩展总共只有约 50 MB：观影模式的队列也压到约 1 秒多的量，再旧的拥塞控制本来就会丢。
    static let qQueueLimitSmall = 3 << 20
    static let audioQueueLimit = 256 << 10
    static let sendBufferMs: Int64 = 50
    static let sendBufferMin: Int64 = 64 << 10
    static let sendBufferMax: Int64 = 1 << 20
    static let assumedRttUs: Int64 = 100_000

    /// 目标码率（视频 + 音频）下 max(50ms, 2 × RTT) 的量，限制在 64KB～1MB。rttUs ≤ 0 = 还没测出来。
    static func sendBufferBytes(videoBps: Int, rttUs: Int64) -> Int {
        // 光 50 ms 的视频就已经装满上限，无须再乘 RTT。
        if videoBps >= sendBufferMax * 8000 / sendBufferMs { return Int(sendBufferMax) }
        let perSec = (Int64(max(0, videoBps)) + CongestionController.audioBps) / 8
        let rtt = min(rttUs > 0 ? rttUs : assumedRttUs, 10_000_000)
        return Int(max(sendBufferMin, min(sendBufferMax, max(perSec * sendBufferMs / 1000, perSec * rtt * 2 / 1_000_000))))
    }

    private struct MediaItem {
        let msg: Message
        let video: Bool
        let mustSend: Bool
        let enqueueUs: Int64
    }

    let host: String
    let port: Int
    let helloAck: KeyValues
    let cc: CongestionController

    private let socket: TcpSocket
    private let reader: MessageReader
    private weak var listener: Listener?
    private let qLimit: Int

    private let cond = NSCondition()
    // 以下由 cond 保护
    /// 控制消息在写出时才生成（PONG 的 t3 要取真正写出的时刻）。
    private var control = Fifo<() -> Message>()
    private var audioQ = Fifo<MediaItem>()
    private var videoQ = Fifo<MediaItem>()
    private var audioBytes = 0
    private var videoBytes = 0
    private var scheduler = MediaScheduler()
    private var closing = false
    private var closed = false
    private var writerDone = false
    private var firstRttPending = false
    private var clock = ClockSync()
    private var rttSeen = false
    private var byeReason: String?
    private var lost: Error?
    private var capsSeen: KeyValues?
    private var tvLatency: Int?
    private var tvDropped: Int64 = 0
    /// 上次把电视的回报写进日志的时刻，只在读线程用。
    private var reportLoggedUs: Int64 = 0
    private var sendRate: Int64 = 0
    private var stallCount: Int64 = 0
    private var stats: (() -> [(String, String)])?

    // 只在写线程用
    private var sendBuffer = 0
    private var sendBufferActual = -1
    private var audioWait = AudioWait()
    private var stall = StallCounter()

    private init(host: String, port: Int, socket: TcpSocket, reader: MessageReader, helloAck: KeyValues,
                 cc: CongestionController, listener: Listener, qLimit: Int) {
        self.host = host
        self.port = port
        self.socket = socket
        self.reader = reader
        self.helloAck = helloAck
        self.cc = cc
        self.listener = listener
        self.qLimit = qLimit
    }

    /// 连接并完成握手，调用方存好凭据后才可 start。抛 `SocketError`（TCP 没连上）、`Rejected`（电视明确拒绝）或 `HandshakeFailed`。
    /// socket 由调用方新建：点停止时调用方 cancel 它，可以立刻打断。
    static func open(_ s: TcpSocket, host: String, port: Int, hello: KeyValues, mode: CastMode, res: Int, audioOn: Bool,
                     smallMemory: Bool, actions: CongestionController.Actions, listener: Listener) throws -> Connection {
        try s.connect(host: host, port: port, timeoutMs: connectTimeoutMs)
        // TCP 已连上：之后的错误都算握手失败
        do {
            s.setReadTimeout(ms: readTimeoutMs)
            let r = MessageReader(BufferedSource(s))
            let h = Message(type: MsgType.hello, kv: hello)
            try writeHandshake(h, to: s)
            try r.readPreamble()
            guard let ack = try r.read(maxPayload: Proto.maxHandshakePayload) else { throw WireError.truncated }
            if ack.type == MsgType.bye { throw Rejected(reason: ack.kv.get("reason", "对端结束")) }
            guard ack.type == MsgType.helloAck else { throw WireError.malformed("期望 HELLO_ACK，收到 \(ack)") }
            let kv = ack.kv
            if kv.getInt("accepted", 1) == 0 { throw Rejected(ack: kv) }
            if kv.getInt("proto", Proto.version) != Proto.version {
                var e = Rejected(reason: "协议版本不一致")
                e.versionMismatch = true
                throw e
            }
            let bps = Caps.defaultBitrates(kv, res: res)
            let cc = CongestionController(actions: actions, mode: mode, maxBitrate: max(0, min(kv.getLong("maxBitrate", 0), 1 << 40)),
                                          lowLatencyDefaultBps: bps.lowLatency, qualityDefaultBps: bps.quality, audioOn: audioOn,
                                          initialSentBytes: Int64(Proto.preamble.count + h.wireSize), nowUs: Proto.nowUs())
            return Connection(host: host, port: port, socket: s, reader: r, helloAck: kv, cc: cc, listener: listener,
                               qLimit: smallMemory ? qQueueLimitSmall : qQueueLimit)
        } catch let e as Rejected {
            s.cancel()
            throw e
        } catch {
            s.cancel()
            throw HandshakeFailed(cause: error)
        }
    }

    struct HandshakeFailed: Error { let cause: Error }

    private static func writeHandshake(_ message: Message, to socket: TcpSocket) throws {
        guard message.payload.count <= Proto.maxHandshakePayload else { throw WireError.malformed("握手负载超限") }
        try socket.write(Array(Proto.preamble))
        try socket.write(message)
    }

    /// need_confirm 或 busy 回包后原连接已断开：另开短连接，第一条消息直接撤回请求，电视马上收起提示。
    static func withdrawConfirmation(host: String, port: Int, phoneId: String, waitId: String) throws {
        if phoneId.isEmpty { return }
        let s = TcpSocket()
        try s.connect(host: host, port: port, timeoutMs: withdrawTimeoutMs)
        var kv = KeyValues()
        kv.put("reason", Proto.byeUser)
        kv.put("id", phoneId)
        kv.put(Proto.keyWaitId, waitId)
        try writeHandshake(Message(type: MsgType.bye, kv: kv), to: s)
    }

    func start() {
        let r = Thread { [self] in readLoop() }
        r.name = "镜投-读"
        r.qualityOfService = .userInitiated
        let w = Thread { [self] in writeLoop() }
        w.name = "镜投-写"
        w.qualityOfService = .userInteractive
        r.start()
        w.start()
    }

    // MARK: 状态（任意线程）

    func setStatsSource(_ f: @escaping () -> [(String, String)]) { cond.withLock { stats = f } }
    var isClosed: Bool { cond.withLock { closed } }
    /// 对端 BYE 的 reason。
    var remoteBye: String? { cond.withLock { byeReason } }
    var lostError: Error? { cond.withLock { lost } }
    /// 最近一次收到的 CAPS：候选连接提交前收到的也不会丢。
    var lastCaps: KeyValues? { cond.withLock { capsSeen } }
    var sendBps: Int64 { cond.withLock { sendRate } }
    /// 一共停过几次，见 `StallCounter`。
    var stalls: Int64 { cond.withLock { stallCount } }
    var localAddress: String? { socket.localAddress }
    /// 电视报的采集→显示延迟。
    var tvLatencyMs: Int? { cond.withLock { tvLatency } }
    var tvDroppedFrames: Int64 { cond.withLock { tvDropped } }

    var bestRttMs: Int? {
        let r = cond.withLock { clock.bestRttUs }
        return r < 0 ? nil : Int(r / 1000)
    }

    // MARK: 入队（任意线程，非阻塞）

    func sendVideoFormat(_ kv: KeyValues) { enqueue(Message(type: MsgType.videoFormat, kv: kv), video: true, mustSend: true) }
    func sendAudioFormat(_ kv: KeyValues) { enqueue(Message(type: MsgType.audioFormat, kv: kv), video: false, mustSend: true) }

    func sendVideo(_ data: Data, flags: UInt8, ptsUs: Int64) {
        enqueue(Message(type: MsgType.videoData, flags: flags, ptsUs: ptsUs, payload: data), video: true,
                mustSend: flags & Proto.flagCodecConfig != 0)
    }

    func sendAudio(_ pcm: Data, ptsUs: Int64) {
        enqueue(Message(type: MsgType.audioData, ptsUs: ptsUs, payload: pcm), video: false, mustSend: false)
    }

    func sendMode(_ mode: CastMode) { sendControl(MsgType.mode, "mode", mode.rawValue) }
    func sendView(_ fit: FitMode) { sendControl(MsgType.view, "fit", fit.rawValue) }
    func sendTvTip(_ code: String) { sendControl(MsgType.tvTip, TvTip.key, code) }

    private func sendControl(_ type: UInt8, _ key: String, _ value: String) {
        var kv = KeyValues()
        kv.put(key, value)
        let m = Message(type: type, kv: kv)
        enqueueControl { m }
    }

    private func enqueue(_ m: Message, video: Bool, mustSend: Bool) {
        guard m.payload.count <= Proto.maxPayload(type: m.type) else { return }
        let limit = !video ? Self.audioQueueLimit : cc.mode == .quality ? qLimit : Self.llQueueLimit
        let dropped: Bool = cond.withLock {
            if closing { return false }
            if !mustSend && (video ? videoBytes : audioBytes) + m.wireSize > limit { return true }
            let item = MediaItem(msg: m, video: video, mustSend: mustSend, enqueueUs: Proto.nowUs())
            if video {
                videoQ.append(item)
                videoBytes += m.wireSize
            } else {
                audioQ.append(item)
                audioBytes += m.wireSize
            }
            cond.signal()
            return false
        }
        if dropped {
            if video { cc.onLocalVideoDrop() } else { cc.onLocalAudioDrop() }
        }
    }

    private func enqueueControl(_ item: @escaping () -> Message) {
        cond.withLock {
            if closing { return }
            control.append(item)
            cond.signal()
        }
    }

    // MARK: 写线程

    private enum Next { case control(() -> Message), media(MediaItem), idle, exit }

    /// 取下一条要发的；没有就等到有事、或该发 PING / STATS 的时候。
    private func next(wakeAtUs: Int64) -> Next {
        cond.lock()
        defer { cond.unlock() }
        while control.isEmpty && audioQ.isEmpty && videoQ.isEmpty && !closing && !firstRttPending {
            let wait = wakeAtUs - Proto.nowUs()
            if wait <= 0 { return .idle }
            cond.wait(until: Date(timeIntervalSinceNow: Double(max(1000, min(50_000, wait))) / 1_000_000))
            cond.unlock()
            cc.tick(Proto.nowUs())
            cond.lock()
        }
        if let c = control.removeFirst() { return .control(c) }
        if closing { return .exit }
        if audioQ.isEmpty && videoQ.isEmpty { return .idle }
        if scheduler.pickAudio(audioReady: !audioQ.isEmpty, videoReady: !videoQ.isEmpty, nowUs: Proto.nowUs()) {
            let item = audioQ.removeFirst()!
            audioBytes -= item.msg.wireSize
            scheduler.onAudioTaken(item.msg.wireSize)
            return .media(item)
        }
        let item = videoQ.removeFirst()!
        videoBytes -= item.msg.wireSize
        return .media(item)
    }

    /// 有声音时只看声音，没开声音时看画面；必须发的（格式这类）不算。
    private func countStall(_ item: MediaItem, _ nowUs: Int64) {
        guard !item.mustSend, !item.video || !cc.audioOn else { return }
        let old = stall.count
        stall.add(spentUs: nowUs - item.enqueueUs, nowUs: nowUs)
        if stall.count != old { cond.withLock { stallCount = stall.count } }
    }

    private func writeLoop() {
        defer {
            cond.withLock {
                writerDone = true
                cond.broadcast()
            }
        }
        adjustSendBuffer()
        var nextPingUs = Proto.nowUs() + 200_000
        var nextStatsUs = Proto.nowUs() + 1_000_000
        var windowStartUs = Proto.nowUs()
        var windowBytes: Int64 = 0
        do {
            loop: while true {
                let stop: Bool = try autoreleasepool {
                    var out: Message?
                    var media: MediaItem?
                    var bye = false
                    let n = next(wakeAtUs: min(nextPingUs, nextStatsUs))
                    let now = Proto.nowUs()
                    cc.tick(now)
                    switch n {
                    case .exit: return true
                    case .idle: break
                    case .control(let build):
                        out = build()
                        bye = out?.type == MsgType.bye
                    case .media(let item):
                        media = item
                        let send = item.mustSend || (item.video
                            ? cc.shouldSendVideo(key: item.msg.hasFlag(Proto.flagKeyFrame), config: false, enqueueUs: item.enqueueUs, nowUs: now)
                            : cc.shouldSendAudio(enqueueUs: item.enqueueUs, nowUs: now))
                        // 等太久被丢掉的也是停了一下
                        if send { out = item.msg } else { countStall(item, now) }
                    }
                    if let m = out {
                        let t = Proto.nowUs()
                        try socket.write(m)
                        // 媒体从入队算起：排队的时间也是积压
                        cc.onSent(m.wireSize, startUs: min(t, media?.enqueueUs ?? t))
                        windowBytes += Int64(m.wireSize)
                        if let i = media {
                            let done = Proto.nowUs()
                            if !i.video { audioWait.add(waitUs: t - i.enqueueUs, writeUs: done - t) }
                            countStall(i, done)
                        }
                    }
                    return bye
                }
                if stop { break loop }
                let first: Bool = cond.withLock {
                    defer { firstRttPending = false }
                    return firstRttPending
                }
                if first { adjustSendBuffer() }

                let now = Proto.nowUs()
                if now >= nextPingUs {
                    nextPingUs = now + 1_000_000
                    let ping = Message(type: MsgType.ping, ptsUs: Proto.nowUs())
                    try socket.write(ping)
                    cc.onSent(ping.wireSize, startUs: ping.ptsUs)
                }
                if now >= nextStatsUs {
                    if let line = audioWait.take(netDelayMs: cc.netDelayMs) { Log.numbers(line) }
                    adjustSendBuffer()
                    nextStatsUs = now + 1_000_000
                    let dt = now - windowStartUs
                    let rate = CongestionController.bitsPerSecond(windowBytes, dt)
                    windowStartUs = now
                    windowBytes = 0
                    cond.withLock { sendRate = rate }
                    let m = Message(type: MsgType.stats, kv: buildStats())
                    try socket.write(m)
                    cc.onSent(m.wireSize, startUs: Proto.nowUs())
                }
            }
            socket.cancel()
        } catch {
            failed(error)
        }
    }

    /// 按当前码率和实测 RTT 调整发送缓冲（启动时、测到第一个 RTT 时和每秒一次；差得不多不动）。
    private func adjustSendBuffer() {
        let want = Self.sendBufferBytes(videoBps: cc.bitrate, rttUs: cond.withLock { clock.bestRttUs })
        if sendBuffer > 0 && abs(want - sendBuffer) < sendBuffer / 4 { return }
        sendBuffer = want
        sendBufferActual = socket.setSendBuffer(want) ?? -1
    }

    private func buildStats() -> KeyValues {
        let s = cc.snapshot()
        var kv = KeyValues()
        kv.put("mode", s.mode.rawValue)
        kv.put("bitrate", s.bitrate)
        kv.put("sendBps", sendBps)
        kv.put("sentBytes", s.sentBytes)
        kv.put("inflightBytes", s.inflightBytes)
        kv.put("netDelayMs", s.netDelayMs)
        kv.put("rttMs", bestRttMs ?? -1)
        kv.put("congested", s.congested ? 1 : 0)
        kv.put("encDropped", s.droppedVideo)
        kv.put("audioDropped", s.droppedAudio)
        kv.put("congestionEvents", s.congestionEvents)
        kv.put("sndBufKB", sendBufferActual < 0 ? -1 : sendBufferActual / 1024)
        for (k, v) in cond.withLock({ stats })?() ?? [] { kv.put(k, v) }
        return kv
    }

    // MARK: 读线程

    private func readLoop() {
        do {
            while try autoreleasepool(invoking: readOne) {}
        } catch {
            failed(error)
        }
    }

    /// 返回 false = 收到 BYE，正常结束。
    private func readOne() throws -> Bool {
        guard let m = try reader.read() else { throw WireError.truncated }
        let now = Proto.nowUs()
        switch m.type {
        case MsgType.ping:
            enqueueControl { ClockSync.makePong(t1: m.ptsUs, t2: now, t3: Proto.nowUs()) }
        case MsgType.pong:
            let t = try ClockSync.parsePong(m)
            let rtt: Int64 = cond.withLock {
                let r = clock.addSample(m.ptsUs, t.t2, t.t3, now)
                if r > 0 && !rttSeen {
                    rttSeen = true
                    firstRttPending = true
                    cond.signal()
                }
                return r
            }
            if rtt > 0 { cc.onRttSample(max(rtt, 1000)) }
        case MsgType.recvReport:
            let kv = m.kv
            cc.onReport(bytes: max(0, kv.getLong("bytes", 0)), nowUs: now)
            if now - reportLoggedUs >= 1_000_000 {
                reportLoggedUs = now
                Log.info("电视回报 \(kv)")
            }
            let latency = kv.getInt("latencyMs", -1)
            cond.withLock {
                tvLatency = (1...60_000).contains(latency) ? latency : nil
                tvDropped = max(0, min(kv.getLong("dropped", 0), 1 << 40))
            }
        case MsgType.keyframeRequest:
            listener?.connectionWantsKeyFrame(self)
        case MsgType.mode:
            listener?.connection(self, wantsMode: m.kv.get("mode", ""))
        case MsgType.view:
            listener?.connection(self, wantsFit: m.kv.get("fit", ""))
        case MsgType.caps:
            let kv = m.kv
            cond.withLock { capsSeen = kv }
            listener?.connection(self, caps: kv)
        case MsgType.bye:
            let reason = m.kv.get("reason", "")
            cond.withLock {
                byeReason = reason
                closed = true
                closing = true
                cond.broadcast()
            }
            socket.cancel()
            listener?.connection(self, bye: reason)
            return false
        default:
            break // 不认识的消息忽略
        }
        return true
    }

    /// 网络已经换了，这条连接肯定没用：不等读超时。
    func abort(_ error: Error) { failed(error) }

    private func failed(_ e: Error) {
        let notify: Bool = cond.withLock {
            let n = !closed && !closing
            if n { lost = e }
            closed = true
            closing = true
            cond.broadcast()
            return n
        }
        socket.cancel()
        if notify {
            Log.warn("连接断开：\(e)")
            listener?.connection(self, lost: e)
        }
    }

    // MARK: 关闭

    /// 发 BYE 后关闭，最多等 waitMs 让 BYE 写出去；reason 为 nil 时直接关。
    func close(bye reason: String?, waitMs: Int) {
        cond.lock()
        if closed {
            cond.unlock()
            return
        }
        if let reason = reason, !closing {
            var kv = KeyValues()
            kv.put("reason", reason)
            let m = Message(type: MsgType.bye, kv: kv)
            control.append { m }
        }
        closing = true
        audioQ.removeAll()
        videoQ.removeAll()
        audioBytes = 0
        videoBytes = 0
        cond.broadcast()
        if reason != nil {
            let deadline = Date(timeIntervalSinceNow: Double(waitMs) / 1000)
            while !writerDone && cond.wait(until: deadline) {}
        }
        closed = true
        cond.unlock()
        socket.cancel()
    }

    /// 同 close，放到后台，不阻塞调用方。
    func closeAsync(bye reason: String?, waitMs: Int) {
        DispatchQueue.global(qos: .userInitiated).async { self.close(bye: reason, waitMs: waitMs) }
    }
}
