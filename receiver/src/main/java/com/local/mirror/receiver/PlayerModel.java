package com.local.mirror.receiver;

import com.local.mirror.proto.Protocol;

import java.util.Locale;

/**
 * 播放页的行为与状态（BEHAVIOR-SPEC §1.2、§4、A1 / A3 / A4 / A7–A14），纯逻辑，时间由调用方传入（毫秒，单调时钟）。
 * 状态：首帧前、播放、结束卡，叠在上面的换手机提示（居中 / 角落）、统计档位、按键提示条、模式 / 填充指示、
 * 断流提示、兼容播放提示。界面只读 {@link #snapshot} 的结果画出来（第 2 轮换肤只替换画的那一处）。
 * 只在主线程使用，不加锁。
 */
final class PlayerModel {
    enum Phase { NONE, BEFORE_FIRST_FRAME, PLAYING, END_CARD }

    enum StatsLevel { OFF, BRIEF, DETAIL }

    /** 模式 / 填充指示的状态（A8 / A9）。 */
    enum Indicator { NONE, PENDING, CONFIRMED, FAILED, BLOCKED }

    /** A10 / A4：按键提示条显示时长。 */
    static final long KEY_HINT_MS = 5000;
    /** A11：首帧迟迟不来时补一行说明。 */
    static final long FIRST_FRAME_SLOW_MS = 5000;
    /** A11：过渡页最多挡这么久。 */
    static final long FIRST_FRAME_GIVE_UP_MS = 15000;
    /** A11：断线重连成新会话后这么久还没首帧，显示「正在恢复画面…」。 */
    static final long RESTORING_HINT_DELAY_MS = 1000;
    /** A12：多久没收到任何消息算断流。 */
    static final long STALL_AFTER_MS = 4000;
    /** A12：和 Session 读超时对齐，到点由会话自己结束。 */
    static final long READ_TIMEOUT_MS = 10000;
    /** A12：「连接已恢复」显示时长。 */
    static final long RECOVERED_MS = 2000;
    /** A8 / A9：等手机确认的超时。 */
    static final long CONFIRM_TIMEOUT_MS = 3000;
    /** A8 / A9：确认 / 失败 / 说明的显示时长。 */
    static final long INDICATOR_MS = 2500;
    /** A13：兼容播放提示时长。 */
    static final long FALLBACK_HINT_MS = 5000;
    /** A14：结束卡时长。 */
    static final long END_CARD_MS = 2000;
    /** A7：提示多久没人处理就缩到角落。 */
    static final long PROMPT_COMPACT_MS = 8000;
    /** A5：「先处理换手机请求」那句显示时长。 */
    static final long PROMPT_BLOCKED_MS = 2000;
    /** 一句轻提示（允许 / 拒绝换手机后的反馈）显示时长。 */
    static final long NOTICE_MS = 2500;

    static final String[] FIT_ORDER = {Protocol.FIT_CONTAIN, Protocol.FIT_COVER, Protocol.FIT_STRETCH};

    /** 界面要画的全部内容。字段为 null / false 表示不显示。 */
    static final class Snapshot {
        Phase phase = Phase.NONE;
        /** 首帧前过渡页（A11）。 */
        String transitionTitle;
        String transitionSlow;
        /** 断线重连后还没首帧（A11）。 */
        String restoringLine;
        StatsLevel stats = StatsLevel.OFF;
        /** 按键提示条（A10 / A4）。 */
        String keyHint;
        /** 断流 / 恢复（A12）。 */
        String stallLine;
        boolean stalled;
        /** 模式指示（A9）：文字 + 是否「等手机确认」态。 */
        String modeLine;
        boolean modePending;
        /** 填充指示（A8）：文字 + 是否虚线（等确认）态。 */
        String fitLine;
        boolean fitPending;
        /** 兼容播放提示（A13）。 */
        String fallbackLine;
        /** 轻提示。 */
        String notice;
        /** 结束卡（A14）。 */
        String endTitle;
        String endReason;
        String endName;
        /** 换手机提示（A5 / A6 / A7）。 */
        boolean prompt;
        boolean promptCompact;
        String promptName;
        String promptElapsed;
        String promptKeys;
        String promptBlocked;
    }

    private Phase phase = Phase.NONE;
    private String senderName = "";
    private long sessionStartMs;
    private boolean reconnect;
    private boolean firstFrame;
    private boolean gaveUpFirstFrame;
    private StatsLevel stats = StatsLevel.OFF;
    private long keyHintUntil;
    private boolean keyHintShown;
    private boolean stalled;
    private int stallSecondsLeft;
    private long recoveredUntil;

    private Indicator modeState = Indicator.NONE;
    private String modeTarget;
    private String modeShown;
    private long modeDeadline;
    private long modeUntil;

    private Indicator fitState = Indicator.NONE;
    private String fitTarget;
    private String fitShown;
    private long fitDeadline;
    private long fitUntil;

    private boolean fallbackHinted;
    private long fallbackUntil;
    private String notice;
    private long noticeUntil;
    private long promptBlockedUntil;

    private EndReason endReason;
    private String endName = "";
    private long endCardUntil;

    Phase phase() {
        return phase;
    }

    StatsLevel stats() {
        return stats;
    }

    boolean beforeFirstFrame() {
        return phase == Phase.BEFORE_FIRST_FRAME;
    }

    boolean stalled() {
        return stalled;
    }

    boolean endCard() {
        return phase == Phase.END_CARD;
    }

    boolean gaveUpFirstFrame() {
        return gaveUpFirstFrame;
    }

    /** 按键判定用的状态（§1.2）。 */
    PlayerKeys.State keyState(boolean promptVisible) {
        return new PlayerKeys.State()
                .endCard(phase == Phase.END_CARD)
                .takeoverPrompt(promptVisible && phase != Phase.END_CARD)
                .beforeFirstFrame(phase == Phase.BEFORE_FIRST_FRAME)
                .statsOn(stats != StatsLevel.OFF)
                .stalled(stalled);
    }

    // ---------------- 会话事件 ----------------

    /**
     * 新会话开始（或播放页重建后接上已有会话）。结束卡在显示时立即撤掉（A14 M4）。
     *
     * @param reconnect        同一台手机断线重连（A10 判定）：不显示整页过渡、不弹按键提示条，显示「连接已恢复」
     * @param firstFrameShown  会话已经出过首帧（播放页重建时）
     */
    void onSessionStarted(String name, boolean reconnect, boolean firstFrameShown, long now) {
        boolean takeover = phase == Phase.BEFORE_FIRST_FRAME || phase == Phase.PLAYING;
        senderName = name == null ? "" : name;
        sessionStartMs = now;
        this.reconnect = reconnect;
        firstFrame = firstFrameShown;
        gaveUpFirstFrame = false;
        endReason = null;
        stalled = false;
        recoveredUntil = reconnect ? now + RECOVERED_MS : 0;
        clearIndicators();
        fallbackHinted = false;
        fallbackUntil = 0;
        if (!takeover) stats = StatsLevel.OFF; // 换手机接管时档位保持（A3），其余从「关」开始
        if (reconnect) {
            // 断线重连不算新开始，不弹按键提示条（A10）
            keyHintShown = true;
            phase = Phase.PLAYING;
        } else {
            keyHintShown = firstFrameShown;
            keyHintUntil = 0;
            phase = firstFrameShown ? Phase.PLAYING : Phase.BEFORE_FIRST_FRAME;
        }
    }

    /** 首帧已显示（A11）：过渡页淡出，新开始时显示按键提示条 5 秒（A10）。 */
    void onFirstFrame(long now) {
        if (firstFrame) return;
        firstFrame = true;
        if (phase == Phase.BEFORE_FIRST_FRAME) phase = Phase.PLAYING;
        showKeyHintOnce(now);
    }

    private void showKeyHintOnce(long now) {
        if (keyHintShown) return;
        keyHintShown = true;
        keyHintUntil = now + KEY_HINT_MS;
    }

    /**
     * 会话结束。返回是否显示结束卡（A14）：离开播放页（tv_exit）不显示，调用方直接关页面。
     * 已经在结束卡上（电视按返回时已先进了结束卡）就不再换内容。
     */
    boolean onSessionEnded(EndReason reason, String name, long now) {
        if (phase == Phase.END_CARD) return true;
        if (reason != null && !reason.showsEndCard()) {
            reset();
            return false;
        }
        reset();
        phase = Phase.END_CARD;
        endReason = reason;
        endName = name == null ? senderName : name;
        endCardUntil = now + END_CARD_MS;
        return true;
    }

    /** 统计档位在会话结束时归零（A3），其余叠加层全部收起。 */
    private void reset() {
        phase = Phase.NONE;
        stats = StatsLevel.OFF;
        stalled = false;
        recoveredUntil = 0;
        keyHintUntil = 0;
        clearIndicators();
        fallbackUntil = 0;
        noticeUntil = 0;
        promptBlockedUntil = 0;
    }

    private void clearIndicators() {
        modeState = Indicator.NONE;
        modeTarget = null;
        fitState = Indicator.NONE;
        fitTarget = null;
    }

    /** 播放页离开（结束卡期间 onStop 等）：结束卡作废。 */
    void cancelEndCard() {
        if (phase == Phase.END_CARD) phase = Phase.NONE;
    }

    /** A13：退回兼容播放，同一会话只提示一次。 */
    void onFallback(long now) {
        if (fallbackHinted || phase == Phase.NONE || phase == Phase.END_CARD) return;
        fallbackHinted = true;
        fallbackUntil = now + FALLBACK_HINT_MS;
    }

    /**
     * 定时调用（几百毫秒一次）。
     *
     * @param sinceLastMessageMs 距会话最后一次收到手机消息的毫秒数（A12）；没有会话时传 -1
     * @return true = 结束卡到点，该回等待页了
     */
    boolean tick(long now, long sinceLastMessageMs) {
        if (phase == Phase.END_CARD) return now >= endCardUntil;
        if (phase == Phase.BEFORE_FIRST_FRAME && now - sessionStartMs >= FIRST_FRAME_GIVE_UP_MS) {
            // 兜底：会话还在但首帧回调一直没来，收起过渡页按普通播放处理
            gaveUpFirstFrame = true;
            phase = Phase.PLAYING;
            showKeyHintOnce(now);
        }
        if (phase == Phase.PLAYING && reconnect && !firstFrame && !gaveUpFirstFrame
                && now - sessionStartMs >= FIRST_FRAME_GIVE_UP_MS) {
            // m4：断线重连成的新会话也按 A11 的 15 秒兜底收起「正在恢复画面…」（同样是防首帧回调没来时一直挂着）
            gaveUpFirstFrame = true;
        }
        if (phase == Phase.PLAYING && sinceLastMessageMs >= 0) {
            if (sinceLastMessageMs >= STALL_AFTER_MS) {
                stalled = true;
                long left = READ_TIMEOUT_MS - sinceLastMessageMs;
                stallSecondsLeft = (int) Math.max(0, (left + 999) / 1000);
            } else if (stalled) {
                stalled = false;
                recoveredUntil = now + RECOVERED_MS;
            }
        }
        if (modeState == Indicator.PENDING && now >= modeDeadline) {
            modeState = Indicator.FAILED;
            modeUntil = now + INDICATOR_MS;
        }
        if (fitState == Indicator.PENDING && now >= fitDeadline) {
            fitState = Indicator.FAILED;
            fitUntil = now + INDICATOR_MS;
        }
        return false;
    }

    // ---------------- 按键结果 ----------------

    void cycleStats() {
        switch (stats) {
            case OFF:
                stats = StatsLevel.BRIEF;
                break;
            case BRIEF:
                stats = StatsLevel.DETAIL;
                break;
            default:
                stats = StatsLevel.OFF;
                break;
        }
    }

    void closeStats() {
        stats = StatsLevel.OFF;
    }

    /** A4：下键再看一次按键提示（已经在显示时重新计时 5 秒）。 */
    void showKeyHint(long now) {
        keyHintShown = true;
        keyHintUntil = now + KEY_HINT_MS;
    }

    /**
     * A9：确认 / 菜单切模式。返回要发给手机的目标模式：等确认期间再按，目标反过来（又切回去）。
     *
     * @param currentMode 会话当前（手机确认过的）模式
     */
    String requestMode(String currentMode, long now) {
        String from = modeState == Indicator.PENDING && modeTarget != null ? modeTarget : currentMode;
        String target = Protocol.MODE_QUALITY.equals(from) ? Protocol.MODE_LOW_LATENCY : Protocol.MODE_QUALITY;
        modeTarget = target;
        modeShown = target;
        modeState = Indicator.PENDING;
        modeDeadline = now + CONFIRM_TIMEOUT_MS;
        return target;
    }

    /** 手机回了 MODE（遥控器请求的确认，或手机端主动切换）：直接显示「已切换到…」。 */
    void onModeConfirmed(String mode, long now) {
        modeTarget = null;
        modeShown = mode;
        modeState = Indicator.CONFIRMED;
        modeUntil = now + INDICATOR_MS;
    }

    /** A9 c：断流时按确认 / 菜单，立即说明，不发请求。 */
    void modeBlocked(long now) {
        modeTarget = null;
        modeState = Indicator.BLOCKED;
        modeUntil = now + INDICATOR_MS;
    }

    /** A8：左右切填充。等确认期间再按，从目标项继续往下切。返回要发给手机的目标。 */
    String requestFit(boolean forward, String currentFit, long now) {
        String from = fitState == Indicator.PENDING && fitTarget != null ? fitTarget : currentFit;
        String target = nextFit(from, forward);
        fitTarget = target;
        fitShown = target;
        fitState = Indicator.PENDING;
        fitDeadline = now + CONFIRM_TIMEOUT_MS;
        return target;
    }

    static String nextFit(String from, boolean forward) {
        int i = 0;
        for (int k = 0; k < FIT_ORDER.length; k++) if (FIT_ORDER[k].equals(from)) i = k;
        return FIT_ORDER[(i + (forward ? 1 : FIT_ORDER.length - 1)) % FIT_ORDER.length];
    }

    /** 手机回了 VIEW：以手机确认的为准显示实线 2.5 秒（含手机主动修改）。 */
    void onFitConfirmed(String fit, long now) {
        fitTarget = null;
        fitShown = fit;
        fitState = Indicator.CONFIRMED;
        fitUntil = now + INDICATOR_MS;
    }

    /** A8 规格补充：断流时按左右，立即说明，不发请求。 */
    void fitBlocked(long now) {
        fitTarget = null;
        fitState = Indicator.BLOCKED;
        fitUntil = now + INDICATOR_MS;
    }

    /** A5：提示在时按了其他键（连按不叠加，只重新计时）。 */
    void promptBlocked(long now) {
        promptBlockedUntil = now + PROMPT_BLOCKED_MS;
    }

    void notice(String text, long now) {
        notice = text;
        noticeUntil = now + NOTICE_MS;
    }

    // ---------------- 状态 → 界面内容 ----------------

    /**
     * @param prompt  换手机提示的快照（{@link TakeoverPolicy#prompt}，时间为微秒）
     * @param nowUs   与 prompt 同一时钟的当前时刻（微秒）
     */
    Snapshot snapshot(long now, TakeoverPolicy.Prompt prompt, long nowUs) {
        Snapshot s = new Snapshot();
        s.phase = phase;
        if (phase == Phase.END_CARD) {
            s.endTitle = "投屏已结束";
            s.endReason = endReason == null ? EndReason.textOf(EndReason.Kind.PEER_OTHER) : endReason.text();
            s.endName = endName;
            return s;
        }
        if (phase == Phase.NONE) return s;
        s.stats = stats;
        if (phase == Phase.BEFORE_FIRST_FRAME) {
            // m6：手机没带名字时不写「另一台手机」
            s.transitionTitle = senderName.isEmpty() ? "正在接收手机的画面…" : "正在接收「" + senderName + "」的画面…";
            if (now - sessionStartMs >= FIRST_FRAME_SLOW_MS) s.transitionSlow = "还在等画面，手机可能正在准备";
        } else if (reconnect && !firstFrame && !gaveUpFirstFrame && now - sessionStartMs >= RESTORING_HINT_DELAY_MS) {
            s.restoringLine = "正在恢复画面…";
        }
        if (now < keyHintUntil) s.keyHint = keyHintText();
        if (stalled) {
            s.stalled = true;
            s.stallLine = "手机连接中断，正在等待恢复…还有 " + stallSecondsLeft + " 秒回到等待页";
        } else if (now < recoveredUntil) {
            s.stallLine = "连接已恢复";
        }
        switch (modeState) {
            case PENDING:
                s.modeLine = "正在切换到 " + modeLabel(modeShown) + "…";
                s.modePending = true;
                break;
            case CONFIRMED:
                if (now < modeUntil) s.modeLine = "已切换到 " + modeLabel(modeShown);
                break;
            case FAILED:
                if (now < modeUntil) s.modeLine = "手机没有回应，没换成";
                break;
            case BLOCKED:
                if (now < modeUntil) s.modeLine = "手机连接中断，暂时不能切换模式";
                break;
            default:
                break;
        }
        switch (fitState) {
            case PENDING:
                s.fitLine = fitLabel(fitShown) + "（等手机确认）";
                s.fitPending = true;
                break;
            case CONFIRMED:
                if (now < fitUntil) s.fitLine = fitLabel(fitShown);
                break;
            case FAILED:
                if (now < fitUntil) s.fitLine = "手机没有回应，没换成";
                break;
            case BLOCKED:
                if (now < fitUntil) s.fitLine = "手机连接中断，暂时不能切换画面填充";
                break;
            default:
                break;
        }
        if (now < fallbackUntil) s.fallbackLine = "已换成兼容播放方式，画面最高 30 帧";
        if (now < noticeUntil) s.notice = notice;
        if (prompt != null && prompt.visible) {
            s.prompt = true;
            s.promptName = prompt.name;
            s.promptCompact = nowUs - prompt.shownAtUs >= PROMPT_COMPACT_MS * 1000L;
            s.promptElapsed = "已请求 " + formatElapsed((nowUs - prompt.startUs) / 1000L);
            s.promptKeys = "确认 = 换到「" + prompt.name + "」 · 返回 = 拒绝";
            if (now < promptBlockedUntil) s.promptBlocked = "先处理换手机请求：确认 切换 / 返回 拒绝";
        }
        return s;
    }

    /** A10 按键提示条。C6 真机结论：菜单键就是遥控器上的齿轮键（82）；没有信息键，不列（代码仍把信息键当上键）。 */
    static String keyHintText() {
        return "确认 / 菜单（齿轮） 切换模式 · 左右 画面填充 · 上 统计 · 下 按键提示 · 返回 断开";
    }

    /** m:ss（负数按 0）。 */
    static String formatElapsed(long ms) {
        long sec = Math.max(0, ms) / 1000L;
        return String.format(Locale.US, "%d:%02d", sec / 60, sec % 60);
    }

    static String modeLabel(String mode) {
        return Protocol.MODE_QUALITY.equals(mode) ? "高画质" : "低延迟";
    }

    static String fitLabel(String fit) {
        if (Protocol.FIT_COVER.equals(fit)) return "放大铺满";
        if (Protocol.FIT_STRETCH.equals(fit)) return "拉伸铺满";
        return "完整显示";
    }
}
