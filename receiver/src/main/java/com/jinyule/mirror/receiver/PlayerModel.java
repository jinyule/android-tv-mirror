package com.jinyule.mirror.receiver;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.TvTip;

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
    /** A11 / §2.6：首帧到达后过渡页整页淡出的时长（和 {@link TvTokens.Motion#TRANSITION_OUT_MS} 一致）。 */
    static final long TRANSITION_FADE_MS = TvTokens.Motion.TRANSITION_OUT_MS;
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
    /** A28 c：「已接上手机的声音」显示时长（dev-verify-5-user A3：2 秒太短，3 米外没注意到，改 4 秒）。 */
    static final long AUDIO_JOINED_MS = 4000;

    static final String[] FIT_ORDER = {Protocol.FIT_CONTAIN, Protocol.FIT_COVER, Protocol.FIT_STRETCH};

    /** 字幕条 / 说明条左侧的标记（§3.2.2）：实心琥珀 = 进行中 / 成功；空心 = 等手机确认；红 = 断流；灰 = 没换成 / 已拒绝 / 说明；图标 = 兼容播放；
     * {@link Dot#AUDIO} = 「已接上手机的声音」加大版（喇叭图标 + 大标题 + 琥珀描边，T38）。 */
    enum Dot { AMBER, HOLLOW, RED, MUTE, INFO, AUDIO }

    /** 第 60 节：手机连着说黑着，最多写到第一次说之后这么久，不永远挂在画面上。 */
    static final long BLACK_TIP_MAX_MS = 120_000;
    /** 第 60 节：收起后至少隔这么久才再写，乱发时不闪。 */
    static final long BLACK_TIP_GAP_MS = 1000;

    /** 字幕条里放的是哪一类提示（同一时刻字幕条只放一条，后来的顶掉先来的，§3.2.2）。 */
    enum StripKind { KEY_HINT, MODE, FIT, FALLBACK, AUDIO, STALL, RECOVERED, ALLOWED, DENIED, RESTORING }

    /** 一段带名字的文字：模板里的 {@code {phone}} 换成 {@link #name}。名字单独交给界面截断（IMPL-SPEC §4.5）。 */
    static final class Named {
        final String template;
        final String name;

        Named(String template, String name) {
            this.template = template;
            this.name = name == null ? "" : name;
        }

        static Named of(String text) {
            return new Named(text, "");
        }

        String text() {
            return TvText.fill(template, name);
        }

        @Override
        public String toString() {
            return text();
        }
    }

    /** 字幕条 / 说明条的内容（§3.2.2）。 */
    static final class Strip {
        final StripKind kind;
        final Dot dot;
        /** 标题；「正在恢复画面…」只有一行副文，标题为 null（检视 TV-M1）。 */
        final Named title;
        /** 副文，可为 null。 */
        final Named sub;
        /** 模式分段（A9）：是否显示；当前模式（实心，可为 null）和等确认的目标（空心描边，可为 null）。 */
        boolean seg;
        String segOn;
        String segPending;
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

        String titleText() {
            return title == null ? null : title.text();
        }

        String subText() {
            return sub == null ? null : sub.text();
        }
    }

    /** 界面要画的全部内容。字段为 null / false 表示不显示。 */
    static final class Snapshot {
        Phase phase = Phase.NONE;
        /** 首帧前过渡页（A11）：大字（带名字）和副文（马上就好 / 5 秒后换成还在等）。 */
        Named transitionTitle;
        String transitionSub;
        boolean transitionLate;
        StatsLevel stats = StatsLevel.OFF;
        /** 左下字幕条；断流提示占着字幕条时，其他短提示放在说明条（§3.2.2 note）。 */
        Strip strip;
        Strip note;
        /** 断线重连还没画面（检视 TV-M1）：说明条位，和「连接已恢复」可以同时在。 */
        Strip restoring;
        boolean stalled;
        /** 填充面板（A8）：显示哪一项、是不是虚线（等手机确认）。 */
        boolean fill;
        String fillFit;
        boolean fillPending;
        /** 结束卡（A14）。 */
        String endReason;
        String endName;
        /** 换手机提示（A5 / A6 / A7）。 */
        boolean prompt;
        boolean promptCompact;
        /** 要换过来的是没记住过的手机。 */
        boolean promptNew;
        String promptName;
        /** 正在投的手机名（长条副文、已拒绝副文）。 */
        String currentName;
        /** 「已请求」后面的 m:ss。 */
        String promptElapsed;
        /** 长条倒计时线剩几格（8 秒，每秒一格；0 = 走完）。 */
        int promptCountdown;
        /** A5：提示在时按了别的键，显示「先处理换手机请求」。 */
        boolean promptBlocked;
        /** 第 60 节：在画面中间写「可能不让投屏，所以是黑的」。 */
        boolean blackTip;

        /** 字幕条标题（测试和日志用）。 */
        String stripTitle() {
            return strip == null ? null : strip.titleText();
        }

        String noteTitle() {
            return note == null ? null : note.titleText();
        }
    }

    private Phase phase = Phase.NONE;
    private String senderName = "";
    private long sessionStartMs;
    private boolean reconnect;
    private boolean firstFrame;
    private boolean gaveUpFirstFrame;
    private StatsLevel stats = StatsLevel.OFF;
    private long keyHintUntil;
    /** A10：首帧后的按键提示条从过渡页淡出结束才开始算 5 秒（检视 m1）；A4 下键手动显示时就是按下那一刻。 */
    private long keyHintFrom;
    private boolean keyHintShown;
    /** 第 51 节：这台手机是这一次才记住的，按键提示条下面多说一句。 */
    private boolean firstTrusted;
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

    private String modeFrom;
    private String fitFrom;
    /** 填充确认不是遥控器请求的结果（手机端主动改的）。 */
    private boolean fitFromPhone;

    private boolean fallbackHinted;
    /** 首帧前就发生了退回兼容播放：等过渡页淡出后再开始算 5 秒（dev-verify-3 问题 9）。 */
    private boolean fallbackPending;
    private long fallbackFrom;
    private long fallbackUntil;
    /**
     * 首帧自动按键提示条（T11）在等字幕条空出来（A10、A13，REVIEW-unreviewed-1 m4）：首帧前退回兼容播放时，
     * 兼容提示（T22）先播满；期间被别的提示、断流、换手机长条、填充面板打断也不取消，继续往后推，
     * 等字幕条空出来再完整播 5 秒。整次投屏只自动播这一次；顺延期间用户按了遥控器上任意键（{@link #onRemoteKey}），
     * 说明已经在用遥控器了，就不再补播。
     * 由 {@link #tick} 推进，{@link #snapshot} 只读。
     */
    private boolean keyHintDeferredAfterFallback;
    private long audioUntil;
    /** A11：首帧前 10 秒没数据结束时，结束卡写「没有收到手机的画面」。 */
    private boolean endNoPicture;
    private StripKind noticeKind;
    private String noticeName = "";
    private long noticeUntil;
    private long promptBlockedUntil;

    /** 字幕条 / 说明条现在放的是哪一类（后来的顶掉先来的；断流时短提示进说明条）。 */
    private StripKind stripSlot;
    private StripKind noteSlot;
    /** 事件序号：字幕条 / 说明条最近一次被占用、填充确认到达各是第几号（检视 M1：填充确认在快照时才决定走面板还是文字）。 */
    private long seq;
    private long stripSeq;
    private long noteSeq;
    private long fitConfirmSeq;

    /** 第 60 节：手机要写着，而且没过期、没到上限。 */
    private boolean blackTipWanted;
    /** 第 60 节：最早什么时候可以再写。 */
    private long blackTipNotBefore = Long.MIN_VALUE;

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
        firstTrusted = false;
        sessionStartMs = now;
        this.reconnect = reconnect;
        firstFrame = firstFrameShown;
        gaveUpFirstFrame = false;
        endReason = null;
        stalled = false;
        recoveredUntil = reconnect ? now + RECOVERED_MS : 0;
        clearIndicators();
        fallbackHinted = false;
        fallbackPending = false;
        fallbackFrom = 0;
        fallbackUntil = 0;
        keyHintDeferredAfterFallback = false;
        audioUntil = 0;
        noticeUntil = 0;
        clearBlackTip();
        stripSlot = reconnect ? StripKind.RECOVERED : null;
        noteSlot = null;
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

    /** 紧跟 {@link #onSessionStarted}：这台手机是不是这一次才记住的。 */
    void setFirstTrusted(boolean v) {
        firstTrusted = v;
    }

    /** 首帧已显示（A11）：过渡页淡出，新开始时显示按键提示条 5 秒（A10）。 */
    void onFirstFrame(long now) {
        if (firstFrame) return;
        firstFrame = true;
        if (phase == Phase.BEFORE_FIRST_FRAME) phase = Phase.PLAYING;
        showKeyHintOnce(now);
    }

    /**
     * A10：新开始的会话第一次出画面，过渡页淡出（{@link #TRANSITION_FADE_MS}）后显示按键提示条 5 秒。
     * 若首帧前已退回兼容播放（A13，dev-verify-3 问题 9）：先完整播放 5 秒兼容提示（T22），
     * 首帧自动按键提示条（T11）顺延到兼容提示播完后再播，不被抢占。
     */
    private void showKeyHintOnce(long now) {
        if (fallbackPending) {
            fallbackPending = false;
            fallbackFrom = now + TRANSITION_FADE_MS;
            fallbackUntil = fallbackFrom + FALLBACK_HINT_MS;
            post(StripKind.FALLBACK);
        }
        if (keyHintShown) return;
        keyHintShown = true;
        if (stripSlot == StripKind.FALLBACK && now < fallbackUntil) {
            // 什么时候播由 tick 在字幕条空出来时决定，到时再算 5 秒
            keyHintFrom = 0;
            keyHintUntil = 0;
            keyHintDeferredAfterFallback = true;
            return;
        }
        keyHintDeferredAfterFallback = false;
        keyHintFrom = now + TRANSITION_FADE_MS;
        keyHintUntil = keyHintFrom + KEY_HINT_MS;
        post(StripKind.KEY_HINT);
    }

    /**
     * 一条短提示要上字幕条（§3.2.2）：后来的顶掉先来的；断流提示占着字幕条时进说明条，不顶掉断流提示。
     * 只决定显示在哪，各提示自己的计时不变。
     */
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
        stalled = false;
        recoveredUntil = 0;
        keyHintUntil = 0;
        clearIndicators();
        fallbackPending = false;
        fallbackFrom = 0;
        fallbackUntil = 0;
        keyHintDeferredAfterFallback = false;
        audioUntil = 0;
        noticeUntil = 0;
        promptBlockedUntil = 0;
        clearBlackTip();
        stripSlot = null;
        noteSlot = null;
    }

    private void clearIndicators() {
        modeState = Indicator.NONE;
        modeTarget = null;
        fitState = Indicator.NONE;
        fitTarget = null;
        fitFromPhone = false;
    }

    private void clearBlackTip() {
        blackTipWanted = false;
        blackTipNotBefore = Long.MIN_VALUE;
    }

    /**
     * 第 60 节：手机说投出来的画面是黑的。每个节拍喂一次；手机每 2 秒重说一遍，太久没再说就当成收起
     * （手机没来得及说「收起」时的兜底）。
     *
     * @param sinceMs  手机从什么时候起一直说黑着（中间没说过收起），由会话记着：手机安静一阵、播放页重建都不重新算上限
     * @param saidAtMs 手机最近一次说的时刻，-1 = 没说或已经收起
     */
    void blackTip(long sinceMs, long saidAtMs, long now) {
        if (saidAtMs < 0 || now - saidAtMs >= TvTip.EXPIRE_MS || now - sinceMs >= BLACK_TIP_MAX_MS) {
            if (blackTipWanted) blackTipNotBefore = now + BLACK_TIP_GAP_MS;
            blackTipWanted = false;
        } else if (now >= blackTipNotBefore) {
            blackTipWanted = true;
        }
    }

    /**
     * 第 60 节：黑屏说明让着别的提示。断流时画面停住了，手机的话也可能过时，只留断流提示；
     * 换手机长条在等人按键，先让它；断线重连后还没画面的，写的是「正在恢复画面…」。
     */
    private boolean blackTipOn(boolean promptFull) {
        return phase == Phase.PLAYING && (firstFrame || gaveUpFirstFrame) && !stalled && !promptFull
                && blackTipWanted;
    }

    /** 播放页离开（结束卡期间 onStop 等）：结束卡作废。 */
    void cancelEndCard() {
        if (phase == Phase.END_CARD) phase = Phase.NONE;
    }

    /**
     * A13：退回兼容播放，同一会话只提示一次。
     * 首帧前发生退回时过渡页还在挡着，记为待播，等首帧到达、过渡页淡出后再完整显示 5 秒（dev-verify-3 问题 9）。
     */
    void onFallback(long now) {
        if (fallbackHinted || phase == Phase.NONE || phase == Phase.END_CARD) return;
        fallbackHinted = true;
        if (phase == Phase.BEFORE_FIRST_FRAME) {
            fallbackPending = true;
            fallbackFrom = 0;
            fallbackUntil = 0;
            return;
        }
        fallbackPending = false;
        fallbackFrom = now;
        fallbackUntil = now + FALLBACK_HINT_MS;
        post(StripKind.FALLBACK);
    }

    /**
     * A28 c：会话中途接上了手机的声音（电视真的开始放出声音的那一刻 atMs），提示 {@link #AUDIO_JOINED_MS}（T38）。
     * 播放页不可见期间发生、回来时已经过了这么久的不补（检视 M3）。
     */
    void onAudioJoined(long atMs, long now) {
        if (phase == Phase.NONE || phase == Phase.END_CARD) return;
        if (now - atMs >= AUDIO_JOINED_MS) return;
        audioUntil = atMs + AUDIO_JOINED_MS;
        post(StripKind.AUDIO);
    }

    /**
     * 定时调用（几百毫秒一次）。
     *
     * @param sinceLastMessageMs 距会话最后一次收到手机消息的毫秒数（A12）；没有会话时传 -1
     * @return true = 结束卡到点，该回等待页了
     */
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
        if (modeState == Indicator.PENDING && now >= modeDeadline) {
            modeState = Indicator.FAILED;
            modeUntil = now + INDICATOR_MS;
            post(StripKind.MODE);
        }
        if (fitState == Indicator.PENDING && now >= fitDeadline) {
            fitState = Indicator.FAILED;
            fitUntil = now + INDICATOR_MS;
            post(StripKind.FIT);
        }
        boolean promptFull = promptFull(prompt, nowUs);
        // 检视 TV-m1：换手机长条出现时收起正在播的按键提示条，长条走后也不再回来
        if (promptFull) keyHintUntil = 0;
        if (keyHintDeferredAfterFallback && phase == Phase.PLAYING && stripFree(now, promptFull)) {
            keyHintDeferredAfterFallback = false;
            keyHintFrom = now;
            keyHintUntil = now + KEY_HINT_MS;
            post(StripKind.KEY_HINT);
        }
        return false;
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
        if (fitState == Indicator.PENDING || (fitState == Indicator.CONFIRMED && now < fitUntil)) return false;
        if (stripSlot == null) return true;
        if (stripSlot == StripKind.FALLBACK) return now >= fallbackUntil;
        return strip(stripSlot, now) == null;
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

    /**
     * 播放页收到一次遥控器按键（第一次按下，长按连发不算；音量等不归播放页的键不算）。
     * 顺延中的首帧自动按键提示条（T11）就此作废：用户已经在用遥控器了（REVIEW-unreviewed-1 m4，协调者定）。
     * 只取消补播，按键本身照常由调用方按 {@link PlayerKeys#decide} 处理（返回键结束投屏等不受影响）。
     */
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

    /**
     * A9：确认 / 菜单切模式。返回要发给手机的目标模式：等确认期间再按，目标反过来（又切回去）。
     *
     * @param currentMode 会话当前（手机确认过的）模式
     */
    String requestMode(String currentMode, long now) {
        String from = modeState == Indicator.PENDING && modeTarget != null ? modeTarget : currentMode;
        String target = Protocol.MODE_QUALITY.equals(from) ? Protocol.MODE_LOW_LATENCY : Protocol.MODE_QUALITY;
        modeFrom = currentMode;
        modeTarget = target;
        modeShown = target;
        modeState = Indicator.PENDING;
        modeDeadline = now + CONFIRM_TIMEOUT_MS;
        post(StripKind.MODE);
        return target;
    }

    /** 手机回了 MODE（遥控器请求的确认，或手机端主动切换）：直接显示「已切换到…」。 */
    void onModeConfirmed(String mode, long now) {
        modeTarget = null;
        modeShown = mode;
        modeState = Indicator.CONFIRMED;
        modeUntil = now + INDICATOR_MS;
        post(StripKind.MODE);
    }

    /** A9 c：断流时按确认 / 菜单，立即说明，不发请求。 */
    void modeBlocked(long now) {
        modeTarget = null;
        modeState = Indicator.BLOCKED;
        modeUntil = now + INDICATOR_MS;
        post(StripKind.MODE);
    }

    /** A8：左右切填充。等确认期间再按，从目标项继续往下切。返回要发给手机的目标。 */
    String requestFit(boolean forward, String currentFit, long now) {
        String from = fitState == Indicator.PENDING && fitTarget != null ? fitTarget : currentFit;
        String target = nextFit(from, forward);
        fitFrom = currentFit;
        fitFromPhone = false;
        fitTarget = target;
        fitShown = target;
        fitState = Indicator.PENDING;
        fitDeadline = now + CONFIRM_TIMEOUT_MS;
        // 填充面板出来时收起字幕条上的短提示（原型 fillKey；断流时根本走不到这里）
        if (stripSlot != StripKind.STALL) stripSlot = null;
        return target;
    }

    static String nextFit(String from, boolean forward) {
        int i = 0;
        for (int k = 0; k < FIT_ORDER.length; k++) if (FIT_ORDER[k].equals(from)) i = k;
        return FIT_ORDER[(i + (forward ? 1 : FIT_ORDER.length - 1)) % FIT_ORDER.length];
    }

    /**
     * 手机回了 VIEW：以手机确认的为准显示 2.5 秒（含手机主动修改）。
     * 显示在哪由快照时决定（检视 M1）：平常是填充面板，不占字幕条；换手机长条在时（检视 TV-m1）或断流时面板收起，
     * 改成一行文字放进字幕条 / 说明条——只在那一刻真要显示文字时才算占位，不会把字幕条上还有效的提示顶成空白。
     */
    void onFitConfirmed(String fit, long now) {
        // 没有在等确认时收到的 VIEW 是手机端主动改的（§6.11 tv_fill_from_phone 带「手机上改的」）
        fitFromPhone = fitState != Indicator.PENDING;
        fitTarget = null;
        fitShown = fit;
        fitState = Indicator.CONFIRMED;
        fitUntil = now + INDICATOR_MS;
        fitConfirmSeq = ++seq;
    }

    /** A8 规格补充：断流时按左右，立即说明，不发请求。 */
    void fitBlocked(long now) {
        fitTarget = null;
        fitState = Indicator.BLOCKED;
        fitUntil = now + INDICATOR_MS;
        post(StripKind.FIT);
    }

    /** A5：提示在时按了其他键（连按不叠加，只重新计时）。 */
    void promptBlocked(long now) {
        promptBlockedUntil = now + PROMPT_BLOCKED_MS;
    }

    /** A5：允许了换手机，等那台连上（T20）。 */
    void onTakeoverAllowed(String name, long now) {
        notice(StripKind.ALLOWED, name, now);
    }

    /** A5：拒绝了换手机（T21）。 */
    void onTakeoverDenied(String name, long now) {
        notice(StripKind.DENIED, name, now);
    }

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
            // m6：手机没带名字时写「手机」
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
        // 检视 TV-m1：换手机长条出现时立即收起按键提示条（填充面板见下），避免底部浮层叠得太高。
        // 这里只管这一帧不画；把计时清掉（长条走后也不再回来）在 tick 里做，快照不改状态（REVIEW-unreviewed-1 m4）
        if (promptFull && s.strip != null && s.strip.kind == StripKind.KEY_HINT) s.strip = null;
        s.note = noteSlot == null || (promptFull && noteSlot == StripKind.KEY_HINT) ? null : strip(noteSlot, now);
        // 检视 M1：填充确认平常画在面板里；面板收起（长条在 / 断流）时改成文字，比它早的提示才让位
        if (fitState == Indicator.CONFIRMED && now < fitUntil && (promptFull || stalled)) {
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
        if (!promptFull && !stalled && (fitState == Indicator.PENDING
                || (fitState == Indicator.CONFIRMED && now < fitUntil))) {
            s.fill = true;
            s.fillFit = fitShown;
            s.fillPending = fitState == Indicator.PENDING;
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

    /** 换手机长条倒计时 8 格，每秒收一格（IMPL-SPEC §2.6）。 */
    static final int PROMPT_COUNTDOWN_STEPS = 8;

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
            case MODE:
                return modeStrip(now);
            case FIT:
                return fitStrip(now);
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
        Strip st;
        switch (modeState) {
            case PENDING:
                st = new Strip(StripKind.MODE, Dot.HOLLOW,
                        Named.of(TvText.format(TvText.TV_MODE_PENDING, TvText.modeName(modeShown))),
                        Named.of(TvText.TV_MODE_PENDING_SUB));
                // 检视 m5：目标和当前是同一项（等确认期间又按回来）时，那一项画成等确认的空心描边，不画成已选
                st.segOn = modeShown.equals(modeFrom) ? null : modeFrom;
                st.segPending = modeShown;
                st.seg = true;
                return st;
            case CONFIRMED:
                if (now >= modeUntil) return null;
                st = new Strip(StripKind.MODE, Dot.AMBER,
                        Named.of(TvText.format(TvText.TV_MODE_DONE, TvText.modeName(modeShown))),
                        Named.of(TvText.modeDesc(modeShown)));
                st.segOn = modeShown;
                st.seg = true;
                return st;
            case FAILED:
                if (now >= modeUntil) return null;
                return new Strip(StripKind.MODE, Dot.MUTE, Named.of(TvText.TV_NO_RESPONSE),
                        Named.of(TvText.format(TvText.TV_NO_RESPONSE_MODE, TvText.modeName(modeFrom))));
            case BLOCKED:
                if (now >= modeUntil) return null;
                return new Strip(StripKind.MODE, Dot.MUTE, Named.of(TvText.TV_STALL_MODE), null);
            default:
                return null;
        }
    }

    /** 填充确认的文字形式（面板收起时用；§6.11 tv_fill_from_phone，手机端主动改的带「手机上改的」）。 */
    private Strip fitConfirmedStrip() {
        return new Strip(StripKind.FIT, Dot.AMBER,
                Named.of(TvText.format(TvText.TV_FILL_FROM_PHONE, TvText.fitName(fitShown))),
                fitFromPhone ? Named.of(TvText.TV_FILL_FROM_PHONE_SUB) : null);
    }

    /** 填充的失败 / 断流说明（字幕条这一类只放这两种；确认见 {@link #fitConfirmedStrip}）。 */
    private Strip fitStrip(long now) {
        if (now >= fitUntil) return null;
        switch (fitState) {
            case FAILED:
                return new Strip(StripKind.FIT, Dot.MUTE, Named.of(TvText.TV_NO_RESPONSE),
                        Named.of(TvText.format(TvText.TV_NO_RESPONSE_FILL, TvText.fitName(fitFrom))));
            case BLOCKED:
                return new Strip(StripKind.FIT, Dot.MUTE, Named.of(TvText.TV_STALL_FILL), null);
            default:
                return null;
        }
    }

    /** A11：断线重连成新会话、1 秒还没画面（15 秒兜底收起）。 */
    private boolean restoring(long now) {
        return phase == Phase.PLAYING && reconnect && !firstFrame && !gaveUpFirstFrame
                && now - sessionStartMs >= RESTORING_HINT_DELAY_MS;
    }

    /** m:ss（负数按 0）。 */
    static String formatElapsed(long ms) {
        long sec = Math.max(0, ms) / 1000L;
        return String.format(Locale.US, "%d:%02d", sec / 60, sec % 60);
    }
}
