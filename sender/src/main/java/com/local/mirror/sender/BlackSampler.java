package com.local.mirror.sender;

/**
 * 整屏投判黑的取样节奏（BEHAVIOR-SPEC 第 53 节），纯 Java，只在节拍线程上改，{@link #blackForMs} 任意线程读。
 *
 * <p>不逐帧读像素：自动裁黑边开着时用它本来就在读的亮度剖面（最多每 400ms 一次），不另外读；
 * 关着时每 {@value #INTERVAL_MS}ms 读一次。画面停住后只为「最后那张还没看过的画面」补读一次——没有新画面，
 * 上次的结论就一直有效，静止画面不会反复读。
 */
final class BlackSampler {
    static final long INTERVAL_MS = 1000;
    private static final long INTERVAL_NS = INTERVAL_MS * 1_000_000L;

    /** 有新画面到了、还没有取过样。 */
    private boolean unseen;
    private boolean sampled;
    private long lastNs;
    private volatile boolean black;
    private volatile long blackSinceNs;

    void onNewFrame() {
        unseen = true;
    }

    /** 现在要不要专门读一次。 */
    boolean due(long nowNs) {
        return unseen && (!sampled || nowNs - lastNs >= INTERVAL_NS);
    }

    /**
     * 读到一次结果（不管是专门读的还是裁黑边顺带的）。
     *
     * @return 这次投屏第一次读到
     */
    boolean onSample(boolean isBlack, long nowNs) {
        boolean first = !sampled;
        unseen = false;
        sampled = true;
        lastNs = nowNs;
        if (isBlack && !black) blackSinceNs = nowNs;
        black = isBlack;
        return first;
    }

    /** 到此刻连续黑了多久；最近一次取样不黑、或还没取过样时为 0。 */
    long blackForMs(long nowNs) {
        return black ? Math.max(1, (nowNs - blackSinceNs) / 1_000_000L) : 0;
    }
}
