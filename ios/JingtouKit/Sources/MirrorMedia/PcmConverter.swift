import AudioToolbox
import CoreMedia
import Foundation

/// 把系统给的 App 声音（采样率、位宽、大小端、声道都可能不同）转成 48k 立体声 s16le。
final class PcmConverter {
    private var converter: AudioConverterRef?
    private var input = AudioStreamBasicDescription()

    static let output = AudioStreamBasicDescription(
        mSampleRate: Double(AudioBlocker.rate), mFormatID: kAudioFormatLinearPCM,
        mFormatFlags: kAudioFormatFlagIsSignedInteger | kAudioFormatFlagIsPacked,
        mBytesPerPacket: 4, mFramesPerPacket: 1, mBytesPerFrame: 4, mChannelsPerFrame: 2, mBitsPerChannel: 16, mReserved: 0)

    deinit { if let converter { AudioConverterDispose(converter) } }

    private static func same(_ a: AudioStreamBasicDescription, _ b: AudioStreamBasicDescription) -> Bool {
        a.mSampleRate == b.mSampleRate && a.mFormatID == b.mFormatID && a.mFormatFlags == b.mFormatFlags
            && a.mBytesPerFrame == b.mBytesPerFrame && a.mChannelsPerFrame == b.mChannelsPerFrame
            && a.mBitsPerChannel == b.mBitsPerChannel
    }

    func convert(_ sample: CMSampleBuffer) throws -> Data {
        guard let f = CMSampleBufferGetFormatDescription(sample),
              let d = CMAudioFormatDescriptionGetStreamBasicDescription(f)?.pointee,
              d.mFormatID == kAudioFormatLinearPCM else { throw MediaError(what: "认不出的声音格式", status: -1) }
        if converter == nil || !Self.same(d, input) {
            if let converter { AudioConverterDispose(converter) }
            converter = nil
            input = d
            var i = d, o = Self.output
            try MediaError.check(AudioConverterNew(&i, &o, &converter), "声音转换建不起来")
            if d.mChannelsPerFrame == 1 { // 单声道：左右都放同一路
                var map: [Int32] = [0, 0]
                AudioConverterSetProperty(converter!, kAudioConverterChannelMap, 8, &map)
            }
        }
        let frames = CMSampleBufferGetNumSamples(sample)
        guard frames > 0 else { return Data() }

        var size = 0
        CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer(
            sample, bufferListSizeNeededOut: &size, bufferListOut: nil, bufferListSize: 0,
            blockBufferAllocator: nil, blockBufferMemoryAllocator: nil, flags: 0, blockBufferOut: nil)
        let raw = UnsafeMutableRawPointer.allocate(byteCount: max(size, MemoryLayout<AudioBufferList>.size), alignment: 16)
        defer { raw.deallocate() }
        let list = raw.assumingMemoryBound(to: AudioBufferList.self)
        var block: CMBlockBuffer?
        try MediaError.check(CMSampleBufferGetAudioBufferListWithRetainedBlockBuffer(
            sample, bufferListSizeNeededOut: nil, bufferListOut: list, bufferListSize: size, blockBufferAllocator: nil,
            blockBufferMemoryAllocator: nil, flags: kCMSampleBufferFlag_AudioBufferList_Assure16ByteAlignment,
            blockBufferOut: &block), "取不出声音数据")

        final class Feed {
            let list: UnsafeMutablePointer<AudioBufferList>, frames: UInt32
            var used = false
            init(_ l: UnsafeMutablePointer<AudioBufferList>, _ f: UInt32) { list = l; frames = f }
        }
        let feed = Feed(list, UInt32(frames))
        let capacity = Int(Double(frames) * Double(AudioBlocker.rate) / d.mSampleRate) + 256
        var out = Data(count: capacity * 4)
        var packets = UInt32(capacity)
        let status: OSStatus = out.withUnsafeMutableBytes { bytes in
            var o = AudioBufferList(mNumberBuffers: 1, mBuffers: AudioBuffer(
                mNumberChannels: 2, mDataByteSize: UInt32(bytes.count), mData: bytes.baseAddress))
            return AudioConverterFillComplexBuffer(converter!, { _, count, data, _, ref in
                let feed = Unmanaged<Feed>.fromOpaque(ref!).takeUnretainedValue()
                if feed.used { count.pointee = 0; return PcmConverter.noMoreData }
                feed.used = true
                let src = UnsafeMutableAudioBufferListPointer(feed.list), dst = UnsafeMutableAudioBufferListPointer(data)
                for i in 0..<min(src.count, dst.count) { dst[i] = src[i] }
                count.pointee = feed.frames
                return noErr
            }, Unmanaged.passUnretained(feed).toOpaque(), &packets, &o, nil)
        }
        withExtendedLifetime((feed, block)) {}
        if status != noErr && status != Self.noMoreData { throw MediaError(what: "声音转换失败", status: status) }
        return Data(out.prefix(Int(packets) * 4))
    }

    /// 自定的返回值：这次的数据给完了，转换器留着下次接着用。
    private static let noMoreData: OSStatus = 0x6E6D6F72
}
