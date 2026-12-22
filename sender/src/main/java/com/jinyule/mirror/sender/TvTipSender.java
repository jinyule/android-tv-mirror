package com.jinyule.mirror.sender;

import com.jinyule.mirror.proto.TvTip;

/**
 * 「电视上是黑的」什么时候告诉电视（BEHAVIOR-SPEC 第 60 节），纯 Java，只在会话的控制线程上用。
 * 要写着的时候每 {@link TvTip#REPEAT_MS} 重说一遍，电视太久听不到会自己收起；换了连接从头来（新会话里电视什么都没写）。
 */
final class TvTipSender {
    private Object link;
    private boolean on;
    private long sentAtMs;

    /**
     * @param link      此刻的连接，没有为 null
     * @param supported 这台电视认得这种消息（老电视不发）
     * @param want      电视上此刻该写着
     * @return 要发的代号，不用发时为 null
     */
    String next(long nowMs, Object link, boolean supported, boolean want) {
        if (link != this.link) {
            this.link = link;
            on = false;
        }
        if (link == null || !supported) return null;
        if (!want) {
            if (!on) return null;
            on = false;
            return TvTip.NONE;
        }
        if (on && nowMs - sentAtMs < TvTip.REPEAT_MS) return null;
        on = true;
        sentAtMs = nowMs;
        return TvTip.BLACK;
    }

    /** 电视上正写着（最后一次发的是写）。 */
    boolean on() {
        return on;
    }
}
