package com.local.mirror.receiver;

import com.local.mirror.proto.DiscoveryQr;

import java.util.List;
import java.util.Random;

/**
 * 等待页发现二维码的刷新规则（扫码添加电视，协调者规则 2），纯逻辑，时间由调用方传入（elapsedRealtime）。
 * <ul>
 *   <li>等待页开着时，每 {@link DiscoveryQr#REFRESH_MS}（3 分钟）换一个新令牌、重新生成码；</li>
 *   <li>地址（网络）、电视名或 tvId 变了：立刻换令牌重新生成；</li>
 *   <li>离开等待页（{@link #stop}）停止；回到等待页（{@link #start}）后下一次 {@link #update} 立刻生成新码；</li>
 *   <li>有手机扫码连上来不影响：码继续显示，刷新照常；</li>
 *   <li>等待页闲置变暗时 {@link #pause}：码不显示、不换令牌；叫醒时 {@link #resume}，下一次 update 立刻换新码（旧码可能早过期了）。</li>
 * </ul>
 * 不是线程安全的，只在主线程用。
 */
final class DiscoveryQrRefresh {
    /** 新令牌生成时的回调（登记到 {@link DiscoveryScans}，用来认出扫的是哪个码）。 */
    interface Issued {
        void onIssued(String token);
    }

    private final Random random;
    private final Issued issued;
    private boolean active;
    private boolean paused;
    private String token;
    private long issuedAt;
    private String key;
    private String content;

    DiscoveryQrRefresh(Random random, Issued issued) {
        this.random = random;
        this.issued = issued;
    }

    /** 回到等待页：下一次 update 一定生成新码。 */
    void start() {
        active = true;
        paused = false;
        token = null;
        content = null;
    }

    /** 离开等待页：停止刷新，丢掉当前码。 */
    void stop() {
        active = false;
        paused = false;
        token = null;
        content = null;
        key = null;
    }

    boolean active() {
        return active;
    }

    /** 等待页变暗：暂停（update 返回 null，不换令牌）。 */
    void pause() {
        paused = true;
    }

    /** 叫醒：恢复，并让下一次 update 立刻生成新码。没暂停时什么都不做。 */
    void resume() {
        if (!paused) return;
        paused = false;
        token = null;
        content = null;
    }

    boolean paused() {
        return paused;
    }

    /**
     * 算这一刻该显示的码。没开始、没有可用的 IPv4 地址时返回 null（不显示）。
     * 到期（距上次生成 ≥ 3 分钟）或地址 / 名字 / tvId 变了就换令牌重新生成；否则原样返回上一次的内容。
     */
    String update(long nowMs, List<String> ips, int port, String tvId, String name) {
        if (!active || paused) return null;
        String k = String.valueOf(ips) + '\n' + port + '\n' + tvId + '\n' + name;
        boolean due = token == null || nowMs - issuedAt >= DiscoveryQr.REFRESH_MS || nowMs < issuedAt;
        if (!due && k.equals(key)) return content;
        String t = DiscoveryQr.newToken(random);
        String c;
        try {
            c = DiscoveryQr.build(ips, port, tvId, name, t);
        } catch (IllegalArgumentException e) {
            // 没网 / 只有本机地址：不显示；有了地址后 key 变了会立刻生成
            c = null;
        }
        key = k;
        if (c == null) {
            token = null;
            content = null;
            return null;
        }
        token = t;
        issuedAt = nowMs;
        content = c;
        if (issued != null) issued.onIssued(t);
        return c;
    }

    /** 当前令牌（没有码时为 null）。 */
    String token() {
        return token;
    }

    /** 距离下一次到期换码还有多少毫秒；没有码时为 -1。 */
    long msUntilRefresh(long nowMs) {
        if (token == null) return -1;
        return Math.max(0, issuedAt + DiscoveryQr.REFRESH_MS - nowMs);
    }
}
