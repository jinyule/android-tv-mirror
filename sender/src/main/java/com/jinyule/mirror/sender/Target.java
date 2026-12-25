package com.jinyule.mirror.sender;

import com.jinyule.mirror.proto.Protocol;

import java.util.Locale;

/**
 * 一台投屏目标电视（不可变）：显示名 + 地址。显示名已按 A33 去掉「镜投-」前缀，取不到时用地址，永不为空。
 * 同一台电视按 host:port 判定（host 不区分大小写）。
 */
final class Target {
    final String name;
    final String host;
    final int port;
    /** 要投的是哪台（电视的编号）；手填地址、老电视为 null。地址换了主人时靠它认（第 70 节）。 */
    final String tvId;

    private Target(String name, String host, int port, String tvId) {
        this.name = name;
        this.host = host;
        this.port = port;
        this.tvId = tvId;
    }

    /** name 可以是电视原始名（带不带前缀都行）或 null；为空时用地址。 */
    static Target of(String name, String host, int port) {
        String h = host == null ? "" : host.trim();
        String n = DeviceHistory.displayName(name);
        return new Target(n == null ? addressText(h, port) : n, h, port, null);
    }

    Target withName(String rawName) {
        return of(rawName, host, port).withId(tvId);
    }

    /** 知道是哪台了；id 为 null 时原样返回。 */
    Target withId(String id) {
        return id == null || id.equals(tvId) ? this : new Target(name, host, port, id);
    }

    /** 名字是不是只是地址（手填地址、还没拿到电视名）。 */
    boolean nameIsAddress() {
        return name.equals(address()) || name.equals(host);
    }

    String address() {
        return addressText(host, port);
    }

    /** 默认端口时只写 host，否则 host:port。 */
    static String addressText(String host, int port) {
        return port == Protocol.DEFAULT_PORT ? host : host + ":" + port;
    }

    /** 历史/选择用的主键。 */
    String key() {
        return key(host, port);
    }

    static String key(String host, int port) {
        return (host == null ? "" : host.toLowerCase(Locale.ROOT)) + ":" + port;
    }

    /** 地址相同，而且不是明知道的两台（两边都有编号、又不一样）。 */
    boolean sameAddress(Target o) {
        return o != null && port == o.port && host.equalsIgnoreCase(o.host)
                && (tvId == null || o.tvId == null || tvId.equals(o.tvId));
    }

    @Override
    public String toString() {
        return name + "(" + host + ":" + port + ")";
    }
}
