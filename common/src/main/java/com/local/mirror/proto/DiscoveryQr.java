package com.local.mirror.proto;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * 发现二维码（扫码添加电视）：电视等待页一直显示，手机镜投自己的扫码页（或系统相机深链）扫到后直接记住这台电视。
 *
 * <p>格式（电视生成）：{@code https://jinyule.github.io/android-tv-mirror/tv/#v=1&h=<IPv4，多个用逗号>&p=<端口>&id=<tvId>&n=<电视名，百分号编码>&t=<令牌>}。
 * 用开源仓库 GitHub Pages 上的网址，手机系统相机、微信扫一扫都认 https；装了镜投的手机由清单里的 https intent-filter
 * 拉起镜投，没装或系统先进了浏览器时，说明页（仓库 docs/tv/index.html）负责把人带回镜投或指去下载。
 * 参数放在 {@code #} 后面：浏览器不会把 # 后面的内容发给服务器，局域网地址和令牌不出家门。
 *
 * <p>旧格式 {@code jingtou://tv?<同样的参数>} 继续认（老电视的码、说明页拉起镜投用的也是它）。
 * <ul>
 *   <li>v：版本，现在只认 1；不认识的版本解析返回 null（手机提示更新）。</li>
 *   <li>h：一个或多个 IPv4（点分十进制），逗号分隔；必须全部合法，最多 {@link #MAX_HOSTS} 个。</li>
 *   <li>p：TCP 端口 1–65535。</li>
 *   <li>id：可选，规则同 {@link ProtocolFields#isValidTvId}；不合法当作没带。</li>
 *   <li>n：可选，电视名，UTF-8 百分号编码（空格写成 %20，解析时也接受 '+'）；最多 {@link #MAX_NAME_CHARS} 个字符。</li>
 *   <li>t：可选，令牌，{@link #isValidToken} 规则；不合法当作没带。这一版只用来区分新旧码，不做校验。</li>
 * </ul>
 * 整串不超过 {@link #MAX_BYTES} 字节（码越小越容易在远处扫到）：太长时先截短电视名，再去掉多余的地址。
 * 未知参数忽略（以后加字段老手机不受影响）；scheme 和 host 不区分大小写。
 *
 * <p>手机连上时可以在 HELLO 里带 {@link #KEY_QR_TOKEN}（可选，老电视忽略）。
 * 纯 Java 8，不依赖 Android（两端共用，JVM 单测）。
 */
public final class DiscoveryQr {
    private DiscoveryQr() {}

    public static final String SCHEME = "jingtou";
    public static final String HOST = "tv";
    /** 旧格式（自定义 scheme）的固定前缀，参数在 ? 后面。说明页拉起镜投也用它。 */
    public static final String APP_PREFIX = SCHEME + "://" + HOST + "?";
    /** 网址形式的主机（GitHub Pages 项目页）。 */
    public static final String WEB_HOST = "jinyule.github.io";
    /** 网址形式的路径（清单里 intent-filter 的 pathPrefix 也是它）；区分大小写。 */
    public static final String WEB_PATH = "/android-tv-mirror/tv";
    /** 码的固定前缀（build 产出的就是它），参数在 # 后面。 */
    public static final String PREFIX = "https://" + WEB_HOST + WEB_PATH + "/#";
    public static final int VERSION = 1;

    /** 电视名最多保留的字符数（按 Unicode 码点算），超出截短。 */
    public static final int MAX_NAME_CHARS = 24;
    /** 参数部分（前缀后面）的字节上限，和旧格式整串 200 字节时一样。 */
    static final int MAX_PARAM_BYTES = 200 - APP_PREFIX.length();
    /** 整串的字节上限（UTF-8，百分号编码后其实全是 ASCII）：网址前缀加参数上限。 */
    public static final int MAX_BYTES = PREFIX.length() + MAX_PARAM_BYTES;
    /** 码里最多带几个地址。 */
    public static final int MAX_HOSTS = 4;
    /** 令牌长度范围。 */
    public static final int MIN_TOKEN_LENGTH = 4;
    public static final int MAX_TOKEN_LENGTH = 32;
    /** 电视生成的令牌长度。 */
    public static final int TOKEN_LENGTH = 8;
    /** 电视等待页开着时，每隔多久换一个令牌、重新生成码（协调者规则 2）。 */
    public static final long REFRESH_MS = 180_000L;

    /** HELLO（S→R）可选字段：手机是扫这个令牌的码找到电视的。老电视忽略。 */
    public static final String KEY_QR_TOKEN = "qrToken";

    static final String KEY_V = "v";
    static final String KEY_H = "h";
    static final String KEY_P = "p";
    static final String KEY_ID = "id";
    static final String KEY_N = "n";
    static final String KEY_T = "t";

    /** 令牌字母表：去掉易混的 0/O/1/I/L，全大写（码里只占很少几个字节）。 */
    private static final String TOKEN_ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";

    /** 扫到的内容是哪一类（手机据此给不同提示）。 */
    public enum Kind {
        /** 合法的发现码，{@link #parse} 有结果。 */
        DISCOVERY,
        /** 是 jingtou://tv 或说明页网址开头，但版本不认识或内容不合法（多半是手机镜投太旧）。 */
        DISCOVERY_UNSUPPORTED,
        /** 系统「无线调试」用的配对码（WIFI:T:ADB;…），要在手机设置里扫。 */
        ADB_PAIRING,
        /** 其他任何东西。 */
        OTHER
    }

    /** 解析结果。字段都已校验过。 */
    public static final class Info {
        /** 至少一个，已去重，按码里的顺序。 */
        public final List<String> hosts;
        public final int port;
        /** 可能为 null（老电视没有 tvId，或码里不合法）。 */
        public final String tvId;
        /** 可能为 null；不会是空串，不含控制字符。 */
        public final String name;
        /** 可能为 null。 */
        public final String token;

        Info(List<String> hosts, int port, String tvId, String name, String token) {
            this.hosts = Collections.unmodifiableList(hosts);
            this.port = port;
            this.tvId = tvId;
            this.name = name;
            this.token = token;
        }

        public String firstHost() {
            return hosts.get(0);
        }

        @Override
        public String toString() {
            return "DiscoveryQr.Info{" + hosts + ":" + port + ", id=" + tvId + ", name=" + name + ", t=" + token + "}";
        }
    }

    // ---------------- 生成（电视） ----------------

    /**
     * 拼码。不合法的地址跳过（去重、最多 {@link #MAX_HOSTS} 个）；tvId、token 不合法时不写；
     * name 去掉控制字符、截到 {@link #MAX_NAME_CHARS} 个字符，为空时不写。
     * 超过 {@link #MAX_BYTES} 时先继续截短电视名，再从后往前去掉地址（至少留一个）。
     *
     * @throws IllegalArgumentException 没有任何合法地址，或端口不在 1–65535
     */
    public static String build(List<String> hosts, int port, String tvId, String name, String token) {
        if (!isValidPort(port)) throw new IllegalArgumentException("端口不合法: " + port);
        List<String> hs = new ArrayList<String>();
        if (hosts != null) {
            for (String h : hosts) {
                String t = h == null ? "" : h.trim();
                if (isValidIpv4(t) && !hs.contains(t) && hs.size() < MAX_HOSTS) hs.add(t);
            }
        }
        if (hs.isEmpty()) throw new IllegalArgumentException("没有合法的 IPv4 地址");
        String id = ProtocolFields.isValidTvId(tvId) ? tvId : null;
        String tk = isValidToken(token) ? token : null;
        String nm = truncate(cleanName(name), MAX_NAME_CHARS);

        String s = assemble(hs, port, id, nm, tk);
        while (s.length() > MAX_BYTES && nm != null && !nm.isEmpty()) {
            nm = truncate(nm, nm.codePointCount(0, nm.length()) - 1);
            s = assemble(hs, port, id, nm, tk);
        }
        while (s.length() > MAX_BYTES && hs.size() > 1) {
            hs.remove(hs.size() - 1);
            s = assemble(hs, port, id, nm, tk);
        }
        // 一个地址 + 64 字符 tvId + 32 字符令牌 + 空名字，参数也只有一百五十字节左右，不会走到这里
        if (s.length() > MAX_BYTES) throw new IllegalStateException("码太长: " + s.length());
        return s;
    }

    private static String assemble(List<String> hosts, int port, String id, String name, String token) {
        StringBuilder sb = new StringBuilder(PREFIX);
        appendParams(sb, hosts, port, id, name, token);
        return sb.toString();
    }

    /**
     * 把发现码换成旧的 {@code jingtou://tv?…} 形式（参数原样搬到 ? 后面）；不是合法发现码返回 null。
     * 说明页拉起镜投用的是同一条规则（JS 实现），这里给单测和以后需要时用。
     */
    public static String toAppLink(String text) {
        String q;
        try {
            q = paramsOf(text);
        } catch (RuntimeException e) {
            return null;
        }
        return q == null || parse(text) == null ? null : APP_PREFIX + q;
    }

    private static void appendParams(StringBuilder sb, List<String> hosts, int port, String id, String name, String token) {
        sb.append(KEY_V).append('=').append(VERSION);
        sb.append('&').append(KEY_H).append('=');
        for (int i = 0; i < hosts.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(hosts.get(i));
        }
        sb.append('&').append(KEY_P).append('=').append(port);
        if (id != null) sb.append('&').append(KEY_ID).append('=').append(id);
        if (name != null && !name.isEmpty()) sb.append('&').append(KEY_N).append('=').append(encode(name));
        if (token != null) sb.append('&').append(KEY_T).append('=').append(token);
    }

    /** 新令牌（{@link #TOKEN_LENGTH} 位，字母表见 {@link #TOKEN_ALPHABET}）。 */
    public static String newToken(Random random) {
        Random r = random != null ? random : new SecureRandom();
        char[] c = new char[TOKEN_LENGTH];
        for (int i = 0; i < c.length; i++) c[i] = TOKEN_ALPHABET.charAt(r.nextInt(TOKEN_ALPHABET.length()));
        return new String(c);
    }

    // ---------------- 解析（手机） ----------------

    /** 解析发现码；不是发现码、版本不认识、h 或 p 不合法时返回 null。不抛异常。 */
    public static Info parse(String text) {
        try {
            return parseOrNull(text);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Info parseOrNull(String text) {
        String q = paramsOf(text);
        if (q == null) return null;
        String v = null, h = null, p = null, id = null, n = null, t = null;
        for (String part : q.split("&", -1)) {
            if (part.isEmpty()) continue;
            int eq = part.indexOf('=');
            String k = eq < 0 ? part : part.substring(0, eq);
            String val = eq < 0 ? "" : part.substring(eq + 1);
            // 同一个 key 出现多次时取第一个
            if (KEY_V.equals(k)) { if (v == null) v = val; }
            else if (KEY_H.equals(k)) { if (h == null) h = val; }
            else if (KEY_P.equals(k)) { if (p == null) p = val; }
            else if (KEY_ID.equals(k)) { if (id == null) id = val; }
            else if (KEY_N.equals(k)) { if (n == null) n = val; }
            else if (KEY_T.equals(k)) { if (t == null) t = val; }
        }
        if (!Integer.toString(VERSION).equals(v)) return null;
        if (h == null || h.isEmpty()) return null;
        List<String> hosts = new ArrayList<String>();
        for (String one : h.split(",", -1)) {
            if (!isValidIpv4(one)) return null;
            if (!hosts.contains(one)) hosts.add(one);
        }
        if (hosts.size() > MAX_HOSTS) return null;
        int port = parsePort(p);
        if (port < 0) return null;
        String tvId = ProtocolFields.isValidTvId(id) ? id : null;
        String name = n == null ? null : truncate(cleanName(decode(n)), MAX_NAME_CHARS);
        if (name != null && name.isEmpty()) name = null;
        String token = isValidToken(t) ? t : null;
        return new Info(hosts, port, tvId, name, token);
    }

    /** 判断扫到的内容是哪一类；null 当作 OTHER。 */
    public static Kind kindOf(String text) {
        if (text == null) return Kind.OTHER;
        if (parse(text) != null) return Kind.DISCOVERY;
        if (paramsOf(text) != null || hasDiscoveryPrefix(text)) return Kind.DISCOVERY_UNSUPPORTED;
        if (isAdbPairing(text)) return Kind.ADB_PAIRING;
        return Kind.OTHER;
    }

    /** 系统无线调试的配对码：{@code WIFI:T:ADB;S:…;P:…;;}（字段顺序不保证，不区分大小写）。 */
    public static boolean isAdbPairing(String text) {
        if (text == null) return false;
        String s = text.trim().toUpperCase(java.util.Locale.ROOT);
        return s.startsWith("WIFI:") && (s.startsWith("WIFI:T:ADB;") || s.contains(";T:ADB;"));
    }

    /**
     * 取参数串：旧格式 "jingtou://tv?" 或 "jingtou://tv/?" 后面（到 # 为止）；网址格式
     * "https://jinyule.github.io/android-tv-mirror/tv/#" 后面（路径后的 "/"、"index.html"、"?…" 都可以有可以没有，
     * http 也认）。都不是返回 null。
     */
    private static String paramsOf(String text) {
        if (text == null) return null;
        String s = text.trim();
        if (s.length() > 4 * MAX_BYTES) return null; // 不是我们生成的
        String lower = s.toLowerCase(java.util.Locale.ROOT);
        String head = SCHEME + "://" + HOST;
        if (lower.startsWith(head)) {
            String rest = s.substring(head.length());
            if (rest.startsWith("/")) rest = rest.substring(1);
            if (!rest.startsWith("?")) return null;
            rest = rest.substring(1);
            int hash = rest.indexOf('#');
            return hash >= 0 ? rest.substring(0, hash) : rest;
        }
        int at = webPathEnd(s, lower);
        if (at < 0) return null;
        String rest = s.substring(at);
        if (rest.startsWith("/index.html")) rest = rest.substring("/index.html".length());
        else if (rest.startsWith("/")) rest = rest.substring(1);
        if (rest.startsWith("?")) {
            int hash = rest.indexOf('#');
            if (hash < 0) return null;
            rest = rest.substring(hash);
        }
        if (!rest.startsWith("#")) return null;
        rest = rest.substring(1);
        int hash = rest.indexOf('#');
        return hash >= 0 ? rest.substring(0, hash) : rest;
    }

    /** 网址形式（http/https，主机不区分大小写，路径区分）：返回路径 "/android-tv-mirror/tv" 后面的下标；不是返回 -1。 */
    private static int webPathEnd(String s, String lower) {
        String authority = WEB_HOST + WEB_PATH;
        int at;
        if (lower.startsWith("https://")) at = "https://".length();
        else if (lower.startsWith("http://")) at = "http://".length();
        else return -1;
        if (!lower.startsWith(WEB_HOST, at)) return -1;
        if (!s.startsWith(WEB_PATH, at + WEB_HOST.length())) return -1;
        return at + authority.length();
    }

    private static boolean hasDiscoveryPrefix(String text) {
        String s = text.trim();
        String lower = s.toLowerCase(java.util.Locale.ROOT);
        if (lower.startsWith(SCHEME + "://" + HOST)) return true;
        int at = webPathEnd(s, lower);
        if (at < 0) return false;
        // 说明页本身（"/tv"、"/tv/"、"/tv/index.html"，带不带参数）算发现码；"/tvx" 之类不算
        return at == s.length() || "/?#".indexOf(s.charAt(at)) >= 0;
    }

    // ---------------- HELLO 里的 qrToken ----------------

    /** 手机写 HELLO 时调用；令牌不合法时不写（字段可选）。 */
    public static KeyValues putQrToken(KeyValues hello, String token) {
        if (isValidToken(token)) hello.put(KEY_QR_TOKEN, token);
        return hello;
    }

    /** 电视读 HELLO 里的令牌；没带（老手机、没扫码）或不合法返回 null。 */
    public static String qrToken(KeyValues hello) {
        if (hello == null || !hello.has(KEY_QR_TOKEN)) return null;
        String v = hello.get(KEY_QR_TOKEN, "").trim();
        return isValidToken(v) ? v : null;
    }

    // ---------------- 校验 ----------------

    /** 令牌：{@link #MIN_TOKEN_LENGTH}–{@link #MAX_TOKEN_LENGTH} 个 ASCII 字母或数字。 */
    public static boolean isValidToken(String t) {
        if (t == null || t.length() < MIN_TOKEN_LENGTH || t.length() > MAX_TOKEN_LENGTH) return false;
        for (int i = 0; i < t.length(); i++) {
            char c = t.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9'))) return false;
        }
        return true;
    }

    /**
     * 可以用来连的单播 IPv4：四段 0–255 的十进制，每段 1–3 位、不带多余的前导 0；
     * 排除 0.x.x.x、127.x.x.x（本机）、224 及以上（组播、保留、广播）。
     */
    public static boolean isValidIpv4(String s) {
        if (s == null || s.isEmpty() || s.length() > 15) return false;
        String[] parts = s.split("\\.", -1);
        if (parts.length != 4) return false;
        int[] b = new int[4];
        for (int i = 0; i < 4; i++) {
            String p = parts[i];
            if (p.isEmpty() || p.length() > 3) return false;
            if (p.length() > 1 && p.charAt(0) == '0') return false;
            int n = 0;
            for (int j = 0; j < p.length(); j++) {
                char c = p.charAt(j);
                if (c < '0' || c > '9') return false;
                n = n * 10 + (c - '0');
            }
            if (n > 255) return false;
            b[i] = n;
        }
        return b[0] != 0 && b[0] != 127 && b[0] < 224;
    }

    public static boolean isValidPort(int port) {
        return port >= 1 && port <= 65535;
    }

    /** 1–5 位十进制、1–65535；否则 -1。 */
    private static int parsePort(String p) {
        if (p == null || p.isEmpty() || p.length() > 5) return -1;
        int n = 0;
        for (int i = 0; i < p.length(); i++) {
            char c = p.charAt(i);
            if (c < '0' || c > '9') return -1;
            n = n * 10 + (c - '0');
        }
        return isValidPort(n) ? n : -1;
    }

    // ---------------- 名字 ----------------

    /** 去掉控制字符和首尾空白；null 进 null 出。 */
    static String cleanName(String name) {
        if (name == null) return null;
        StringBuilder sb = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); ) {
            int cp = name.codePointAt(i);
            i += Character.charCount(cp);
            int type = Character.getType(cp);
            if (Character.isISOControl(cp) || type == Character.FORMAT && cp != 0x200D
                    || type == Character.SURROGATE || type == Character.LINE_SEPARATOR
                    || type == Character.PARAGRAPH_SEPARATOR) {
                continue;
            }
            sb.appendCodePoint(cp);
        }
        return sb.toString().trim();
    }

    /** 按码点截到 max 个（不会把代理对切开）。 */
    static String truncate(String s, int max) {
        if (s == null) return null;
        if (max <= 0) return "";
        int count = s.codePointCount(0, s.length());
        if (count <= max) return s;
        return s.substring(0, s.offsetByCodePoints(0, max)).trim();
    }

    /** 百分号编码：只保留 RFC 3986 的非保留字符，其余按 UTF-8 编成 %XX（大写）。 */
    static String encode(String s) {
        byte[] bytes = s.getBytes(Protocol.UTF8);
        StringBuilder sb = new StringBuilder(bytes.length * 3);
        for (byte x : bytes) {
            int c = x & 0xFF;
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '.' || c == '_' || c == '~') {
                sb.append((char) c);
            } else {
                sb.append('%').append(HEX[c >> 4]).append(HEX[c & 0xF]);
            }
        }
        return sb.toString();
    }

    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    /** 百分号解码（'+' 当空格）；%XX 不合法或不是合法 UTF-8 时返回 null。 */
    static String decode(String s) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '%') {
                if (i + 2 >= s.length()) return null;
                int hi = Character.digit(s.charAt(i + 1), 16);
                int lo = Character.digit(s.charAt(i + 2), 16);
                if (hi < 0 || lo < 0) return null;
                out.write((hi << 4) | lo);
                i += 2;
            } else if (c == '+') {
                out.write(' ');
            } else if (c < 0x80) {
                out.write(c);
            } else {
                byte[] b = String.valueOf(c).getBytes(Protocol.UTF8);
                if (Character.isHighSurrogate(c) && i + 1 < s.length()) {
                    b = s.substring(i, i + 2).getBytes(Protocol.UTF8);
                    i++;
                }
                out.write(b, 0, b.length);
            }
        }
        try {
            return Protocol.UTF8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(out.toByteArray()))
                    .toString();
        } catch (CharacterCodingException e) {
            return null;
        }
    }
}
