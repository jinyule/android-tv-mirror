package com.jinyule.mirror.receiver;

import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/** 等待页的行为（BEHAVIOR-SPEC A16 / A17 / A18），纯逻辑。 */
final class WaitingPage {
    enum Action { PASS, OPEN_HELP, CLOSE_HELP, RETRY }

    /** 电视系统时间早于它就认为不可信（没联网、没校时）：「上次」只写原因不写时间（A18）。 */
    static final long MIN_TRUSTED_WALL_MS = 1735689600000L; // 2025-01-01 00:00 UTC

    private WaitingPage() {}

    /** 帮助面板优先。面板外仅确认键触发重试，菜单始终打开说明。 */
    static Action decide(PlayerKeys.Key k, boolean helpOpen, boolean listenFailed) {
        if (helpOpen && k == PlayerKeys.Key.BACK) return Action.CLOSE_HELP;
        if (k != PlayerKeys.Key.CONFIRM && k != PlayerKeys.Key.MENU) return Action.PASS;
        if (helpOpen) return Action.CLOSE_HELP;
        return k == PlayerKeys.Key.CONFIRM && listenFailed ? Action.RETRY : Action.OPEN_HELP;
    }

    /**
     * A18 日常版的「上次」一行：「上次：手机名 · 人话原因 · 时间」；时间不可信时省掉时间。
     *
     * @param endWallMs 结束时的系统时间（毫秒）
     */
    static String lastLine(String name, EndReason.Kind kind, long endWallMs, long nowWallMs, TimeZone tz) {
        return TvText.waitLast(name, EndReason.textOf(kind == null ? EndReason.Kind.PEER_OTHER : kind),
                whenText(endWallMs, nowWallMs, tz));
    }

    /** 等待页只有今天写时分。不可信或超过一分钟的未来时刻省略。 */
    static String whenText(long endWallMs, long nowWallMs, TimeZone tz) {
        if (nowWallMs < MIN_TRUSTED_WALL_MS || endWallMs > nowWallMs + 60000L) return null;
        return historyTime(endWallMs, nowWallMs, tz, false);
    }

    /** 名单总带时分以区分同名手机。电视未校时或时钟回跳时写全年月日。 */
    static String phoneWhen(long lastWallMs, long nowWallMs, TimeZone tz) {
        return historyTime(lastWallMs, nowWallMs, tz, true);
    }

    private static String historyTime(long at, long now, TimeZone tz, boolean phone) {
        if (at < MIN_TRUSTED_WALL_MS) return null;
        Calendar last = Calendar.getInstance(tz, Locale.US);
        last.setTimeInMillis(at);
        Calendar today = Calendar.getInstance(tz, Locale.US);
        today.setTimeInMillis(now);
        boolean later = at > now + 60000L;
        boolean sameDay = !later && sameDay(last, today);
        String day = "今天";
        if (!sameDay) {
            boolean sameYear = !later && last.get(Calendar.YEAR) == today.get(Calendar.YEAR);
            today.add(Calendar.DAY_OF_MONTH, -1);
            day = sameDay(last, today) ? "昨天" : (sameYear ? "" : last.get(Calendar.YEAR) + " 年 ")
                    + (last.get(Calendar.MONTH) + 1) + " 月 " + last.get(Calendar.DAY_OF_MONTH) + " 日";
        }
        return phone || sameDay ? TvText.format("%s %02d:%02d", day, last.get(Calendar.HOUR_OF_DAY),
                last.get(Calendar.MINUTE)) : day;
    }

    private static boolean sameDay(Calendar a, Calendar b) {
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR);
    }

    /** A17：监听失败的人话原因（原文另外以小字显示；文案见 {@link TvText#listenFailLead}，检视 m3）。 */
    static String listenErrorText(String raw) { return TvText.listenFailLead(raw); }

    /**
     * 电视的系统时间可信（检视 TV-m12；等待页时钟、「上次」时间、结束卡时刻共用，检视 m4）：
     * 联网，且不早于系统编译时间和 {@link #MIN_TRUSTED_WALL_MS}。
     */
    static boolean timeTrusted(boolean hasNetwork, long wallMs, long buildTimeMs) {
        return hasNetwork && wallMs >= Math.max(MIN_TRUSTED_WALL_MS, buildTimeMs);
    }

    /** 左下角「…输入电视地址：」后面的地址（第 43 轮）：一个就写一个；两个写「甲 或 乙」；更多时加「等」。没有时返回 null。 */
    static String ipsText(List<String> ips) {
        if (ips == null || ips.isEmpty()) return null;
        if (ips.size() == 1) return ips.get(0);
        return TvText.format(ips.size() > 2 ? TvText.TV_IP_TWO_ETC : TvText.TV_IP_TWO, ips.get(0), ips.get(1));
    }
}
