import CoreMedia
import CoreVideo
import Foundation
import os
#if canImport(ScreenCaptureKit)
import ScreenCaptureKit
#endif

/// 采集到编码的整条线：系统给的画面和声音 → 节拍、裁剪缩放转正、H.264 → 会话。
/// 画面在自己的串行队列上处理；系统的回调只放下最新一帧就走，处理不过来时旧的直接被新的盖掉，不会越堆越多。
public final class CapturePipeline: MediaPipeline, SampleIngest, @unchecked Sendable {
    /// 给日志和真机自测看的数字。
    public struct Stats: Sendable {
        public var width = 0, height = 0, targetFps = 0, bitrate = 0
        /// 最近一秒：编出的帧、其中重复的帧、来不及编跳过的帧、系统送来的帧。
        public var encoded = 0, repeated = 0, skipped = 0, arrived = 0
        /// 编码器的码控自己丢掉的帧。
        public var dropped = 0
        /// 每帧裁剪缩放平均用时、送编码那一下平均占住队列多久、送进编码器到出来平均用时、其中最慢的一帧。
        public var shapeMs = 0.0, submitMs = 0.0, encodeMs = 0.0, encodeMaxMs = 0.0
        public var kbps = 0
        /// 自动降档：0 没降，1 减到 30 帧，2 再降到 720p。
        public var step = 0
        public var footprintMB = 0.0
        public var freeMB: Double?
        public var audioBlocks = 0, silentBlocks = 0
        public var crop = "", source = ""
    }

    private struct Incoming {
        var buffer: CVPixelBuffer
        var ptsNs: Int64
        var turn: Turn
        /// 画面真正占的那块（只投一个 App 时窗口可能比缓冲小）。
        var area: UnitRect
    }

    /// 编码器里最多同时放几帧。
    private static let maxInFlight = 3
    private static let detectIntervalNs: Int64 = 400_000_000
    private static let keyGapNs: Int64 = 250_000_000
    private static let stuckNs: Int64 = 700_000_000
    /// 刚建好的编码器出第一帧可能慢一些，多等一会儿再当它卡死。
    private static let firstStuckNs: Int64 = 1_500_000_000
    private static let log = Logger(subsystem: "com.jinyule.mirror.ios", category: "media")

    private let q = DispatchQueue(label: "镜投.画面", qos: .userInteractive)
    private let audioQ = DispatchQueue(label: "镜投.声音", qos: .userInteractive)
    private let gate = SinkGate()

    // 系统回调和画面队列之间
    private let inbox = NSLock()
    private var pending: Incoming?
    private var pendingArrivals: [Int64] = []
    private var scheduled = false

    // 以下只在 q 上用
    private var running = false
    private var paused = false
    private var caps = TvCaps(maxBitrate: 0, maxFps: 30, maxWidth: 1920, maxHeight: 1080)
    private var settings = CastSettings()
    private var bitrate = 0
    private var source: Incoming?
    private var shaped: CVPixelBuffer?
    private var layout: EncodeLayout?
    private var builtFps = 0
    private var builtMode = CastMode.lowLatency
    private var encoder: H264Encoder?
    private var generation = 0
    private var inFlight = 0
    private var lastEncodeNs: Int64 = 0
    private var lastOutputNs: Int64 = 0
    /// 这个编码器还没出过帧。
    private var fresh = true
    /// 每帧送进编码器的时刻，按时间戳记。
    private var sentAt: [Int64: Int64] = [:]
    private var blockedByEncoder = false
    private var keyWanted = false
    private var lastKeyNs: Int64 = 0
    /// 刚出过关键帧又有人要：不当场再出，隔满 keyGapNs 就补。
    private var keySoon = false
    private var failures = 0
    private var retryAtNs: Int64 = 0
    private var clock = FrameClock()
    private let shaper = PictureShaper()
    private var detector = BlackBarDetector()
    private var sampler = BlackSampler()
    private var blackReported = false
    private var governor = LoadGovernor()
    private var lastDetectNs: Int64 = 0
    private var timer: DispatchSourceTimer?
    private var secondTimer: DispatchSourceTimer?
    private var count = Stats()
    private var shapeNs: Int64 = 0
    private var submitNs: Int64 = 0
    private var submits = 0
    private var encodeNs: Int64 = 0
    private var encodeMaxNs: Int64 = 0
    private var bytes = 0
    private var lastSecondNs: Int64 = 0

    private let statsLock = NSLock()
    private var published = Stats()
    public var stats: Stats { statsLock.withLock { published } }

    // 以下只在 audioQ 上用
    private var audioOn = false
    private let pcm = PcmConverter()
    private var blocker = AudioBlocker()
    private var fillTimer: DispatchSourceTimer?
    private var audioErrorLogged = false
    // audioQ 写、q 读
    private let countLock = NSLock()
    private var audioBlocks = 0
    private var silentBlocks = 0

    public init() {}

    // MARK: MediaPipeline

    public func attach(_ sink: MediaSink) { gate.attach(sink) }

    public func start(caps: TvCaps, settings: CastSettings) {
        q.async { [self] in
            let first = !running
            running = true
            paused = false
            failures = 0
            retryAtNs = 0
            if first { governor = LoadGovernor(); startTimers() }
            apply(caps, settings, resetBitrate: true)
            // 换电视、重连：编码器还合用就不重建，把格式和参数集补给新连接，马上来一个关键帧
            if encoder != nil { gate.replay(bitrate: bitrate) }
            keyWanted = true
            clock.drawSoon()
            tick()
        }
        audioQ.async { [self] in setAudio(settings.sendAudio, announce: true) }
    }

    public func update(caps: TvCaps, settings: CastSettings) {
        q.async { [self] in
            apply(caps, settings, resetBitrate: false)
            tick()
        }
        audioQ.async { [self] in setAudio(settings.sendAudio, announce: false) }
    }

    public func setBitrate(_ bps: Int) {
        q.async { [self] in
            guard bps > 0, bps != bitrate else { return }
            bitrate = bps
            encoder?.setBitrate(bps)
        }
    }

    public func setVideoPaused(_ p: Bool) {
        q.async { [self] in
            guard p != paused else { return }
            paused = p
            if !p { keyWanted = true; clock.drawSoon(); tick() }
        }
    }

    /// 刚接上电视时编码器开头已经给了一个，会话往往紧跟着又要一次；两个挨着发，网络不好时一开头就堵。
    public func requestKeyFrame() {
        q.async { [self] in
            if HostClock.nowNs() - lastKeyNs < Self.keyGapNs { keySoon = true; return }
            keyWanted = true
            clock.drawSoon()
            tick()
        }
    }

    public func stop() {
        q.sync { [self] in
            running = false
            timer?.cancel(); timer = nil
            secondTimer?.cancel(); secondTimer = nil
            dropEncoder()
            gate.invalidate()
            layout = nil
            source = nil
            clock = FrameClock()
            detector.reset()
            sampler = BlackSampler()
            blackReported = false
        }
        inbox.withLock { pending = nil; pendingArrivals = [] }
        audioQ.sync { [self] in audioOn = false; fillTimer?.cancel(); fillTimer = nil; blocker.reset() }
    }

    /// 采集端停了（系统停的、用户在系统界面里点了停止、锁屏）。reason 用 SessionSnapshot.endCode 的取值。
    public func captureEnded(reason: String) { gate.forward { $0.captureStopped(reason: reason) } }

    // MARK: SampleIngest

    public func video(_ b: CMSampleBuffer, orientation: UInt32?) {
        guard CMSampleBufferIsValid(b), let buffer = CMSampleBufferGetImageBuffer(b) else { return }
        let now = HostClock.nowNs()
        guard let extra = Self.frameInfo(b, buffer) else { return }
        let item = Incoming(buffer: buffer, ptsNs: HostClock.ns(CMSampleBufferGetPresentationTimeStamp(b), now: now),
                            turn: Turn(orientation: orientation ?? extra.orientation), area: extra.area)
        let wake: Bool = inbox.withLock {
            pending = item
            if pendingArrivals.count < 64 { pendingArrivals.append(now) }
            if scheduled { return false }
            scheduled = true
            return true
        }
        if wake { q.async { [self] in takePending() } }
    }

    public func appAudio(_ b: CMSampleBuffer) {
        guard CMSampleBufferIsValid(b) else { return }
        audioQ.async { [self] in
            guard audioOn else { return }
            do {
                let data = try pcm.convert(b)
                let pts = HostClock.ns(CMSampleBufferGetPresentationTimeStamp(b), now: HostClock.nowNs()) / 1000
                emit(blocker.feed(data, ptsUs: pts), silent: false)
            } catch {
                if !audioErrorLogged { Self.log.error("声音处理失败：\(String(describing: error), privacy: .public)") }
                audioErrorLogged = true
            }
        }
    }

    /// ScreenCaptureKit 在采样上附带的信息；直播扩展给的没有这些。画面没更新的采样返回 nil。
    private static func frameInfo(_ s: CMSampleBuffer, _ b: CVPixelBuffer) -> (orientation: UInt32?, area: UnitRect)? {
        var turn: UInt32?
        #if canImport(ScreenCaptureKit)
        // 方向挂在整个采样上，不在下面逐帧的那份附加信息里；App 在后台、前台是别的 App 时也跟着转屏变
        if #available(iOS 27.0, macOS 27.0, *) {
            turn = (CMGetAttachment(s, key: SCStreamFrameInfo.videoOrientation.rawValue as CFString, attachmentModeOut: nil) as? NSNumber)?.uint32Value
        }
        if #available(iOS 27.0, macOS 13.0, *),
           let list = CMSampleBufferGetSampleAttachmentsArray(s, createIfNecessary: false) as? [[SCStreamFrameInfo: Any]],
           let info = list.first, let raw = info[.status] as? Int {
            guard let status = SCFrameStatus(rawValue: raw), status == .complete || status == .started else { return nil }
            guard let dict = info[.contentRect], let r = CGRect(dictionaryRepresentation: dict as! CFDictionary) else { return (turn, .full) }
            let k = (info[.scaleFactor] as? NSNumber)?.doubleValue ?? 1
            return (turn, contentArea(r, scale: k, width: CVPixelBufferGetWidth(b), height: CVPixelBufferGetHeight(b)))
        }
        #endif
        return (turn, .full)
    }

    /// 内容在缓冲里占哪一块；算出来不合理、或者差不到 2 个像素时按整块。
    static func contentArea(_ r: CGRect, scale: Double, width: Int, height: Int) -> UnitRect {
        let w = Double(width), h = Double(height)
        let x0 = r.minX * scale, y0 = r.minY * scale, x1 = r.maxX * scale, y1 = r.maxY * scale
        guard w > 0, h > 0, x0 >= -1, y0 >= -1, x1 <= w + 1, y1 <= h + 1, x1 - x0 >= 32, y1 - y0 >= 32 else { return .full }
        let a = UnitRect(x0: x0 < 2 ? 0 : x0 / w, y0: y0 < 2 ? 0 : y0 / h, x1: x1 > w - 2 ? 1 : x1 / w, y1: y1 > h - 2 ? 1 : y1 / h)
        return a
    }

    // MARK: 画面队列

    private func takePending() {
        let (item, arrivals): (Incoming?, [Int64]) = inbox.withLock {
            defer { pending = nil; pendingArrivals.removeAll(keepingCapacity: true); scheduled = false }
            return (pending, pendingArrivals)
        }
        guard let item else { return }
        // 手上那张还没编就被新的盖掉，而且是编码器没腾出手造成的
        if clock.newFrame, blockedByEncoder { count.skipped += 1 }
        for t in arrivals { clock.arrived(t) }
        count.arrived += arrivals.count
        source = item
        shaped = nil
        guard running else { return }
        sampler.onNewFrame(arrivals.last ?? HostClock.nowNs())
        tick()
        let now = HostClock.nowNs()
        if settings.cropBlackBars, now - lastDetectNs >= Self.detectIntervalNs { lastDetectNs = now; look(now) }
    }

    private func apply(_ c: TvCaps, _ s: CastSettings, resetBitrate: Bool) {
        let before = EncodeLimits.make(caps: caps, settings: settings), mode = settings.mode
        caps = c
        if settings.cropBlackBars, !s.cropBlackBars { detector.reset() }
        settings = s
        let after = EncodeLimits.make(caps: c, settings: s)
        if resetBitrate || bitrate == 0 || before != after || mode != s.mode {
            // 会话随后会按拥塞情况改；这里先给一个和安卓一样的起点，变小时立即生效，变大等会话来调
            let d = EncodeLimits.defaultBitrate(mode: s.mode, limits: after, tvMaxBitrate: c.maxBitrate, audio: s.sendAudio)
            let b = resetBitrate || bitrate == 0 ? d : min(bitrate, d)
            if b != bitrate { bitrate = b; encoder?.setBitrate(b) }
        }
        clock.drawSoon()
    }

    /// 手上的画面按现在的设置该编成什么样；和正在用的不一样就重建编码器。
    private func prepare(_ now: Int64) -> Bool {
        guard let src = source else { return false }
        let bw = Double(CVPixelBufferGetWidth(src.buffer)) * src.area.width
        let bh = Double(CVPixelBufferGetHeight(src.buffer)) * src.area.height
        let sw = Int((src.turn.swapsSides ? bh : bw).rounded()), sh = Int((src.turn.swapsSides ? bw : bh).rounded())
        if let l = layout, l.srcWidth != sw || l.srcHeight != sh {
            detector.reset() // 旋转或换了大小：旧的裁剪不适用，等画面稳一下再检测
            lastDetectNs = now
        }
        let limits = governor.apply(EncodeLimits.make(caps: caps, settings: settings))
        let next = EncodeLayout.make(srcWidth: sw, srcHeight: sh, barCrop: settings.cropBlackBars ? detector.current : .full,
                                     fit: settings.fit, boxLong: limits.boxLong, boxShort: limits.boxShort)
        if encoder != nil, next.sameOutput(layout), limits.fps == builtFps, settings.mode == builtMode {
            layout = next
            return true
        }
        guard now >= retryAtNs else { return false }
        // 只是裁剪变了、输出尺寸没变：编码器照用，换一块画面就行
        if let e = encoder, e.width == next.width, e.height == next.height, limits.fps == builtFps, settings.mode == builtMode {
            layout = next
            shaped = nil
            keyWanted = true
            return true
        }
        dropEncoder()
        gate.invalidate()
        do {
            let gen = generation
            encoder = try H264Encoder(width: next.width, height: next.height, fps: limits.fps, bitrate: bitrate, mode: settings.mode) { [weak self] out in
                let at = HostClock.nowNs()
                self?.output(out, gen: gen, at: at)
            }
        } catch {
            fail(error, now)
            return false
        }
        layout = next
        builtFps = limits.fps
        builtMode = settings.mode
        shaped = nil
        keyWanted = true
        clock.configure(fps: limits.fps, nowNs: now)
        governor.rebuilt(now)
        lastOutputNs = now
        fresh = true
        gate.begin(.init(width: next.width, height: next.height, fps: limits.fps, bitrate: bitrate))
        Self.log.info("编码器启动 \(next.width)x\(next.height)@\(limits.fps) 码率 \(self.bitrate / 1000)k 源 \(sw)x\(sh) 转 \(src.turn.rawValue) 低延迟码控 \(self.encoder?.lowLatencyControl == true)")
        return true
    }

    private func dropEncoder() {
        generation += 1 // 旧编码器晚到的输出不再要
        shaped = nil // 先放掉手上这张：旧编码器在另一个队列上收尾，和新的会并存一小会儿，少占一张是一张
        encoder = nil
        inFlight = 0
        sentAt.removeAll()
    }

    private func tick() {
        guard running else { return }
        let now = HostClock.nowNs()
        guard !paused, clock.haveFrame, prepare(now) else { return schedule(now) }
        let every = EncodeLimits.keyFrameIntervalNs(settings.mode)
        if now - lastKeyNs >= (keySoon ? Self.keyGapNs : every) { keyWanted = true }
        if clock.shouldDraw(now) {
            if inFlight >= Self.maxInFlight {
                blockedByEncoder = true // 有一帧出来就会再叫 tick
                return
            }
            blockedByEncoder = false
            draw(now)
        }
        schedule(now)
        if sampler.due(now), !settings.cropBlackBars || now - lastDetectNs >= Self.detectIntervalNs { lastDetectNs = now; look(now) }
    }

    private func draw(_ now: Int64) {
        guard let src = source, let lay = layout, let enc = encoder else { return }
        let isRepeat = !clock.newFrame
        do {
            if shaped == nil {
                guard let pool = enc.pool else { throw MediaError(what: "编码器没有缓冲池", status: -1) }
                let out = try PictureShaper.take(pool)
                try shaper.shape(src.buffer, crop: Self.within(src.area, lay.crop.beforeTurn(src.turn)), turn: src.turn, into: out)
                shaped = out
                shapeNs += HostClock.nowNs() - now
            }
            let ptsUs = clock.drawn(now, sourcePtsNs: src.ptsNs) / 1000
            sentAt[ptsUs] = now
            inFlight += 1
            lastEncodeNs = now
            let sent = HostClock.nowNs()
            defer { submitNs += HostClock.nowNs() - sent; submits += 1 }
            do { try enc.encode(shaped!, ptsUs: ptsUs, forceKey: keyWanted) } catch { inFlight -= 1; throw error }
            if keyWanted { keyWanted = false; keySoon = false; lastKeyNs = now }
            if isRepeat { count.repeated += 1 }
        } catch {
            fail(error, now)
        }
    }

    /// 把「内容里的一块」换算成「整个缓冲里的一块」。
    static func within(_ area: UnitRect, _ r: UnitRect) -> UnitRect {
        UnitRect(x0: area.x0 + r.x0 * area.width, y0: area.y0 + r.y0 * area.height,
                 x1: area.x0 + r.x1 * area.width, y1: area.y0 + r.y1 * area.height)
    }

    /// 编码器的回调线程。
    private func output(_ out: H264Encoder.Output, gen: Int, at: Int64) {
        q.async { [self] in
            guard gen == generation else { return }
            inFlight -= 1
            lastOutputNs = at
            fresh = false
            switch out {
            case let .frame(data, sets, key, ptsUs):
                failures = 0
                count.encoded += 1
                bytes += data.count
                if let t = sentAt.removeValue(forKey: ptsUs) { encodeNs += at - t; encodeMaxNs = max(encodeMaxNs, at - t) }
                gate.frame(data, parameterSets: sets, key: key, ptsUs: ptsUs)
            case let .dropped(key):
                count.dropped += 1
                if key { keyWanted = true } // 要的关键帧被码控丢了，下一帧再要
                if sentAt.count > 32 { sentAt.removeAll() }
            case let .failed(status):
                fail(MediaError(what: "编码出错", status: status), HostClock.nowNs())
            }
            if blockedByEncoder || encoder == nil { tick() }
        }
    }

    /// 出错就丢掉编码器稍后重建（App 切换、来电时系统会收走编码器）；连着 5 次才算真不行。
    private func fail(_ error: Error, _ now: Int64) {
        failures += 1
        Self.log.error("编码第 \(self.failures) 次出错：\(String(describing: error), privacy: .public)")
        dropEncoder()
        retryAtNs = now + 200_000_000 * Int64(min(failures, 5))
        if failures == 5 { captureEnded(reason: "encoder_error") }
        timer?.schedule(deadline: .now() + 0.2 * Double(min(failures, 5)), leeway: .milliseconds(1))
    }

    private func startTimers() {
        let t = DispatchSource.makeTimerSource(flags: .strict, queue: q)
        t.setEventHandler { [weak self] in self?.tick() }
        t.schedule(deadline: .distantFuture)
        t.resume()
        timer = t
        let s = DispatchSource.makeTimerSource(queue: q)
        s.setEventHandler { [weak self] in self?.second() }
        s.schedule(deadline: .now() + 1, repeating: 1, leeway: .milliseconds(20))
        s.resume()
        secondTimer = s
        lastSecondNs = HostClock.nowNs()
    }

    private func schedule(_ now: Int64) {
        guard !paused, let at = clock.nextCheck(now) else { return }
        let wait = max(at, encoder == nil ? retryAtNs : 0) - HostClock.nowNs()
        timer?.schedule(deadline: .now() + .nanoseconds(Int(max(0, wait))), leeway: .microseconds(200))
    }

    /// 看一眼亮度：判黑屏，顺带检测黑边。
    private func look(_ now: Int64) {
        guard let src = source, let p = try? shaper.profile(src.buffer, area: src.area, turn: src.turn) else { return }
        sampler.onSample(black: BlackBarDetector.pureBlack(p), nowNs: now)
        reportBlack(now)
        guard settings.cropBlackBars, detector.update(BlackBarDetector.analyze(p), nowNs: now) else { return }
        clock.drawSoon()
        tick()
    }

    /// 只报「此刻画面是不是整块纯黑」；黑多久、有没有声音、要不要说（BEHAVIOR-SPEC 第 53、60 节）由会话判断。
    private func reportBlack(_ now: Int64) {
        let black = sampler.isBlack(now)
        guard black != blackReported else { return }
        blackReported = black
        gate.forward { $0.blackScreenChanged(black) }
    }

    static func stuck(inFlight: Int, sinceOutput: Int64, sinceEncode: Int64, fresh: Bool) -> Bool {
        let limit = fresh ? firstStuckNs : stuckNs
        return inFlight > 0 && sinceOutput > limit && (sinceEncode > limit || inFlight >= maxInFlight)
    }

    private func second() {
        guard running else { return }
        let now = HostClock.nowNs()
        let span = Double(max(1, now - lastSecondNs)) / 1e9
        lastSecondNs = now
        reportBlack(now)
        // 退到后台时系统可能悄悄收走编码器：不报错，也不再出帧
        if Self.stuck(inFlight: inFlight, sinceOutput: now - lastOutputNs, sinceEncode: now - lastEncodeNs, fresh: fresh) {
            fail(MediaError(what: "编码器不出帧了", status: 0), now)
        }
        var s = count
        let made = max(1, s.encoded - s.repeated)
        s.width = layout?.width ?? 0
        s.height = layout?.height ?? 0
        s.targetFps = builtFps
        s.bitrate = bitrate
        s.shapeMs = Double(shapeNs) / 1e6 / Double(made)
        s.submitMs = Double(submitNs) / 1e6 / Double(max(1, submits))
        s.encodeMs = Double(encodeNs) / 1e6 / Double(max(1, s.encoded))
        s.encodeMaxMs = Double(encodeMaxNs) / 1e6
        s.kbps = Int(Double(bytes) * 8 / 1000 / span)
        let free = ProcessLoad.freeMemory()
        s.footprintMB = Double(ProcessLoad.footprint()) / 1_048_576
        s.freeMB = free.map { Double($0) / 1_048_576 }
        (s.audioBlocks, s.silentBlocks) = countLock.withLock { (audioBlocks, silentBlocks) }
        if let l = layout { s.crop = String(format: "%.3f,%.3f-%.3f,%.3f", l.crop.x0, l.crop.y0, l.crop.x1, l.crop.y1); s.source = "\(l.srcWidth)x\(l.srcHeight)" }
        let hot = ProcessInfo.processInfo.thermalState == .critical
        if governor.tick(nowNs: now, encoded: s.encoded, skipped: s.skipped, short: min(s.arrived, builtFps) - made,
                         busy: (s.shapeMs + s.submitMs) * 1e6 / Double(clock.intervalNs), freeMemory: free, hot: hot) {
            Self.log.notice("自动降到第 \(self.governor.step.rawValue) 档：来 \(s.arrived) 编 \(s.encoded) 跳 \(s.skipped) 缩放 \(s.shapeMs)ms 送编码 \(s.submitMs)ms 编码 \(s.encodeMs)ms 最慢 \(s.encodeMaxMs)ms 剩余内存 \(s.freeMB ?? -1)MB 过热 \(hot)")
            clock.drawSoon()
            tick()
        }
        s.step = governor.step.rawValue
        statsLock.withLock { published = s }
        Self.log.info("一秒 来 \(s.arrived) 编 \(s.encoded) 重复 \(s.repeated) 跳 \(s.skipped) 丢 \(s.dropped) 缩放 \(s.shapeMs)ms 送编码 \(s.submitMs)ms 编码 \(s.encodeMs)ms 最慢 \(s.encodeMaxMs)ms \(s.kbps)kbps 内存 \(s.footprintMB)MB 发热 \(ProcessInfo.processInfo.thermalState.rawValue)")
        count = Stats()
        shapeNs = 0
        submitNs = 0
        submits = 0
        encodeNs = 0
        encodeMaxNs = 0
        bytes = 0
    }

    // MARK: 声音队列

    private func setAudio(_ on: Bool, announce: Bool) {
        if on, announce || !audioOn { gate.forward { $0.audioFormat(rate: AudioBlocker.rate, channels: 2) } }
        guard on != audioOn else { return }
        audioOn = on
        blocker.reset()
        fillTimer?.cancel()
        fillTimer = nil
        guard on else { return }
        let t = DispatchSource.makeTimerSource(queue: audioQ)
        t.setEventHandler { [weak self] in
            guard let self else { return }
            self.emit(self.blocker.fill(nowUs: HostClock.nowUs()), silent: true)
        }
        t.schedule(deadline: .now() + 0.05, repeating: 0.05, leeway: .milliseconds(5))
        t.resume()
        fillTimer = t
    }

    private func emit(_ blocks: [AudioBlocker.Block], silent: Bool) {
        guard !blocks.isEmpty else { return }
        for b in blocks { gate.forward { $0.audio(b.pcm, ptsUs: b.ptsUs) } }
        countLock.withLock {
            audioBlocks += blocks.count
            if silent { silentBlocks += blocks.count }
        }
    }
}
