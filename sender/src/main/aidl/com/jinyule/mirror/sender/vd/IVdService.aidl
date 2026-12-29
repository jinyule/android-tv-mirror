package com.jinyule.mirror.sender.vd;

import com.jinyule.mirror.sender.vd.IVdCallback;

/**
 * 跑在 Shizuku UserService 进程（shell 身份）里的虚拟屏服务，见 WP-V-design.md 第 3 节。
 * 失败时抛 IllegalStateException，消息带 VdError 错误码（VdError.encode）。
 */
interface IVdService {
    /** 接口版本（VdShellService.VERSION），客户端核对用。 */
    int version() = 1;

    /** 服务进程的 uid（shell 为 2000，root 为 0）。 */
    int uid() = 2;

    /** 登记回调，同时监听本次启动 UserService 的 Shizuku 服务。 */
    void setCallback(IVdCallback cb, IBinder shizukuServer) = 3;

    /** 建虚拟屏并渲染到 surface，返回 displayId。已有虚拟屏时先释放旧的。 */
    int createDisplay(in Surface surface, int width, int height, int densityDpi, int flags) = 4;

    /** 换输出 Surface（null = 暂停输出）并改尺寸。 */
    void setSurface(in Surface surface, int width, int height, int densityDpi) = 5;

    void releaseDisplay() = 6;

    /** 在 shell 侧查包的 uid（App 侧受包可见性限制）。 */
    int resolveUid(String packageName) = 7;

    /**
     * 在虚拟屏上启动该包的启动 Activity，返回启动的组件名。该包已有任务时先移到虚拟屏；reuseExisting 为 true
     * （再投、重绑后恢复）且移成功时不再 startActivity，保留 App 原来的页面。
     */
    String startApp(String packageName, boolean reuseExisting) = 8;

    /** 把虚拟屏上的任务移回主屏，返回移动的任务数。 */
    int moveAppsToMainDisplay() = 9;

    /** 按 uid 回环采集该 App 的声音（手机不外放），PCM 帧写到 sink（管道写端）。 */
    void startAudioCapture(int uid, in ParcelFileDescriptor sink, int generation) = 10;

    void stopAudioCapture() = 11;

    /** 注入到虚拟屏（坐标已是虚拟屏逻辑坐标）。 */
    oneway void injectMotion(in MotionEvent event, int displayId) = 12;

    boolean injectKey(in KeyEvent event) = 13;

    /** 调试用状态文本。 */
    String status() = 14;

    /**
     * 手机上的小预览：把虚拟屏再镜像一份到 surface（shell 有 CAPTURE_VIDEO_OUTPUT），null = 关掉预览。
     * 与编码那一路互不影响。返回是否成功（不支持的系统返回 false）。
     */
    boolean setPreviewSurface(in Surface surface, int width, int height) = 15;

    /** 把主屏上的该 App 任务移回正在投屏的虚拟屏。 */
    void moveToDisplay(String packageName) = 16;

    /** 暂停活跃 App 并把旧任务移回主屏后台，供客户端在启动新 App 前切换采音 UID。 */
    void parkApp(String packageName) = 17;

    /**
     * 镜投助手（内置、常驻）：这次单独投收尾（按 StopPlan 先暂停再释放虚拟屏、撤音频策略），清掉回调，进程留着。
     * Shizuku 路径不用（那边解绑即退出）。
     */
    void endSession() = 18;

    /** IMPL-SPEC §12.10.13 #25：给（true）/ 收回（false）镜投自己的 WRITE_SECURE_SETTINGS。返回是否成功。 */
    boolean setSecureSettingsGrant(boolean grant) = 19;

    /** #25：把镜投加进（true）/ 移出（false）电池优化白名单（cmd deviceidle whitelist +/-）。返回是否成功。 */
    boolean setIdleWhitelist(boolean add) = 20;

    /** #25：读 adb_allowed_connection_time；键不存在返回 null；读不准时抛 IllegalStateException。 */
    String getConnectionTimeout() = 21;

    /** #25：写 adb_allowed_connection_time（null = 删键，恢复系统默认），并读回核对。返回是否成功。 */
    boolean putConnectionTimeout(String value) = 22;

    /** 服务进程的 pid（交接时和调用方 pid 核对，检视 m7）。 */
    int pid() = 23;

    /** #24：打开（true）/ 关掉（false）无线调试（settings put global adb_wifi_enabled 1/0），读回核对。返回是否成功。 */
    boolean setWirelessDebugging(boolean on) = 24;

    /**
     * 镜投助手：开一次投屏会话（集成检视 A5），登记回调并返回会话号。之前的会话先收尾。复检 F8：order 是这次绑定的序号，
     * 比已登记过的旧（迟到的旧绑定）时返回 0，不动当前会话。
     */
    int openSession(IVdCallback cb, long order) = 25;

    /** 收这次会话（同 endSession），会话号不是当前的就不动（旧会话迟到的收尾清不掉下一次投屏）。 */
    void closeSession(int session) = 26;

    /**
     * 复检 F11：给（true）/ 收回（false）WRITE_SECURE_SETTINGS，返回 ShellOps.GRANT_*：0 成功、1 被系统拒绝、2 失败、3 超时。
     */
    int grantSecureSettings(boolean grant) = 27;

    /**
     * 停止投屏（用户 12-20 反馈）：把虚拟屏上的任务移回主屏后台，手机原来的前台不变，返回移动的任务数。
     * 之后释放虚拟屏时这些任务已不在上面，不会被销毁；下次再投时 startApp 把它移回来。
     */
    int moveAppsToMainBackground() = 28;

    /** 按精确的钥匙指纹删掉一条无线调试配对记录（DAY-unpair-clean），成功返回 true。 */
    boolean unpairAdbDevice(String fingerprint) = 29;

    /** 读系统自己的已配对设备列表，每行「指纹<TAB>名称」；读不到返回 null。 */
    String getAdbPairedDevices() = 30;

    /**
     * DAY-a11y-pairing：把镜投自己的无障碍服务加进（true）/ 移出（false）系统已开列表（别的服务不动），读回核对。
     * 返回 ShellOps.A11Y_*：0 成功、1 写了读回不对、2 失败。
     */
    int setOwnAccessibility(boolean on) = 31;

    /** Shizuku 约定的销毁事务（16777115 = FIRST_CALL_TRANSACTION + 16777114）：收尾后退出进程。 */
    void destroy() = 16777114;

    /** 可选扩展：命令成功后的原始读数，字符串 "null" 表示已证实缺键，空引用表示未确认。 */
    String putConnectionTimeoutReadback(String value) = 32;
}
