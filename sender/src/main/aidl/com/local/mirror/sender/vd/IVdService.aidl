package com.local.mirror.sender.vd;

import com.local.mirror.sender.vd.IVdCallback;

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
     * （重绑后恢复）且移成功时不再 startActivity，保留 App 原来的页面。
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

    /** Shizuku 约定的销毁事务（16777115 = FIRST_CALL_TRANSACTION + 16777114）：收尾后退出进程。 */
    void destroy() = 16777114;
}
