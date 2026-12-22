package com.jinyule.mirror.receiver;

import android.content.Intent;
import android.content.pm.ApplicationInfo;

/**
 * 等待页是导出的启动页，任何应用都能给它发 Intent。联调用的 extra 只在可调试（debug）构建里处理，
 * release 构建先判 debug、不读 Intent 里的任何内容（和手机端 TestExtras 同一个口径）。
 */
final class DebugExtras {
    /**
     * 强制显示首次引导版等待页（A18 第一次那一版，含屏保提示两行），不清数据：
     * {@code am start -n com.jinyule.mirror.receiver/.MainActivity --ez debug_first_guide true}。
     * 再发一次不带这个 extra 的启动（或 false）恢复按记录显示。
     */
    static final String EXTRA_FIRST_GUIDE = "debug_first_guide";

    /**
     * 假装读不到解码器清单（{@link MediaCheck}，第 58 节）：{@code adb shell setprop debug.mirror.media stuck} 后重新打开镜投，
     * 就一直读不到，改成 0 后马上读到；写数字 N 则晚 N 秒读到。测完设回 0。
     */
    static final String PROP_MEDIA = "debug.mirror.media";
    static final String MEDIA_STUCK = "stuck";

    private DebugExtras() {}

    /** 读清单前先等多少毫秒：0 = 不等，-1 = 一直等。release 构建恒为 0。 */
    static long mediaDelayMs(int appInfoFlags, String prop) {
        if ((appInfoFlags & ApplicationInfo.FLAG_DEBUGGABLE) == 0 || prop == null) return 0;
        String p = prop.trim();
        if (MEDIA_STUCK.equals(p)) return -1;
        try {
            return p.isEmpty() ? 0 : Math.max(0, Long.parseLong(p)) * 1000L;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** @param appInfoFlags {@code getApplicationInfo().flags} */
    static boolean forceFirstGuide(int appInfoFlags, Intent intent) {
        if ((appInfoFlags & ApplicationInfo.FLAG_DEBUGGABLE) == 0 || intent == null) return false;
        return intent.getBooleanExtra(EXTRA_FIRST_GUIDE, false);
    }
}
