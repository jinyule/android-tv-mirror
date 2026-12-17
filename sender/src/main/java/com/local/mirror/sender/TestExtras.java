package com.local.mirror.sender;

import android.content.pm.ApplicationInfo;

/**
 * MainActivity 是导出的启动页，任何应用都能给它发 Intent。adb 联调用的 extra（stop/autostart/host/mode/res/
 * fit/autocrop）只在可调试（debug）构建里处理，release 构建一律忽略。
 */
final class TestExtras {
    private TestExtras() {
    }

    /** @param appInfoFlags {@code getApplicationInfo().flags} */
    static boolean enabled(int appInfoFlags) {
        return (appInfoFlags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    }
}
