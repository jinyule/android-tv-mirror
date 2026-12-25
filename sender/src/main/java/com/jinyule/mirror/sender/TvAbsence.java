package com.jinyule.mirror.sender;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 首页开着，电视关了：每台连着几轮没答（BEHAVIOR-SPEC 第 71 节）。只管数，按 {@link TvList.Item#key()} 认；
 * 问谁、连端口、改列表在 {@link MainActivity}。只在主线程用。
 */
final class TvAbsence {
    /** 连着这么多轮没答才去连端口。 */
    static final int ROUNDS = 3;
    /** 有没答的，隔这么久就再问它。 */
    static final long AGAIN_MS = 2_000;
    /** 端口连得上的（搜索包被挡了），这么久以内不再连。 */
    static final long KNOCK_GAP_MS = 30_000;

    private static final class Quiet {
        int rounds;
        /** 这几轮里，它的地址上有别的电视答过话。 */
        boolean taken;
        /** 定了：不在了，等着改列表。 */
        boolean gone;
    }

    private final Map<String, Quiet> quiet = new HashMap<>();
    /** 端口连得上的，上次是什么时候连的。 */
    private final Map<String, Long> openAtMs = new HashMap<>();
    /** 每清一次加一：清之前问的，答案不算。 */
    private int epoch;

    int epoch() {
        return epoch;
    }

    /** 离开首页、开始投、正在正常搜索：从头数。 */
    void reset() {
        quiet.clear();
        epoch++;
    }

    /** 手机换了网络：连端口的结果也过时了。 */
    void newNetwork() {
        reset();
        openAtMs.clear();
    }

    /** 答了，或者不用管了。 */
    void clear(String key) {
        quiet.remove(key);
    }

    /**
     * 又一轮没答。
     *
     * @param taken 它的地址上是别的电视在答话
     * @return 该定下来了：去连端口，或 {@link #taken} 时直接算不在
     */
    boolean missed(String key, boolean taken, long nowMs) {
        Quiet q = quiet.computeIfAbsent(key, k -> new Quiet());
        q.rounds++;
        q.taken |= taken;
        return !q.gone && q.rounds >= ROUNDS && !openLately(key, nowMs);
    }

    boolean taken(String key) {
        Quiet q = quiet.get(key);
        return q != null && q.taken;
    }

    /** 没答、还没定下来：不等 5 秒，提前再问。 */
    boolean askAgain(String key, long nowMs) {
        Quiet q = quiet.get(key);
        return q != null && q.rounds < ROUNDS && !openLately(key, nowMs);
    }

    /** 端口连得上：还在，从头数。 */
    void open(String key, long nowMs) {
        clear(key);
        openAtMs.put(key, nowMs);
    }

    private boolean openLately(String key, long nowMs) {
        Long at = openAtMs.get(key);
        return at != null && nowMs - at < KNOCK_GAP_MS;
    }

    void gone(String key) {
        quiet.computeIfAbsent(key, k -> new Quiet()).gone = true;
    }

    /** 定了不在、列表还没改的。 */
    List<String> gone() {
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Quiet> e : quiet.entrySet()) if (e.getValue().gone) out.add(e.getKey());
        return out;
    }
}
