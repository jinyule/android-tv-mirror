package com.jinyule.mirror.sender;

import com.jinyule.mirror.sender.vd.ShizukuStartWatch;
import com.jinyule.mirror.sender.vd.ShizukuStatus;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.FailCause;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.Grant;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.Helper;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.NoExpiry;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.Pairing;

import java.util.Locale;

/**
 * debug 夹具：{@code --es vd_state V54…V61 [--es vd_reason <变体>]}（IMPL-SPEC §12.10.11、§12.10.13 #30；WP-P1-UI-B）。
 * 只在可调试构建里生效（同 {@link TestExtras}）。首页背景沿用 {@link TestExtras.VdCase} 的一个现有状态（{@link #base}）。
 */
final class VdHelperFixture {
    /** 变体参数（和 UI-A 共用同一个 extra 名）。 */
    static final String EXTRA_REASON = "vd_reason";

    enum Case { V54, V55, V56, V57, V58, V59, V60, V61 }

    final Case kind;
    /** 变体，没给时为空字符串。 */
    final String reason;

    private VdHelperFixture(Case kind, String reason) {
        this.kind = kind;
        this.reason = reason == null ? "" : reason.trim().toLowerCase(Locale.ROOT);
    }

    /** 不是本包负责的状态、或 release 构建，返回 null。 */
    static VdHelperFixture of(int appInfoFlags, String key, String reason) {
        if (!TestExtras.enabled(appInfoFlags) || key == null) return null;
        try {
            return new VdHelperFixture(Case.valueOf(key.trim().toUpperCase(Locale.ROOT)), reason);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** 保存 / 恢复用的键（「V55:stopped」）。 */
    String key() {
        return kind.name() + (reason.isEmpty() ? "" : ":" + reason);
    }

    static VdHelperFixture fromKey(int appInfoFlags, String key) {
        if (key == null) return null;
        int at = key.indexOf(':');
        return of(appInfoFlags, at < 0 ? key : key.substring(0, at), at < 0 ? null : key.substring(at + 1));
    }

    /** 首页背景：V56 是投屏中（V17），V59 是结果卡（V24 的结束原因换成镜投助手版），其余是就绪的首页（V03）。 */
    TestExtras.VdCase base() {
        switch (kind) {
            case V56: return TestExtras.VdCase.V17;
            case V59: return TestExtras.VdCase.V24;
            default: return TestExtras.VdCase.V03;
        }
    }

    /** V54–V57、V61 都画在设置页上；V58 单独一页；V59 只有首页；V60 是通知示意。 */
    boolean onManage() {
        return kind != Case.V58 && kind != Case.V59 && kind != Case.V60;
    }

    /** 假引擎的初始快照：默认已配对、助手在运行、两项授权都给了、授权超时没改过。 */
    VdBuiltinSnapshot state() {
        VdBuiltinSnapshot.Builder b = new VdBuiltinSnapshot.Builder().pairing(Pairing.PAIRED)
                .helper(Helper.READY, 0, false, false, FailCause.NONE).secureSettings(Grant.GRANTED)
                .idleWhitelisted(true).noExpiry(NoExpiry.OFF, 1);
        if (kind == Case.V56) b.inCast(true).castViaHelper(true);
        if (kind == Case.V54 && reason.equals("system")) b.noExpiry(NoExpiry.ON_BY_SYSTEM, 1);
        if (kind == Case.V54 && reason.equals("working") || kind == Case.V58) idle(b);
        if (kind != Case.V55) return b.build();
        switch (reason) {
            case "stopped": idle(b).stoppedByUser(true); break;
            case "unpaired": return VdBuiltinSnapshot.initial();
            case "repair": idle(b).pairing(Pairing.REVOKED); break;
            case "shizuku": idle(b); break;
            case "preparing": b.helper(Helper.PREPARING, 1, false, false, FailCause.NONE); break;
            case "refused": b.secureSettings(Grant.REFUSED); break;
            // 检视 m5：这一轮没准备好，原因是无线调试关着
            case "failed": b.helper(Helper.FAILED, 0, false, false, FailCause.WIRELESS_OFF); break;
            // 检视 m4：拨关时助手没准备好，权限还在
            case "revoke-pending": b.autoPrepare(false); break;
            // 检视 m4：想开，权限还没给上
            case "grant-pending": idle(b).secureSettings(Grant.NOT_GRANTED).idleWhitelisted(false); break;
            case "on": b.noExpiry(NoExpiry.ON_BY_MIRROR, 1); break;
            case "system": b.noExpiry(NoExpiry.ON_BY_SYSTEM, 1); break;
            default: break;
        }
        return b.build();
    }

    private static VdBuiltinSnapshot.Builder idle(VdBuiltinSnapshot.Builder b) {
        return b.helper(Helper.IDLE, 0, false, false, FailCause.NONE);
    }

    /** 首页「投什么」那一侧是不是 Shizuku 就绪（V55 变体 {@code shizuku}）。 */
    boolean shizukuReady() {
        return kind == Case.V55 && reason.equals("shizuku");
    }

    /** P14 品牌提示：{@code refused} 变体用小米的，两行都能看到。 */
    VdHelperUi.Brand brand() {
        return kind == Case.V55 && reason.equals("refused") ? VdHelperUi.Brand.XIAOMI : VdHelperUi.Brand.OTHER;
    }

    /** V54 复选框是否勾上（变体 {@code checked}；{@code working} 也是勾上后点了确认）。 */
    boolean consentChecked() {
        return kind == Case.V54 && (reason.equals("checked") || reason.equals("working"));
    }

    /** V54 主按钮转圈「正在设置…」（助手没运行，正在先准备）。 */
    boolean consentWorking() {
        return kind == Case.V54 && reason.equals("working");
    }

    /** V58 的 Shizuku 状态：默认「装了没运行」；{@code none} 没装；{@code grant} / {@code denied} 第 2 步。 */
    ShizukuStatus shizuku() {
        switch (reason) {
            case "none": return ShizukuStatus.NOT_INSTALLED;
            case "grant": return ShizukuStatus.NEED_PERMISSION;
            case "denied": return ShizukuStatus.PERMISSION_DENIED;
            default: return ShizukuStatus.NOT_RUNNING;
        }
    }

    /** V58 第 1 步的启动判定：{@code wait} 等待中、{@code confirm} 确认中（只用这两档，§12.10.9）。 */
    ShizukuStartWatch.Phase shizukuPhase() {
        switch (reason) {
            case "wait": return ShizukuStartWatch.Phase.WAITING;
            case "confirm": return ShizukuStartWatch.Phase.CONFIRMING;
            default: return ShizukuStartWatch.Phase.NONE;
        }
    }

    /** V60 的通知变体，默认 {@code quiet}（主路径，POC 修订 1；协调者裁定）。 */
    Notif notif() {
        for (Notif n : Notif.values()) if (n.name().toLowerCase(Locale.ROOT).equals(reason)) return n;
        return Notif.QUIET;
    }

    /**
     * V60 配对通知示意（§12.10.5 N1–N9；二维码 N11、N12 见 DESIGN-qr-pairing §3.5）。只给走查看，系统通知由系统画。
     * 文字直接引用 P1-ENG-B 的 {@link CopyPairNotif}（§12.10.12 {@code n_pair_*}，集成时改成引用，免得两份对不上）。
     */
    enum Notif {
        QUIET("N1", CopyPairNotif.N_PAIR_QUIET_TITLE, CopyPairNotif.N_PAIR_QUIET_TEXT, Buttons.CODE, "静静放进通知栏：不响、不弹"),
        FOUND("N2", CopyPairNotif.N_PAIR_FOUND_TITLE, CopyPairNotif.N_PAIR_FOUND_TEXT, Buttons.CODE, "响、弹横幅；没人填就在 8、20、40 秒后再提醒"),
        CODE("N4", CopyPairNotif.N_PAIR_FOUND_TITLE, CopyPairNotif.N_PAIR_BAD_CODE, Buttons.CODE, "响一次，输入框保留"),
        WINDOW("N5", CopyPairNotif.N_PAIR_FOUND_TITLE, CopyPairNotif.N_PAIR_NO_WINDOW, Buttons.CODE, "响一次，输入框保留"),
        WORKING("N6", CopyPairNotif.N_PAIR_WORKING, null, Buttons.NONE, "不响"),
        DONE("N8", CopyPairNotif.N_PAIR_DONE_TITLE, CopyPairNotif.N_PAIR_DONE_TEXT, Buttons.NONE, "不响，8 秒后自动撤掉"),
        PROBLEM("N9", CopyPairNotif.N_PAIR_PROBLEM_TITLE, CopyPairNotif.N_PAIR_PROBLEM_TEXT, Buttons.NONE, "响一次"),
        // ---- 二维码配对（DESIGN-qr-pairing §3.5 N11、N12；§10.4 V60 变体）----
        QR("N11", CopyPairNotif.N_PAIR_QR_TITLE, CopyPairNotif.N_PAIR_QR_TEXT, Buttons.QR,
                "静静放进通知栏：不响、不弹；点正文是「我已扫码」，不打开页面；到点和电视上的二维码一起消失"),
        QR_RETRY("N11 retry", CopyPairNotif.N_PAIR_QR_TITLE, CopyPairNotif.N_PAIR_QR_RETRY, Buttons.QR,
                "点了 5 秒内没找到要配的那台手机时换成这句，不响"),
        QR_LOCKED("N11 locked", CopyPairNotif.N_PAIR_QR_TITLE, CopyPairNotif.N_PAIR_QR_LOCKED, Buttons.QR,
                "会话中锁过屏时换成这句，不响"),
        QR_FAILED("N12", CopyPairNotif.N_PAIR_QR_FAILED_TITLE, CopyPairNotif.N_PAIR_QR_FAILED_TEXT, Buttons.NONE,
                "响一次；点了回到镜投第 3 步，10 分钟后自动撤掉"),
        QR_HIJACK("N12 hijack", CopyPairNotif.N_PAIR_QR_HIJACK_TITLE, CopyPairNotif.N_PAIR_QR_HIJACK_TEXT, Buttons.NONE,
                "响一次；点了回到镜投第 3 步，10 分钟后自动撤掉");

        final String id;
        final String title;
        final String text;
        /** 通知上的按钮。 */
        final Buttons buttons;
        /** 夹具底下的说明：这条通知响不响、弹不弹。 */
        final String behavior;

        Notif(String id, String title, String text, Buttons buttons, String behavior) {
            this.id = id;
            this.title = title;
            this.text = text;
            this.buttons = buttons;
            this.behavior = behavior;
        }
    }

    /** V60 通知上的按钮组。 */
    enum Buttons {
        /** 「填配对码」（RemoteInput，带输入框）和「不配了」。 */
        CODE,
        /** 二维码 N11：「改用配对码」和「不配了」，没有输入框。 */
        QR,
        NONE
    }

    /** V60 示意页里的固定字（只在 debug 夹具里出现，不进 Copy）。 */
    static final String NOTIF_PAGE_TITLE = "配对通知（示意）";
    static final String NOTIF_APP = "镜投";
    static final String NOTIF_NOW = "现在";
    static final String NOTIF_ACTION = CopyPairNotif.N_PAIR_ACTION;
    static final String NOTIF_CANCEL = CopyPairNotif.N_PAIR_CANCEL;
    static final String NOTIF_INPUT = CopyPairNotif.N_PAIR_INPUT;
    static final String NOTIF_QR_TOCODE = CopyPairNotif.N_PAIR_QR_TOCODE;
}
