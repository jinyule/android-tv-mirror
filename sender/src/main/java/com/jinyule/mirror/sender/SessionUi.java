package com.jinyule.mirror.sender;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.TvLabel;
import com.jinyule.mirror.sender.vd.ShizukuStatus;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 「状态 → 界面」映射集中在这里（纯 Java，便于单测）：银幕卡、过程提示卡、切换卡、操作坞、结果卡、
 * 电视列表的行、切换确认、轻提示、通知（A29–A32）、结果通知（A31）。界面类只把这里给出的模型画出来。
 * 文案见 {@link Copy}（IMPL-SPEC §6），组合规则见 IMPL-SPEC §4.1、§5 和原型 index.html 的 phoneScreen / dockHtml 等。
 */
final class SessionUi {
    private SessionUi() {
    }

    /** 首次连接前 10 秒用不确定进度（IMPL-SPEC §3.1.3）。 */
    static final long INDETERMINATE_MS = 10_000;
    /** 连接中右上「已等」3 秒后出现。 */
    static final long WAITED_SHOW_MS = 3_000;
    /** 重连中 5 秒后提示卡换成「还没连上电视，继续重试」。 */
    static final long RECON_LATE_MS = 5_000;
    /** 「已接上声音」显示多久（A28 c）。 */
    static final long AUDIO_JOINED_MS = 3_000;

    // ---------------- 小工具 ----------------

    /** m:ss。 */
    static String mmss(long ms) {
        long s = Math.max(0, ms) / 1000;
        return Copy.f("%d:%02d", s / 60, s % 60);
    }

    /** 已投时长：h:mm:ss 或 m:ss。 */
    static String duration(long ms) {
        long s = Math.max(0, ms) / 1000;
        if (s >= 3600) return Copy.f("%d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60);
        return mmss(ms);
    }

    static String quote(Target t) {
        return Copy.q(t);
    }

    /** B2-1：跟手 / 观影。 */
    static String modeName(String mode) {
        return Protocol.MODE_QUALITY.equals(mode) ? Copy.P_MODE_QUALITY : Copy.P_MODE_LOW;
    }

    static String otherMode(String mode) {
        return Protocol.MODE_QUALITY.equals(mode) ? Protocol.MODE_LOW_LATENCY : Protocol.MODE_QUALITY;
    }

    static String fitText(String fit) {
        if (Protocol.FIT_COVER.equals(fit)) return Copy.P_FIT_COVER;
        if (Protocol.FIT_STRETCH.equals(fit)) return Copy.P_FIT_STRETCH;
        return Copy.P_FIT_CONTAIN;
    }

    static String fitDesc(String fit) {
        if (Protocol.FIT_COVER.equals(fit)) return Copy.P_FIT_COVER_DESC;
        if (Protocol.FIT_STRETCH.equals(fit)) return Copy.P_FIT_STRETCH_DESC;
        return Copy.P_FIT_CONTAIN_DESC;
    }

    /** 画面设置行副文：1080p · 完整显示 · 自动裁黑边。 */
    static String settingsSummary(int res, String fit, boolean crop) {
        return Copy.f(Copy.P_SETTINGS_ROW_SUB, res, fitText(fit), crop ? Copy.P_CROP_ON : Copy.P_CROP_OFF);
    }

    /** 检视 PH-m7：对话框标题里的名字先截短（约 8 个字），保证后半句能显示。 */
    static String shortName(Target t) {
        String n = t == null ? null : TvNames.show(t);
        if (n == null || n.isEmpty()) return Copy.q((String) null);
        // 末尾的短号要留住：两台同名电视就靠它分
        String code = TvNames.endsWithCode(n) ? n.substring(n.length() - TvLabel.CODE_CHARS - 1) : "";
        n = n.substring(0, n.length() - code.length());
        if (n.codePointCount(0, n.length()) > 8) n = n.substring(0, n.offsetByCodePoints(0, 7)) + "…";
        return Copy.q(n + code);
    }

    /** 电视端版本拒绝的 reason（receiver 写的是「协议版本不支持: N」）。 */
    static boolean isVersionReject(String code) {
        return code != null && code.startsWith("协议版本不支持");
    }

    static String versionOf(String code) {
        int i = code.indexOf(':');
        return i < 0 ? code : code.substring(i + 1).trim();
    }

    // ---------------- 银幕卡（IMPL-SPEC §3.1.3、§6.2） ----------------

    enum Tone {
        /** screenText2。 */
        NORMAL,
        AMBER,
        RED,
    }

    enum Glow {
        NORMAL,
        /** 普通地光淡一些（未选中电视时，原型 .dim）。 */
        DIM,
        CAST,
        FAIL,
    }

    enum Step {
        NONE,
        DOING,
        DONE,
        WARN,
    }

    enum Remote {
        NONE,
        /** 等确认：确认键实心点 glow。 */
        CONFIRM,
        /** 电视忙：实心点 screenLine。 */
        BUSY,
    }

    enum Progress {
        NONE,
        INDETERMINATE,
        DETERMINATE,
    }

    static final class Chip {
        final String text;
        final boolean warn;

        Chip(String text, boolean warn) {
            this.text = text;
            this.warn = warn;
        }
    }

    /** 银幕卡模型。title 为大字（电视名或两行提示），sub 可能为 null。 */
    static final class Screen {
        String eyebrow;
        Tone tone = Tone.NORMAL;
        boolean dot;
        /** 右上小字（已等、已投、在线…），可能为 null。 */
        String meta;
        boolean metaNum;
        String title;
        /** title 是不是电视名（否则是说明性大字，可能两行）。 */
        boolean titleIsName;
        String sub;
        /** sub 是地址（用数字字体）。 */
        boolean subNum;
        final List<Chip> chips = new ArrayList<>();
        /** 三段步骤（null 表示不画）。 */
        Step[] steps;
        String[] stepLabels;
        /** 底部一行说明（P03「可以在下面输入电视地址」），可能为 null。 */
        String foot;
        Glow glow = Glow.NORMAL;
        boolean sweep;
        Progress progress = Progress.NONE;
        float progressValue;
        Remote remote = Remote.NONE;
        /** 投屏中：已投时长的起点（墙钟），界面每秒刷新 meta。 */
        long castingSinceWallMs;
    }

    /** 首页（未投屏）输入。 */
    static final class Home {
        Target selected;
        boolean selectedFound;
        boolean searching;
        boolean searchedOnce;
        int foundCount;
        boolean noNetwork;
        boolean auth;
        Card card;
        String mode = Protocol.MODE_LOW_LATENCY;
        int resolution = 1080;
        String fit = Protocol.FIT_CONTAIN;
    }

    static Screen homeScreen(Home h) {
        Screen s = new Screen();
        Target d = h.selected;
        if (h.noNetwork && !h.auth) {
            s.eyebrow = Copy.P_SCREEN_NONET_EB;
            s.tone = Tone.RED;
            s.dot = true;
            s.title = Copy.P_SCREEN_NONET_TITLE;
            s.sub = Copy.P_SCREEN_NONET_SUB;
            s.glow = Glow.FAIL;
            return s;
        }
        if (d == null) {
            s.glow = Glow.DIM;
            if (h.searching && h.foundCount == 0) {
                s.eyebrow = Copy.P_SCREEN_SEARCHING_EB;
                s.title = Copy.P_SCREEN_SEARCHING_TITLE;
                s.sub = Copy.P_SCREEN_SEARCHING_SUB;
                s.sweep = true;
            } else if (h.searchedOnce && !h.searching && h.foundCount == 0) {
                s.eyebrow = Copy.P_SCREEN_NONE_EB;
                s.title = Copy.P_SCREEN_NONE_TITLE;
                s.sub = Copy.P_SCREEN_NONE_SUB;
                s.foot = Copy.P_SCREEN_NONE_FOOT;
            } else {
                s.eyebrow = Copy.P_SCREEN_PICK_EB;
                s.title = Copy.P_SCREEN_PICK_TITLE;
                s.sub = Copy.P_SCREEN_PICK_SUB;
            }
            return s;
        }
        String onl = h.searching ? Copy.P_SCREEN_FINDING
                : h.selectedFound ? Copy.P_SCREEN_ONLINE : h.searchedOnce ? Copy.P_SCREEN_OFFLINE : null;
        if (h.auth) {
            s.eyebrow = Copy.P_SCREEN_AUTH;
            s.tone = Tone.AMBER;
            s.dot = true;
        } else if (h.card != null) {
            s.eyebrow = h.card.eyebrow;
            s.dot = true;
            s.meta = onl;
            if (h.card.tone == CardTone.FAIL) {
                s.tone = Tone.RED;
                s.glow = Glow.FAIL;
            }
        } else if (h.selectedFound) {
            s.eyebrow = Copy.P_SCREEN_READY;
            s.tone = Tone.AMBER;
            s.dot = true;
        } else if (h.searching) {
            s.eyebrow = Copy.P_SCREEN_FINDING;
        } else if (h.searchedOnce) {
            s.eyebrow = Copy.P_SCREEN_MISSING;
        } else {
            s.eyebrow = Copy.P_SCREEN_LAST_USED;
        }
        s.title = Copy.verbatim(TvNames.show(d));
        s.titleIsName = true;
        boolean named = TvNames.given(d, null) != null;
        if (named && !d.nameIsAddress()) {
            // 起过名：小字写原名好对照电视，地址在列表里
            s.sub = Copy.f(CopyHome.HM_NAME_WAS, TvNames.original(d, null));
        } else if (named || !d.nameIsAddress()) {
            s.sub = d.address();
            s.subNum = true;
        }
        s.chips.add(new Chip(modeName(h.mode), false));
        s.chips.add(new Chip(h.resolution + "p", false));
        s.chips.add(new Chip(fitText(h.fit), false));
        return s;
    }

    /** 投屏会话（连接中 / 投屏中 / 重连中）的银幕卡。 */
    static Screen sessionScreen(SessionStatus st, long nowWallMs) {
        Screen s = new Screen();
        s.title = Copy.verbatim(TvNames.show(st.target));
        s.titleIsName = true;
        if (st.firstConnection()) {
            ConnectFailure k = st.failure;
            boolean wait = st.phase == SessionStatus.Phase.WAIT_CONFIRM || st.phase == SessionStatus.Phase.BUSY;
            s.tone = Tone.AMBER;
            s.dot = true;
            s.metaNum = true;
            if (wait) {
                boolean busy = st.phase == SessionStatus.Phase.BUSY;
                s.eyebrow = busy ? Copy.P_SCREEN_BUSY_EB : Copy.P_SCREEN_CONFIRM_EB;
                s.meta = Copy.f(Copy.P_SCREEN_WAITED_FULL, mmss(st.waitedMs));
                s.title = busy ? Copy.P_SCREEN_BUSY_TITLE : Copy.P_SCREEN_CONFIRM_TITLE;
                if (k == ConnectFailure.FIRST_SCAN) {
                    s.eyebrow = CopyTrust.TR_SCANONLY_EB;
                    s.title = CopyTrust.TR_SCANONLY_TITLE;
                }
                s.titleIsName = false;
                s.remote = busy ? Remote.BUSY : Remote.CONFIRM;
                s.steps = new Step[] {Step.DONE, Step.DONE, Step.DOING};
                s.stepLabels = new String[] {Copy.P_STEP_NET, Copy.P_STEP_RECEIVER, Copy.P_STEP_CONFIRM};
            } else {
                s.eyebrow = Copy.P_SCREEN_CONNECTING;
                s.meta = st.waitedMs >= WAITED_SHOW_MS ? Copy.f(Copy.P_SCREEN_WAITED, mmss(st.waitedMs)) : null;
                s.sub = k == ConnectFailure.UNREACHABLE ? Copy.P_SCREEN_CONN_SUB_UNREACHABLE
                        : k == ConnectFailure.RECEIVER_NOT_RUNNING ? Copy.P_SCREEN_CONN_SUB_REFUSED
                        : k == ConnectFailure.HANDSHAKE ? Copy.P_SCREEN_CONN_SUB_HANDSHAKE
                        : Copy.P_SCREEN_CONN_SUB_NULL;
                Step s1 = k == ConnectFailure.UNREACHABLE ? (st.waitedMs >= 30_000 ? Step.WARN : Step.DOING)
                        : k != null ? Step.DONE : Step.DOING;
                Step s2 = k == ConnectFailure.HANDSHAKE ? Step.WARN
                        : k == ConnectFailure.RECEIVER_NOT_RUNNING ? Step.DOING : Step.NONE;
                s.steps = new Step[] {s1, s2, Step.NONE};
                s.stepLabels = new String[] {Copy.P_STEP_NET, Copy.P_STEP_RECEIVER, Copy.P_STEP_PICTURE};
            }
            progress(s, st.waitedMs, st.budgetMs, true);
            return s;
        }
        if (st.phase == SessionStatus.Phase.CONNECTED) {
            s.eyebrow = Copy.P_SCREEN_CASTING_EB;
            s.tone = Tone.AMBER;
            s.dot = true;
            s.glow = Glow.CAST;
            s.castingSinceWallMs = st.castingSinceWallMs;
            s.meta = castingMeta(st.castingSinceWallMs, nowWallMs);
            s.metaNum = true;
            boolean silent = st.audio != SessionStatus.Audio.ON;
            s.sub = Copy.f(silent ? Copy.P_SCREEN_CASTING_SUB_SILENT : Copy.P_SCREEN_CASTING_SUB, modeName(st.mode));
            s.chips.add(new Chip(st.resolution + "p", false));
            int fps = st.compatPlayback ? 30 : st.targetFps > 0 ? st.targetFps : 60;
            s.chips.add(new Chip(Copy.f(Copy.P_CHIP_FPS, fps), st.compatPlayback));
            s.chips.add(new Chip(silent ? Copy.P_CHIP_AUDIO_OFF : Copy.P_CHIP_AUDIO_ON, silent));
            return s;
        }
        // 重连中（含切换中旧电视已断、只剩候选）
        s.tone = Tone.RED;
        s.dot = true;
        s.glow = Glow.FAIL;
        s.metaNum = true;
        SessionStatus.Switching sw = st.switching;
        if (st.onlyCandidateLeft()) {
            if (sw.oldEndedByTv) {
                s.eyebrow = Copy.P_SCREEN_X_ENDED_EB;
                s.meta = Copy.P_SCREEN_X_ENDED_COUNT;
                s.sub = Copy.f(Copy.P_SCREEN_X_ENDED_SUB, Copy.q(st.target));
            } else {
                s.eyebrow = Copy.P_SCREEN_RECON_LOST_EB;
                s.meta = Copy.P_SCREEN_RECON_LOST_COUNT;
                s.sub = Copy.P_SCREEN_RECON_LOST_SUB;
            }
            s.metaNum = false;
        } else {
            s.eyebrow = Copy.P_SCREEN_RECON_EB;
            s.meta = Copy.f(Copy.P_SCREEN_RECON_COUNT, (int) Math.min(st.waitedMs / 1000, st.budgetMs / 1000));
            s.sub = Copy.P_SCREEN_RECON_SUB;
            progress(s, st.waitedMs, st.budgetMs, false);
        }
        s.steps = new Step[] {Step.WARN, Step.NONE, Step.NONE};
        s.stepLabels = new String[] {Copy.P_STEP_NET, Copy.P_STEP_RECEIVER, Copy.P_STEP_PICTURE};
        return s;
    }

    static String castingMeta(long sinceWallMs, long nowWallMs) {
        if (sinceWallMs <= 0) return null;
        return Copy.f(Copy.P_SCREEN_CASTING_DUR, duration(nowWallMs - sinceWallMs));
    }

    private static void progress(Screen s, long waitedMs, long budgetMs, boolean first) {
        if (first && waitedMs < INDETERMINATE_MS) {
            s.progress = Progress.INDETERMINATE;
            return;
        }
        s.progress = Progress.DETERMINATE;
        s.progressValue = budgetMs <= 0 ? 0 : Math.min(1f, waitedMs / (float) budgetMs);
    }

    // ---------------- 提示卡（结果卡、过程提示卡、通知权限卡） ----------------

    enum CardTone {
        /** 失败（可重试）：银幕卡眉题红色 + 红色地光。 */
        FAIL,
        /** 正常结束。 */
        END,
        /** 没开始。 */
        NONE,
    }

    enum CardKind {
        /** 图标底 surface2 / text2。 */
        NEUTRAL,
        /** 图标底 amberSoft / amberText。 */
        WARN,
        /** 图标底 redSoft / red。 */
        ERR,
    }

    enum CardAction {
        /** A27：保存 720p 后对同一台电视重新开始（新的一次投屏，会弹授权）。 */
        RETRY_720,
        /** A27：已经是 720p 时「再试一次」。 */
        RETRY,
        /** 被接管后「再次投屏」。 */
        START,
        /** 连不上时「修改电视地址」。 */
        EDIT_ADDRESS,
        /** P35「去开启通知」。 */
        NOTIF_SETTINGS,
        VD_SHOW_OPTIONS,
        VD_REACTIVATE,
        VD_USE_SCREEN,
        VD_MOVE,
        VD_CHANGE,
        VD_RELAUNCH,
        VD_MOVE_BACK,
        /** V59「重新准备」：按选路准备镜投助手（WP-P1-UI-B；IMPL-SPEC §12.10.7）。 */
        VD_HELPER_PREPARE,
        /** 第 53 节「网络有点慢」：改用观影 / 改用 720p，各配一个不用。 */
        TIP_USE_QUALITY,
        TIP_NO_QUALITY,
        TIP_USE_720,
        TIP_NO_720,
        /** 从桌面图标进来没找到电视：再走一遍同一个图标（day4-shortcut，由 {@link HomeShortcut} 处理）。 */
        SHORTCUT_RETRY,
        /** 图标指的电视不在列表里：扫码添加（day4-shortcut）。 */
        SHORTCUT_SCAN,
        /** 手机没让往桌面放图标：去打开「桌面快捷方式」（day4-shortcut2）。 */
        SHORTCUT_ALLOW,
        /** 第 51 节「去扫码」：打开扫码页。 */
        SCAN,
    }

    static final class CardButton {
        final String label;
        final CardAction action;

        CardButton(String label, CardAction action) {
            this.label = label;
            this.action = action;
        }
    }

    /** 提示卡模型（IMPL-SPEC §3.1.6）。 */
    static final class Card {
        final String eyebrow;
        final CardTone tone;
        final CardKind kind;
        /** 图标名（ic_ui_ 后面的部分）。 */
        final String icon;
        final String title;
        final String body;
        /** A26 倒数（第二段），可能为 null。 */
        final String extra;
        /** 技术信息（CODE 字体），可能为 null。 */
        final String code;
        final List<CardButton> buttons;
        /** 失败可重试：主按钮变「重新连接 · 电视名」。 */
        final boolean retry;

        Card(String eyebrow, CardTone tone, CardKind kind, String icon, String title, String body, String extra,
             String code, List<CardButton> buttons, boolean retry) {
            this.eyebrow = eyebrow;
            this.tone = tone;
            this.kind = kind;
            this.icon = icon;
            this.title = title;
            this.body = body;
            this.extra = extra;
            this.code = code;
            this.buttons = Collections.unmodifiableList(buttons);
            this.retry = retry;
        }

        CardAction firstAction() {
            return buttons.isEmpty() ? null : buttons.get(0).action;
        }
    }

    private static Card card(String eb, CardTone tone, CardKind kind, String icon, String title, String body) {
        return new Card(eb, tone, kind, icon, title, body, null, null, new ArrayList<>(), false);
    }

    private static List<CardButton> buttons(CardButton... b) {
        List<CardButton> l = new ArrayList<>();
        Collections.addAll(l, b);
        return l;
    }

    /** 结束结果卡（IMPL-SPEC §6.6）；本机用户停止返回 null（A25）。 */
    static Card resultCard(EndReason r, int currentResolution, long nowMs) {
        return resultCard(r, currentResolution, nowMs, ShizukuStatus.MIN_SDK);
    }

    /** @param sdk 手机系统版本：Android 10 及以下锁屏结果卡不出「锁屏也不停的投法」（检视 m9，单独投不可用） */
    static Card resultCard(EndReason r, int currentResolution, long nowMs, int sdk) {
        if (r == null || r.byLocalUser()) return null;
        switch (r.kind) {
            case AUTH_CANCELLED:
                return card(Copy.P_END_NONE_EB, CardTone.NONE, CardKind.NEUTRAL, "info", Copy.P_END_NONE_EB,
                        Copy.P_END_CANCELLED_AUTH_B);
            case TARGET_LOST:
                return card(Copy.P_END_NONE_EB, CardTone.NONE, CardKind.NEUTRAL, "info", Copy.P_END_NONE_EB,
                        Copy.P_END_TARGET_LOST_B);
            case NO_CAPTURE_GRANT:
                return card(Copy.P_END_NONE_EB, CardTone.NONE, CardKind.NEUTRAL, "info", Copy.P_END_NONE_EB,
                        Copy.P_END_NO_GRANT_B);
            case TV_ENDED: {
                String code = r.code == null || r.code.isEmpty() ? Protocol.BYE_USER : r.code;
                String body = Protocol.BYE_USER.equals(code) ? Copy.P_END_TV_USER_B
                        : Protocol.BYE_TV_EXIT.equals(code) ? Copy.P_END_TV_EXIT_B : Copy.P_END_TV_OTHER_B;
                return new Card(Copy.P_SCREEN_EB_END, CardTone.END, CardKind.NEUTRAL, "tv", Copy.P_END_TV_T, body,
                        null, Copy.f(Copy.P_END_CODE, "电视发来 BYE reason=" + code), new ArrayList<>(), false);
            }
            case REPLACED:
                return new Card(Copy.P_END_TAKEN_OVER_EB, CardTone.END, CardKind.NEUTRAL, "phone",
                        Copy.P_END_TAKEN_OVER_T, Copy.P_END_TAKEN_OVER_B, null, null,
                        buttons(new CardButton(Copy.P_END_TAKEN_OVER_BTN, CardAction.START)), false);
            case DENIED:
                if (EndReason.CODE_FIRST_VISIT.equals(r.code) && !EndReason.DENY_SCOPE_IDLE.equals(r.denyScope)) {
                    return new Card(CopyTrust.TR_DENIED_EB, CardTone.END, CardKind.NEUTRAL, "x", CopyTrust.TR_DENIED_T,
                            CopyTrust.TR_DENIED_B, denyCountdownLine(r, nowMs), null, scanButton(), false);
                }
                if (EndReason.DENY_SCOPE_IDLE.equals(r.denyScope)) {
                    return card(Copy.P_END_DENIED_IDLE_EB, CardTone.END, CardKind.NEUTRAL, "tv",
                            Copy.P_END_DENIED_IDLE_T, Copy.P_END_DENIED_IDLE_B);
                }
                return new Card(Copy.P_END_DENIED_BUSY_EB, CardTone.END, CardKind.NEUTRAL, "x",
                        Copy.P_END_DENIED_BUSY_T, Copy.P_END_DENIED_BUSY_B, denyCountdownLine(r, nowMs), null,
                        new ArrayList<>(), false);
            case REJECTED:
                if (EndReason.CODE_MEDIA_STUCK.equals(r.code)) {
                    return card(CopyTvStuck.TS_EB, CardTone.FAIL, CardKind.ERR, "tv", CopyTvStuck.TS_T, CopyTvStuck.TS_B);
                }
                if (isVersionReject(r.code)) {
                    return card(Copy.P_END_VERSION_EB, CardTone.FAIL, CardKind.ERR, "alert", Copy.P_END_VERSION_T,
                            Copy.f(Copy.P_END_VERSION_B, versionOf(r.code)));
                }
                return card(Copy.P_END_REJECTED_T, CardTone.FAIL, CardKind.ERR, "alert", Copy.P_END_REJECTED_T,
                        Copy.f(Copy.P_END_REJECTED_B, r.code == null ? "" : r.code));
            case FIRST_TIMEOUT: {
                ConnectFailure k = r.failure == null ? ConnectFailure.UNREACHABLE : r.failure;
                String title;
                switch (k) {
                    case RECEIVER_NOT_RUNNING:
                        title = Copy.P_END_TIMEOUT_REFUSED_T;
                        break;
                    case NEED_CONFIRM:
                        title = Copy.P_END_TIMEOUT_NEED_CONFIRM_T;
                        break;
                    case BUSY:
                        title = Copy.P_END_TIMEOUT_BUSY_T;
                        break;
                    case FIRST_VISIT:
                    case FIRST_BUSY:
                    case FIRST_SCAN:
                        return new Card(Copy.P_SCREEN_EB_FAIL, CardTone.FAIL, CardKind.WARN, "alert",
                                k == ConnectFailure.FIRST_VISIT ? CopyTrust.TR_TIMEOUT_T
                                        : k == ConnectFailure.FIRST_SCAN ? CopyTrust.TR_SCANONLY_T : Copy.P_END_TIMEOUT_BUSY_T,
                                Copy.hint(k), null, null, scanButton(), true);
                    case HANDSHAKE:
                        title = Copy.P_END_TIMEOUT_HANDSHAKE_T;
                        break;
                    default:
                        title = Copy.P_END_TIMEOUT_UNREACHABLE_T;
                        break;
                }
                List<CardButton> b = k == ConnectFailure.UNREACHABLE
                        ? buttons(new CardButton(Copy.P_END_EDIT_ADDRESS, CardAction.EDIT_ADDRESS)) : new ArrayList<>();
                return new Card(Copy.P_SCREEN_EB_FAIL, CardTone.FAIL, CardKind.WARN, "alert", title, Copy.hint(k),
                        null, null, b, true);
            }
            case RECONNECT_FAILED:
                return new Card(Copy.P_SCREEN_EB_FAIL, CardTone.FAIL, CardKind.WARN, "link", Copy.P_END_RECON_FAILED_T,
                        Copy.hint(r.failure), null, null, new ArrayList<>(), true);
            case SWITCH_FAILED_OLD_LOST:
                return new Card(Copy.P_SCREEN_EB_FAIL, CardTone.FAIL, CardKind.WARN, "link",
                        Copy.f(Copy.P_END_SWITCH_BOTH_LOST_T, Copy.q(r.target), Copy.q(r.other)),
                        Copy.P_HINT_UNREACHABLE, null, null, new ArrayList<>(), true);
            case VD_LOST:
                // V59（WP-P1-UI-B；IMPL-SPEC §12.10.7）：内置路径上停的是镜投助手，眉题不变，标题说具体是谁停了
                if (EndReason.CODE_VD_LOST_HELPER.equals(r.code)) {
                    return new Card(Copy.VD_END_LOST_EB, CardTone.FAIL, CardKind.WARN, "power",
                            CopyVdHelper.VD_HR_END_TITLE, CopyVdHelper.VD_HR_END_BODY, null, null,
                            buttons(new CardButton(CopyVdHelper.VD_HR_END_ACT, CardAction.VD_HELPER_PREPARE),
                                    new CardButton(Copy.VD_END_LOST_ACT_SCREEN, CardAction.VD_USE_SCREEN)), false);
                }
                // dev-verify-4 A2：原型是失败样式（红点红字 + 红色地光）
                return new Card(Copy.VD_END_LOST_EB, CardTone.FAIL, CardKind.WARN, "power",
                        Copy.VD_END_LOST_TITLE, Copy.VD_END_LOST_BODY, null, null,
                        buttons(new CardButton(Copy.VD_END_LOST_ACT_REACT, CardAction.VD_REACTIVATE),
                                new CardButton(Copy.VD_END_LOST_ACT_SCREEN, CardAction.VD_USE_SCREEN)), false);
            case PROJECTION_STOPPED:
                if (EndReason.CODE_SCREEN_OFF.equals(r.code)) {
                    return new Card(Copy.P_END_LOCK_EB, CardTone.END, CardKind.NEUTRAL, "lock", Copy.P_END_LOCK_T,
                            Copy.P_END_LOCK_B, null, null, VdUi.supported(sdk)
                            ? buttons(new CardButton(Copy.VD_LOCK_CTA, CardAction.VD_SHOW_OPTIONS)) : buttons(), false);
                }
                return card(Copy.P_END_SHARE_STOPPED_T, CardTone.END, CardKind.NEUTRAL, "info",
                        Copy.P_END_SHARE_STOPPED_T, Copy.P_END_SHARE_STOPPED_B);
            case ENCODER_ERROR: {
                boolean is720 = currentResolution == 720;
                return new Card(Copy.P_END_ENCODER_EB, CardTone.FAIL, CardKind.ERR, "alert", Copy.P_END_ENCODER_T,
                        is720 ? Copy.P_END_ENCODER_B_AGAIN : Copy.P_END_ENCODER_B_720, null,
                        r.detail == null ? null : Copy.f(Copy.P_END_CODE, r.detail),
                        buttons(is720 ? new CardButton(Copy.P_END_ENCODER_BTN_AGAIN, CardAction.RETRY)
                                : new CardButton(Copy.P_END_ENCODER_BTN_720, CardAction.RETRY_720)), false);
            }
            case SERVICE_DESTROYED:
            default:
                return card(Copy.P_SCREEN_EB_END, CardTone.END, CardKind.NEUTRAL, "info", Copy.P_END_SERVICE_T,
                        Copy.P_END_SERVICE_B);
        }
    }

    static Card vdAppCard(VdUi.Live live) {
        String name = live.app.label;
        switch (live.mask()) {
            case PROTECTED:
                return new Card(null, CardTone.NONE, CardKind.WARN, "shield", Copy.VD_BLACK_TITLE,
                        Copy.f(Copy.VD_BLACK_BODY, name), null, null,
                        buttons(new CardButton(Copy.VD_BLACK_ACT_TOPHONE, CardAction.VD_MOVE),
                                new CardButton(Copy.VD_ACT_CHANGE_APP, CardAction.VD_CHANGE)), false);
            case EXITED:
                // dev-verify-4 C6：图标按原型（App 已退出 = 后台屏，App 在手机上 = 移回手机）
                return new Card(null, CardTone.NONE, CardKind.WARN, "vd", Copy.f(Copy.VD_EXITED_TITLE, name),
                        Copy.VD_EXITED_BODY, null, null,
                        buttons(new CardButton(Copy.VD_EXITED_ACT, CardAction.VD_RELAUNCH),
                                new CardButton(Copy.VD_ACT_CHANGE_APP, CardAction.VD_CHANGE)), false);
            case PHONE:
                return new Card(null, CardTone.NONE, CardKind.WARN, "tophone", Copy.f(Copy.VD_ONPHONE_TITLE, name),
                        Copy.f(Copy.VD_ONPHONE_BODY, name), null, null,
                        buttons(new CardButton(Copy.VD_ONPHONE_ACT, CardAction.VD_MOVE_BACK)), false);
            default: return null;
        }
    }

    /** A26：被拒后的倒数句，倒数结束或 idle 时返回 null。 */
    static String denyCountdownLine(EndReason r, long nowMs) {
        long left = r == null ? 0 : r.denyLeftSec(nowMs);
        if (left <= 0) return null;
        return Copy.f(EndReason.CODE_FIRST_VISIT.equals(r.code) ? CopyTrust.TR_DENIED_LEFT : Copy.P_END_DENIED_BUSY_LEFT, left);
    }

    /** 过程提示卡（连接中 / 重连中，不可关，IMPL-SPEC §6.5）；没有时返回 null。 */
    static Card explainCard(SessionStatus st, String phoneName) {
        if (st.firstConnection()) {
            ConnectFailure k = st.failure;
            if (k == null) return null;
            switch (k) {
                case UNREACHABLE:
                    return card(null, CardTone.NONE, CardKind.WARN, "alert", Copy.P_EXPLAIN_UNREACHABLE_T,
                            Copy.P_EXPLAIN_UNREACHABLE_B);
                case RECEIVER_NOT_RUNNING:
                    return card(null, CardTone.NONE, CardKind.WARN, "info", Copy.P_EXPLAIN_REFUSED_T,
                            Copy.P_EXPLAIN_REFUSED_B);
                case HANDSHAKE:
                    return card(null, CardTone.NONE, CardKind.WARN, "alert", Copy.P_EXPLAIN_HANDSHAKE_T,
                            Copy.P_EXPLAIN_HANDSHAKE_B);
                case NEED_CONFIRM:
                    return card(null, CardTone.NONE, CardKind.WARN, "remote", Copy.P_EXPLAIN_NEED_CONFIRM_T,
                            Copy.f(Copy.P_EXPLAIN_NEED_CONFIRM_B, phoneName == null || phoneName.isEmpty() ? ""
                                    : Copy.q(phoneName)));
                case FIRST_VISIT:
                    return new Card(null, CardTone.NONE, CardKind.WARN, "remote", CopyTrust.TR_WAIT_T,
                            phoneName == null || phoneName.isEmpty() ? CopyTrust.TR_WAIT_B_NONAME
                                    : Copy.f(CopyTrust.TR_WAIT_B, Copy.q(phoneName)), null, null, scanButton(), false);
                case FIRST_BUSY:
                    return new Card(null, CardTone.NONE, CardKind.NEUTRAL, "info", CopyTrust.TR_BUSY_T,
                            CopyTrust.TR_BUSY_B, null, null, scanButton(), false);
                case FIRST_SCAN:
                    return new Card(null, CardTone.NONE, CardKind.WARN, "scan", CopyTrust.TR_SCANONLY_T,
                            CopyTrust.TR_SCANONLY_B, null, null, scanButton(), false);
                default:
                    return card(null, CardTone.NONE, CardKind.NEUTRAL, "info", Copy.P_EXPLAIN_BUSY_T,
                            Copy.P_EXPLAIN_BUSY_B);
            }
        }
        if (st.phase != SessionStatus.Phase.RECONNECTING || st.onlyCandidateLeft()) return null;
        if (st.waitedMs >= RECON_LATE_MS) {
            return card(null, CardTone.NONE, CardKind.WARN, "link", Copy.P_EXPLAIN_RECON_LATE_T,
                    Copy.hint(st.failure) + Copy.P_EXPLAIN_RECON_LATE_TAIL);
        }
        return card(null, CardTone.NONE, CardKind.WARN, "link", Copy.P_EXPLAIN_RECON_T, Copy.P_EXPLAIN_RECON_B);
    }

    private static List<CardButton> scanButton() {
        return buttons(new CardButton(CopyTrust.TR_SCAN, CardAction.SCAN));
    }

    /** 一屏只摆一张提示卡：按先后给出候选（没有的传 null），取第一张。 */
    static Card first(Card... candidates) {
        for (Card c : candidates) if (c != null) return c;
        return null;
    }

    /** P35：没有通知权限时投屏页的提示卡。 */
    static Card notificationsOffCard() {
        return new Card(null, CardTone.NONE, CardKind.WARN, "bell", Copy.P_NOTIF_OFF_TITLE, Copy.P_NOTIF_OFF_BODY,
                null, null, buttons(new CardButton(Copy.P_NOTIF_OFF_BTN, CardAction.NOTIF_SETTINGS)), false);
    }

    // ---------------- 常驻提示行（A13、A28） ----------------

    enum RowKind {
        /** 没有声音 · 去开启。 */
        WARN,
        /** 已接上声音（3 秒）。 */
        OK,
        PLAIN,
    }

    static final class InfoRow {
        final RowKind kind;
        final String icon;
        final String text;
        /** 右侧文字链接（「去开启」），可能为 null。 */
        final String link;

        InfoRow(RowKind kind, String icon, String text, String link) {
            this.kind = kind;
            this.icon = icon;
            this.text = text;
            this.link = link;
        }
    }

    /**
     * 投屏中的常驻提示行。
     *
     * @param audioJoinedRecently 3 秒内收到过「已接上声音」
     */
    static List<InfoRow> infoRows(SessionStatus st, boolean audioJoinedRecently) {
        List<InfoRow> rows = new ArrayList<>();
        if (st.audio == SessionStatus.Audio.NO_PERMISSION) {
            rows.add(new InfoRow(RowKind.WARN, "micoff", Copy.P_AUDIO_OFF, Copy.P_AUDIO_ENABLE));
        } else if (st.audio == SessionStatus.Audio.JOIN_FAILED) {
            rows.add(new InfoRow(RowKind.PLAIN, "micoff", Copy.P_AUDIO_JOIN_FAILED, null));
        } else if (st.audio == SessionStatus.Audio.ON && audioJoinedRecently) {
            rows.add(new InfoRow(RowKind.OK, "check", Copy.P_AUDIO_JOINED, null));
        }
        if (st.compatPlayback) rows.add(new InfoRow(RowKind.PLAIN, "info", Copy.P_COMPAT, null));
        return rows;
    }

    // ---------------- 切换卡（A20，IMPL-SPEC §3.1.8） ----------------

    enum SwitchAction {
        CANCEL_SWITCH,
        /** 只剩候选：停止投屏 = 取消切换，原因用旧电视那边的（n4、检视 PH-M6）。 */
        STOP,
    }

    static final class SwitchCard {
        final String eyebrow;
        final String meta;
        final String title;
        final String sub;
        final String button;
        final SwitchAction action;

        SwitchCard(String eyebrow, String meta, String title, String sub, String button, SwitchAction action) {
            this.eyebrow = eyebrow;
            this.meta = meta;
            this.title = title;
            this.sub = sub;
            this.button = button;
            this.action = action;
        }
    }

    static SwitchCard switchCard(SessionStatus st) {
        return switchCard(st, Copy::q);
    }

    static SwitchCard switchCard(SessionStatus st, java.util.function.Function<Target, String> name) {
        SessionStatus.Switching sw = st.switching;
        if (sw == null) return null;
        String x = name.apply(st.target);
        String y = name.apply(sw.to);
        String eb = sw.phase == SessionStatus.Phase.WAIT_CONFIRM ? Copy.P_SW_EB_CONFIRM : Copy.P_SW_EB;
        String title;
        if (sw.phase == SessionStatus.Phase.WAIT_CONFIRM) {
            title = Copy.f(Copy.P_SW_TITLE_CONFIRM, y);
        } else if (sw.phase == SessionStatus.Phase.BUSY) {
            title = Copy.f(sw.failure == ConnectFailure.FIRST_SCAN ? CopyTrust.TR_SCANONLY_SW : Copy.P_SW_TITLE_BUSY, y);
        } else if (sw.failure == ConnectFailure.UNREACHABLE && sw.waitedMs >= WAITED_SHOW_MS) {
            title = Copy.f(Copy.P_SW_TITLE_UNREACHABLE, y);
        } else if (st.reconnectingGoneOld()) {
            title = Copy.f(Copy.P_SW_TITLE_BACK, y);
        } else {
            title = Copy.f(Copy.P_SW_TITLE, y);
        }
        String sub;
        switch (sw.old) {
            case CASTING:
                sub = Copy.f(Copy.P_SW_SUB, x, y);
                break;
            case RECONNECTING:
                sub = Copy.f(Copy.P_SW_SUB_RECON, x, y);
                break;
            default:
                sub = st.reconnectingGoneOld() ? Copy.f(Copy.P_SW_SUB_BACK, x)
                        : Copy.f(sw.oldEndedByTv ? Copy.P_SW_SUB_X_ENDED : Copy.P_SW_SUB_LOST, x, y);
                break;
        }
        boolean only = st.onlyCandidateLeft();
        return new SwitchCard(eb, Copy.f(Copy.P_SW_WAITED, mmss(sw.waitedMs)), title, sub,
                only ? Copy.P_CTA_STOP : Copy.P_SW_CANCEL, only ? SwitchAction.STOP : SwitchAction.CANCEL_SWITCH);
    }

    // ---------------- 操作坞（IMPL-SPEC §3.1.1、§6.4） ----------------

    enum DockVariant {
        PRIMARY,
        DISABLED,
        GHOST,
        STOP,
        BUSY,
    }

    enum DockAction {
        NONE,
        START,
        CANCEL,
        STOP,
    }

    static final class Dock {
        final String pre;
        final String label;
        /** 主按钮里单独截断的电视名，可能为 null。 */
        final String name;
        final DockVariant variant;
        final DockAction action;

        Dock(String pre, String label, String name, DockVariant variant, DockAction action) {
            this.pre = pre;
            this.label = label;
            this.name = name;
            this.variant = variant;
            this.action = action;
        }
    }

    static Dock homeDock(Home h) {
        if (h.auth) return new Dock(Copy.P_DOCK_AUTH, Copy.P_CTA_AUTH, null, DockVariant.BUSY, DockAction.NONE);
        if (h.selected == null) {
            String pre = h.noNetwork ? Copy.P_DOCK_NONET : h.searching ? Copy.P_DOCK_SEARCHING : Copy.P_DOCK_PICK;
            return new Dock(pre, Copy.P_CTA_START, null, DockVariant.DISABLED, DockAction.NONE);
        }
        boolean retry = h.card != null && h.card.retry;
        return new Dock(retry ? "" : Copy.P_DOCK_START, retry ? Copy.P_CTA_RETRY : Copy.P_CTA_START,
                TvNames.show(h.selected), DockVariant.PRIMARY, DockAction.START);
    }

    static Dock sessionDock(SessionStatus st) {
        if (st.firstConnection()) {
            String pre = st.phase == SessionStatus.Phase.WAIT_CONFIRM ? Copy.P_DOCK_CONFIRM
                    : st.failure == ConnectFailure.FIRST_SCAN ? CopyTrust.TR_SCANONLY_DOCK
                    : st.phase == SessionStatus.Phase.BUSY ? Copy.P_DOCK_BUSY : Copy.P_DOCK_WAIT;
            return new Dock(pre, Copy.P_CTA_CANCEL, null, DockVariant.GHOST, DockAction.CANCEL);
        }
        return new Dock("", Copy.P_CTA_STOP, null, DockVariant.STOP, DockAction.STOP);
    }

    // ---------------- 电视列表（IMPL-SPEC §3.1.4、§6.3） ----------------

    /** 行副文里地址后面的状态（「在线」用 amberText）。 */
    static final class RowMeta {
        final String text;
        final boolean online;

        RowMeta(String text, boolean online) {
            this.text = text;
            this.online = online;
        }
    }

    static RowMeta rowMeta(TvList.Item it, boolean searching, boolean searchedOnce) {
        return rowMeta(it, searching, searchedOnce, false);
    }

    /**
     * @param sessionLost 会话已认定这台断开了（投屏中列表的 {@link RowRole#CURRENT_GONE}，右侧标「已断开」）：
     *                    当前会话状态优先于上次发现结果，副文不再写「在线」，也不写「正在找 / 没找到」（联动 R3-3）
     */
    static RowMeta rowMeta(TvList.Item it, boolean searching, boolean searchedOnce, boolean sessionLost) {
        if (sessionLost) return new RowMeta(it.target.nameIsAddress() ? Copy.P_DEV_MANUAL : null, false);
        if (it.found) return new RowMeta(Copy.P_DEV_ONLINE, true);
        if (searching) return new RowMeta(Copy.P_DEV_FINDING, false);
        if (it.target.nameIsAddress()) return new RowMeta(Copy.P_DEV_MANUAL, false);
        if (it.inHistory) return new RowMeta(searchedOnce ? Copy.P_DEV_MISSING : Copy.P_DEV_RECENT, false);
        return new RowMeta(searchedOnce ? Copy.P_DEV_MISSING : null, false);
    }

    /** 投屏中展开列表时一行右侧的东西。 */
    enum RowRole {
        /** 当前那台：标签「正在投 / 正在重连 / 正在连接」，不可点。 */
        CURRENT,
        /** m7：只剩候选时的旧电视：标签「已断开」，点了 = 改选目标（重新连它）。 */
        CURRENT_GONE,
        /** 正在切换过去的那台：标签「切换中」，不可点。 */
        CANDIDATE,
        /** 其他：右箭头，点了确认切换。 */
        OTHER,
    }

    static RowRole rowRole(boolean isCurrent, boolean isCandidate, SessionStatus st) {
        if (isCandidate && !st.reconnectingGoneOld()) return RowRole.CANDIDATE;
        if (isCurrent) {
            if (st.reconnectingGoneOld()) return RowRole.CANDIDATE;
            return st.onlyCandidateLeft() ? RowRole.CURRENT_GONE : RowRole.CURRENT;
        }
        return RowRole.OTHER;
    }

    static String currentTag(SessionStatus st) {
        if (st.firstConnection()) return Copy.P_TAG_CONNECTING;
        if (st.phase == SessionStatus.Phase.RECONNECTING) return Copy.P_TAG_RECONNECTING;
        return Copy.P_TAG_CASTING;
    }

    // ---------------- 切换确认对话框（A20，IMPL-SPEC §3.1.10） ----------------

    static final class Ask {
        final String title;
        final String body;
        final String ok;

        Ask(String title, String body, String ok) {
            this.title = title;
            this.body = body;
            this.ok = ok;
        }
    }

    static Ask ask(SessionStatus st, Target to) {
        return ask(st, to, SessionUi::shortName);
    }

    static Ask ask(SessionStatus st, Target to, java.util.function.Function<Target, String> titleName) {
        String x = titleName.apply(st.target);
        String y = titleName.apply(to);
        if (st.firstConnection()) {
            return new Ask(Copy.f(Copy.P_ASK_RETARGET_TITLE, y), Copy.f(Copy.P_ASK_RETARGET_BODY, Copy.q(st.target)),
                    Copy.P_ASK_OK_RETARGET);
        }
        SessionStatus.Switching sw = st.switching;
        if (sw != null && st.onlyCandidateLeft()) {
            if (to.sameAddress(st.target)) {
                return new Ask(Copy.f(Copy.P_ASK_BACK_TITLE, y),
                        Copy.f(Copy.P_ASK_BACK_BODY, Copy.q(sw.to), Copy.q(to)), Copy.P_ASK_OK_SWITCH);
            }
            return new Ask(Copy.f(Copy.P_ASK_RESWITCH_TITLE, y), Copy.f(Copy.P_ASK_RESWITCH_LOST_BODY, Copy.q(sw.to),
                    Copy.q(to)), Copy.P_ASK_OK_SWITCH);
        }
        if (sw != null) {
            return new Ask(Copy.f(Copy.P_ASK_RESWITCH_TITLE, y),
                    Copy.f(Copy.P_ASK_RESWITCH_BODY, Copy.q(sw.to), Copy.q(to), Copy.q(st.target)),
                    Copy.P_ASK_OK_SWITCH);
        }
        String body = Copy.f(Copy.P_ASK_SWITCH_BODY, Copy.q(st.target), Copy.q(to));
        if (st.phase == SessionStatus.Phase.RECONNECTING) {
            body += Copy.f(Copy.P_ASK_SWITCH_BODY_RECON, Copy.q(st.target));
        }
        return new Ask(Copy.f(Copy.P_ASK_SWITCH_TITLE, x, y), body, Copy.P_ASK_OK_SWITCH);
    }

    // ---------------- 轻提示 ----------------

    /** A25：本机用户停止后的轻提示（还没投上 = 已取消投屏）。 */
    static String localStopSnack(EndReason r) {
        if (EndReason.CODE_VD_MOVED.equals(r.code)) return Copy.f(Copy.VD_SNACK_MOVED, r.detail);
        if (EndReason.CODE_VD_STOPPED.equals(r.code)) return Copy.f(Copy.VD_SNACK_STOPPED, r.detail);
        if (EndReason.CODE_VD_STOPPED_ON_PHONE.equals(r.code)) return Copy.f(Copy.VD_SNACK_STOPPED_ONPHONE, r.detail);
        return EndReason.CODE_BEFORE_CAST.equals(r.code) ? Copy.P_SNACK_CANCELLED : Copy.P_SNACK_STOPPED;
    }

    static long snackDurationMs(MirrorSession.Notice.Kind kind) {
        return kind == MirrorSession.Notice.Kind.FAIL ? 4000 : 3000;
    }

    // ---------------- 连接详情 ----------------

    static String netRating(long rttMs) {
        if (rttMs < 50) return Copy.P_NET_GOOD;
        if (rttMs < 150) return Copy.P_NET_FAIR;
        return Copy.P_NET_POOR;
    }

    static String detailsSummary(MirrorSession.Stats s, int resolution) {
        if (s == null) return "";
        return Copy.f(Copy.P_DETAILS_SUM, resolution, s.fps, s.rttMs,
                s.slow ? Copy.P_NET_POOR : netRating(s.rttMs));
    }

    /** 连接详情的键值（顺序同 IMPL-SPEC §6.7 p_kv_*）。 */
    static List<String[]> detailsRows(MirrorSession.Stats s, boolean compat) {
        List<String[]> rows = new ArrayList<>();
        if (s == null) return rows;
        rows.add(new String[] {Copy.P_KV_PICTURE, pictureDetails(s.size, s.fps)});
        rows.add(new String[] {Copy.P_KV_RATE, Copy.f(Copy.P_KV_RATE_V, s.targetBps / 1e6, s.sendBps / 1e6)});
        rows.add(new String[] {Copy.P_KV_RTT, Copy.f(Copy.P_KV_RTT_V, s.rttMs)});
        rows.add(new String[] {Copy.P_KV_QUEUE,
                Copy.f(Copy.P_KV_QUEUE_V, s.queueMs, s.congested ? Copy.P_KV_QUEUE_HIGH : Copy.P_KV_QUEUE_OK)});
        rows.add(new String[] {Copy.P_KV_DROP, Copy.f(Copy.P_KV_DROP_V, s.dropped)});
        rows.add(new String[] {Copy.P_KV_TV, compat ? Copy.P_KV_TV_COMPAT : Copy.P_KV_TV_VO});
        return rows;
    }

    static String pictureDetails(String size, int fps) {
        // VideoPipeline.sizeText() 已经带 P_SIZE_CROPPED；半角括号的旧写法（检视 P3）照样换成全角
        String text = size.replaceFirst("(\\d+)x(\\d+)", "$1×$2").replace(" (已裁黑边)", Copy.P_SIZE_CROPPED)
                .replace("(已裁黑边)", Copy.P_SIZE_CROPPED);
        return Copy.f(Copy.P_KV_PICTURE_V, text, fps);
    }

    // ---------------- 投屏中通知（A29 / A30，IMPL-SPEC §3.3、§6.9） ----------------

    enum NotifAction {
        /** 连接中 / 等确认：取消 = 停止。 */
        CANCEL,
        STOP,
        VD_PAUSE, VD_PLAY, VD_TOGGLE,
        /** A30：切到另一个模式（目标模式见 {@link Notif#modeTarget}）。 */
        MODE,
        CANCEL_SWITCH,
    }

    static final class Notif {
        final String title;
        final String text;
        /** 投屏中：setWhen + setUsesChronometer 的起点（墙钟），0 表示不计时。 */
        final long chronometerSinceWallMs;
        final List<NotifAction> actions;
        final String modeTarget;
        /** 需要按秒刷新（正文里有已等时长）。 */
        final boolean ticking;
        /** 进度条（检视 PH-m2：连接中有）：max 为 0 表示没有。 */
        final int progressMax;
        final int progress;
        final boolean progressIndeterminate;

        Notif(String title, String text, long chronometerSinceWallMs, List<NotifAction> actions,
              String modeTarget, boolean ticking) {
            this(title, text, chronometerSinceWallMs, actions, modeTarget, ticking, 0, 0, false);
        }

        Notif(String title, String text, long chronometerSinceWallMs, List<NotifAction> actions,
              String modeTarget, boolean ticking, int progressMax, int progress, boolean progressIndeterminate) {
            this.title = title;
            this.text = text;
            this.chronometerSinceWallMs = chronometerSinceWallMs;
            this.actions = Collections.unmodifiableList(actions);
            this.modeTarget = modeTarget;
            this.ticking = ticking;
            this.progressMax = progressMax;
            this.progress = progress;
            this.progressIndeterminate = progressIndeterminate;
        }
    }

    static String actionLabel(NotifAction a, String modeTarget) {
        switch (a) {
            case VD_PAUSE: return Copy.N_ACT_VD_PAUSE;
            case VD_PLAY: return Copy.N_ACT_VD_PLAY;
            case VD_TOGGLE: return Copy.N_ACT_VD_PP;
            case CANCEL:
                return Copy.N_ACT_CANCEL;
            case MODE:
                return Protocol.MODE_QUALITY.equals(modeTarget) ? Copy.N_ACT_TO_QUALITY : Copy.N_ACT_TO_LOW;
            case CANCEL_SWITCH:
                return Copy.N_ACT_SW_CANCEL;
            default:
                return Copy.N_ACT_STOP;
        }
    }

    static Notif notification(SessionStatus st) { return notification(st, null); }

    static Notif notification(SessionStatus st, VdUi.Live live) {
        List<NotifAction> acts = new ArrayList<>();
        String x = Copy.q(st.target);
        SessionStatus.Switching sw = st.switching;
        if (sw != null) {
            String y = Copy.q(sw.to);
            boolean only = st.onlyCandidateLeft();
            String text;
            String title = Copy.f(Copy.N_SWITCH_TITLE, y);
            if (st.reconnectingGoneOld()) {
                // 检视 m6：只剩候选时选回了已断开的 X，不写「正在切换到 X」「X 已断开，正在等 X」
                title = Copy.f(Copy.N_SWITCH_BACK_TITLE, y);
                text = Copy.f(Copy.N_SWITCH_BODY_BACK, x);
            } else if (only) {
                text = Copy.f(Copy.N_SWITCH_BODY_LOST, x, y);
            } else if (sw.old == SessionStatus.Old.RECONNECTING) {
                text = Copy.f(Copy.N_SWITCH_BODY_RECON, x);
            } else {
                text = Copy.f(Copy.N_SWITCH_BODY, x);
            }
            if (!only) acts.add(NotifAction.CANCEL_SWITCH);
            acts.add(NotifAction.STOP);
            // 检视 PH-m1：还在投 X 时通知继续显示投屏时长（A20.5），只剩 Y 时不计时
            boolean timer = !only && st.castingSinceWallMs > 0;
            return new Notif(title, text, timer ? st.castingSinceWallMs : 0, acts, null, true);
        }
        switch (st.phase) {
            case CONNECTING: {
                ConnectFailure k = st.failure;
                String suffix = k == ConnectFailure.RECEIVER_NOT_RUNNING ? Copy.N_CONNECTING_REFUSED
                        : k == ConnectFailure.UNREACHABLE ? Copy.N_CONNECTING_UNREACHABLE
                        : k == ConnectFailure.HANDSHAKE ? Copy.N_CONNECTING_HANDSHAKE : "";
                acts.add(NotifAction.CANCEL);
                boolean ind = st.waitedMs < INDETERMINATE_MS;
                return new Notif(Copy.f(Copy.N_CONNECTING_TITLE, x),
                        Copy.f(Copy.N_CONNECTING_BODY, mmss(st.waitedMs), suffix), 0, acts, null, true,
                        (int) (st.budgetMs / 1000), ind ? 0 : (int) (st.waitedMs / 1000), ind);
            }
            case WAIT_CONFIRM:
            case BUSY: {
                acts.add(NotifAction.CANCEL);
                String body = st.failure == ConnectFailure.FIRST_SCAN ? CopyTrust.TR_SCANONLY_N
                        : st.phase == SessionStatus.Phase.BUSY ? Copy.N_CONFIRM_BODY_BUSY : Copy.N_CONFIRM_BODY;
                return new Notif(Copy.f(Copy.N_CONFIRM_TITLE, x), Copy.f(body, mmss(st.waitedMs)),
                        0, acts, null, true);
            }
            case RECONNECTING:
                acts.add(NotifAction.STOP);
                return new Notif(Copy.f(Copy.N_RECON_TITLE, x), Copy.f(Copy.N_RECON_BODY,
                        (int) Math.min(st.waitedMs / 1000, st.budgetMs / 1000)), 0, acts, null, true);
            case CONNECTED:
            default: {
                StringBuilder tail = new StringBuilder();
                if (st.compatPlayback) tail.append(Copy.N_CASTING_COMPAT);
                if (live != null) {
                    acts.add(NotifAction.STOP);
                    switch (live.playback) {
                        case PLAYING: acts.add(NotifAction.VD_PAUSE); break;
                        case PAUSED: acts.add(NotifAction.VD_PLAY); break;
                        default: acts.add(NotifAction.VD_TOGGLE); break;
                    }
                    acts.add(NotifAction.MODE);
                    return new Notif(Copy.f(Copy.N_CASTING_TITLE, x),
                            Copy.f(Copy.N_VD_CASTING_BODY, live.app.label, modeName(st.mode)) + tail,
                            st.castingSinceWallMs, acts, otherMode(st.mode), false);
                }
                if (st.audio != SessionStatus.Audio.ON) tail.append(Copy.N_CASTING_SILENT);
                acts.add(NotifAction.STOP);
                acts.add(NotifAction.MODE);
                return new Notif(Copy.f(Copy.N_CASTING_TITLE, x), Copy.f(Copy.N_CASTING_BODY, modeName(st.mode), tail),
                        st.castingSinceWallMs, acts, otherMode(st.mode), false);
            }
        }
    }

    /** A31 结果通知：{标题, 正文}；本机停止返回 null（不发）。 */
    static String[] resultNotification(EndReason r) {
        Card c = resultCard(r, 1080, 0, android.os.Build.VERSION.SDK_INT);
        if (c == null) return null;
        String body = c.title;
        if (r.kind == EndReason.Kind.TV_ENDED && r.target != null) {
            if (r.code == null || r.code.isEmpty() || Protocol.BYE_USER.equals(r.code)) {
                body = Copy.f(Copy.N_END_TV_USER, Copy.q(r.target));
            } else if (Protocol.BYE_TV_EXIT.equals(r.code)) {
                body = Copy.f(Copy.N_END_TV_EXIT, Copy.q(r.target));
            }
        }
        return new String[] {Copy.N_END_TITLE, body};
    }
}
