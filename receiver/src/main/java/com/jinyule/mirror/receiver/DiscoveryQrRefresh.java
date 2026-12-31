package com.jinyule.mirror.receiver;

import com.jinyule.mirror.proto.DiscoveryQr;

import java.util.List;
import java.util.Random;

/** 主线程的发现码刷新状态。时间由调用方传入（elapsedRealtime），每个页面独立持有。 */
final class DiscoveryQrRefresh {
    /** 新令牌生成时的回调（登记到 {@link DiscoveryScans}，用来认出扫的是哪个码）。 */
    interface Issued {
        void onIssued(String token);
    }

    private final Random random;
    private final Issued issued;
    private boolean active, paused;
    private String token;
    private long issuedAt;
    private String key, content;

    DiscoveryQrRefresh(Random random, Issued issued) {
        this.random = random;
        this.issued = issued;
    }

    void start() {
        active = true;
        reset();
    }

    void stop() {
        active = false;
        reset();
        key = null;
    }

    private void reset() {
        paused = false;
        token = content = null;
    }

    boolean active() { return active; }
    boolean paused() { return paused; }

    /** 暗场期间不换令牌。叫醒时作废旧码，下一次 update 立刻换新。 */
    void pause() { paused = true; }
    void resume() { if (paused) reset(); }

    /**
     * 算这一刻该显示的码。没开始、没有可用的 IPv4 地址时返回 null（不显示）。
     * 到期（距上次生成 ≥ 3 分钟）或地址 / 端口变了就换令牌重新生成；否则原样返回上一次的内容。
     * 码里不带电视名和 tvId（紧凑格式，见 {@link DiscoveryQr}），改名不用换码。
     */
    String update(long nowMs, List<String> ips, int port) {
        if (!active || paused) return null;
        String k = String.valueOf(ips) + '\n' + port;
        boolean due = token == null || nowMs - issuedAt >= DiscoveryQr.REFRESH_MS || nowMs < issuedAt;
        if (!due && k.equals(key)) return content;
        String t = DiscoveryQr.newToken(random);
        String c;
        try {
            c = DiscoveryQr.build(ips, port, t);
        } catch (IllegalArgumentException e) {
            // 没网 / 只有本机地址：不显示；有了地址后 key 变了会立刻生成
            c = null;
        }
        key = k;
        if (c == null) {
            token = content = null;
            return null;
        }
        token = t;
        issuedAt = nowMs;
        content = c;
        if (issued != null) issued.onIssued(t);
        return c;
    }

    /** 当前令牌（没有码时为 null）。 */
    String token() { return token; }

    /** 距离下一次到期换码还有多少毫秒；没有码时为 -1。 */
    long msUntilRefresh(long nowMs) {
        if (token == null) return -1;
        return Math.max(0, issuedAt + DiscoveryQr.REFRESH_MS - nowMs);
    }
}
