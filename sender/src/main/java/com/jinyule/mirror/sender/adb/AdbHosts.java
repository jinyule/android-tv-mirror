/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/adb/AdbHosts.kt@c1d5ff108，Kotlin→Java。
 * 删去/改动：删去 IPv6 字面量的自行解析（POC 只连 127.0.0.1；IPv6 只收 ::1 和本机网卡地址的标准写法，经 InetAddress 的数字解析且先确认不含字母以外的域名字符）；其余规则不变：不做 DNS、只收本机地址。
 *
 * Mika
 * Copyright 2026 wangzan101
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.jinyule.mirror.sender.adb;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;

/**
 * adb 只连本机自己：127/8、IPv6 回环，或本机网卡上的地址。
 *
 * <p>这里不把域名交给系统解析。除精确的 {@code localhost}（固定映射到 127.0.0.1）外，只收数字字面量；
 * 解析、核对和随后 Socket 实际使用的是同一个 InetAddress，不存在校验后再解析原字符串的间隙。
 */
public final class AdbHosts {
    private static final byte[] LOOPBACK4 = {127, 0, 0, 1};

    private AdbHosts() {
    }

    /** 返回可直接交给 Socket 的已解析地址；域名、非法字面量和别的机器的地址都返回 null。全程不做 DNS。 */
    public static InetSocketAddress ownSocketAddress(String host, int port) {
        InetAddress a = ownAddress(host);
        return a == null ? null : new InetSocketAddress(a, port);
    }

    public static InetAddress ownAddress(String host) {
        return ownAddress(host, localAddresses());
    }

    static InetAddress ownAddress(String host, List<InetAddress> locals) {
        InetAddress address = parseLiteral(host);
        if (address == null) return null;
        if (address.isLoopbackAddress() || (address.getAddress().length == 4 && address.getAddress()[0] == 127)) return address;
        for (InetAddress local : locals) {
            if (Arrays.equals(address.getAddress(), local.getAddress())) return address;
        }
        return null;
    }

    private static List<InetAddress> localAddresses() {
        List<InetAddress> out = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> nics = NetworkInterface.getNetworkInterfaces();
            if (nics == null) return out;
            for (NetworkInterface nic : Collections.list(nics)) out.addAll(Collections.list(nic.getInetAddresses()));
        } catch (Exception ignored) {
            // 读不到网卡就只认回环
        }
        return out;
    }

    static InetAddress parseLiteral(String raw) {
        if (raw == null) return null;
        String host = raw.trim();
        try {
            if (host.equalsIgnoreCase("localhost") || host.equalsIgnoreCase("localhost.")) {
                return InetAddress.getByAddress(null, LOOPBACK4);
            }
            if (host.isEmpty()) return null;
            for (int i = 0; i < host.length(); i++) if (Character.isWhitespace(host.charAt(i))) return null;
            if (host.startsWith("[") || host.endsWith("]")) {
                if (!host.startsWith("[") || !host.endsWith("]") || host.length() < 3) return null;
                host = host.substring(1, host.length() - 1);
                if (host.indexOf(':') < 0) return null;
            }
            if (host.indexOf(':') >= 0) return parseIpv6(host);
            byte[] v4 = parseIpv4(host);
            return v4 == null ? null : InetAddress.getByAddress(null, v4);
        } catch (UnknownHostException e) {
            return null;
        }
    }

    /** 严格四段十进制；不收缩写、十六进制、八进制或一个整数表示的 IPv4。 */
    static byte[] parseIpv4(String host) {
        String[] parts = host.split("\\.", -1);
        if (parts.length != 4) return null;
        byte[] out = new byte[4];
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 3) return null;
            int v = 0;
            for (int k = 0; k < p.length(); k++) {
                char c = p.charAt(k);
                if (c < '0' || c > '9') return null;
                v = v * 10 + (c - '0');
            }
            if (v > 255) return null;
            out[i] = (byte) v;
        }
        return out;
    }

    /**
     * IPv6：只收十六进制数字和冒号（不带 zone、不带嵌入的 IPv4），这样交给 InetAddress 时只会按数字字面量解析，
     * 不会走名字解析。IPv4-mapped 地址统一成 IPv4。
     */
    private static InetAddress parseIpv6(String host) throws UnknownHostException {
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            boolean ok = c == ':' || (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!ok) return null;
        }
        if (host.indexOf(":::") >= 0) return null;
        InetAddress a;
        try {
            a = InetAddress.getByName(host);
        } catch (UnknownHostException e) {
            return null;
        }
        if (a instanceof Inet6Address || a.getAddress().length == 4) return a;
        return null;
    }
}
