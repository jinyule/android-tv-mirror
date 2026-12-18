package com.local.mirror.sender;

import com.local.mirror.proto.Protocol;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * 「状态 → 界面」映射集中在这里（纯 Java，便于单测）：首页状态区、投屏中通知（A29–A32）、结束结果卡（A25–A27）、
 * 结果通知（A31）。界面类只负责把这里给出的文字和按钮摆出来——第 2 轮换肤只替换视图，不动这里的逻辑。
 * 措辞是第 1 轮的占位，第 2 轮随方案 2 影院暗场的文案定稿替换。
 */
final class SessionUi {
    private SessionUi() {
    }

    /** m:ss。 */
    static String mmss(long ms) {
        long s = Math.max(0, ms) / 1000;
        return String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }

    static String quote(Target t) {
        return t == null ? "电视" : "「" + t.name + "」";
    }

    static String modeName(String mode) {
        return Protocol.MODE_QUALITY.equals(mode) ? "高画质" : "低延迟";
    }

    static String otherMode(String mode) {
        return Protocol.MODE_QUALITY.equals(mode) ? Protocol.MODE_LOW_LATENCY : Protocol.MODE_QUALITY;
    }

    /** 首次连接 / 候选的「已等 m:ss（最多 2:00）」。 */
    static String waitedLine(long waitedMs, long budgetMs) {
        return "已等 " + mmss(waitedMs) + "（最多 " + mmss(budgetMs) + "）";
    }

    // ---------------- 首页 ----------------

    /** 首页状态区（多行）。未投屏时给结果卡之外的一行。 */
    static String homeStatus(SessionStatus st) {
        if (st == null || !st.running()) return "未投屏";
        StringBuilder sb = new StringBuilder();
        String x = quote(st.target);
        SessionStatus.Switching sw = st.switching;
        if (sw != null) {
            String y = quote(sw.to);
            switch (sw.old) {
                case CASTING:
                    sb.append("正在切换到 ").append(y).append("…（").append(x).append(" 上的画面会继续，直到 ").append(y)
                            .append(" 接上）");
                    break;
                case RECONNECTING:
                    sb.append(x).append(" 的连接断了，正在重连；同时在切换到 ").append(y);
                    break;
                default:
                    sb.append(x).append(" 已经断开，正在等 ").append(y);
                    break;
            }
            sb.append('\n').append(candidateLine(sw));
        } else {
            switch (st.phase) {
                case CONNECTING:
                    sb.append("正在连接 ").append(x);
                    if (st.failure != null) {
                        sb.append("\n").append(waitedLine(st.waitedMs, st.budgetMs)).append("\n").append(st.failure.hint());
                    }
                    break;
                case WAIT_CONFIRM:
                    sb.append("等 ").append(x).append(" 上确认：请在电视上按确认键\n")
                            .append(waitedLine(st.waitedMs, st.budgetMs));
                    break;
                case BUSY:
                    sb.append(x).append(" 正在处理另一台手机的请求，请稍后\n").append(waitedLine(st.waitedMs, st.budgetMs));
                    break;
                case CONNECTED:
                    sb.append("正在投屏到 ").append(x);
                    break;
                case RECONNECTING:
                    sb.append("和 ").append(x).append(" 的连接断了，正在重连（已 ").append(st.waitedMs / 1000)
                            .append(" 秒，最多 ").append(st.budgetMs / 1000).append(" 秒）");
                    if (st.failure != null) sb.append("\n").append(st.failure.hint());
                    break;
                default:
                    break;
            }
        }
        sb.append("\n模式：").append(modeName(st.mode)).append("，").append(st.resolution).append("p，")
                .append(fitText(st.fit)).append(st.audio == SessionStatus.Audio.ON ? "，有声音" : "，没有声音");
        if (st.compatPlayback) sb.append("\n电视改用了兼容播放，这次最高 30 帧");
        return sb.toString();
    }

    /** A20 候选的等待行。 */
    static String candidateLine(SessionStatus.Switching sw) {
        String y = quote(sw.to);
        switch (sw.phase) {
            case WAIT_CONFIRM:
                return "请在 " + y + " 上按确认键（" + waitedLine(sw.waitedMs, sw.budgetMs) + "）";
            case BUSY:
                return y + " 正在处理另一台手机的请求（" + waitedLine(sw.waitedMs, sw.budgetMs) + "）";
            default:
                return sw.failure == null ? "正在连接 " + y
                        : waitedLine(sw.waitedMs, sw.budgetMs) + "：" + sw.failure.hint();
        }
    }

    static String fitText(String fit) {
        if (Protocol.FIT_COVER.equals(fit)) return "放大铺满";
        if (Protocol.FIT_STRETCH.equals(fit)) return "拉伸铺满";
        return "完整显示";
    }

    /** 首页主按钮（投屏中）：切换中 → 「取消切换」，只剩候选 → 「停止投屏」（n4）；其他 → 「停止投屏」。 */
    static String runningPrimaryLabel(SessionStatus st) {
        if (st.switching != null && !st.onlyCandidateLeft()) return "取消切换";
        return "停止投屏";
    }

    /** 首页主按钮（未投屏）：A19「开始投屏 · 电视名」，没选中时提示先选。 */
    static String idlePrimaryLabel(Target selected) {
        return selected == null ? "先选一台电视" : "开始投屏 · " + selected.name;
    }

    /** A20.1 切换确认对话框的问题。 */
    static String switchQuestion(SessionStatus st, Target to) {
        if (st.firstConnection()) return "正在连接 " + quote(st.target) + "，改为投到 " + quote(to) + "？";
        return "正在投屏到 " + quote(st.target) + "，切换到 " + quote(to) + "？";
    }

    // ---------------- 投屏中通知（A29 / A30 / A32） ----------------

    enum NotifAction {
        /** 连接中 / 等确认：取消 = 停止。 */
        CANCEL,
        STOP,
        /** A30：切到另一个模式（目标模式见 {@link Notif#modeTarget}）。 */
        MODE,
        CANCEL_SWITCH,
    }

    static final class Notif {
        final String title;
        final String text;
        /** A32 胶囊短文字（≤7 字），投屏中为 null（胶囊显示计时）。 */
        final String shortCritical;
        /** 投屏中：setWhen + setUsesChronometer 的起点（墙钟），0 表示不计时。 */
        final long chronometerSinceWallMs;
        final List<NotifAction> actions;
        final String modeTarget;
        /** 需要按秒刷新（正文里有已等时长）。 */
        final boolean ticking;

        Notif(String title, String text, String shortCritical, long chronometerSinceWallMs, List<NotifAction> actions,
              String modeTarget, boolean ticking) {
            this.title = title;
            this.text = text;
            this.shortCritical = shortCritical;
            this.chronometerSinceWallMs = chronometerSinceWallMs;
            this.actions = Collections.unmodifiableList(actions);
            this.modeTarget = modeTarget;
            this.ticking = ticking;
        }
    }

    static String actionLabel(NotifAction a, String modeTarget) {
        switch (a) {
            case CANCEL:
                return "取消";
            case MODE:
                return "切到" + modeName(modeTarget);
            case CANCEL_SWITCH:
                return "取消切换";
            default:
                return "停止";
        }
    }

    static Notif notification(SessionStatus st) {
        List<NotifAction> acts = new ArrayList<>();
        String x = quote(st.target);
        SessionStatus.Switching sw = st.switching;
        if (sw != null) {
            String y = quote(sw.to);
            String text;
            switch (sw.old) {
                case CASTING:
                    text = "仍在投 " + x;
                    break;
                case RECONNECTING:
                    text = x + " 的连接断了，正在重连";
                    break;
                default:
                    text = x + " 已经断开，正在等 " + y;
                    break;
            }
            text += "\n" + candidateLine(sw);
            if (!st.onlyCandidateLeft()) acts.add(NotifAction.CANCEL_SWITCH);
            acts.add(NotifAction.STOP);
            // 切换期间胶囊继续显示计时（A20.5「其他边界」）
            return new Notif("正在切换到 " + y, text, st.castingSinceWallMs > 0 ? null : "切换中",
                    st.castingSinceWallMs, acts, null, true);
        }
        switch (st.phase) {
            case CONNECTING: {
                String text = waitedLine(st.waitedMs, st.budgetMs);
                if (st.failure != null) text += "\n" + st.failure.hint();
                acts.add(NotifAction.CANCEL);
                return new Notif("正在连接 " + x, text, "等电视", 0, acts, null, true);
            }
            case WAIT_CONFIRM:
                acts.add(NotifAction.CANCEL);
                return new Notif("等 " + x + " 上确认", "请在电视上按确认键\n" + waitedLine(st.waitedMs, st.budgetMs),
                        "等确认", 0, acts, null, true);
            case BUSY:
                acts.add(NotifAction.CANCEL);
                return new Notif("等 " + x + " 上确认", "电视正在处理另一台手机的请求\n"
                        + waitedLine(st.waitedMs, st.budgetMs), "等确认", 0, acts, null, true);
            case RECONNECTING:
                acts.add(NotifAction.STOP);
                return new Notif("和 " + x + " 的连接断了，正在重连", "已 " + st.waitedMs / 1000 + " 秒（最多 "
                        + st.budgetMs / 1000 + " 秒）", "重连中", 0, acts, null, true);
            case CONNECTED:
            default: {
                StringBuilder text = new StringBuilder(modeName(st.mode));
                if (st.compatPlayback) text.append(" · 电视改用了兼容播放，这次最高 30 帧");
                if (st.audio != SessionStatus.Audio.ON) text.append(" · 没有声音");
                acts.add(NotifAction.STOP);
                acts.add(NotifAction.MODE);
                return new Notif("正在投屏到 " + x, text.toString(), null, st.castingSinceWallMs, acts,
                        otherMode(st.mode), false);
            }
        }
    }

    // ---------------- 结束（A25–A27、A31） ----------------

    enum CardAction {
        NONE,
        /** A27：保存 720p 后对同一台电视重新开始（新的一次投屏，会弹授权）。 */
        RETRY_720,
        /** A27：已经是 720p 时「再试一次」。 */
        RETRY,
    }

    static final class Card {
        final String title;
        final String body;
        /** A26 倒数行（可能为 null）。 */
        final String extra;
        final CardAction action;

        Card(String title, String body, String extra, CardAction action) {
            this.title = title;
            this.body = body;
            this.extra = extra;
            this.action = action;
        }

        String actionLabel() {
            switch (action) {
                case RETRY_720:
                    return "用 720p 重试";
                case RETRY:
                    return "再试一次";
                default:
                    return null;
            }
        }
    }

    /** A25：本机用户停止时只弹这句轻提示（3 秒），不留结果卡。 */
    static final String LOCAL_STOP_TOAST = "已停止投屏";

    /** 结束结果卡；本机用户停止返回 null（A25）。 */
    static Card resultCard(EndReason r, int currentResolution, long nowMs) {
        if (r == null || r.byLocalUser()) return null;
        String body = ConnectFailure.endText(r);
        CardAction action = CardAction.NONE;
        if (r.kind == EndReason.Kind.ENCODER_ERROR) {
            action = currentResolution == 720 ? CardAction.RETRY : CardAction.RETRY_720;
            if (action == CardAction.RETRY_720) body += "\n点「用 720p 重试」会改成 720p，可在画面设置里改回";
        }
        String extra = r.kind == EndReason.Kind.DENIED ? ConnectFailure.denyCountdownLine(r, nowMs) : null;
        return new Card("投屏已结束", body, extra, action);
    }

    /** A31 结果通知的正文；本机停止返回 null（不发）。 */
    static String resultNotificationText(EndReason r) {
        if (r == null || r.byLocalUser()) return null;
        return ConnectFailure.endText(r);
    }
}
