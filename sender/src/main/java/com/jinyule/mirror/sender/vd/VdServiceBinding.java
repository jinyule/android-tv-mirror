package com.jinyule.mirror.sender.vd;

/**
 * 拿到 {@link IVdService} 的一条路（Shizuku UserService 或镜投助手）。两条路最后都落到同一个 IVdService，
 * 上层的投屏状态机、重绑计数（§12.5）不分叉（BEHAVIOR 增补稿 §2 末条）。
 */
public interface VdServiceBinding {
    /** 开始绑定（立即返回，结果经 Callback；断开只回调一次）。 */
    void bind(VdServiceConnector.Callback cb, IVdCallback vdCallback) throws VdError.VdException;

    /** 解绑：Shizuku 路径让服务进程退出；镜投助手只收尾这次投屏，进程留着（常驻）。不再回调。 */
    void unbind();

    /** 拿到的是乐观恢复中暂用的镜投助手，而它至今没确认过（Shizuku 路径恒为假）。 */
    default boolean unconfirmedLoss() {
        return false;
    }
}
