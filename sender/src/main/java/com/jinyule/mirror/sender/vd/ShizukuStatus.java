package com.jinyule.mirror.sender.vd;

/** Shizuku 可用性和引导（WP-V-design.md 第 7 节）。 */
public enum ShizukuStatus {
    UNSUPPORTED_ANDROID("系统低于 Android 11，不支持虚拟屏模式"),
    NOT_INSTALLED("没有安装 Shizuku：请先安装 Shizuku"),
    NOT_RUNNING("Shizuku 没有启动：打开开发者选项里的「无线调试」，再到 Shizuku 里点「启动」（手机每次重启后都要重新启动一次）"),
    CONNECTING("正在连接 Shizuku…"),
    SERVER_TOO_OLD("Shizuku 版本太旧，请升级到最新版"),
    NEED_PERMISSION("需要允许镜投使用 Shizuku"),
    PERMISSION_DENIED("已拒绝镜投使用 Shizuku：请到 Shizuku 的「应用管理」里打开镜投"),
    READY("Shizuku 已就绪");

    /** 虚拟屏模式需要的最低系统版本（Android 11，无线调试启动 Shizuku 从这一版开始）。 */
    public static final int MIN_SDK = 30;
    /** 支持的最低 Shizuku 服务端版本（attachApplication 的 v13 握手）。 */
    public static final int MIN_SERVER_VERSION = 11;

    public static final int ATTACH_PENDING = 0;
    public static final int ATTACH_OK = 1;
    public static final int ATTACH_FAILED = -1;

    public final String hint;

    ShizukuStatus(String hint) { this.hint = hint; }
    public boolean ready() { return this == READY; }

    /** attach 为握手状态，serverVersion 来自 bindApplication（未知为 -1）。denyForever 表示拒绝且不再询问。 */
    public static ShizukuStatus classify(int sdk, boolean installed, boolean binderAlive, int attach,
                                         int serverVersion, boolean granted, boolean denyForever) {
        if (sdk < MIN_SDK) return UNSUPPORTED_ANDROID;
        // 收到 binder 说明服务端在跑（也可能是 Sui 这类不带管理器 App 的实现），不再看 installed
        if (!binderAlive) return installed ? NOT_RUNNING : NOT_INSTALLED;
        if (attach == ATTACH_PENDING) return CONNECTING;
        if (attach == ATTACH_FAILED || serverVersion < MIN_SERVER_VERSION) return SERVER_TOO_OLD;
        if (granted) return READY;
        return denyForever ? PERMISSION_DENIED : NEED_PERMISSION;
    }
}
