package com.local.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.local.mirror.proto.Protocol;

import org.junit.Test;

/** A23 地址解析。 */
public class AddressParserTest {
    private static AddressParser.Result ok(String in) {
        AddressParser.Result r = AddressParser.parse(in);
        assertTrue(in + " 应通过：" + r.error, r.ok());
        return r;
    }

    private static String err(String in) {
        AddressParser.Result r = AddressParser.parse(in);
        assertFalse(in + " 不应通过", r.ok());
        return r.error;
    }

    @Test
    public void plainIpUsesDefaultPort() {
        AddressParser.Result r = ok(" 192.168.1.11 ");
        assertEquals("192.168.1.11", r.host);
        assertEquals(Protocol.DEFAULT_PORT, r.port);
        assertEquals("192.168.1.11", r.normalized);
    }

    @Test
    public void hostAndPort() {
        AddressParser.Result r = ok("192.168.1.11:5555");
        assertEquals("192.168.1.11", r.host);
        assertEquals(5555, r.port);
    }

    @Test
    public void fullWidthIsConverted() {
        AddressParser.Result r = ok("１９２。１６８．１．１１：２７１８３");
        assertEquals("192.168.1.11", r.host);
        assertEquals(27183, r.port);
        assertEquals("192.168.1.11:27183", r.normalized);
        // 全角空格当空白去掉
        assertEquals("10.0.0.1", ok("\u300010.0.0.1\u3000").host);
    }

    @Test
    public void hostnamesPass() {
        assertEquals("tv.local", ok("tv.local").host);
        assertEquals("living-room", ok("living-room:27183").host);
        assertEquals("1.2.3.4.example", ok("1.2.3.4.example").host);
    }

    @Test
    public void ipv4Errors() {
        assertTrue(err("192.168.1").contains("4 段"));
        assertTrue(err("192.168.1").contains("3 段"));
        assertTrue(err("192.168.1.11.5").contains("5 段"));
        assertTrue(err("192.168..11").contains("第 3 段是空的"));
        assertTrue(err("192.168.1.").contains("第 4 段是空的"));
        assertTrue(err("192.168.256.1").contains("第 3 段超过 255"));
        assertTrue(err("1000.1.1.1").contains("第 1 段超过 255"));
    }

    @Test
    public void portErrors() {
        assertTrue(err("192.168.1.11:").contains("端口"));
        assertTrue(err("192.168.1.11:0").contains("端口"));
        assertTrue(err("192.168.1.11:65536").contains("端口"));
        assertTrue(err("192.168.1.11:abc").contains("端口"));
        assertTrue(err("192.168.1.11:-1").contains("端口"));
        assertEquals(65535, ok("192.168.1.11:65535").port);
        assertEquals(1, ok("192.168.1.11:1").port);
    }

    @Test
    public void otherErrors() {
        assertTrue(err("").contains("请输入"));
        assertTrue(err("   ").contains("请输入"));
        assertTrue(err("fe80::1").contains("IPv6"));
        assertTrue(err("192.168.1.11:1:2").contains("IPv6"));
        assertTrue(err(":27183").contains("冒号前面"));
        assertTrue(err("192.168. 1.11").contains("空格"));
    }
}
