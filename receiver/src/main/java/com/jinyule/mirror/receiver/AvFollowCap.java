package com.jinyule.mirror.receiver;

import android.util.Log;

/**
 * 视频跟着音频延后的上限（DAY2-review2 m2）：quality 下声音晚到、慢慢追回期间音频延迟会高几百毫秒，视频跟着延后保持音画对齐，
 * 但最多延后 {@link #MAX_US}（规格：多出来的延迟最多留 400ms）。两条管线都走这里：视频层管线是写给播放器的延后量（vo_pace），
 * MediaCodec 管线是音频主时钟相对正常目标多出来的部分。到顶时计一次「进入上限」，回落时记这次在上限待了多久，
 * 进统计（{@link Stats#avCapEnters} / {@link Stats#avCapMs}）和日志。
 *
 * <p>线程：视频层管线由控制线程调用，MediaCodec 管线由音频播放线程调用；每个实例只给一个线程用。
 */
final class AvFollowCap {
    static final long MAX_US = 400000L;
    private static final String TAG = "MirrorAvSync";

    private final Stats stats;
    private final String what;
    private boolean capped;
    private long sinceUs;

    AvFollowCap(Stats stats, String what) {
        this.stats = stats;
        this.what = what;
    }

    /** 想延后 wantUs：返回实际允许的延后量（0 ～ {@link #MAX_US}），并维护进入 / 退出上限的统计。 */
    long apply(long wantUs, long nowUs) {
        boolean over = wantUs > MAX_US;
        if (over && !capped) {
            capped = true;
            sinceUs = nowUs;
            stats.avCapEnters.incrementAndGet();
            stats.avCapped = true;
            Log.i(TAG, what + "：想延后 " + wantUs / 1000 + "ms，到上限 " + MAX_US / 1000 + "ms（多出来的声音延迟由音频切掉）");
        } else if (!over && capped) {
            capped = false;
            long ms = (nowUs - sinceUs) / 1000;
            stats.avCapMs.addAndGet(ms);
            stats.avCapped = false;
            Log.i(TAG, what + "：回到上限以内（延后 " + Math.max(0, wantUs) / 1000 + "ms），在上限待了 " + ms + "ms");
        }
        return Math.max(0, Math.min(MAX_US, wantUs));
    }

    boolean capped() {
        return capped;
    }
}
