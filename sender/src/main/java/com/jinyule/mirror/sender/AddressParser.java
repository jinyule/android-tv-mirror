package com.jinyule.mirror.sender;

import com.jinyule.mirror.proto.Protocol;

/**
 * A23 手填电视地址的解析与校验（纯函数，便于单测）：
 * <ol>
 *   <li>全角字符转半角（全角数字、字母、「。」「．」→「.」、「：」→「:」），去首尾空白；</li>
 *   <li>只有一个冒号时按 host:port，端口必须是 1–65535 的整数；多个冒号 → 暂不支持 IPv6；</li>
 *   <li>host 只由数字和点组成时必须正好 4 段、每段 0–255、不能有空段；带字母的当主机名放行。</li>
 * </ol>
 * 错误说明具体错在哪。
 */
final class AddressParser {
    private AddressParser() {
    }

    static final class Result {
        final String host;
        final int port;
        /** 不为 null 表示校验失败，给用户看的说明。 */
        final String error;
        /** 规范化后的文本（存为「上次手填」）。 */
        final String normalized;

        private Result(String host, int port, String error, String normalized) {
            this.host = host;
            this.port = port;
            this.error = error;
            this.normalized = normalized;
        }

        boolean ok() {
            return error == null;
        }

        static Result error(String msg, String normalized) {
            return new Result(null, 0, msg, normalized);
        }
    }

    /** 全角转半角：U+FF01–U+FF5E → ASCII，全角空格 → 空格，「。」→「.」。 */
    static String toHalfWidth(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '\uFF01' && c <= '\uFF5E') {
                c = (char) (c - 0xFEE0);
            } else if (c == '\u3000') {
                c = ' ';
            } else if (c == '\u3002' || c == '\uFF61') {
                c = '.';
            }
            sb.append(c);
        }
        return sb.toString();
    }

    static Result parse(String input) {
        String text = toHalfWidth(input == null ? "" : input).trim();
        if (text.isEmpty()) return Result.error(Copy.P_ADDR_ERR_EMPTY, text);
        for (int i = 0; i < text.length(); i++) {
            if (Character.isWhitespace(text.charAt(i))) return Result.error(Copy.P_ADDR_ERR_SPACE, text);
        }
        String host = text;
        int port = Protocol.DEFAULT_PORT;
        int first = text.indexOf(':');
        if (first >= 0) {
            if (text.indexOf(':', first + 1) >= 0) return Result.error(Copy.P_ADDR_ERR_IPV6, text);
            host = text.substring(0, first);
            String p = text.substring(first + 1);
            port = parsePort(p);
            if (port < 0) return Result.error(Copy.P_ADDR_ERR_PORT, text);
        }
        if (host.isEmpty()) return Result.error(Copy.P_ADDR_ERR_HOST_EMPTY, text);
        if (!isHostChars(host)) return Result.error(Copy.P_ADDR_ERR_CHARS, text);
        if (isNumericHost(host)) {
            String err = checkIpv4(host);
            if (err != null) return Result.error(err, text);
            // 检视 m9：去掉每段的前导零（192.168.001.096 → 10.0.0.96）。带前导零的写法系统不认为是数字地址，
            // 会拿去查 DNS，结果是连不上
            String canon = canonicalIpv4(host);
            if (!canon.equals(host)) {
                host = canon;
                text = first >= 0 ? host + ":" + port : host;
            }
        }
        return new Result(host, port, null, text);
    }

    private static int parsePort(String p) {
        if (p.isEmpty() || p.length() > 5) return -1;
        for (int i = 0; i < p.length(); i++) {
            if (p.charAt(i) < '0' || p.charAt(i) > '9') return -1;
        }
        int v = Integer.parseInt(p);
        return v >= 1 && v <= 65535 ? v : -1;
    }

    /** 每段转成整数再拼回去（调用前已通过 {@link #checkIpv4}）。 */
    private static String canonicalIpv4(String h) {
        String[] parts = h.split("\\.", -1);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) sb.append('.');
            sb.append(Integer.parseInt(parts[i]));
        }
        return sb.toString();
    }

    /** 规范写法的 IPv4 字面量（发现时直接用、不走 DNS，检视 m5）。 */
    static boolean isIpv4Literal(String h) {
        return h != null && !h.isEmpty() && isNumericHost(h) && checkIpv4(h) == null && canonicalIpv4(h).equals(h);
    }

    /** 主机名只认字母、数字、点、连字符、下划线（IMPL-SPEC p_addr_err_chars）。 */
    private static boolean isHostChars(String h) {
        for (int i = 0; i < h.length(); i++) {
            char c = h.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c == '.'
                    || c == '-' || c == '_';
            if (!ok) return false;
        }
        return true;
    }

    private static boolean isNumericHost(String h) {
        for (int i = 0; i < h.length(); i++) {
            char c = h.charAt(i);
            if (c != '.' && (c < '0' || c > '9')) return false;
        }
        return true;
    }

    /** 纯数字和点的 host：必须是合法 IPv4，返回错误说明，合法时返回 null。 */
    private static String checkIpv4(String h) {
        String[] parts = h.split("\\.", -1);
        if (parts.length != 4) return Copy.f(Copy.P_ADDR_ERR_PARTS, parts.length);
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (p.isEmpty()) return Copy.f(Copy.P_ADDR_ERR_PART_EMPTY, i + 1);
            if (p.length() > 3 || Integer.parseInt(p) > 255) return Copy.f(Copy.P_ADDR_ERR_PART_RANGE, i + 1);
        }
        return null;
    }
}
