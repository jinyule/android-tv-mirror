import CoreMedia
import MirrorKit
import MirrorMedia
import ReplayKit

/// 系统直播扩展的入口（iOS 15～26 走这条路）。骨架，实现由媒体部分补上。
final class SampleHandler: RPBroadcastSampleHandler {
    override func broadcastStarted(withSetupInfo setupInfo: [String: NSObject]?) {}

    override func broadcastFinished() {}

    override func processSampleBuffer(_ sampleBuffer: CMSampleBuffer, with type: RPSampleBufferType) {}
}
