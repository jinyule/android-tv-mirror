package com.local.mirror.sender;

import android.content.pm.ApplicationInfo;
import android.content.res.Configuration;

import java.util.Locale;

/**
 * MainActivity 是导出的启动页，任何应用都能给它发 Intent。adb 联调用的 extra（stop/autostart/host/mode/res/
 * fit/autocrop/switch/theme）只在可调试（debug）构建里处理，release 构建一律忽略。
 */
final class TestExtras {
    /** 启动覆盖主题的 extra 键：{@code --es theme day|night|system}（仅 debug 生效，不改系统设置）。 */
    static final String EXTRA_THEME = "theme";

    private TestExtras() {
    }

    /** @param appInfoFlags {@code getApplicationInfo().flags} */
    static boolean enabled(int appInfoFlags) {
        return (appInfoFlags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    }

    /**
     * 解析 {@link #EXTRA_THEME}：debug 构建里 {@code "night"} 返回 {@link Configuration#UI_MODE_NIGHT_YES}，
     * {@code "day"} 返回 {@link Configuration#UI_MODE_NIGHT_NO}，{@code "system"} / {@code "default"} 返回 {@code 0}
     * （恢复跟随系统）；其余取值或 release 构建一律返回 {@code -1}（忽略）。
     */
    static int parseThemeOverride(int appInfoFlags, String value) {
        if (!enabled(appInfoFlags) || value == null) return -1;
        switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "night":
                return Configuration.UI_MODE_NIGHT_YES;
            case "day":
                return Configuration.UI_MODE_NIGHT_NO;
            case "system":
            case "default":
                return 0;
            default:
                return -1;
        }
    }

    /** 仅替换 {@link Configuration#uiMode} 中的夜间位，保留其他位（例如 {@code UI_MODE_TYPE_*}）。 */
    static int applyNightMode(int baseUiMode, int nightMode) {
        return (baseUiMode & ~Configuration.UI_MODE_NIGHT_MASK)
                | (nightMode & Configuration.UI_MODE_NIGHT_MASK);
    }

    /** 构造只覆盖 uiMode 夜间位的 delta {@link Configuration}，不冻住字号缩放、屏幕尺寸等其他系统配置。 */
    static Configuration themeOverrideConfig(int nightMode) {
        Configuration override = new Configuration();
        override.fontScale = 0f;
        override.uiMode = applyNightMode(0, nightMode);
        return override;
    }
}
