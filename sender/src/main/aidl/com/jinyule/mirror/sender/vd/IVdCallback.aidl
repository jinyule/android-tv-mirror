package com.jinyule.mirror.sender.vd;

/** shell 进程 → App 进程的通知（单向，不阻塞 shell 侧）。 */
oneway interface IVdCallback {
    /** 虚拟屏的逻辑尺寸或旋转变了（例如 App 把屏转成竖屏）。rotation 是 Surface.ROTATION_*。 */
    void onDisplayChanged(int displayId, int width, int height, int rotation, int densityDpi, boolean on) = 1;

    void onAppChanged(String packageName, int location, int playback) = 3;

    /** 音频采集停了（出错，或策略被系统撤销）。code 是 VdError 的错误码。 */
    void onAudioStopped(int generation, int code, String message) = 2;
}
