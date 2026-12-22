package com.jinyule.mirror.sender.a11y;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

public class PairingScreenTest {
    @Test
    public void readsCodeAndPort() {
        PairingScreen.Reading r = PairingScreen.read(Arrays.asList("与设备配对", "WLAN 配对码", "482 913",
                "IP 地址和端口", "10.0.0.93:37451", "取消"));
        assertEquals("482913", r.code);
        assertEquals(Integer.valueOf(37451), r.port);
    }

    @Test
    public void ipv6Port() {
        assertEquals(Integer.valueOf(40001), PairingScreen.read(Arrays.asList("[fe80::1%wlan0]:40001")).port);
    }

    @Test
    public void ambiguousMeansNothing() {
        PairingScreen.Reading r = PairingScreen.read(Arrays.asList("111111", "222222", "10.0.0.2:1", "10.0.0.2:2"));
        assertNull(r.code);
        assertNull(r.port);
        // 7 位、带字母、版本号样子的都不是码
        assertNull(PairingScreen.read(Arrays.asList("1234567", "12345a", "16.0.1")).code);
        // 999.1.1.1 不是 IPv4
        assertNull(PairingScreen.read(Arrays.asList("999.1.1.1:5555")).port);
    }

    @Test
    public void attemptNeedsPortAndNewCode() {
        Set<String> tried = new HashSet<>();
        PairingScreen.Reading noPort = PairingScreen.read(Arrays.asList("123456"));
        assertNull(PairingScreen.attempt(noPort, false, tried));
        assertEquals("123456", PairingScreen.attempt(noPort, true, tried));
        tried.add("123456");
        assertNull(PairingScreen.attempt(noPort, true, tried));
    }
}
