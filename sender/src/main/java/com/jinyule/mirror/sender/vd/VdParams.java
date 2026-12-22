// 部分写法参照 scrcpy v5.1（Copyright (C) 2018 Genymobile，Copyright (C) 2018-2026 Romain Vimont，Apache-2.0）
// https://github.com/Genymobile/scrcpy/tree/v5.1 的 server/src/main/java/com/genymobile/scrcpy/video/NewDisplayCapture.java（scaleDpi），按镜投需要重新编写、有修改；详见仓库根目录 THIRD_PARTY_NOTICES.md。
package com.jinyule.mirror.sender.vd;

/**
 * 虚拟屏参数（WP-V-design.md 第 4 节），纯逻辑。
 *
 * <p>固定横屏、不带 ROTATES_WITH_CONTENT：App 把逻辑屏转成竖屏时，系统（LogicalDisplay.configureDisplayLocked）
 * 把内容正着等比放进横屏 Surface、左右补黑边，编码管线不用做旋转。不带 SHOULD_SHOW_SYSTEM_DECORATIONS：
 * OriginOS 不会在虚拟屏上放副屏桌面盖住 App。
 */
public final class VdParams {
    // DisplayManager.VIRTUAL_DISPLAY_FLAG_*（后几个是隐藏常量，按 AOSP 取值）
    public static final int FLAG_PUBLIC = 1;
    public static final int FLAG_PRESENTATION = 1 << 1;
    public static final int FLAG_SECURE = 1 << 2;
    public static final int FLAG_OWN_CONTENT_ONLY = 1 << 3;
    public static final int FLAG_AUTO_MIRROR = 1 << 4;
    public static final int FLAG_SUPPORTS_TOUCH = 1 << 6;
    public static final int FLAG_ROTATES_WITH_CONTENT = 1 << 7;
    public static final int FLAG_DESTROY_CONTENT_ON_REMOVAL = 1 << 8;
    public static final int FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS = 1 << 9;
    public static final int FLAG_TRUSTED = 1 << 10;
    public static final int FLAG_OWN_DISPLAY_GROUP = 1 << 11;
    public static final int FLAG_ALWAYS_UNLOCKED = 1 << 12;
    public static final int FLAG_TOUCH_FEEDBACK_DISABLED = 1 << 13;
    public static final int FLAG_OWN_FOCUS = 1 << 14;
    public static final int FLAG_DEVICE_DISPLAY_GROUP = 1 << 15;

    /** 可信屏（TRUSTED / ALWAYS_UNLOCKED，锁屏不停）从 Android 13 起。 */
    public static final int TRUSTED_SDK = 33;
    /** OWN_FOCUS / DEVICE_DISPLAY_GROUP 从 Android 14 起。 */
    public static final int OWN_FOCUS_SDK = 34;
    public static final int MIN_DPI = 160;
    public static final int MAX_DPI = 480;
    /** 电视没给框时的缺省（与 VideoPipeline.DEFAULT_BOX_* 一致）。 */
    public static final int DEFAULT_LONG = 1920;
    public static final int DEFAULT_SHORT = 1080;

    public final int width;
    public final int height;
    public final int dpi;
    public final int flags;

    public VdParams(int width, int height, int dpi, int flags) {
        this.width = width;
        this.height = height;
        this.dpi = dpi;
        this.flags = flags;
    }

    /**
     * @param boxLong, boxShort 电视的编码框（HELLO_ACK maxSize），≤0 时用 1920×1080
     * @param mainW, mainH      手机主屏的物理尺寸（任意方向）
     * @param mainDpi           手机主屏 densityDpi
     */
    public static VdParams forTv(int boxLong, int boxShort, int mainW, int mainH, int mainDpi, int sdk) {
        int[] size = size(boxLong, boxShort);
        int dpi = scaleDpi(mainDpi, Math.max(mainW, mainH), Math.max(size[0], size[1]));
        return new VdParams(size[0], size[1], dpi, flagsFor(sdk));
    }

    /** 横屏尺寸：长边、短边各向下取 16 的倍数；正好 16:9 的框（1920×1080、1280×720）原样用。 */
    static int[] size(int boxLong, int boxShort) {
        int l = boxLong > 0 ? boxLong : DEFAULT_LONG;
        int s = boxShort > 0 ? boxShort : DEFAULT_SHORT;
        if (s > l) {
            int t = l;
            l = s;
            s = t;
        }
        if (l * 9 == s * 16) return new int[] {l, s};
        return new int[] {Math.max(16, l / 16 * 16), Math.max(16, s / 16 * 16)};
    }

    /** 按长边等比换算主屏密度（scrcpy NewDisplayCapture.scaleDpi 的做法），夹在 [160, 480]。 */
    static int scaleDpi(int mainDpi, int mainLong, int vdLong) {
        if (mainDpi <= 0 || mainLong <= 0) return 240;
        int d = (int) ((long) mainDpi * vdLong / mainLong);
        return Math.max(MIN_DPI, Math.min(MAX_DPI, d));
    }

    public static int flagsFor(int sdk) {
        int f = FLAG_PUBLIC | FLAG_PRESENTATION | FLAG_SUPPORTS_TOUCH | FLAG_OWN_CONTENT_ONLY
                | FLAG_DESTROY_CONTENT_ON_REMOVAL;
        if (sdk >= TRUSTED_SDK) {
            f |= FLAG_TRUSTED | FLAG_OWN_DISPLAY_GROUP | FLAG_ALWAYS_UNLOCKED | FLAG_TOUCH_FEEDBACK_DISABLED;
        }
        if (sdk >= OWN_FOCUS_SDK) f |= FLAG_OWN_FOCUS | FLAG_DEVICE_DISPLAY_GROUP;
        return f;
    }

    /** 这个系统上建的是不是可信屏（不是的话锁屏可能停、焦点和主屏共用）。 */
    public static boolean trusted(int sdk) {
        return sdk >= TRUSTED_SDK;
    }

    private static final String[] FLAG_NAMES = {
            "PUBLIC", "PRESENTATION", "SECURE", "OWN_CONTENT_ONLY", "AUTO_MIRROR", "UNIQUE", "SUPPORTS_TOUCH",
            "ROTATES_WITH_CONTENT", "DESTROY_CONTENT_ON_REMOVAL", "SHOULD_SHOW_SYSTEM_DECORATIONS", "TRUSTED",
            "OWN_DISPLAY_GROUP", "ALWAYS_UNLOCKED", "TOUCH_FEEDBACK_DISABLED", "OWN_FOCUS", "DEVICE_DISPLAY_GROUP"};

    public static String flagsText(int flags) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 32; i++) {
            if ((flags & (1 << i)) == 0) continue;
            if (sb.length() > 0) sb.append('|');
            sb.append(i < FLAG_NAMES.length ? FLAG_NAMES[i] : "1<<" + i);
        }
        return sb.length() == 0 ? "0" : sb.toString();
    }

    @Override
    public String toString() {
        return width + "x" + height + "/" + dpi + "dpi " + flagsText(flags);
    }
}
