package com.jinyule.mirror.sender;

import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions.UnpairIssue;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.Grant;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.Helper;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.NoExpiry;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.Pairing;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 镜投助手设置页「状态 → 显示什么」的纯函数（WP-P1-UI-B；IMPL-SPEC §12.10.8、§12.10.9）。JVM 单测逐条覆盖。
 */
final class VdHelperUi {
    private VdHelperUi() {
    }

    /** P14 的品牌提示（照 Mika ShellGrantHints 的结论：小米「USB 调试（安全设置）」、OPPO 系「禁止权限监控」）。 */
    enum Brand { OTHER, XIAOMI, OPPO }

    /** 按 {@code Build.MANUFACTURER} 认品牌。 */
    static Brand brand(String manufacturer) {
        String m = manufacturer == null ? "" : manufacturer.trim().toLowerCase(Locale.ROOT);
        if (m.equals("xiaomi") || m.equals("redmi") || m.equals("poco")) return Brand.XIAOMI;
        if (m.equals("oppo") || m.equals("oneplus") || m.equals("realme")) return Brand.OPPO;
        return Brand.OTHER;
    }

    /** 内置助手从 Android 12 起可用（§12.10.1）。 */
    static final int MIN_SDK = 31;

    /** 「镜投助手设置」入口（「投什么」面板、V10、V49、V52）只在 Android 12+、并且不是 romBlocked 的手机上出现。 */
    static boolean entryVisible(int sdk, boolean romBlocked) {
        return sdk >= MIN_SDK && !romBlocked;
    }

    /** 状态卡左侧圆的样子（§12.10.3「状态卡」）。 */
    enum Badge {
        /** 运行中：amber 实心 + ink 对勾。 */
        OK,
        /** 没运行：surface2 + power。 */
        IDLE,
        /** 要处理：amberSoft + info。 */
        ATTENTION,
        /** 正在准备：surface2 + 转圈。 */
        BUSY,
    }

    /** 状态卡卡内按钮做什么。 */
    enum CardAction { NONE, PREPARE, REPAIR, SETUP }

    /** 状态卡（§12.10.9 第 1 项）。 */
    enum StateCard {
        RUNNING(CopyVdHelper.VD_HM_STATE_RUNNING, CopyVdHelper.VD_HM_STATE_RUNNING_SUB, null, CardAction.NONE, Badge.OK),
        PREPARING(CopyVdHelper.VD_HM_STATE_PREPARING, null, null, CardAction.NONE, Badge.BUSY),
        STOPPING(CopyVdHelper.VD_HM_STATE_STOPPING, null, null, CardAction.NONE, Badge.BUSY),
        STOP_UNKNOWN(CopyVdHelper.VD_HM_STATE_STOP_UNKNOWN, CopyVdHelper.VD_HM_STATE_STOP_UNKNOWN_SUB,
                CopyVdHelper.VD_HM_START, CardAction.PREPARE, Badge.ATTENTION),
        STOP_FAILED(CopyVdHelper.VD_HM_STATE_STOP_UNKNOWN, CopyVdHelper.VD_HM_STATE_STOP_FAILED_SUB,
                CopyVdHelper.VD_HM_START, CardAction.PREPARE, Badge.ATTENTION),
        STOPPED(CopyVdHelper.VD_HM_STATE_STOPPED, CopyVdHelper.VD_HM_STATE_STOPPED_SUB, CopyVdHelper.VD_HM_START,
                CardAction.PREPARE, Badge.IDLE),
        /** 这一轮没准备好（检视 m5）：副文按失败原因换，见 {@link #cardSub}。 */
        FAILED(CopyVdHelper.VD_HM_STATE_FAILED, null, CopyVdHelper.VD_HM_START, CardAction.PREPARE, Badge.ATTENTION),
        REPAIR(CopyVdHelper.VD_HM_STATE_REPAIR, CopyVdHelper.VD_HM_STATE_REPAIR_SUB, CopyVdHelper.VD_HM_REPAIR_BTN,
                CardAction.REPAIR, Badge.ATTENTION),
        UNPAIRED(CopyVdHelper.VD_HM_STATE_UNPAIRED, CopyVdHelper.VD_HM_STATE_UNPAIRED_SUB, CopyVdHelper.VD_HM_SETUP_BTN,
                CardAction.SETUP, Badge.ATTENTION),
        SHIZUKU(CopyVdHelper.VD_HM_STATE_SHIZUKU, CopyVdHelper.VD_HM_STATE_SHIZUKU_SUB, null, CardAction.NONE, Badge.OK);

        final String title;
        final String sub;
        final String button;
        final CardAction action;
        final Badge badge;

        StateCard(String title, String sub, String button, CardAction action, Badge badge) {
            this.title = title;
            this.sub = sub;
            this.button = button;
            this.action = action;
            this.badge = badge;
        }
    }

    /**
     * 按选路的优先级（§12.10.2：助手就绪 → Shizuku 就绪 → 没配对 → 配对失效 → 准备中 → 其余）挑状态卡。
     * 正在准备时先说「正在准备」（只有已配对才会进准备）。
     */
    static StateCard stateCard(VdBuiltinSnapshot s, boolean shizukuReady) {
        if (s.helper == Helper.READY) return StateCard.RUNNING;
        if (shizukuReady) return StateCard.SHIZUKU;
        if (s.pairing == Pairing.UNPAIRED) return StateCard.UNPAIRED;
        if (s.pairing == Pairing.REVOKED || s.pairing == Pairing.KEY_BAD) return StateCard.REPAIR;
        if (s.helper == Helper.PREPARING) return StateCard.PREPARING;
        // 这一轮失败：说原因（检视 m5）；按钮同样是「现在准备」（USER_RETRY 会清掉失败记录再试一轮）
        if (s.helper == Helper.FAILED) return StateCard.FAILED;
        return StateCard.STOPPED;
    }

    /** 状态卡副文：FAILED 按失败原因（不在 Wi‑Fi、无线调试关着沿用首页 vd_hr_row_* 的说法），其余用卡自带的。 */
    static String cardSub(StateCard card, VdBuiltinSnapshot s) {
        if (card != StateCard.FAILED) return card.sub;
        switch (s.failCause) {
            case NO_WIFI: return CopyVdSetup.VD_HR_ROW_WIFI;
            case WIRELESS_OFF: return CopyVdSetup.VD_HR_ROW_WIRELESS;
            case CONNECT_FAILED: return CopyVdHelper.VD_HM_FAIL_CONNECT;
            case STOPPED_AGAIN: return CopyVdHelper.VD_HM_FAIL_STOPPED;
            default: return CopyVdHelper.VD_HM_FAIL_OTHER;
        }
    }

    /** 开关卡的显示。 */
    static final class Toggle {
        final boolean on;
        final boolean enabled;
        final String sub;
        /** 副文下面的第二行（P14 品牌提示），没有为 null。 */
        final String hint;

        Toggle(boolean on, boolean enabled, String sub, String hint) {
            this.on = on;
            this.enabled = enabled;
            this.sub = sub;
            this.hint = hint;
        }
    }

    /** 「重启后自动准备」（§12.10.9 第 2 项；P14 时不可拨，副文换成拒绝说明 + 品牌提示）。 */
    static Toggle auto(VdBuiltinSnapshot s, Brand brand) {
        if (s.secureSettings == Grant.REFUSED) {
            String hint = brand == Brand.XIAOMI ? CopyVdHelper.VD_HM_AUTO_HINT_XIAOMI
                    : brand == Brand.OPPO ? CopyVdHelper.VD_HM_AUTO_HINT_OPPO : null;
            return new Toggle(false, false, CopyVdHelper.VD_HM_AUTO_REFUSED, hint);
        }
        // 检视 m4：按实际授权显示。拨关没做成（助手没准备好）、权限还在 → 仍显示开，副文说还没关掉；
        // 想开但还没给上（没配对、助手还没准备好）→ 显示开，副文说还没生效（引擎在助手就绪后补上）
        boolean granted = s.secureSettings == Grant.GRANTED;
        if (!s.autoPrepare && granted) return new Toggle(true, true, CopyVdHelper.VD_HM_AUTO_PENDING_OFF, null);
        if (s.autoPrepare && s.secureSettings == Grant.NOT_GRANTED) {
            return new Toggle(true, true, CopyVdHelper.VD_HM_AUTO_PENDING_ON, null);
        }
        return new Toggle(s.autoPrepare, true, CopyVdHelper.VD_HM_AUTO_SUB, null);
    }

    /**
     * 拨动「重启后自动准备」后、结果回来前（要先启动镜投助手，约几秒）：开关位置照实际授权，副文说正在处理，
     * 不显示「再点一次试试」（走查 A9，第 25 轮；那句只在这次处理完还没关掉时才对）。
     *
     * @param busyTarget 正在拨向的值；没在处理为 null
     */
    static Toggle auto(VdBuiltinSnapshot s, Brand brand, Boolean busyTarget) {
        Toggle t = auto(s, brand);
        if (busyTarget == null || s.secureSettings == Grant.REFUSED) return t;
        return new Toggle(t.on, t.enabled, busyTarget ? CopyVdHelper.VD_HM_AUTO_WORKING_ON : CopyVdHelper.VD_HM_AUTO_WORKING_OFF,
                null);
    }

    /** 已知开关值和写入来源分开显示。读取失败时显式标明是上次的状态。 */
    static Toggle expire(VdBuiltinSnapshot s) {
        String sub;
        switch (s.noExpiry) {
            case ON_BY_MIRROR: sub = CopyVdHelper.VD_HM_EXPIRE_SUB_ON; break;
            case ON_BY_SYSTEM: sub = CopyVdHelper.VD_HM_EXPIRE_SUB_SYSTEM; break;
            case ON_UNVERIFIED: sub = CopyVdHelper.VD_HM_EXPIRE_SUB_UNVERIFIED; break;
            case OFF: sub = CopyVdHelper.VD_HM_EXPIRE_SUB_OFF; break;
            default: sub = CopyVdHelper.VD_HM_EXPIRE_UNKNOWN;
        }
        String hint = s.noExpiry == NoExpiry.UNKNOWN ? CopyVdHelper.VD_HC_READ_FAILED : CopyVdHelper.VD_HM_EXPIRE_STALE;
        return new Toggle(s.noExpiryOn(), true, sub, s.noExpiryReadFailed ? hint : null);
    }

    /**
     * 「不让配对过期」卡显不显示：没配对时没有助手可用，拨了也一定失败，所以只在已配对、或系统里已经是不过期时显示
     * （设计没写，按小白原则不放点了必失败的开关；报告里列出）。
     */
    static boolean expireVisible(VdBuiltinSnapshot s) {
        return s.paired() || s.noExpiryOn();
    }

    /** 本次手动停止尚未被新一轮准备或解除配对取代。null 表示仍在等结果。 */
    static StateCard stopCard(StateCard normal, VdBuiltinActions.Result result) {
        if (normal != StateCard.STOPPED && normal != StateCard.RUNNING) return normal;
        if (result == null) return StateCard.STOPPING;
        if (result == VdBuiltinActions.Result.PARTIAL) return StateCard.STOP_UNKNOWN;
        if (result == VdBuiltinActions.Result.OK) return StateCard.STOPPED;
        return normal == StateCard.RUNNING ? normal : StateCard.STOP_FAILED;
    }

    /** 正常情况只在运行中显示；同进程停止未确认时可以再次调用，复查上次的退出结果。 */
    static String stopLabel(StateCard card, boolean canRetry) {
        if (card == StateCard.RUNNING) return CopyVdHelper.VD_HM_STOP;
        if (canRetry && (card == StateCard.STOP_UNKNOWN || card == StateCard.STOP_FAILED)) {
            return CopyVdHelper.VD_HM_STOP_RETRY;
        }
        return null;
    }

    /** 「解除配对」只在已配对（含配对失效、钥匙读不出）时显示。 */
    static boolean unpairVisible(VdBuiltinSnapshot s) {
        return s.paired();
    }

    /** 停止镜投助手前要不要确认（V56）：正在单独投时要。 */
    static boolean stopNeedsConfirm(String castingApp) {
        return castingApp != null;
    }

    /** V56 正文。 */
    static String stopAskBody(String castingApp) {
        return Copy.f(CopyVdHelper.VD_HM_STOP_ASK_BODY, castingApp);
    }

    /** 解除配对后的轻提示：只有总结果时，不推断哪一步已经完成。 */
    static String unpairSnack(VdBuiltinActions.Result r) {
        return r == VdBuiltinActions.Result.OK ? CopyVdHelper.VD_HM_UNPAIR_SNACK : CopyVdHelper.VD_HM_UNPAIR_PARTIAL;
    }

    static String unpairSnack(java.util.Set<UnpairIssue> issues) {
        return issues.isEmpty() ? CopyVdHelper.VD_HM_UNPAIR_SNACK : String.join("", unpairDetails(issues));
    }

    /** 每个项目的状态和核对方法放在一起，轻提示和面板共用。 */
    static List<String> unpairDetails(java.util.Set<UnpairIssue> issues) {
        List<String> lines = new ArrayList<>();
        if (issues.contains(UnpairIssue.LOCAL_FAILED) || issues.contains(UnpairIssue.LOCAL_UNKNOWN)) {
            String local = issues.contains(UnpairIssue.LOCAL_FAILED)
                    ? CopyVdHelper.VD_HM_UNPAIR_LOCAL_FAILED : CopyVdHelper.VD_HM_UNPAIR_LOCAL_UNKNOWN;
            lines.add(local + CopyVdHelper.VD_HM_UNPAIR_LOCAL_CHECK);
        } else if (!issues.contains(UnpairIssue.STORAGE)) {
            lines.add(CopyVdHelper.VD_HM_UNPAIR_CLEARED);
        }
        if (issues.contains(UnpairIssue.STOP)) lines.add(CopyVdHelper.VD_HM_UNPAIR_STOP);
        if (issues.contains(UnpairIssue.EXPIRY)) lines.add(CopyVdHelper.VD_HM_UNPAIR_EXPIRY);
        if (issues.contains(UnpairIssue.SECURE_SETTINGS)) lines.add(CopyVdHelper.VD_HM_UNPAIR_SECURE);
        if (issues.contains(UnpairIssue.BATTERY)) lines.add(CopyVdHelper.VD_HM_UNPAIR_BATTERY);
        if (issues.contains(UnpairIssue.ACCESSIBILITY)) lines.add(CopyVdHelper.VD_HM_UNPAIR_ACCESS);
        if (issues.contains(UnpairIssue.STORAGE)) lines.add(CopyVdHelper.VD_HM_UNPAIR_STORAGE);
        return lines;
    }

    static boolean expirySuccess(VdBuiltinActions.Result r) {
        return r == VdBuiltinActions.Result.OK || r == VdBuiltinActions.Result.DEFAULTED
                || r == VdBuiltinActions.Result.UNCHANGED;
    }

    static String expirySnack(boolean on, VdBuiltinActions.Result r) {
        switch (r) {
            case OK: return on ? CopyVdHelper.VD_HC_SNACK_ON : CopyVdHelper.VD_HC_SNACK_OFF;
            case DEFAULTED: return CopyVdHelper.VD_HC_DEFAULTED;
            case UNCHANGED: return on ? CopyVdHelper.VD_HC_SYSTEM : CopyVdHelper.VD_HC_ALREADY_OFF;
            case NOT_READY: return CopyVdHelper.VD_HC_FAIL;
            case READ_FAILED: return CopyVdHelper.VD_HC_READ_FAILED;
            case SAVE_FAILED: return CopyVdHelper.VD_HC_SAVE_FAILED;
            default: return CopyVdHelper.VD_HC_UNVERIFIED;
        }
    }

    /** 「重启后自动准备」拨动后的轻提示：成功不提示（开关自己变）；系统拒绝不提示（副文换成拒绝说明）；其余没做成。 */
    static String autoSnack(VdBuiltinActions.Result r) {
        return r == VdBuiltinActions.Result.OK || r == VdBuiltinActions.Result.REFUSED ? null : CopyVdHelper.VD_HC_FAIL;
    }

    /**
     * 拨完以后的轻提示（检视 m4）：开关按实际授权显示，拨完后显示的已经是想要的（例如没配对时拨开、拨关时本来就没授权），
     * 就不报「没改成」。
     */
    static String autoSnack(VdBuiltinActions.Result r, boolean wanted, Toggle now) {
        if (now.enabled && now.on == wanted) return null;
        return autoSnack(r);
    }

    /**
     * V54 面板：系统里已经是不过期时（POC 修订 2：有的手机出厂就是 0）不让用户再确认一遍，换成「系统里已设置」。
     */
    static boolean consentAlreadySet(VdBuiltinSnapshot s) {
        return s.noExpiryOn();
    }

    /** V54 确认后要先准备助手（主按钮转圈「正在设置…」）。 */
    static boolean consentNeedsPrepare(VdBuiltinSnapshot s) {
        return !s.ready();
    }

    /** V54 主按钮可不可点：勾上了，并且没在设置中。 */
    static boolean consentOkEnabled(boolean checked, boolean working) {
        return checked && !working;
    }
}
