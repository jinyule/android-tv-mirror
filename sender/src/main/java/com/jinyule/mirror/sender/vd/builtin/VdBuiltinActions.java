package com.jinyule.mirror.sender.vd.builtin;

/**
 * 内置配对和助手操作（IMPL-SPEC §12.10.13）。界面通过 {@link VdBuiltin#get} 取得，主线程调用后立即返回。
 * Listener 和 Done 都回到主线程，登记时投递当前快照。界面按快照更新，Done 只决定提示。
 */
public interface VdBuiltinActions {
    interface Listener { void onSnapshot(VdBuiltinSnapshot snapshot); }

    interface Done {
        void onDone(Result result);

        /** 解除配对可逐项说明，旧调用方仍只关心是否全部完成。 */
        default void onUnpaired(java.util.Set<UnpairIssue> issues) {
            onDone(issues.isEmpty() ? Result.OK : Result.PARTIAL);
        }
    }

    enum UnpairIssue { EXPIRY, SECURE_SETTINGS, BATTERY, ACCESSIBILITY, STORAGE, STOP, LOCAL_FAILED, LOCAL_UNKNOWN }

    enum Result {
        OK,
        DEFAULTED,   // 已验证恢复系统默认，不能声称恢复了历史自定义值
        UNCHANGED,   // 已是目标值，没有写入
        UNVERIFIED,  // 读到了值，无法确认是本次写入
        READ_FAILED, SAVE_FAILED, PARTIAL, NOT_READY, REFUSED, FAILED
    }

    enum Trigger { FOREGROUND, PICK_APP, START_CAST, SETUP, USER_RETRY, ENVIRONMENT_CHANGED }

    VdBuiltinSnapshot snapshot();
    void addListener(Listener l);
    void removeListener(Listener l);

    /** 幂等。环境变化、设置、重试及开始投屏可清失败重来。能自动打开无线调试时由引擎处理。 */
    void prepare(Trigger why);
    /** 投屏中的确认和停止投屏由界面负责。手动停止结果也随快照发布。 */
    void stopHelper(Done done);

    /** 先记录开关意愿，再经助手处理安全设置授权和电池白名单，未完成部分就绪后补做。 */
    void setAutoPrepare(boolean on, Done done);
    /** 开启须先获用户确认。经助手保存原值、写 0 并核实；关闭按归属和原值补偿。 */
    void setNoExpiry(boolean on, Done done);
    /** 助手没运行时保留上次读数。 */
    void refreshNoExpiry();
    void setSilentRenew(boolean on);

    /**
     * 界面先停投屏。封住配对后准备助手（最多 15 秒）、恢复超时和授权、停助手，再清本机钥匙和记录。
     * 即使前面失败也尝试清本机；有未完成或未确认项时报告 PARTIAL。
     */
    void unpair(Done done);

    /** 通知权限由界面先检查。会话进度见 pairSession / pairError，成功后引擎触发 SETUP。 */
    void beginPairing();
    /** 仅重置填码的 10 分钟滑动窗口，不延长扫码时限。 */
    void touchPairing();
    /** 放弃配对，扫码模式同时撤电视码和 N11。 */
    void endPairing();
    /** 手动填码，port 可空。 */
    void submitPairingCode(String code, Integer port);

    /** 电视信息取自发现应答或 HELLO_ACK，本机信息与 HELLO 同源。phoneId 仅用来认同一手机。 */
    final class QrTarget {
        public final String host;
        public final int port;
        public final String tvName, tvId, phoneName, phoneId;

        public QrTarget(String host, int port, String tvName, String tvId, String phoneName, String phoneId) {
            if (host == null || host.isEmpty()) throw new IllegalArgumentException("host 为空");
            if (port <= 0 || port > 65535) throw new IllegalArgumentException("port 不对：" + port);
            if (phoneId == null || phoneId.isEmpty()) throw new IllegalArgumentException("phoneId 为空");
            this.host = host;
            this.port = port;
            this.tvName = tvName == null ? "" : tvName;
            this.tvId = tvId == null ? "" : tvId;
            this.phoneName = phoneName == null ? "" : phoneName;
            this.phoneId = phoneId;
        }

        @Override
        public String toString() {
            return "QrTarget{" + host + ":" + port + ", tv=" + tvName + "}";
        }
    }

    /**
     * 每次换新服务名和密码，先结束旧会话。立即发布 QR / TV_PENDING，电视确认显示后才进 WAITING，
     * 界面再进画中画并跳设置。失败进 ERROR（DESIGN-qr-pairing §3.1）。
     */
    default void beginQrPairing(QrTarget target) {}
    /** 撤电视码和 N11 后开填码会话。跳转由界面决定。 */
    default void switchToCodePairing() {}
    /** N11「我已扫码」只在 WAITING 时触发立即发现。 */
    default void kickQrPairing() {}
    /** 只记录小窗状态，不改流程。 */
    default void setQrPip(boolean inPip) {}
}
