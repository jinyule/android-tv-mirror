package com.local.mirror.receiver;

import java.io.IOException;
import java.io.InputStream;

/**
 * 视频层管线里的纯逻辑（不依赖 Android，便于 JVM 单测）：管线延迟计算、追帧计数、卡住判定、本地 HTTP 请求解析。
 */
final class VoChecks {
    private VoChecks() {}

    /** TS 的 PTS 是 33 位 90kHz 计数，约 26.5 小时回绕一次；/proc/msp 的显示 PTS（毫秒）跟着回绕。 */
    static final long PTS_WRAP_TICKS = 1L << 33;
    /** 写给播放器的 write 调用持续这么久没返回：播放器不报错地停读（DESIGN：2–3 秒没有进展）。 */
    static final long WRITE_STALL_US = 2500000L;
    /** 播放器创建后这么久仍未就绪（含 mediaserver 调用卡住）。 */
    static final long PREPARE_TIMEOUT_US = 5000000L;
    /** 投给播放器线程的心跳这么久没执行：播放器线程卡在 mediaserver 调用里。 */
    static final long PLAYER_STUCK_US = 3000000L;
    /** 追帧退回：DESIGN "20 秒内第 3 次追帧"。 */
    static final long CATCHUP_WINDOW_US = 20000000L;
    static final int CATCHUP_FALLBACK_COUNT = 3;

    /**
     * 管线延迟 = 已写给播放器的最新帧 − 正在显示的帧（微秒）。
     * dispPtsMs 是 /proc/msp 里的显示 PTS（毫秒，随 TS 的 33 位 PTS 回绕），写出的 PTS 以 baseUs 为 0 点。
     * 两边都换算成 90kHz 节拍按 2^33 取模比较，结果落在 (−回绕周期/2, 回绕周期/2]，长时间投屏回绕后也不会变成巨大值。
     */
    static long pipeLatencyUs(long writtenPtsUs, long baseUs, long dispPtsMs) {
        long writtenTicks = mod((writtenPtsUs - baseUs) * 9 / 100, PTS_WRAP_TICKS);
        long dispTicks = mod(dispPtsMs * 90L, PTS_WRAP_TICKS);
        long d = mod(writtenTicks - dispTicks, PTS_WRAP_TICKS);
        if (d > PTS_WRAP_TICKS / 2) d -= PTS_WRAP_TICKS;
        return d * 100 / 9;
    }

    /** 非负取模（API 21 没有 Math.floorMod）。 */
    private static long mod(long a, long m) {
        long r = a % m;
        return r < 0 ? r + m : r;
    }

    /** "20 秒内第 3 次追帧就退回"的计数器（只在监控线程里用）。 */
    static final class CatchupCounter {
        /** 之前最近的 CATCHUP_FALLBACK_COUNT − 1 次追帧时刻，环形。 */
        private final long[] times = new long[CATCHUP_FALLBACK_COUNT - 1];
        private int idx;
        private int count;

        /** 记一次追帧；返回 true 表示连同这次在 20 秒内已有 3 次，应当退回。 */
        boolean record(long nowUs) {
            boolean full = count >= times.length;
            long oldest = times[idx];
            times[idx] = nowUs;
            idx = (idx + 1) % times.length;
            if (!full) count++;
            return full && nowUs - oldest < CATCHUP_WINDOW_US;
        }
    }

    /** 写给播放器的 write 调用已经持续 writeBeganUs 至今（0 = 当前没在写）：是否算卡住。 */
    static boolean writeStalled(long nowUs, long writeBeganUs) {
        return writeBeganUs != 0 && nowUs - writeBeganUs > WRITE_STALL_US;
    }

    /** 播放器创建后（createStartedUs，0 = 没有在创建的播放器）多久还没就绪：是否超时。 */
    static boolean prepareTimedOut(long nowUs, long createStartedUs, boolean prepared) {
        return createStartedUs != 0 && !prepared && nowUs - createStartedUs > PREPARE_TIMEOUT_US;
    }

    /** 投给播放器线程的心跳（postedUs，0 = 没有待执行的心跳）多久没被执行：是否认为线程卡死。 */
    static boolean playerThreadStuck(long nowUs, long postedUs) {
        return postedUs != 0 && nowUs - postedUs > PLAYER_STUCK_US;
    }

    /** 是否是取流请求：GET/HEAD 且路径和本会话的随机路径完全一致（DESIGN 第 7 节：本地 HTTP 路径带随机串）。 */
    static boolean isStreamRequest(String requestLine, String path) {
        if (requestLine == null) return false;
        String[] parts = requestLine.split(" ");
        if (parts.length != 3) return false;
        if (!"GET".equals(parts[0]) && !"HEAD".equals(parts[0])) return false;
        return parts[1].equals(path) && parts[2].startsWith("HTTP/");
    }

    /** 读 HTTP 请求头（到空行为止），返回请求行；对端没发任何东西就关闭时返回 null；累计超过 maxBytes 抛 IOException。 */
    static String readRequestHead(InputStream in, int maxBytes) throws IOException {
        StringBuilder first = new StringBuilder();
        boolean firstDone = false;
        int lineLen = 0;
        int total = 0;
        while (true) {
            int c = in.read();
            if (c < 0) return firstDone ? first.toString() : null;
            if (++total > maxBytes) throw new IOException("请求头超过 " + maxBytes + " 字节");
            if (c == '\n') {
                if (!firstDone) {
                    firstDone = true;
                } else if (lineLen == 0) {
                    return first.toString();
                }
                lineLen = 0;
                continue;
            }
            if (c == '\r') continue;
            if (!firstDone) first.append((char) c);
            lineLen++;
        }
    }
}
