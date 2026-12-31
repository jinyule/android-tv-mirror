package com.jinyule.mirror.receiver;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.TvTip;

/** 主线程的播放状态（A1–A14）。调用方传入单调毫秒，换手机提示用微秒。tick 推进，snapshot 只读。 */
final class PlayerModel {
    enum Phase { NONE, BEFORE_FIRST_FRAME, PLAYING, END_CARD }

    enum StatsLevel { OFF, BRIEF, DETAIL }

    /** 模式 / 填充指示的状态（A8 / A9）。 */
    enum Indicator { NONE, PENDING, CONFIRMED, FAILED, BLOCKED }

    static final long KEY_HINT_MS = 5000, FALLBACK_HINT_MS = 5000;
    static final long TRANSITION_FADE_MS = TvTokens.Motion.TRANSITION_OUT_MS;
    static final long FIRST_FRAME_SLOW_MS = 5000, FIRST_FRAME_GIVE_UP_MS = 15000;
    static final long RESTORING_HINT_DELAY_MS = 1000, RECOVERED_MS = 2000;
    static final long STALL_AFTER_MS = 4000, READ_TIMEOUT_MS = 10000; // 与会话读超时一致
    static final long CONFIRM_TIMEOUT_MS = 3000, INDICATOR_MS = 2500;
    static final long END_CARD_MS = 2000, NOTICE_MS = 2500;
    static final long PROMPT_COMPACT_MS = 8000, PROMPT_BLOCKED_MS = 2000;
    static final int PROMPT_COUNTDOWN_STEPS = TvTokens.Motion.COUNTDOWN_STEPS;
    static final long AUDIO_JOINED_MS = 4000;
    static final long BLACK_TIP_MAX_MS = 120_000, BLACK_TIP_GAP_MS = 1000;
    static final String[] FIT_ORDER = {Protocol.FIT_CONTAIN, Protocol.FIT_COVER, Protocol.FIT_STRETCH};

    enum Dot { AMBER, HOLLOW, RED, MUTE, INFO, AUDIO }

    /** 字幕条里放的是哪一类提示（同一时刻字幕条只放一条，后来的顶掉先来的，§3.2.2）。 */
    enum StripKind { KEY_HINT, MODE, FIT, FALLBACK, AUDIO, STALL, RECOVERED, ALLOWED, DENIED, RESTORING }

    /** 一段带名字的文字：模板里的 {@code {phone}} 换成 {@link #name}。名字单独交给界面截断（IMPL-SPEC §4.5）。 */
    static final class Named {
        final String template, name;

        Named(String template, String name) {
            this.template = template;
            this.name = name == null ? "" : name;
        }

        static Named of(String text) { return new Named(text, ""); }
        String text() { return TvText.fill(template, name); }
        @Override public String toString() { return text(); }
    }

    /** 字幕条 / 说明条的内容（§3.2.2）。 */
    static final class Strip {
        final StripKind kind;
        final Dot dot;
        /** 两者都可空。恢复画面时只有副文。 */
        final Named title, sub;
        /** 模式分段（A9）：是否显示；当前模式（实心，可为 null）和等确认的目标（空心描边，可为 null）。 */
        boolean seg;
        String segOn, segPending;
        /** 按键提示条（A10 / A4）：标题下面一行按键说明（「切到 X」的 X 由界面按会话当前模式填）。 */
        boolean keys;
        /** 副文里要用窄体等宽数字画的那一段（断流倒数秒，检视 m7），可为 null。 */
        String subNum;

        Strip(StripKind kind, Dot dot, Named title, Named sub) {
            this.kind = kind;
            this.dot = dot;
            this.title = title;
            this.sub = sub;
        }

        String titleText() { return title == null ? null : title.text(); }
        String subText() { return sub == null ? null : sub.text(); }
    }

    /** 界面要画的全部内容。字段为 null / false 表示不显示。 */
    static final class Snapshot {
        Phase phase = Phase.NONE;
        Named transitionTitle;
        String transitionSub;
        boolean transitionLate;
        StatsLevel stats = StatsLevel.OFF;
        // 断流时其他短提示进 note。重连无画面时 restoring 可与「已恢复」并存。
        Strip strip, note, restoring;
        boolean stalled, blackTip;
        boolean fill, fillPending;
        String fillFit;
        String endReason, endName;
        boolean prompt, promptCompact, promptNew, promptBlocked;
        String promptName, currentName, promptElapsed;
        int promptCountdown; // 长条每秒收一格

        String stripTitle() { return strip == null ? null : strip.titleText(); }
        String noteTitle() { return note == null ? null : note.titleText(); }
    }

    private Phase phase = Phase.NONE;
    private String senderName = "";
    private long sessionStartMs;
    private boolean reconnect, firstFrame, gaveUpFirstFrame;
    private StatsLevel stats = StatsLevel.OFF;
    private long keyHintFrom, keyHintUntil;
    private boolean keyHintShown, firstTrusted;
    private boolean stalled;
    private int stallSecondsLeft;
    private long recoveredUntil;

    /** A8/A9 共用请求和反馈时钟。PENDING 时 shown 是下一次连按的起点，from 始终是已确认的值。 */
    private static final class Change {
        Indicator state = Indicator.NONE;
        String from, shown;
        long deadline, until;

        String start(String current) { return state == Indicator.PENDING && shown != null ? shown : current; }

        void request(String current, String target, long now) {
            from = current;
            shown = target;
            state = Indicator.PENDING;
            deadline = now + CONFIRM_TIMEOUT_MS;
        }

        void finish(Indicator result, long now) {
            state = result;
            until = now + INDICATOR_MS;
        }

        boolean confirmed(long now) { return state == Indicator.CONFIRMED && now < until; }
        boolean active(long now) { return state == Indicator.PENDING || confirmed(now); }

        Strip failure(StripKind kind, long now) {
            if (now >= until) return null;
            boolean mode = kind == StripKind.MODE;
            if (state == Indicator.BLOCKED) {
                return new Strip(kind, Dot.MUTE, Named.of(mode ? TvText.TV_STALL_MODE : TvText.TV_STALL_FILL), null);
            }
            if (state != Indicator.FAILED) return null;
            String text = mode ? TvText.format(TvText.TV_NO_RESPONSE_MODE, TvText.modeName(from))
                    : TvText.format(TvText.TV_NO_RESPONSE_FILL, TvText.fitName(from));
            return new Strip(kind, Dot.MUTE, Named.of(TvText.TV_NO_RESPONSE), Named.of(text));
        }
    }

    private final Change mode = new Change(), fit = new Change();
    /** 填充确认不是遥控器请求的结果（手机端主动改的）。 */
    private boolean fitFromPhone;

    private boolean fallbackHinted, fallbackPending;
    private long fallbackFrom, fallbackUntil;
    // T22 先播，T11 等字幕条空闲再完整播一次。被其他浮层打断仍顺延，收到遥控键才取消。
    private boolean keyHintDeferredAfterFallback;
    private long audioUntil;
    /** A11：首帧前 10 秒没数据结束时，结束卡写「没有收到手机的画面」。 */
    private boolean endNoPicture;
    private StripKind noticeKind;
    private String noticeName = "";
    private long noticeUntil, promptBlockedUntil;

    /** 字幕条 / 说明条现在放的是哪一类（后来的顶掉先来的；断流时短提示进说明条）。 */
    private StripKind stripSlot, noteSlot;
    // 填充确认在快照时才决定走面板还是文字，用序号和已有提示比较先后。
    private long seq, stripSeq, noteSeq, fitConfirmSeq;
    private boolean blackTipWanted;
    private long blackTipNotBefore = Long.MIN_VALUE;

    private EndReason endReason;
    private String endName = "";
    private long endCardUntil;

    Phase phase() { return phase; }
    StatsLevel stats() { return stats; }
    boolean beforeFirstFrame() { return phase == Phase.BEFORE_FIRST_FRAME; }
    boolean stalled() { return stalled; }
    boolean endCard() { return phase == Phase.END_CARD; }
    boolean gaveUpFirstFrame() { return gaveUpFirstFrame; }

    /** 按键判定用的状态（§1.2）。 */
    PlayerKeys.State keyState(boolean promptVisible) {
        return new PlayerKeys.State()
                .endCard(endCard())
                .takeoverPrompt(promptVisible && !endCard())
                .beforeFirstFrame(beforeFirstFrame())
                .statsOn(stats != StatsLevel.OFF)
                .stalled(stalled);
    }

    // ---------------- 会话事件 ----------------

    /** M4 立即撤旧结束卡。重连及重建后已有画面时跳过过渡页和按键提示。 */
    void onSessionStarted(String name, boolean reconnect, boolean firstFrameShown, long now) {
        boolean takeover = phase == Phase.BEFORE_FIRST_FRAME || phase == Phase.PLAYING;
        senderName = name == null ? "" : name;
        firstTrusted = false;
        sessionStartMs = now;
        this.reconnect = reconnect;
        firstFrame = firstFrameShown;
        gaveUpFirstFrame = false;
        endReason = null;
        clearOverlays();
        fallbackHinted = false;
        recoveredUntil = reconnect ? now + RECOVERED_MS : 0;
        stripSlot = reconnect ? StripKind.RECOVERED : null;
        if (!takeover) stats = StatsLevel.OFF; // 换手机接管时档位保持（A3），其余从「关」开始
        keyHintShown = reconnect || firstFrameShown;
        if (!reconnect) keyHintUntil = 0;
        phase = keyHintShown ? Phase.PLAYING : Phase.BEFORE_FIRST_FRAME;
    }

    /** 紧跟 {@link #onSessionStarted}：这台手机是不是这一次才记住的。 */
    void setFirstTrusted(boolean v) { firstTrusted = v; }

    /** 首帧已显示（A11）：过渡页淡出，新开始时显示按键提示条 5 秒（A10）。 */
    void onFirstFrame(long now) {
        if (firstFrame) return;
        firstFrame = true;
        if (phase == Phase.BEFORE_FIRST_FRAME) phase = Phase.PLAYING;
        showKeyHintOnce(now);
    }

    /** 首帧后从过渡页淡出完算起，兼容提示先于自动按键提示。 */
    private void showKeyHintOnce(long now) {
        if (fallbackPending) showFallback(now + TRANSITION_FADE_MS);
        if (keyHintShown) return;
        keyHintShown = true;
        if (stripSlot == StripKind.FALLBACK && now < fallbackUntil) {
            // 什么时候播由 tick 在字幕条空出来时决定，到时再算 5 秒
            keyHintFrom = keyHintUntil = 0;
            keyHintDeferredAfterFallback = true;
            return;
        }
        showKeyHint(now + TRANSITION_FADE_MS);
    }

    /** 断流占用字幕条时把短提示放到说明条，各提示独立计时。 */
    private void post(StripKind k) {
        if (stalled && k != StripKind.STALL && k != StripKind.RECOVERED) {
            noteSlot = k;
            noteSeq = ++seq;
        } else {
            stripSlot = k;
            stripSeq = ++seq;
            if (noteSlot == k) noteSlot = null; // 同一类提示不在两处重复
        }
    }

    /** tv_exit 直接关页，已显示结束卡时保留原内容和截止时间。 */
    boolean onSessionEnded(EndReason reason, String name, long now) {
        if (phase == Phase.END_CARD) return true;
        if (reason != null && !reason.showsEndCard()) {
            reset();
            return false;
        }
        endNoPicture = phase == Phase.BEFORE_FIRST_FRAME && reason != null
                && reason.kind == EndReason.Kind.TIMEOUT;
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
        recoveredUntil = keyHintUntil = promptBlockedUntil = 0;
        stripSlot = null;
        clearOverlays();
    }

    private void clearOverlays() {
        stalled = fallbackPending = keyHintDeferredAfterFallback = false;
        fallbackFrom = fallbackUntil = audioUntil = noticeUntil = 0;
        noteSlot = null;
        mode.state = fit.state = Indicator.NONE;
        fitFromPhone = blackTipWanted = false;
        blackTipNotBefore = Long.MIN_VALUE;
    }

    /** sinceMs 是会话记录的首次报告，页面重建不重算上限。saidAtMs 为 -1 或过期即收起。 */
    void blackTip(long sinceMs, long saidAtMs, long now) {
        if (saidAtMs < 0 || now - saidAtMs >= TvTip.EXPIRE_MS || now - sinceMs >= BLACK_TIP_MAX_MS) {
            if (blackTipWanted) blackTipNotBefore = now + BLACK_TIP_GAP_MS;
            blackTipWanted = false;
        } else if (now >= blackTipNotBefore) {
            blackTipWanted = true;
        }
    }

    private boolean blackTipOn(boolean promptFull) {
        return phase == Phase.PLAYING && (firstFrame || gaveUpFirstFrame) && !stalled && !promptFull
                && blackTipWanted;
    }

    /** 播放页离开（结束卡期间 onStop 等）：结束卡作废。 */
    void cancelEndCard() {
        if (phase == Phase.END_CARD) phase = Phase.NONE;
    }

    /** 兼容提示每会话一次。首帧前发生则等过渡页淡出。 */
    void onFallback(long now) {
        if (fallbackHinted || phase == Phase.NONE || phase == Phase.END_CARD) return;
        fallbackHinted = true;
        if (phase == Phase.BEFORE_FIRST_FRAME) {
            fallbackPending = true;
            fallbackFrom = 0;
            fallbackUntil = 0;
            return;
        }
        showFallback(now);
    }

    private void showFallback(long now) {
        fallbackPending = false;
        fallbackFrom = now;
        fallbackUntil = now + FALLBACK_HINT_MS;
        post(StripKind.FALLBACK);
    }

    /** T38 从实际出声算起，不补播过时提示。 */
    void onAudioJoined(long atMs, long now) {
        if (phase == Phase.NONE || phase == Phase.END_CARD) return;
        if (now - atMs >= AUDIO_JOINED_MS) return;
        audioUntil = atMs + AUDIO_JOINED_MS;
        post(StripKind.AUDIO);
    }

    /** 距最后一条消息的毫秒数为 -1 时不判断流。返回 true 表示结束卡到点。 */
    boolean tick(long now, long sinceLastMessageMs) {
        return tick(now, sinceLastMessageMs, TakeoverPolicy.Prompt.NONE, now * 1000L);
    }

    /**
     * @param prompt 换手机提示的快照（{@link TakeoverPolicy#prompt}，时间为微秒）
     * @param nowUs  与 prompt 同一时钟的当前时刻（微秒）
     */
    boolean tick(long now, long sinceLastMessageMs, TakeoverPolicy.Prompt prompt, long nowUs) {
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
                if (!stalled) {
                    stalled = true;
                    stripSlot = StripKind.STALL; // 断流提示顶掉字幕条上原来的提示
                }
                // N = 10 − 已断秒数，最小 1（IMPL-SPEC §6.11 tv_stall_sub）
                long left = READ_TIMEOUT_MS - sinceLastMessageMs;
                stallSecondsLeft = (int) Math.max(1, (left + 999) / 1000);
            } else if (stalled) {
                stalled = false;
                recoveredUntil = now + RECOVERED_MS;
                post(StripKind.RECOVERED);
            }
        }
        timeout(mode, StripKind.MODE, now);
        timeout(fit, StripKind.FIT, now);
        boolean promptFull = promptFull(prompt, nowUs);
        // 检视 TV-m1：换手机长条出现时收起正在播的按键提示条，长条走后也不再回来
        if (promptFull) keyHintUntil = 0;
        if (keyHintDeferredAfterFallback && phase == Phase.PLAYING && stripFree(now, promptFull)) {
            showKeyHint(now);
        }
        return false;
    }

    private void timeout(Change change, StripKind kind, long now) {
        if (change.state == Indicator.PENDING && now >= change.deadline) {
            change.finish(Indicator.FAILED, now);
            post(kind);
        }
    }

    private static boolean promptFull(TakeoverPolicy.Prompt prompt, long nowUs) {
        return prompt != null && prompt.visible && nowUs - prompt.shownAtUs < PROMPT_COMPACT_MS * 1000L;
    }

    /**
     * 字幕条现在空着、顺延的按键提示条可以上了：没有断流、换手机长条和填充面板，字幕条上的提示已经到时。
     * 兼容提示按它自己的 5 秒算（过渡页淡出期间还没开始显示，也算占着）。
     */
    private boolean stripFree(long now, boolean promptFull) {
        if (stalled || promptFull) return false;
        if (fit.active(now)) return false;
        if (stripSlot == null) return true;
        if (stripSlot == StripKind.FALLBACK) return now >= fallbackUntil;
        return strip(stripSlot, now) == null;
    }

    // ---------------- 按键结果 ----------------

    void cycleStats() {
        stats = stats == StatsLevel.OFF ? StatsLevel.BRIEF
                : stats == StatsLevel.BRIEF ? StatsLevel.DETAIL : StatsLevel.OFF;
    }

    void closeStats() { stats = StatsLevel.OFF; }

    /** 调用方已过滤长按重复。音量等系统键不取消 T11。 */
    void onRemoteKey(PlayerKeys.Key k) {
        if (k != PlayerKeys.Key.OTHER) keyHintDeferredAfterFallback = false;
    }

    /** A4：下键再显示 5 秒（已在显示时重新计时 5 秒）。用户主动按键立即生效，不再顺延。 */
    void showKeyHint(long now) {
        keyHintShown = true;
        keyHintDeferredAfterFallback = false;
        keyHintFrom = now;
        keyHintUntil = now + KEY_HINT_MS;
        post(StripKind.KEY_HINT);
    }

    /** 确认 / 菜单连按时从上次目标反向切换。 */
    String requestMode(String currentMode, long now) {
        String target = Protocol.MODE_QUALITY.equals(mode.start(currentMode))
                ? Protocol.MODE_LOW_LATENCY : Protocol.MODE_QUALITY;
        mode.request(currentMode, target, now);
        post(StripKind.MODE);
        return target;
    }

    /** 手机回了 MODE（遥控器请求的确认，或手机端主动切换）：直接显示「已切换到…」。 */
    void onModeConfirmed(String value, long now) {
        mode.shown = value;
        mode.finish(Indicator.CONFIRMED, now);
        post(StripKind.MODE);
    }

    /** A9 c：断流时按确认 / 菜单，立即说明，不发请求。 */
    void modeBlocked(long now) {
        mode.finish(Indicator.BLOCKED, now);
        post(StripKind.MODE);
    }

    /** A8：左右切填充。等确认期间再按，从目标项继续往下切。返回要发给手机的目标。 */
    String requestFit(boolean forward, String currentFit, long now) {
        String target = nextFit(fit.start(currentFit), forward);
        fitFromPhone = false;
        fit.request(currentFit, target, now);
        // 填充面板出来时收起字幕条上的短提示（原型 fillKey；断流时根本走不到这里）
        if (stripSlot != StripKind.STALL) stripSlot = null;
        return target;
    }

    static String nextFit(String from, boolean forward) {
        int i = 0;
        for (int k = 0; k < FIT_ORDER.length; k++) if (FIT_ORDER[k].equals(from)) i = k;
        return FIT_ORDER[(i + (forward ? 1 : FIT_ORDER.length - 1)) % FIT_ORDER.length];
    }

    /** VIEW 以手机确认为准。快照决定画面板还是文字，此处只记录序号。 */
    void onFitConfirmed(String value, long now) {
        fitFromPhone = fit.state != Indicator.PENDING;
        fit.shown = value;
        fit.finish(Indicator.CONFIRMED, now);
        fitConfirmSeq = ++seq;
    }

    /** A8 规格补充：断流时按左右，立即说明，不发请求。 */
    void fitBlocked(long now) {
        fit.finish(Indicator.BLOCKED, now);
        post(StripKind.FIT);
    }

    /** A5：提示在时按了其他键（连按不叠加，只重新计时）。 */
    void promptBlocked(long now) { promptBlockedUntil = now + PROMPT_BLOCKED_MS; }

    /** A5 换机反馈，T20 允许 / T21 拒绝。 */
    void onTakeoverAllowed(String name, long now) { notice(StripKind.ALLOWED, name, now); }

    void onTakeoverDenied(String name, long now) { notice(StripKind.DENIED, name, now); }

    private void notice(StripKind k, String name, long now) {
        noticeKind = k;
        noticeName = name == null ? "" : name;
        noticeUntil = now + NOTICE_MS;
        post(k);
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
            s.endReason = endNoPicture ? TvText.TV_REASON_NO_PICTURE
                    : endReason == null ? EndReason.textOf(EndReason.Kind.PEER_OTHER) : endReason.text();
            s.endName = endName;
            return s;
        }
        if (phase == Phase.NONE) return s;
        s.stats = stats;
        s.currentName = senderName;
        if (phase == Phase.BEFORE_FIRST_FRAME) {
            s.transitionTitle = senderName.isEmpty() ? Named.of(TvText.TV_RECV_TITLE_NONAME)
                    : new Named(TvText.TV_RECV_TITLE, senderName);
            s.transitionLate = now - sessionStartMs >= FIRST_FRAME_SLOW_MS;
            s.transitionSub = s.transitionLate ? TvText.TV_RECV_SUB_LATE : TvText.TV_RECV_SUB;
        }
        boolean promptFull = promptFull(prompt, nowUs);
        s.stalled = stalled;
        s.blackTip = blackTipOn(promptFull);
        s.strip = stalled ? strip(StripKind.STALL, now)
                : stripSlot == null ? null : strip(stripSlot, now);
        // 长条遮住按键提示，计时留给 tick 清除。
        if (promptFull && s.strip != null && s.strip.kind == StripKind.KEY_HINT) s.strip = null;
        s.note = noteSlot == null || (promptFull && noteSlot == StripKind.KEY_HINT) ? null : strip(noteSlot, now);
        // 检视 M1：填充确认平常画在面板里；面板收起（长条在 / 断流）时改成文字，比它早的提示才让位
        if (fit.confirmed(now) && (promptFull || stalled)) {
            Strip text = fitConfirmedStrip();
            if (stalled) {
                if (s.note == null || fitConfirmSeq > noteSeq) s.note = text;
            } else if (s.strip == null || fitConfirmSeq > stripSeq) {
                s.strip = text;
            }
        }
        if (restoring(now)) {
            s.restoring = new Strip(StripKind.RESTORING, Dot.MUTE, null, Named.of(TvText.TV_RESTORING));
        }
        // 填充面板：长条在、断流时都收起（检视 TV-m1；等确认的计时照走，结果用字幕条报）
        if (!promptFull && !stalled && fit.active(now)) {
            s.fill = true;
            s.fillFit = fit.shown;
            s.fillPending = fit.state == Indicator.PENDING;
        }
        if (prompt != null && prompt.visible) {
            s.prompt = true;
            s.promptName = prompt.name;
            s.promptNew = prompt.willRemember;
            long shownMs = Math.max(0, (nowUs - prompt.shownAtUs) / 1000L);
            s.promptCompact = !promptFull;
            s.promptElapsed = formatElapsed((nowUs - prompt.startUs) / 1000L);
            s.promptCountdown = (int) Math.max(0, PROMPT_COUNTDOWN_STEPS - shownMs / 1000L);
            s.promptBlocked = now < promptBlockedUntil;
        }
        return s;
    }

    /** 字幕条 / 说明条里某一类提示现在该显示的内容；已经到时（或条件不再成立）返回 null。 */
    private Strip strip(StripKind k, long now) {
        switch (k) {
            case KEY_HINT: {
                if (now >= keyHintUntil || now < keyHintFrom) return null;
                Named title = senderName.isEmpty() ? Named.of(TvText.TV_HINT_TITLE_NONAME)
                        : new Named(TvText.TV_HINT_TITLE, senderName);
                Strip st = new Strip(k, Dot.AMBER, title, firstTrusted ? Named.of(TvText.TV_REMEMBERED) : null);
                st.keys = true;
                return st;
            }
            case MODE: return modeStrip(now);
            case FIT: return fit.failure(k, now);
            case FALLBACK:
                if (fallbackPending || now < fallbackFrom || now >= fallbackUntil) return null;
                return new Strip(k, Dot.INFO, Named.of(TvText.TV_COMPAT), Named.of(TvText.TV_COMPAT_SUB));
            case AUDIO:
                if (now >= audioUntil) return null;
                return new Strip(k, Dot.AUDIO, Named.of(TvText.TV_AUDIO_JOINED), null);
            case STALL: {
                if (!stalled) return null;
                Strip st = new Strip(k, Dot.RED, Named.of(TvText.TV_STALL),
                        Named.of(TvText.format(TvText.TV_STALL_SUB, stallSecondsLeft)));
                st.subNum = String.valueOf(stallSecondsLeft);
                return st;
            }
            case RECOVERED:
                if (now >= recoveredUntil) return null;
                return new Strip(k, Dot.AMBER, Named.of(TvText.TV_RECOVERED), null);
            case ALLOWED:
                if (now >= noticeUntil || noticeKind != k) return null;
                return new Strip(k, Dot.HOLLOW, new Named(TvText.TV_ALLOWED, noticeName), null);
            case DENIED: {
                if (now >= noticeUntil || noticeKind != k) return null;
                Named sub = senderName.isEmpty() ? Named.of(TvText.TV_DENIED_SUB_NONAME)
                        : new Named(TvText.format(TvText.TV_DENIED_SUB, "{phone}"), senderName);
                return new Strip(k, Dot.MUTE, new Named(TvText.TV_DENIED, noticeName), sub);
            }
            default:
                return null;
        }
    }

    private Strip modeStrip(long now) {
        if (!mode.active(now)) return mode.failure(StripKind.MODE, now);
        boolean pending = mode.state == Indicator.PENDING;
        String title = TvText.format(pending ? TvText.TV_MODE_PENDING : TvText.TV_MODE_DONE, TvText.modeName(mode.shown));
        String sub = pending ? TvText.TV_MODE_PENDING_SUB : TvText.modeDesc(mode.shown);
        Strip st = new Strip(StripKind.MODE, pending ? Dot.HOLLOW : Dot.AMBER, Named.of(title), Named.of(sub));
        st.seg = true;
        st.segOn = pending ? (mode.shown.equals(mode.from) ? null : mode.from) : mode.shown;
        if (pending) st.segPending = mode.shown;
        return st;
    }

    private Strip fitConfirmedStrip() {
        return new Strip(StripKind.FIT, Dot.AMBER,
                Named.of(TvText.format(TvText.TV_FILL_FROM_PHONE, TvText.fitName(fit.shown))),
                fitFromPhone ? Named.of(TvText.TV_FILL_FROM_PHONE_SUB) : null);
    }

    private boolean restoring(long now) {
        return phase == Phase.PLAYING && reconnect && !firstFrame && !gaveUpFirstFrame
                && now - sessionStartMs >= RESTORING_HINT_DELAY_MS;
    }

    /** m:ss（负数按 0）。 */
    static String formatElapsed(long ms) {
        long sec = Math.max(0, ms) / 1000L;
        return TvText.minutesSeconds(sec);
    }
}
