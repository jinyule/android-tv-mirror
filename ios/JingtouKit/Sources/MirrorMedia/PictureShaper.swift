import Accelerate
import CoreVideo
import Foundation
import VideoToolbox

/// 裁剪、缩放、转正，输出给编码器的 NV12。
/// 用 VideoToolbox 的转换而不用 Metal：App 退到后台后系统不让用 GPU，投屏时我们几乎总在后台。
final class PictureShaper {
    /// 限定范围的 NV12：全范围的码流要靠电视认标志位，认不出来黑色会发灰。
    static let outputFormat = kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange

    private var system: AnyObject?
    private(set) var middlePool: Pool?
    private var probePool: Pool?

    /// 固定尺寸的缓冲池。
    final class Pool {
        let width: Int, height: Int
        private var pool: CVPixelBufferPool?
        init(_ w: Int, _ h: Int) {
            width = w
            height = h
            let attrs: [CFString: Any] = [
                kCVPixelBufferPixelFormatTypeKey: outputFormat, kCVPixelBufferWidthKey: w, kCVPixelBufferHeightKey: h,
                kCVPixelBufferIOSurfacePropertiesKey: [CFString: Any](),
            ]
            CVPixelBufferPoolCreate(nil, [kCVPixelBufferPoolMinimumBufferCountKey: 1] as CFDictionary, attrs as CFDictionary, &pool)
        }
        func next() throws -> CVPixelBuffer {
            guard let pool else { throw MediaError(what: "没有缓冲池", status: -1) }
            return try PictureShaper.take(pool)
        }
    }

    static func take(_ pool: CVPixelBufferPool) throws -> CVPixelBuffer {
        var b: CVPixelBuffer?
        let status = CVPixelBufferPoolCreatePixelBuffer(nil, pool, &b)
        guard let b else { throw MediaError(what: "拿不到画面缓冲", status: status) }
        return b
    }

    /// crop 是没转之前的画面里的一块。output 的宽高是转正以后的。
    func shape(_ source: CVPixelBuffer, crop: UnitRect, turn: Turn, into output: CVPixelBuffer) throws {
        if turn == .none {
            middlePool = nil // 转回来以后用不着了，1080p 一张 3 MB，直播扩展里舍不得留
            return try scale(source, crop: crop, into: output)
        }
        let w = CVPixelBufferGetWidth(output), h = CVPixelBufferGetHeight(output)
        let mw = turn.swapsSides ? h : w, mh = turn.swapsSides ? w : h
        if middlePool?.width != mw || middlePool?.height != mh { middlePool = Pool(mw, mh) }
        let middle = try middlePool!.next()
        try scale(source, crop: crop, into: middle)
        try rotate(middle, turn, into: output)
    }

    private func scale(_ source: CVPixelBuffer, crop: UnitRect, into output: CVPixelBuffer) throws {
        guard #available(iOS 16.0, *) else { return try Self.scaleOnCPU(source, crop: crop, into: output) }
        Self.setAperture(source, crop)
        try sessions().scale(source, into: output)
    }

    @available(iOS 16.0, *)
    private func sessions() throws -> SystemSessions {
        if let s = system as? SystemSessions { return s }
        let s = try SystemSessions()
        system = s
        return s
    }

    @available(iOS 16.0, *)
    private final class SystemSessions {
        private let transfer: VTPixelTransferSession
        private let rotation: VTPixelRotationSession

        init() throws {
            var t: VTPixelTransferSession?
            try MediaError.check(VTPixelTransferSessionCreate(allocator: nil, pixelTransferSessionOut: &t), "建不起来画面转换")
            var r: VTPixelRotationSession?
            try MediaError.check(VTPixelRotationSessionCreate(nil, &r), "建不起来画面旋转")
            transfer = t!
            rotation = r!
            let props: [CFString: Any] = [
                kVTPixelTransferPropertyKey_ScalingMode: kVTScalingMode_CropSourceToCleanAperture,
                kVTPixelTransferPropertyKey_DestinationYCbCrMatrix: kCVImageBufferYCbCrMatrix_ITU_R_709_2,
                kVTPixelTransferPropertyKey_RealTime: true,
            ]
            for (k, v) in props { VTSessionSetProperty(transfer, key: k, value: v as CFTypeRef) }
        }

        deinit {
            VTPixelTransferSessionInvalidate(transfer)
            VTPixelRotationSessionInvalidate(rotation)
        }

        func scale(_ source: CVPixelBuffer, into output: CVPixelBuffer) throws {
            try MediaError.check(VTPixelTransferSessionTransferImage(transfer, from: source, to: output), "画面缩放失败")
        }

        func rotate(_ source: CVPixelBuffer, _ turn: Turn, into output: CVPixelBuffer) throws {
            let value = turn == .cw90 ? kVTRotation_CW90 : turn == .half ? kVTRotation_180 : kVTRotation_CCW90
            VTSessionSetProperty(rotation, key: kVTPixelRotationPropertyKey_Rotation, value: value)
            try MediaError.check(VTPixelRotationSessionRotateImage(rotation, source, output), "画面旋转失败")
        }
    }

    /// 被裁的边往里缩 1 个像素，免得把黑边的颜色带进来。返回缓冲里的像素范围。
    private static func pixels(_ b: CVPixelBuffer, _ c: UnitRect) -> (x0: Double, y0: Double, x1: Double, y1: Double) {
        let w = Double(CVPixelBufferGetWidth(b)), h = Double(CVPixelBufferGetHeight(b))
        return (c.x0 > 0 ? (c.x0 * w).rounded() + 1 : 0, c.y0 > 0 ? (c.y0 * h).rounded() + 1 : 0,
                c.x1 < 1 ? (c.x1 * w).rounded() - 1 : w, c.y1 < 1 ? (c.y1 * h).rounded() - 1 : h)
    }

    /// iOS 15 没有系统的转换接口：用 vImage 缩放两个平面，全范围的顺手压到限定范围。
    static func scaleOnCPU(_ source: CVPixelBuffer, crop: UnitRect, into output: CVPixelBuffer) throws {
        let type = CVPixelBufferGetPixelFormatType(source)
        let full = type == kCVPixelFormatType_420YpCbCr8BiPlanarFullRange
        guard full || type == outputFormat else { throw MediaError(what: "这个系统版本处理不了的画面格式", status: OSStatus(bitPattern: type)) }
        CVPixelBufferLockBaseAddress(source, .readOnly)
        CVPixelBufferLockBaseAddress(output, [])
        defer {
            CVPixelBufferUnlockBaseAddress(output, [])
            CVPixelBufferUnlockBaseAddress(source, .readOnly)
        }
        let p = pixels(source, crop)
        for plane in 0..<2 {
            // 色度平面宽高各一半，每个点 2 字节
            let shift = plane
            let x0 = Int(p.x0) & ~1, y0 = Int(p.y0) & ~1
            let w = max(2, Int(p.x1) - x0) >> shift, h = max(2, Int(p.y1) - y0) >> shift
            let stride = CVPixelBufferGetBytesPerRowOfPlane(source, plane)
            var s = vImage_Buffer(data: CVPixelBufferGetBaseAddressOfPlane(source, plane)! + (y0 >> shift) * stride + x0,
                                  height: vImagePixelCount(h), width: vImagePixelCount(w), rowBytes: stride)
            var d = plane == 0 ? wholePlane(output, 0) : wholePlane(output, 1)
            var e = plane == 0 ? vImageScale_Planar8(&s, &d, nil, vImage_Flags(kvImageNoFlags))
                : vImageScale_CbCr8(&s, &d, nil, vImage_Flags(kvImageNoFlags))
            if e == kvImageNoError, full {
                let table: [UInt8] = (0..<256).map { v -> UInt8 in
                    let x = Double(v)
                    let y: Double = plane == 0 ? 16 + x * 219 / 255 : 128 + (x - 128) * 224 / 255
                    return UInt8(y.rounded())
                }
                d.width = vImagePixelCount(CVPixelBufferGetWidthOfPlane(output, plane) * (plane + 1))
                e = vImageTableLookUp_Planar8(&d, &d, table, vImage_Flags(kvImageNoFlags))
            }
            guard e == kvImageNoError else { throw MediaError(what: "画面缩放失败", status: OSStatus(e)) }
        }
    }

    private static func wholePlane(_ b: CVPixelBuffer, _ plane: Int) -> vImage_Buffer {
        vImage_Buffer(data: CVPixelBufferGetBaseAddressOfPlane(b, plane), height: vImagePixelCount(CVPixelBufferGetHeightOfPlane(b, plane)),
                      width: vImagePixelCount(CVPixelBufferGetWidthOfPlane(b, plane)), rowBytes: CVPixelBufferGetBytesPerRowOfPlane(b, plane))
    }

    /// 用「有效区域」告诉系统只取哪一块。
    private static func setAperture(_ b: CVPixelBuffer, _ c: UnitRect) {
        let w = Double(CVPixelBufferGetWidth(b)), h = Double(CVPixelBufferGetHeight(b))
        let (x0, y0, x1, y1) = pixels(b, c)
        let dict: [CFString: Any] = [
            kCVImageBufferCleanApertureWidthKey: max(2, x1 - x0),
            kCVImageBufferCleanApertureHeightKey: max(2, y1 - y0),
            kCVImageBufferCleanApertureHorizontalOffsetKey: (x0 + x1 - w) / 2,
            kCVImageBufferCleanApertureVerticalOffsetKey: (y0 + y1 - h) / 2,
        ]
        CVBufferSetAttachment(b, kCVImageBufferCleanApertureKey, dict as CFDictionary, .shouldNotPropagate)
    }

    private func rotate(_ source: CVPixelBuffer, _ turn: Turn, into output: CVPixelBuffer) throws {
        guard #available(iOS 16.0, *) else { return try Self.rotateOnCPU(source, turn, into: output) }
        try sessions().rotate(source, turn, into: output)
    }

    /// iOS 15 没有系统的旋转接口，用 vImage 转两个平面。
    static func rotateOnCPU(_ source: CVPixelBuffer, _ turn: Turn, into output: CVPixelBuffer) throws {
        CVPixelBufferLockBaseAddress(source, .readOnly)
        CVPixelBufferLockBaseAddress(output, [])
        defer {
            CVPixelBufferUnlockBaseAddress(output, [])
            CVPixelBufferUnlockBaseAddress(source, .readOnly)
        }
        let k = UInt8(turn == .cw90 ? kRotate90DegreesClockwise : turn == .half ? kRotate180DegreesClockwise : kRotate270DegreesClockwise)
        for plane in 0..<2 {
            var s = wholePlane(source, plane), d = wholePlane(output, plane)
            let e = plane == 0 ? vImageRotate90_Planar8(&s, &d, k, 0, vImage_Flags(kvImageNoFlags))
                : vImageRotate90_Planar16U(&s, &d, k, 0, vImage_Flags(kvImageNoFlags))
            guard e == kvImageNoError else { throw MediaError(what: "画面旋转失败", status: OSStatus(e)) }
        }
    }

    // MARK: 亮度剖面

    /// 量 area 这一块（没转之前的画面里）每列、每行的亮度，结果按转正以后的方向排。
    func profile(_ source: CVPixelBuffer, area: UnitRect, turn: Turn) throws -> LumaProfile? {
        if let p = Self.read(source, area) { return Self.turned(p, turn) }
        // 系统压缩过的格式 CPU 读不了：缩一张小的来量
        let w = Double(CVPixelBufferGetWidth(source)) * area.width, h = Double(CVPixelBufferGetHeight(source)) * area.height
        let k = min(1, 640 / max(w, h, 1))
        let pw = max(16, Int(w * k) & ~1), ph = max(16, Int(h * k) & ~1)
        if probePool?.width != pw || probePool?.height != ph { probePool = Pool(pw, ph) }
        let small = try probePool!.next()
        try scale(source, crop: area, into: small)
        return Self.read(small, .full).map { Self.turned($0, turn) }
    }

    static func turned(_ p: LumaProfile, _ t: Turn) -> LumaProfile {
        func r(_ a: [Int]) -> [Int] { a.reversed() }
        switch t {
        case .none: return p
        case .half: return LumaProfile(colMax: r(p.colMax), colMin: r(p.colMin), rowMax: r(p.rowMax), rowMin: r(p.rowMin))
        case .cw90: return LumaProfile(colMax: r(p.rowMax), colMin: r(p.rowMin), rowMax: p.colMax, rowMin: p.colMin)
        case .cw270: return LumaProfile(colMax: p.rowMax, colMin: p.rowMin, rowMax: r(p.colMax), rowMin: r(p.colMin))
        }
    }

    private static func read(_ b: CVPixelBuffer, _ area: UnitRect) -> LumaProfile? {
        let full: Bool, bgra: Bool
        switch CVPixelBufferGetPixelFormatType(b) {
        case kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange: (full, bgra) = (false, false)
        case kCVPixelFormatType_420YpCbCr8BiPlanarFullRange: (full, bgra) = (true, false)
        case kCVPixelFormatType_32BGRA: (full, bgra) = (true, true)
        default: return nil
        }
        guard CVPixelBufferLockBaseAddress(b, .readOnly) == kCVReturnSuccess else { return nil }
        defer { CVPixelBufferUnlockBaseAddress(b, .readOnly) }
        guard let base = bgra ? CVPixelBufferGetBaseAddress(b) : CVPixelBufferGetBaseAddressOfPlane(b, 0) else { return nil }
        let stride = bgra ? CVPixelBufferGetBytesPerRow(b) : CVPixelBufferGetBytesPerRowOfPlane(b, 0)
        let bw = CVPixelBufferGetWidth(b), bh = CVPixelBufferGetHeight(b)
        let x0 = Int(area.x0 * Double(bw)), y0 = Int(area.y0 * Double(bh))
        let w = min(bw - x0, Int((area.width * Double(bw)).rounded())), h = min(bh - y0, Int((area.height * Double(bh)).rounded()))
        guard w >= 16, h >= 16 else { return nil }
        let px = base.assumingMemoryBound(to: UInt8.self)
        func luma(_ x: Int, _ y: Int) -> Int {
            if bgra {
                let p = px + (y0 + y) * stride + (x0 + x) * 4
                return (Int(p[0]) * 114 + Int(p[1]) * 587 + Int(p[2]) * 299 + 500) / 1000
            }
            let v = Int(px[(y0 + y) * stride + x0 + x])
            return full ? v : max(0, min(255, ((v - 16) * 255 + 109) / 219))
        }
        func points(_ n: Int) -> [Int] {
            (0..<LumaProfile.samples).map {
                let s = LumaProfile.edgeSkip + (Double($0) + 0.5) / Double(LumaProfile.samples) * (1 - 2 * LumaProfile.edgeSkip)
                return min(n - 1, Int(s * Double(n)))
            }
        }
        var p = LumaProfile(colMax: .init(repeating: 0, count: w), colMin: .init(repeating: 255, count: w),
                            rowMax: .init(repeating: 0, count: h), rowMin: .init(repeating: 255, count: h))
        for y in points(h) {
            for x in 0..<w {
                let v = luma(x, y)
                if v > p.colMax[x] { p.colMax[x] = v }
                if v < p.colMin[x] { p.colMin[x] = v }
            }
        }
        let xs = points(w)
        for y in 0..<h {
            var mx = 0, mn = 255
            for x in xs {
                let v = luma(x, y)
                if v > mx { mx = v }
                if v < mn { mn = v }
            }
            p.rowMax[y] = mx
            p.rowMin[y] = mn
        }
        return p
    }
}
