package com.jinyule.mirror.receiver;

import android.util.Log;

/**
 * 视频跟着音频延后的上限（DAY2-review2 m2）：quality 下声音晚到、慢慢追回期间音频延迟会高几百毫秒，视频跟着延后保持音画对齐，
 * 但最多比平常多延后 {@link #MAX_US}（规格：多出来的延迟最多留 400ms），也就是画面延迟最多 620ms。两条管线都走这里：
 * MediaCodec 管线是音频主时钟相对正常目标多出来的部分；视频层管线是写给播放器的延后量（vo_pace），它从采集时刻算起，
 * 写进去以后播放器自己还要约 80ms，所以上限是 {@link #VO_MAX_US}。到顶时计一次「进入上限」，回落时记这次在上限待了多久，
 * 进统计（{@link Stats#avCapEnters} / {@link Stats#avCapMs}）和日志。
 *
 * <p>线程：视频层管线由控制线程调用，MediaCodec 管线由音频播放线程调用；每个实例只给一个线程用。
 */
final class AvFollowCap {
    static final long MAX_US = 400000L;
    static final long VO_MAX_US = 540000L;
    /** 到顶以后要回落这么多才算离开：声音存货正好加到上限时，量出来的延迟会在上限两边来回几毫秒。 */
    private static final long LEAVE_US = 30000L;
    private static final String TAG = "MirrorAvSync";

    private final Stats stats;
    private final String what;
    private final long maxUs;
    private boolean capped;
    private long sinceUs;

    AvFollowCap(Stats stats, String what) {
        this(stats, what, MAX_US);
    }

    AvFollowCap(Stats stats, String what, long maxUs) {
        this.maxUs = maxUs;
        this.stats = stats;
        this.what = what;
    }

    /** 想延后 wantUs：返回实际允许的延后量（0 ～ 上限），并维护进入 / 退出上限的统计。 */
    long apply(long wantUs, long nowUs) {
        boolean over = wantUs > maxUs;
        if (over && !capped) {
            capped = true;
            sinceUs = nowUs;
            stats.avCapEnters.incrementAndGet();
            stats.avCapped = true;
            Log.i(TAG, what + "：想延后 " + wantUs / 1000 + "ms，到上限 " + maxUs / 1000 + "ms（多出来的声音延迟由音频切掉）");
        } else if (capped && wantUs < maxUs - LEAVE_US) {
            capped = false;
            long ms = (nowUs - sinceUs) / 1000;
            stats.avCapMs.addAndGet(ms);
            stats.avCapped = false;
            Log.i(TAG, what + "：回到上限以内（延后 " + Math.max(0, wantUs) / 1000 + "ms），在上限待了 " + ms + "ms");
        }
        return Math.max(0, Math.min(maxUs, wantUs));
    }

    boolean capped() {
        return capped;
    }
}
