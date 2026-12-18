package com.local.mirror.receiver;

import java.util.Calendar;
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
        StringBuilder sb = new StringBuilder("上次：");
        if (name != null && !name.isEmpty()) sb.append(name).append(" · ");
        sb.append(EndReason.textOf(kind == null ? EndReason.Kind.PEER_OTHER : kind));
        String when = whenText(endWallMs, nowWallMs, tz);
        if (when != null) sb.append(" · ").append(when);
        return sb.toString();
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
            return String.format(Locale.US, "今天 %d:%02d", end.get(Calendar.HOUR_OF_DAY), end.get(Calendar.MINUTE));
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

    private static boolean sameDay(Calendar a, Calendar b) {
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR);
    }

    /** A17：监听失败的人话原因（原文另外以小字显示）。 */
    static String listenErrorText(String raw) {
        String r = raw == null ? "" : raw;
        if (r.contains("EADDRINUSE") || r.contains("Address already in use")) {
            return "端口被别的程序占用，没法等待手机连接";
        }
        if (r.contains("EACCES") || r.contains("Permission denied")) return "没有权限打开端口，没法等待手机连接";
        return "没法开始等待手机连接";
    }
}
