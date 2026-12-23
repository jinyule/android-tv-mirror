package com.jinyule.mirror.sender;

/**
 * 投屏中的两种提示（BEHAVIOR-SPEC 第 53 节）：「电视上是黑的？」和「网络有点慢」。决定此刻该显示哪一条，保证不同时出现。
 * 纯 Java，除 {@link #show} 外只在会话的控制线程上用；会话每秒 {@link #tick} 一次。
 */
final class CastTips {
    enum Kind {
        NONE, BLACK,
        /** 「网络有点慢」，建议改用观影。 */
        SLOW_QUALITY,
        /** 「网络有点慢」，建议改用 720p。 */
        SLOW_720;

        boolean slow() {
            return this == SLOW_QUALITY || this == SLOW_720;
        }
    }

    /** 此刻要显示的（不可变）。{@link #popup} 为 true 的才弹通知，断线后回来的只有卡片。 */
    static final class Show {
        final Kind kind;
        final boolean popup;

        Show(Kind kind, boolean popup) {
            this.kind = kind;
            this.popup = popup;
        }
    }

    static final Show NOTHING = new Show(Kind.NONE, false);
    /** 两次弹通知至少隔这么久。 */
    static final long POPUP_GAP_MS = 15_000;

    /** 一秒的输入。 */
    static final class In {
        /** 已连上、没在切换电视（重连中、等确认都不算）。 */
        boolean steady;
        /** 投的是整个屏幕（只投一个 App 时已有自己的黑画面说明）。 */
        boolean wholeScreen;
        boolean screenUsable = true;
        long blackForMs;
        boolean sound;
        boolean selfFront;
        /** 现在编码用的框比 720p 大（已经是 720p、或电视只要 720p 时为 false）。 */
        boolean above720;
        /** 现在是「跟手」。 */
        boolean lowLatency;
        SlowNetJudge.Sample net;
    }

    private final BlackTipJudge black = new BlackTipJudge();
    private final SlowNetJudge net = new SlowNetJudge();
    private boolean askedQuality;
    private boolean asked720;
    /** 点过「不用」，这次投屏两条都不再问。 */
    private boolean declined;
    /** 还没回答的是哪条。 */
    private Kind slowOn = Kind.NONE;
    /** 「网络有点慢」还没回答就被「电视上是黑的？」顶掉了，还欠一次通知。整次投屏最多补一次。 */
    private boolean slowOwed;
    private boolean slowRepeated;
    private long lastPopupMs = Long.MIN_VALUE / 2;
    private volatile Show show = NOTHING;
    private volatile boolean netSlow;

    /** @return 要显示的变了 */
    boolean tick(long now, In in) {
        boolean blackDue = black.tick(now, in.steady && in.wholeScreen && in.screenUsable, in.blackForMs, in.sound,
                in.selfFront);
        if (in.steady && in.net != null) net.tick(now, in.net);
        netSlow = net.slow();
        // 跟手先劝观影（清晰度多少都一样），观影再劝 720p，都换过了就没有可劝的
        Kind want = in.lowLatency ? Kind.SLOW_QUALITY : in.above720 ? Kind.SLOW_720 : Kind.NONE;
        // 用户或遥控器自己换了模式、清晰度（或电视改成只要 720p）：那条建议没用了
        if (slowOn != want) slowOn = Kind.NONE;
        boolean asked = want == Kind.SLOW_QUALITY ? askedQuality : asked720;
        boolean gap = now - lastPopupMs >= POPUP_GAP_MS;
        Kind popped = Kind.NONE;
        if (blackDue && gap) {
            black.said(now);
            popped = Kind.BLACK;
            slowOwed = slowOn != Kind.NONE && !slowRepeated;
        } else if (in.steady && gap && want != Kind.NONE && netSlow && !declined && !black.on() && !black.black()
                && (!asked || slowOn == want && slowOwed)) {
            if (asked) slowRepeated = true;
            slowOwed = false;
            if (want == Kind.SLOW_QUALITY) askedQuality = true;
            else asked720 = true;
            slowOn = want;
            popped = want;
        }
        if (popped != Kind.NONE) lastPopupMs = now;
        return update(in.steady, popped);
    }

    private boolean update(boolean steady, Kind popped) {
        Kind k = !steady ? Kind.NONE : black.on() ? Kind.BLACK : slowOn;
        Show old = show;
        if (popped == Kind.NONE && k == old.kind) return false;
        show = k == Kind.NONE ? NOTHING : new Show(k, popped == k);
        return true;
    }

    /** 新连接、换了模式 / 清晰度 / 电视能力：网络重新算，先等 warmupMs。 */
    void netChanged(long now, long warmupMs) {
        net.reset(now, warmupMs);
        netSlow = false;
    }

    /**
     * 用户答了「网络有点慢」。
     *
     * @param kind 答的是哪条
     * @param use  改用（false = 不用）
     * @return 正是这条在等回答（通知按钮可能点晚了）
     */
    boolean answerSlow(Kind kind, boolean use) {
        if (!kind.slow() || slowOn != kind) return false;
        slowOn = Kind.NONE;
        if (!use) declined = true;
        update(show.kind != Kind.NONE, Kind.NONE);
        return true;
    }

    /** 用户关掉了「电视上是黑的？」。 */
    boolean dismissBlack() {
        if (!black.on()) return false;
        black.dismiss();
        update(show.kind != Kind.NONE, Kind.NONE);
        return true;
    }

    /** 电视上此刻该写「电视上是黑的」（第 60 节）。 */
    boolean blackOnTv(long now) {
        return black.onTv(now);
    }

    /** 任意线程。 */
    Show show() {
        return show;
    }

    /** 任意线程：此刻网络慢（连接详情的网络评价用，不管提醒过没有）。 */
    boolean netSlow() {
        return netSlow;
    }
}
