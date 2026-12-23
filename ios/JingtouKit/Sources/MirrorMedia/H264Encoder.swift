import CoreMedia
import CoreVideo
import Foundation
import VideoToolbox

struct MediaError: Error, CustomStringConvertible {
    let what: String, status: OSStatus
    var description: String { "\(what)（\(status)）" }
    static func check(_ status: OSStatus, _ what: String) throws {
        if status != noErr { throw MediaError(what: what, status: status) }
    }
}

/// VideoToolbox 硬件 H.264：没有 B 帧，输出 Annex-B，参数集单独给。
final class H264Encoder {
    enum Output {
        case frame(annexB: Data, parameterSets: Data?, key: Bool, ptsUs: Int64)
        case dropped(key: Bool)
        case failed(OSStatus)
    }

    /// 编码器自己的关键帧间隔只兜底，平时由节拍按模式主动要。
    static let fallbackKeySeconds = 10

    private let session: VTCompressionSession
    private let onOutput: (Output) -> Void
    let lowLatencyControl: Bool
    let width: Int, height: Int

    init(width: Int, height: Int, fps: Int, bitrate: Int, mode: CastMode,
         onOutput: @escaping (Output) -> Void) throws {
        self.width = width
        self.height = height
        self.onOutput = onOutput
        // 低延迟码控只用在「跟手」；个别机型建不起来就退回普通实时码控
        var made: VTCompressionSession?
        var low = false
        var status: OSStatus = noErr
        for wantLow in (mode == .lowLatency ? [true, false] : [false]) {
            var spec: [CFString: Any] = [:]
            if #available(iOS 17.4, macOS 10.9, *) {
                spec[kVTVideoEncoderSpecification_RequireHardwareAcceleratedVideoEncoder] = true
            }
            if wantLow { spec[kVTVideoEncoderSpecification_EnableLowLatencyRateControl] = true }
            let attrs: [CFString: Any] = [
                kCVPixelBufferPixelFormatTypeKey: PictureShaper.outputFormat,
                kCVPixelBufferWidthKey: width,
                kCVPixelBufferHeightKey: height,
                kCVPixelBufferIOSurfacePropertiesKey: [CFString: Any](),
            ]
            status = VTCompressionSessionCreate(
                allocator: nil, width: Int32(width), height: Int32(height), codecType: kCMVideoCodecType_H264,
                encoderSpecification: spec as CFDictionary, imageBufferAttributes: attrs as CFDictionary,
                compressedDataAllocator: nil, outputCallback: nil, refcon: nil, compressionSessionOut: &made)
            if status == noErr, made != nil { low = wantLow; break }
            made = nil
        }
        guard let s = made else { throw MediaError(what: "建不起来编码器", status: status) }
        session = s
        lowLatencyControl = low

        set(kVTCompressionPropertyKey_RealTime, true)
        set(kVTCompressionPropertyKey_AllowFrameReordering, false)
        set(kVTCompressionPropertyKey_ProfileLevel, kVTProfileLevel_H264_High_AutoLevel)
        set(kVTCompressionPropertyKey_ExpectedFrameRate, fps)
        set(kVTCompressionPropertyKey_MaxKeyFrameInterval, fps * Self.fallbackKeySeconds)
        set(kVTCompressionPropertyKey_MaxKeyFrameIntervalDuration, Self.fallbackKeySeconds)
        set(kVTCompressionPropertyKey_PrioritizeEncodingSpeedOverQuality, true)
        set(kVTCompressionPropertyKey_ColorPrimaries, kCMFormatDescriptionColorPrimaries_ITU_R_709_2)
        set(kVTCompressionPropertyKey_TransferFunction, kCMFormatDescriptionTransferFunction_ITU_R_709_2)
        set(kVTCompressionPropertyKey_YCbCrMatrix, kCMFormatDescriptionYCbCrMatrix_ITU_R_709_2)
        setBitrate(bitrate)
        try MediaError.check(VTCompressionSessionPrepareToEncodeFrames(s), "编码器准备失败")
    }

    /// 收尾单独做：App 退到后台时系统会收走编码器，这时收尾的调用可能永远不返回，不能让画面队列陪着等。
    deinit {
        let old = Closing(session: session)
        DispatchQueue(label: "镜投.编码器收尾", qos: .userInitiated).async { VTCompressionSessionInvalidate(old.session) }
    }

    private struct Closing: @unchecked Sendable { let session: VTCompressionSession }

    @discardableResult
    private func set(_ key: CFString, _ value: Any) -> OSStatus {
        VTSessionSetProperty(session, key: key, value: value as CFTypeRef)
    }

    func setBitrate(_ bps: Int) {
        set(kVTCompressionPropertyKey_AverageBitRate, bps)
        // 平均码率是软目标，另外限住每秒最多超两成：码率一冲高，声音就会排在画面后面晚到
        if !lowLatencyControl {
            set(kVTCompressionPropertyKey_DataRateLimits, [Double(bps) / 8 * 1.2, 1.0] as CFArray)
        }
    }

    /// 编码器自己的缓冲池，送进去的画面从这里拿，不另占内存。
    var pool: CVPixelBufferPool? { VTCompressionSessionGetPixelBufferPool(session) }

    func encode(_ buffer: CVPixelBuffer, ptsUs: Int64, forceKey: Bool) throws {
        let props = forceKey ? [kVTEncodeFrameOptionKey_ForceKeyFrame: true] as CFDictionary : nil
        let out = onOutput
        let status = VTCompressionSessionEncodeFrame(
            session, imageBuffer: buffer, presentationTimeStamp: CMTime(value: ptsUs, timescale: 1_000_000),
            duration: .invalid, frameProperties: props, infoFlagsOut: nil
        ) { status, flags, sample in
            if status != noErr { return out(.failed(status)) }
            guard !flags.contains(.frameDropped), let sample, let f = AnnexB.convert(sample) else {
                return out(.dropped(key: forceKey))
            }
            out(.frame(annexB: f.data, parameterSets: f.parameterSets, key: f.key, ptsUs: ptsUs))
        }
        try MediaError.check(status, "送编码失败")
    }
}

/// AVCC（长度前缀）转 Annex-B（起始码）。
enum AnnexB {
    static let startCode: [UInt8] = [0, 0, 0, 1]

    static func convert(_ s: CMSampleBuffer) -> (data: Data, parameterSets: Data?, key: Bool)? {
        guard let block = CMSampleBufferGetDataBuffer(s), let format = CMSampleBufferGetFormatDescription(s) else { return nil }
        let info = (CMSampleBufferGetSampleAttachmentsArray(s, createIfNecessary: false) as? [[CFString: Any]])?.first
        let key = !(info?[kCMSampleAttachmentKey_NotSync] as? Bool ?? false)
        let length = CMBlockBufferGetDataLength(block)
        var data = Data(count: length)
        let copied = data.withUnsafeMutableBytes {
            CMBlockBufferCopyDataBytes(block, atOffset: 0, dataLength: length, destination: $0.baseAddress!)
        }
        guard copied == noErr, replaceLengths(&data, lengthSize: 4) else { return nil }
        return (data, key ? parameterSets(format) : nil, key)
    }

    /// 长度前缀正好 4 字节，和起始码一样长，原地改，不用再复制一遍。
    static func replaceLengths(_ d: inout Data, lengthSize: Int) -> Bool {
        guard lengthSize == 4 else { return false }
        return d.withUnsafeMutableBytes { raw -> Bool in
            var i = 0
            while i + 4 <= raw.count {
                let n = Int(raw[i]) << 24 | Int(raw[i + 1]) << 16 | Int(raw[i + 2]) << 8 | Int(raw[i + 3])
                guard n > 0, i + 4 + n <= raw.count else { return false }
                raw[i] = 0; raw[i + 1] = 0; raw[i + 2] = 0; raw[i + 3] = 1
                i += 4 + n
            }
            return i == raw.count && i > 0
        }
    }

    static func parameterSets(_ f: CMFormatDescription) -> Data? {
        var count = 0
        guard CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
            f, parameterSetIndex: 0, parameterSetPointerOut: nil, parameterSetSizeOut: nil,
            parameterSetCountOut: &count, nalUnitHeaderLengthOut: nil) == noErr else { return nil }
        var out = Data()
        for i in 0..<count {
            var p: UnsafePointer<UInt8>?
            var n = 0
            guard CMVideoFormatDescriptionGetH264ParameterSetAtIndex(
                f, parameterSetIndex: i, parameterSetPointerOut: &p, parameterSetSizeOut: &n,
                parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil) == noErr, let p else { return nil }
            out.append(contentsOf: startCode)
            out.append(p, count: n)
        }
        return out
    }
}
