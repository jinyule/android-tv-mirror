package com.local.mirror.proto;

import static org.junit.Assert.*;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.Test;

public class DiscoveryQrTest {

    private static final String ID = "3f2a9c1e-7b4d-4e8a-9f00-1234567890ab";

    @Test
    public void buildExactFormat() {
        String s = DiscoveryQr.build(Arrays.asList("10.0.0.96", "192.168.1.11"), 27183, ID, "示例电视 电视", "ABCD2345");
        assertEquals("https://jinyule.github.io/android-tv-mirror/tv/#v=1&h=10.0.0.96,192.168.1.11&p=27183&id=" + ID
                + "&n=%E5%AE%A2%E5%8E%85%20%E7%94%B5%E8%A7%86&t=ABCD2345", s);
    }

    @Test
    public void roundTrip() {
        String s = DiscoveryQr.build(Arrays.asList("10.0.0.5"), 27183, ID, "Example TV TV (2)", "tok9Z");
        DiscoveryQr.Info i = DiscoveryQr.parse(s);
        assertNotNull(i);
        assertEquals(Collections.singletonList("10.0.0.5"), i.hosts);
        assertEquals("10.0.0.5", i.firstHost());
        assertEquals(27183, i.port);
        assertEquals(ID, i.tvId);
        assertEquals("Example TV TV (2)", i.name);
        assertEquals("tok9Z", i.token);
        assertEquals(DiscoveryQr.Kind.DISCOVERY, DiscoveryQr.kindOf(s));
    }

    @Test
    public void roundTripEmojiAndSymbols() {
        String name = "😀电视&=?#%+/";
        DiscoveryQr.Info i = DiscoveryQr.parse(DiscoveryQr.build(Arrays.asList("1.2.3.4"), 1, null, name, null));
        assertNotNull(i);
        assertEquals(name, i.name);
        assertNull(i.tvId);
        assertNull(i.token);
        assertEquals(1, i.port);
    }

    @Test
    public void optionalFieldsOmitted() {
        String s = DiscoveryQr.build(Arrays.asList("192.168.1.2"), 27183, "bad id!", "  \n ", "x");
        assertEquals("https://jinyule.github.io/android-tv-mirror/tv/#v=1&h=192.168.1.2&p=27183", s);
        DiscoveryQr.Info i = DiscoveryQr.parse(s);
        assertNull(i.tvId);
        assertNull(i.name);
        assertNull(i.token);
    }

    @Test
    public void buildSkipsBadHostsDedupesAndCaps() {
        String s = DiscoveryQr.build(Arrays.asList(null, "fe80::1", "127.0.0.1", "192.168.1.2", " 192.168.1.2 ",
                "10.0.0.1", "10.0.0.2", "10.0.0.3", "10.0.0.4"), 27183, null, null, null);
        assertEquals("https://jinyule.github.io/android-tv-mirror/tv/#v=1&h=192.168.1.2,10.0.0.1,10.0.0.2,10.0.0.3&p=27183", s);
    }

    @Test(expected = IllegalArgumentException.class)
    public void buildNoHostThrows() {
        DiscoveryQr.build(Arrays.asList("::1", "0.0.0.0"), 27183, null, null, null);
    }

    @Test(expected = IllegalArgumentException.class)
    public void buildNullHostsThrows() {
        DiscoveryQr.build(null, 27183, null, null, null);
    }

    @Test(expected = IllegalArgumentException.class)
    public void buildBadPortThrows() {
        DiscoveryQr.build(Arrays.asList("1.2.3.4"), 70000, null, null, null);
    }

    @Test
    public void nameTruncatedTo24Chars() {
        String s = DiscoveryQr.build(Arrays.asList("1.2.3.4"), 27183, null, "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123", null);
        assertEquals("ABCDEFGHIJKLMNOPQRSTUVWX", DiscoveryQr.parse(s).name);
    }

    @Test
    public void truncateNeverSplitsSurrogates() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 30; i++) sb.append("😀");
        String t = DiscoveryQr.truncate(sb.toString(), 24);
        assertEquals(24, t.codePointCount(0, t.length()));
        assertEquals(48, t.length());
    }

    @Test
    public void totalBytesCappedLongChineseNameShrinks() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 30; i++) sb.append('电');
        List<String> hosts = Arrays.asList("192.168.100.200", "192.168.101.201", "172.16.200.100", "10.200.200.200");
        String s = DiscoveryQr.build(hosts, 27183, ID, sb.toString(), "ABCD2345");
        assertTrue(s.length() <= DiscoveryQr.MAX_BYTES);
        assertEquals(s.length(), s.getBytes(Protocol.UTF8).length);
        DiscoveryQr.Info i = DiscoveryQr.parse(s);
        assertNotNull(i);
        // 名字先缩，地址全保留
        assertEquals(4, i.hosts.size());
        assertTrue(i.name.length() < 24 && i.name.length() > 0);
        for (char c : i.name.toCharArray()) assertEquals('电', c);
        assertEquals("ABCD2345", i.token);
        assertEquals(ID, i.tvId);
    }

    @Test
    public void totalBytesCappedNameDroppedEntirely() {
        String longId = "";
        for (int i = 0; i < 64; i++) longId += "a";
        String longTok = "";
        for (int i = 0; i < 32; i++) longTok += "Z";
        List<String> hosts = Arrays.asList("192.168.100.200", "192.168.101.201", "172.16.200.100", "10.200.200.200");
        String s = DiscoveryQr.build(hosts, 65535, longId, "电视电视电视", longTok);
        assertTrue(s.length() <= DiscoveryQr.MAX_BYTES);
        DiscoveryQr.Info i = DiscoveryQr.parse(s);
        assertNotNull(i);
        assertEquals(4, i.hosts.size());
        assertNull(i.name);
        assertEquals(longId, i.tvId);
        assertEquals(longTok, i.token);
    }

    @Test
    public void typicalCodeIsSmall() {
        String s = DiscoveryQr.build(Arrays.asList("10.0.0.96", "192.168.1.11"), 27183, ID, "示例电视", "ABCD2345");
        // 网址前缀 48 字节；参数部分和旧格式一样不到 150
        assertTrue(String.valueOf(s.length()), s.length() <= 195);
        assertEquals(48, DiscoveryQr.PREFIX.length());
        assertEquals(235, DiscoveryQr.MAX_BYTES);
    }

    @Test
    public void buildIsHttpsWithParamsAfterHash() {
        String s = DiscoveryQr.build(Arrays.asList("10.0.0.98"), 27183, ID, "Example TV 1_9410", "W4DE9UYM");
        assertTrue(s.startsWith("https://jinyule.github.io/android-tv-mirror/tv/#v=1&"));
        // 局域网地址、令牌都只在 # 后面（浏览器不发给服务器），没有 ? 查询串
        int hash = s.indexOf('#');
        assertEquals(-1, s.indexOf('?'));
        assertTrue(s.indexOf("10.0.0.98") > hash);
        assertTrue(s.indexOf("W4DE9UYM") > hash);
        assertEquals(-1, s.indexOf('#', hash + 1));
    }

    @Test
    public void parsesBothFormsTheSame() {
        String params = "v=1&h=10.0.0.98,192.168.6.11&p=27183&id=" + ID + "&n=%E5%AE%A2%E5%8E%85&t=W4DE9UYM";
        String[] forms = {
            "jingtou://tv?" + params,
            "jingtou://tv/?" + params,
            "https://jinyule.github.io/android-tv-mirror/tv/#" + params,
            "https://jinyule.github.io/android-tv-mirror/tv#" + params,
            "https://jinyule.github.io/android-tv-mirror/tv/index.html#" + params,
            "https://jinyule.github.io/android-tv-mirror/tv/?from=wx#" + params,
            "HTTPS://JinYuLe.GitHub.IO/android-tv-mirror/tv/#" + params + "#more",
            "http://jinyule.github.io/android-tv-mirror/tv/#" + params,
            "  https://jinyule.github.io/android-tv-mirror/tv/#" + params + "\n",
        };
        for (String f : forms) {
            DiscoveryQr.Info i = DiscoveryQr.parse(f);
            assertNotNull(f, i);
            assertEquals(f, Arrays.asList("10.0.0.98", "192.168.6.11"), i.hosts);
            assertEquals(27183, i.port);
            assertEquals(ID, i.tvId);
            assertEquals("示例电视", i.name);
            assertEquals("W4DE9UYM", i.token);
            assertEquals(DiscoveryQr.Kind.DISCOVERY, DiscoveryQr.kindOf(f));
        }
    }

    @Test
    public void webFormRejectsLookalikes() {
        String params = "v=1&h=10.0.0.98&p=27183";
        String[] bad = {
            "https://jinyule.github.io/android-tv-mirror/tv/?" + params,      // 参数在 ? 里（不是我们生成的）
            "https://jinyule.github.io/android-tv-mirror/tv/" + params,
            "https://jinyule.github.io/android-tv-mirror/TV/#" + params,      // 路径区分大小写
            "https://jinyule.github.io/android-tv-mirror/tvx/#" + params,
            "https://jinyule.github.io/android-tv-mirror/tvindex.html#" + params,
            "https://jinyule.github.io/other/tv/#" + params,
            "https://jinyule.github.io.evil.com/android-tv-mirror/tv/#" + params,
            "https://evil.com/jinyule.github.io/android-tv-mirror/tv/#" + params,
            "https://evil.com/#https://jinyule.github.io/android-tv-mirror/tv/#" + params,
            "ftp://jinyule.github.io/android-tv-mirror/tv/#" + params,
            "jinyule.github.io/android-tv-mirror/tv/#" + params,
        };
        for (String b : bad) assertNull(b, DiscoveryQr.parse(b));
        assertEquals(DiscoveryQr.Kind.OTHER, DiscoveryQr.kindOf("https://jinyule.github.io/android-tv-mirror/"));
        assertEquals(DiscoveryQr.Kind.OTHER, DiscoveryQr.kindOf("https://jinyule.github.io/android-tv-mirror/tvx/#" + params));
        assertEquals(DiscoveryQr.Kind.OTHER, DiscoveryQr.kindOf("https://jinyule.github.io.evil.com/android-tv-mirror/tv/#" + params));
        // 是说明页的网址，但版本不认识或没参数：当作镜投太旧
        assertEquals(DiscoveryQr.Kind.DISCOVERY_UNSUPPORTED,
                DiscoveryQr.kindOf("https://jinyule.github.io/android-tv-mirror/tv/#v=2&h=1.2.3.4&p=5"));
        assertEquals(DiscoveryQr.Kind.DISCOVERY_UNSUPPORTED, DiscoveryQr.kindOf("https://jinyule.github.io/android-tv-mirror/tv/"));
        assertEquals(DiscoveryQr.Kind.DISCOVERY_UNSUPPORTED, DiscoveryQr.kindOf("https://jinyule.github.io/android-tv-mirror/tv"));
    }

    @Test
    public void toAppLinkMovesParamsAfterQuestionMark() {
        String web = DiscoveryQr.build(Arrays.asList("10.0.0.98"), 27183, ID, "示例电视 电视", "W4DE9UYM");
        String app = DiscoveryQr.toAppLink(web);
        assertEquals("jingtou://tv?" + web.substring(DiscoveryQr.PREFIX.length()), app);
        assertEquals(DiscoveryQr.parse(web).toString(), DiscoveryQr.parse(app).toString());
        assertEquals(app, DiscoveryQr.toAppLink(app));
        assertNull(DiscoveryQr.toAppLink("https://jinyule.github.io/android-tv-mirror/tv/#v=2&h=1.2.3.4&p=5"));
        assertNull(DiscoveryQr.toAppLink("hello"));
        assertNull(DiscoveryQr.toAppLink(null));
    }

    @Test
    public void parseRejectsBadVersionHostPort() {
        String ok = "jingtou://tv?v=1&h=192.168.1.2&p=27183";
        assertNotNull(DiscoveryQr.parse(ok));
        String[] bad = {
            null, "", "http://tv?v=1&h=1.2.3.4&p=1", "jingtou://phone?v=1&h=1.2.3.4&p=1",
            "jingtou://tv", "jingtou://tvx?v=1&h=1.2.3.4&p=1",
            "jingtou://tv?h=192.168.1.2&p=27183", "jingtou://tv?v=2&h=192.168.1.2&p=27183",
            "jingtou://tv?v=01&h=192.168.1.2&p=27183", "jingtou://tv?v=&h=192.168.1.2&p=27183",
            "jingtou://tv?v=1&p=27183", "jingtou://tv?v=1&h=&p=27183", "jingtou://tv?v=1&h=192.168.1&p=27183",
            "jingtou://tv?v=1&h=192.168.1.256&p=27183", "jingtou://tv?v=1&h=192.168.01.2&p=27183",
            "jingtou://tv?v=1&h=192.168.1.2,&p=27183", "jingtou://tv?v=1&h=192.168.1.2,abc&p=27183",
            "jingtou://tv?v=1&h=127.0.0.1&p=27183", "jingtou://tv?v=1&h=0.0.0.0&p=27183",
            "jingtou://tv?v=1&h=239.1.1.1&p=27183", "jingtou://tv?v=1&h=255.255.255.255&p=27183",
            "jingtou://tv?v=1&h=fe80::1&p=27183", "jingtou://tv?v=1&h=%31.2.3.4&p=27183",
            "jingtou://tv?v=1&h=1.2.3.4,1.2.3.5,1.2.3.6,1.2.3.7,1.2.3.8&p=1",
            "jingtou://tv?v=1&h=192.168.1.2", "jingtou://tv?v=1&h=192.168.1.2&p=0",
            "jingtou://tv?v=1&h=192.168.1.2&p=65536", "jingtou://tv?v=1&h=192.168.1.2&p=-1",
            "jingtou://tv?v=1&h=192.168.1.2&p=+80", "jingtou://tv?v=1&h=192.168.1.2&p=99999999999",
            "jingtou://tv?v=1&h=192.168.1.2&p=27183x", "jingtou://tv?v=1&h=192.168.1.2&p=",
        };
        for (String b : bad) assertNull(String.valueOf(b), DiscoveryQr.parse(b));
    }

    @Test
    public void parseTolerant() {
        DiscoveryQr.Info i = DiscoveryQr.parse("  JINGTOU://TV/?p=8080&x=1&v=1&&h=10.1.2.3,10.1.2.3&n=a+b%20c&v=9#frag\n");
        assertNotNull(i);
        assertEquals(Collections.singletonList("10.1.2.3"), i.hosts);
        assertEquals(8080, i.port);
        assertEquals("a b c", i.name);
    }

    @Test
    public void parseBadOptionalFieldsDropped() {
        DiscoveryQr.Info i = DiscoveryQr.parse("jingtou://tv?v=1&h=1.2.3.4&p=5&id=a%20b&n=%E5%AE&t=ab");
        assertNotNull(i);
        assertNull(i.tvId);
        assertNull(i.name); // 截断的 UTF-8
        assertNull(i.token);
        assertNull(DiscoveryQr.parse("jingtou://tv?v=1&h=1.2.3.4&p=5&n=%ZZ").name);
        assertNull(DiscoveryQr.parse("jingtou://tv?v=1&h=1.2.3.4&p=5&n=%4").name);
        assertNull(DiscoveryQr.parse("jingtou://tv?v=1&h=1.2.3.4&p=5&n=%0A%09").name);
        assertEquals("ab", DiscoveryQr.parse("jingtou://tv?v=1&h=1.2.3.4&p=5&n=a%0Ab").name);
        assertEquals("电视", DiscoveryQr.parse("jingtou://tv?v=1&h=1.2.3.4&p=5&n=电视").name);
    }

    @Test
    public void parseLongNameTruncated() {
        DiscoveryQr.Info i = DiscoveryQr.parse("jingtou://tv?v=1&h=1.2.3.4&p=5&n=ABCDEFGHIJKLMNOPQRSTUVWXYZ0123");
        assertEquals("ABCDEFGHIJKLMNOPQRSTUVWX", i.name);
    }

    @Test
    public void parseNeverThrowsOnGarbage() {
        Random r = new Random(42);
        String alphabet = "jingtou:/?&=,.%+v1hpntid0123456789AF电😀\u0000\n#";
        String base = "jingtou://tv?v=1&h=192.168.1.2&p=27183&n=%E7%94%B5&t=ABCD";
        String web = "https://jinyule.github.io/android-tv-mirror/tv/#v=1&h=192.168.1.2&p=27183&n=%E7%94%B5&t=ABCD";
        for (int k = 0; k < 30000; k++) {
            int pick = r.nextInt(3);
            StringBuilder sb = new StringBuilder(pick == 0 ? base : pick == 1 ? web : "");
            int len = r.nextInt(40);
            for (int i = 0; i < len; i++) {
                int pos = sb.length() == 0 ? 0 : r.nextInt(sb.length() + 1);
                sb.insert(pos, alphabet.charAt(r.nextInt(alphabet.length())));
            }
            DiscoveryQr.parse(sb.toString());
            DiscoveryQr.kindOf(sb.toString());
            DiscoveryQr.toAppLink(sb.toString());
        }
        StringBuilder huge = new StringBuilder("jingtou://tv?v=1&h=1.2.3.4&p=5&n=");
        for (int i = 0; i < 100000; i++) huge.append('a');
        assertNull(DiscoveryQr.parse(huge.toString()));
    }

    @Test
    public void kindOf() {
        assertEquals(DiscoveryQr.Kind.DISCOVERY, DiscoveryQr.kindOf("jingtou://tv?v=1&h=1.2.3.4&p=5"));
        assertEquals(DiscoveryQr.Kind.DISCOVERY, DiscoveryQr.kindOf("https://jinyule.github.io/android-tv-mirror/tv/#v=1&h=1.2.3.4&p=5"));
        assertEquals(DiscoveryQr.Kind.DISCOVERY_UNSUPPORTED, DiscoveryQr.kindOf("jingtou://tv?v=2&h=1.2.3.4&p=5"));
        assertEquals(DiscoveryQr.Kind.DISCOVERY_UNSUPPORTED, DiscoveryQr.kindOf("jingtou://tv?v=1&h=1.2.3&p=5"));
        assertEquals(DiscoveryQr.Kind.DISCOVERY_UNSUPPORTED, DiscoveryQr.kindOf("jingtou://tv"));
        assertEquals(DiscoveryQr.Kind.ADB_PAIRING, DiscoveryQr.kindOf("WIFI:T:ADB;S:ADB_WIFI_abc;P:123456;;"));
        assertEquals(DiscoveryQr.Kind.ADB_PAIRING, DiscoveryQr.kindOf("wifi:S:x;T:ADB;P:1;;"));
        assertEquals(DiscoveryQr.Kind.OTHER, DiscoveryQr.kindOf("WIFI:T:WPA;S:home;P:pw;;"));
        assertEquals(DiscoveryQr.Kind.OTHER, DiscoveryQr.kindOf("https://example.com"));
        assertEquals(DiscoveryQr.Kind.OTHER, DiscoveryQr.kindOf("jingtou://phone?v=1"));
        assertEquals(DiscoveryQr.Kind.OTHER, DiscoveryQr.kindOf(""));
        assertEquals(DiscoveryQr.Kind.OTHER, DiscoveryQr.kindOf(null));
    }

    @Test
    public void tokens() {
        Random r = new Random(1);
        String a = DiscoveryQr.newToken(r);
        String b = DiscoveryQr.newToken(r);
        assertEquals(DiscoveryQr.TOKEN_LENGTH, a.length());
        assertTrue(DiscoveryQr.isValidToken(a));
        assertNotEquals(a, b);
        assertTrue(DiscoveryQr.isValidToken(DiscoveryQr.newToken(null)));
        assertFalse(DiscoveryQr.isValidToken(null));
        assertFalse(DiscoveryQr.isValidToken("abc"));
        assertFalse(DiscoveryQr.isValidToken("abc-d"));
        assertFalse(DiscoveryQr.isValidToken("电视电视"));
        assertTrue(DiscoveryQr.isValidToken("abcd"));
    }

    @Test
    public void helloQrToken() {
        KeyValues hello = new KeyValues();
        DiscoveryQr.putQrToken(hello, "bad token");
        assertFalse(hello.has(DiscoveryQr.KEY_QR_TOKEN));
        DiscoveryQr.putQrToken(hello, null);
        assertFalse(hello.has(DiscoveryQr.KEY_QR_TOKEN));
        assertNull(DiscoveryQr.qrToken(hello));
        assertNull(DiscoveryQr.qrToken(null));
        DiscoveryQr.putQrToken(hello, "ABCD2345");
        byte[] enc = hello.encode();
        KeyValues back = KeyValues.decode(enc, 0, enc.length);
        assertEquals("ABCD2345", DiscoveryQr.qrToken(back));
        assertNull(DiscoveryQr.qrToken(new KeyValues().put("qrToken", "x;y")));
        assertEquals("qrToken", DiscoveryQr.KEY_QR_TOKEN);
    }

    @Test
    public void ipv4Validation() {
        assertTrue(DiscoveryQr.isValidIpv4("10.0.0.96"));
        assertTrue(DiscoveryQr.isValidIpv4("10.0.0.0"));
        assertTrue(DiscoveryQr.isValidIpv4("223.255.255.255"));
        assertFalse(DiscoveryQr.isValidIpv4("224.0.0.1"));
        assertFalse(DiscoveryQr.isValidIpv4("1.2.3.4.5"));
        assertFalse(DiscoveryQr.isValidIpv4("1.2.3."));
        assertFalse(DiscoveryQr.isValidIpv4(" 1.2.3.4"));
        assertFalse(DiscoveryQr.isValidIpv4("１.2.3.4"));
        assertFalse(DiscoveryQr.isValidIpv4(null));
    }

    @Test
    public void refreshIsThreeMinutes() {
        assertEquals(180_000L, DiscoveryQr.REFRESH_MS);
    }
}
