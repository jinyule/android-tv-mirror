package com.local.mirror.receiver;

import android.content.Intent;
import android.content.pm.ApplicationInfo;

/**
 * 等待页是导出的启动页，任何应用都能给它发 Intent。联调用的 extra 只在可调试（debug）构建里处理，
 * release 构建先判 debug、不读 Intent 里的任何内容（和手机端 TestExtras 同一个口径）。
 */
final class DebugExtras {
    /**
     * 强制显示首次引导版等待页（A18 第一次那一版，含屏保提示两行），不清数据：
     * {@code am start -n com.local.mirror.receiver/.MainActivity --ez debug_first_guide true}。
     * 再发一次不带这个 extra 的启动（或 false）恢复按记录显示。
     */
    static final String EXTRA_FIRST_GUIDE = "debug_first_guide";

    private DebugExtras() {}

    /** @param appInfoFlags {@code getApplicationInfo().flags} */
    static boolean forceFirstGuide(int appInfoFlags, Intent intent) {
        if ((appInfoFlags & ApplicationInfo.FLAG_DEBUGGABLE) == 0 || intent == null) return false;
        return intent.getBooleanExtra(EXTRA_FIRST_GUIDE, false);
    }
}
