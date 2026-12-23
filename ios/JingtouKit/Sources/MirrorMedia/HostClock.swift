import CoreMedia
import Foundation
#if os(iOS)
import os
#endif

/// 主机时钟（mach），和安卓 System.nanoTime() 同义；系统给的画面、声音时间戳也在这个时钟上。
public enum HostClock {
    public static func nowNs() -> Int64 { Int64(clock_gettime_nsec_np(CLOCK_UPTIME_RAW)) }
    public static func nowUs() -> Int64 { nowNs() / 1000 }

    /// 采样自带的时刻；没有或者离谱（差一秒以上）时用现在。
    static func ns(_ t: CMTime, now: Int64) -> Int64 {
        guard t.isNumeric else { return now }
        let v = CMTimeConvertScale(t, timescale: 1_000_000_000, method: .default).value
        return abs(v - now) > 1_000_000_000 ? now : v
    }
}

enum ProcessLoad {
    /// 离系统给这个进程的内存上限还有多少；Mac 上没有这个概念，返回 nil。
    static func freeMemory() -> Int? {
        #if os(iOS)
        let n = os_proc_available_memory()
        return n > 0 ? Int(n) : nil
        #else
        return nil
        #endif
    }

    /// 系统用来判上限的那个数（phys_footprint）。
    static func footprint() -> Int {
        var info = task_vm_info_data_t()
        var count = mach_msg_type_number_t(MemoryLayout<task_vm_info_data_t>.size / MemoryLayout<integer_t>.size)
        let r = withUnsafeMutablePointer(to: &info) {
            $0.withMemoryRebound(to: integer_t.self, capacity: Int(count)) {
                task_info(mach_task_self_, task_flavor_t(TASK_VM_INFO), $0, &count)
            }
        }
        return r == KERN_SUCCESS ? Int(info.phys_footprint) : 0
    }
}
