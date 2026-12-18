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
        // IMPL-SPEC p_addr_err_chars：中文、斜杠等不认识的字符
        assertEquals(Copy.P_ADDR_ERR_CHARS, err("客厅电视"));
        assertEquals(Copy.P_ADDR_ERR_CHARS, err("http//192.168.1.11"));
        assertEquals(Copy.P_ADDR_ERR_EMPTY, err(""));
    }

    /** 检视 m9：带前导零的 IPv4 规范化成系统认得的写法，存的「上次手填」也是规范化后的。 */
    @Test
    public void leadingZerosAreCanonicalized() {
        AddressParser.Result r = ok("192.168.001.096");
        assertEquals("192.168.1.96", r.host);
        assertEquals("192.168.1.96", r.normalized);
        r = ok("010.000.000.001:27183");
        assertEquals("10.0.0.1", r.host);
        assertEquals("10.0.0.1:27183", r.normalized);
        assertEquals("192.168.1.96", ok("192.168.1.96").normalized);
        assertTrue(err("192.168.001.256").contains("255"));
    }

    /** 检视 m5：发现时只有规范写法的 IPv4 字面量直接单播，其他当主机名异步解析。 */
    @Test
    public void ipv4Literal() {
        assertTrue(AddressParser.isIpv4Literal("192.168.1.96"));
        assertFalse(AddressParser.isIpv4Literal("192.168.001.096"));
        assertFalse(AddressParser.isIpv4Literal("tv.local"));
        assertFalse(AddressParser.isIpv4Literal("192.168.1"));
        assertFalse(AddressParser.isIpv4Literal(""));
        assertFalse(AddressParser.isIpv4Literal(null));
    }
}
