package com.jinyule.mirror.receiver;

import java.util.Calendar;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;

/** 等待页的行为（BEHAVIOR-SPEC A16 / A17 / A18），纯逻辑。 */
final class WaitingPage {
    enum Action {
        /** 交给系统（返回键离开等待页回桌面、音量等）。 */
        PASS,
        OPEN_HELP,
        CLOSE_HELP,
        /** A17：监听失败时按确认，立即重试。 */
        RETRY
    }

    /** 电视系统时间早于它就认为不可信（没联网、没校时）：「上次」只写原因不写时间（A18）。 */
    static final long MIN_TRUSTED_WALL_MS = 1735689600000L; // 2025-01-01 00:00 UTC

    private WaitingPage() {}

    /**
     * A16 / A17 按键：说明面板开着时返回 / 确认 / 菜单关闭面板；关着时确认（和菜单）打开面板；
     * 监听失败时确认 = 重试（A17 优先），菜单仍打开说明面板；面板关着时返回离开等待页（现状）。
     */
    static Action decide(PlayerKeys.Key k, boolean helpOpen, boolean listenFailed) {
        if (helpOpen) {
            if (k == PlayerKeys.Key.BACK || k == PlayerKeys.Key.CONFIRM || k == PlayerKeys.Key.MENU) {
                return Action.CLOSE_HELP;
            }
            return Action.PASS;
        }
        if (k == PlayerKeys.Key.CONFIRM) return listenFailed ? Action.RETRY : Action.OPEN_HELP;
        if (k == PlayerKeys.Key.MENU) return Action.OPEN_HELP;
        return Action.PASS;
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

    /** 「今天 21:30 / 昨天 / 12 月 16 日」；系统时间不可信（或结束时间在未来）返回 null。 */
    static String whenText(long endWallMs, long nowWallMs, TimeZone tz) {
        if (endWallMs < MIN_TRUSTED_WALL_MS || nowWallMs < MIN_TRUSTED_WALL_MS || endWallMs > nowWallMs + 60000L) {
            return null;
        }
        Calendar end = Calendar.getInstance(tz, Locale.US);
        end.setTimeInMillis(endWallMs);
        Calendar today = Calendar.getInstance(tz, Locale.US);
        today.setTimeInMillis(nowWallMs);
        if (sameDay(end, today)) {
            return String.format(Locale.US, "今天 %02d:%02d", end.get(Calendar.HOUR_OF_DAY), end.get(Calendar.MINUTE));
        }
        Calendar yesterday = (Calendar) today.clone();
        yesterday.add(Calendar.DAY_OF_MONTH, -1);
        if (sameDay(end, yesterday)) return "昨天";
        if (end.get(Calendar.YEAR) != today.get(Calendar.YEAR)) {
            return String.format(Locale.US, "%d 年 %d 月 %d 日", end.get(Calendar.YEAR),
                    end.get(Calendar.MONTH) + 1, end.get(Calendar.DAY_OF_MONTH));
        }
        return String.format(Locale.US, "%d 月 %d 日", end.get(Calendar.MONTH) + 1, end.get(Calendar.DAY_OF_MONTH));
    }

    /**
     * 「记住的手机」里上次投屏的时间（第 59 节）：都带几点几分，同名的两台好分。
     * 今天 21:30 / 昨天 21:30 / 12 月 16 日 21:30；不是今年的、比现在还晚的（电视时间往回跳过），
     * 或现在的系统时间不可信（nowWallMs 传 0）时带上年份写全。没记下时间返回 null。
     */
    static String phoneWhen(long lastWallMs, long nowWallMs, TimeZone tz) {
        if (lastWallMs < MIN_TRUSTED_WALL_MS) return null;
        Calendar last = Calendar.getInstance(tz, Locale.US);
        last.setTimeInMillis(lastWallMs);
        Calendar now = Calendar.getInstance(tz, Locale.US);
        now.setTimeInMillis(nowWallMs);
        Calendar yesterday = (Calendar) now.clone();
        yesterday.add(Calendar.DAY_OF_MONTH, -1);
        String day;
        boolean later = lastWallMs > nowWallMs + 60000L;
        if (!later && sameDay(last, now)) {
            day = "今天";
        } else if (sameDay(last, yesterday)) {
            day = "昨天";
        } else {
            day = (!later && last.get(Calendar.YEAR) == now.get(Calendar.YEAR) ? "" : last.get(Calendar.YEAR) + " 年 ")
                    + (last.get(Calendar.MONTH) + 1) + " 月 " + last.get(Calendar.DAY_OF_MONTH) + " 日";
        }
        return String.format(Locale.US, "%s %02d:%02d", day, last.get(Calendar.HOUR_OF_DAY), last.get(Calendar.MINUTE));
    }

    private static boolean sameDay(Calendar a, Calendar b) {
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR);
    }

    /** A17：监听失败的人话原因（原文另外以小字显示；文案见 {@link TvText#listenFailLead}，检视 m3）。 */
    static String listenErrorText(String raw) {
        return TvText.listenFailLead(raw);
    }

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
