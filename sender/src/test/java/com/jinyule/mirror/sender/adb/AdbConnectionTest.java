/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/test/kotlin/com/wangzan101/mika/core/device/adb/AdbConnectionTest.kt、AdbConnectPortTest.kt、AdbHostsTest.kt@c1d5ff108，Kotlin→Java。
 * 删去/改动：Kotlin→Java；删去老式认证、扫本机端口、IPv4-mapped 字面量用例；AdbConnectPort 用例按删减后的来源顺序重写。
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

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

public class AdbConnectionTest {
    private final AdbTls tls = TestTls.tls(TestTls.CLIENT);
    private static final List<AdbIdentity> ME = Collections.singletonList(TestTls.CLIENT);

    @Test
    public void execReadsOutputUntilClose() throws Exception {
        try (TestTls.FakeAdbd d = new TestTls.FakeAdbd(ME)) {
            try (AdbConnection c = AdbConnection.open("127.0.0.1", d.port(), tls, 10_000)) {
                assertTrue(c.banner().startsWith("device::ro.product.name=fake"));
                assertEquals("hello world\n", c.exec("echo hello world").readText());
                // 同一连接上可以再开流
                assertEquals("again\n", c.exec("echo again").readText());
            }
            d.awaitSessionEnd();
            assertNull(d.error);
            List<String> opens = d.received.stream().filter(m -> m.command == AdbMessage.OPEN)
                    .map(m -> new String(m.data, StandardCharsets.UTF_8)).collect(Collectors.toList());
            assertEquals(Arrays.asList("exec:echo hello world\u0000", "exec:echo again\u0000"), opens);
        }
    }

    @Test
    public void largeOutputIsAcknowledgedPerPacket() throws Exception {
        try (TestTls.FakeAdbd d = new TestTls.FakeAdbd(ME)) {
            try (AdbConnection c = AdbConnection.open("127.0.0.1", d.port(), tls, 10_000)) {
                byte[] out = c.exec("big").readAll();
                assertEquals(3 * 4096, out.length);
                assertEquals(3, out[out.length - 1]);
            }
            d.awaitSessionEnd();
            assertTrue(d.received.stream().filter(m -> m.command == AdbMessage.OKAY).count() >= 3);
        }
    }

    @Test
    public void writeIsChunkedByDeviceMaxDataAndEchoed() throws Exception {
        try (TestTls.FakeAdbd d = new TestTls.FakeAdbd(ME, true, 1000)) {
            try (AdbConnection c = AdbConnection.open("127.0.0.1", d.port(), tls, 10_000)) {
                AdbConnection.Stream s = c.exec("cat");
                byte[] data = new byte[2500];
                for (int i = 0; i < data.length; i++) data[i] = (byte) i;
                s.write(data);
                ByteArrayOutputStream got = new ByteArrayOutputStream();
                while (got.size() < data.length) {
                    byte[] b = s.read();
                    assertNotNull(b);
                    got.write(b, 0, b.length);
                }
                assertArrayEquals(data, got.toByteArray());
                s.close();
                assertNull(s.read());
                assertTrue(s.isRemoteClosed());
            }
            d.awaitSessionEnd();
            assertNull(d.error);
            List<Integer> wrtes = d.received.stream().filter(m -> m.command == AdbMessage.WRTE)
                    .map(m -> m.data.length).collect(Collectors.toList());
            assertEquals(Arrays.asList(1000, 1000, 500), wrtes);
            assertTrue(d.received.stream().anyMatch(m -> m.command == AdbMessage.CLSE));
        }
    }

    @Test
    public void inputStreamView() throws Exception {
        try (TestTls.FakeAdbd d = new TestTls.FakeAdbd(ME);
             AdbConnection c = AdbConnection.open("127.0.0.1", d.port(), tls, 10_000)) {
            BufferedReader r = new BufferedReader(new InputStreamReader(c.exec("echo abc").inputStream(), StandardCharsets.UTF_8));
            assertEquals("abc", r.readLine());
            assertNull(r.readLine());
        }
    }

    @Test
    public void refusedServiceThrows() throws Exception {
        try (TestTls.FakeAdbd d = new TestTls.FakeAdbd(ME);
             AdbConnection c = AdbConnection.open("127.0.0.1", d.port(), tls, 10_000)) {
            assertThrows(IOException.class, () -> c.open("shell:nope"));
            assertEquals("ok\n", c.exec("echo ok").readText());
        }
    }

    @Test
    public void unpairedKeyIsUnauthorized() throws Exception {
        try (TestTls.FakeAdbd d = new TestTls.FakeAdbd(Collections.emptyList())) {
            AdbConnectionException e = assertThrows(AdbConnectionException.class,
                    () -> AdbConnection.open("127.0.0.1", d.port(), tls, 10_000));
            assertEquals(AdbConnectionException.Reason.UNAUTHORIZED, e.reason);
            // 复检 F4：假 adbd 握手后直接断开（不是证书类告警）：算含糊的拒绝，不是明确拒绝；带上对端证书供调用方对照
            assertFalse(e.definite);
            assertNotNull(e.peerCert);
            assertEquals(64, e.peerCert.length());
        }
    }

    /** 复检 F4：只有证书类的 TLS 告警算明确拒绝；别的 SSLException（连接被重置、协议错误）不算。 */
    @Test
    public void onlyCertificateAlertsCountAsRejection() {
        assertTrue(AdbConnection.certificateRejected(new javax.net.ssl.SSLException(
                "error:10000416:SSL routines:OPENSSL_internal:SSLV3_ALERT_CERTIFICATE_UNKNOWN")));
        assertTrue(AdbConnection.certificateRejected(new javax.net.ssl.SSLException("x",
                new javax.net.ssl.SSLException("Received fatal alert: bad_certificate"))));
        assertTrue(AdbConnection.certificateRejected(new javax.net.ssl.SSLException("TLSV13_ALERT_CERTIFICATE_REQUIRED")));
        assertFalse(AdbConnection.certificateRejected(new javax.net.ssl.SSLException("Connection reset by peer")));
        assertFalse(AdbConnection.certificateRejected(new javax.net.ssl.SSLException(
                "Read error: ssl=0x7: I/O error during system call, Broken pipe")));
        assertFalse(AdbConnection.certificateRejected(new javax.net.ssl.SSLException("Received fatal alert: decode_error")));
        assertFalse(AdbConnection.certificateRejected(new javax.net.ssl.SSLException((String) null)));
    }

    /** 复检 F5：openWithin 的总时长是硬上限，对面接了连接却一直不说话也会按时放弃，记成 ABORTED（不记退避）。 */
    @Test
    public void openWithinGivesUpAtTheDeadline() throws Exception {
        try (ServerSocket silent = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            long t0 = System.nanoTime();
            AdbConnectionException e = assertThrows(AdbConnectionException.class,
                    () -> AdbConnection.openWithin("127.0.0.1", silent.getLocalPort(), tls, 300, null));
            long ms = (System.nanoTime() - t0) / 1_000_000;
            assertTrue(e.reason == AdbConnectionException.Reason.ABORTED || e.reason == AdbConnectionException.Reason.PROTOCOL);
            assertTrue("用了 " + ms + " ms", ms < 1_500);
            assertFalse(e.reason == AdbConnectionException.Reason.ABORTED && e.handshakeFailure());
        }
    }

    /** 集成检视 A2、A3：TCP 连上后、握手前调用方的闸门可以拦下，这时一个 adb 包都不发。 */
    @Test
    public void handshakeHookCanAbortBeforeAnyHandshake() throws Exception {
        try (TestTls.FakeAdbd d = new TestTls.FakeAdbd(ME)) {
            int[] asked = {0};
            AdbConnectionException e = assertThrows(AdbConnectionException.class,
                    () -> AdbConnection.open("127.0.0.1", d.port(), tls, 10_000, () -> {
                        asked[0]++;
                        throw new AdbConnectionException(AdbConnectionException.Reason.ABORTED, "backoff");
                    }));
            assertEquals(AdbConnectionException.Reason.ABORTED, e.reason);
            assertEquals(1, asked[0]);
            Thread.sleep(100);
            assertTrue(d.received.isEmpty());
        }
    }

    /** 集成检视 A1：连上后能拿到对端证书指纹，同一个 adbd 两次一样。 */
    @Test
    public void peerCertificateFingerprintIsStable() throws Exception {
        try (TestTls.FakeAdbd d = new TestTls.FakeAdbd(ME)) {
            String a;
            try (AdbConnection c = AdbConnection.open("127.0.0.1", d.port(), tls, 10_000, () -> { })) {
                a = c.peerCertSha256();
            }
            assertNotNull(a);
            assertEquals(64, a.length());
            d.awaitSessionEnd();
        }
    }

    @Test
    public void deviceThatSkipsTlsIsRefused() throws Exception {
        // 检视 m1：回明文 CNXN 的不是无线调试的 adbd，不接受
        try (TestTls.FakeAdbd d = new TestTls.FakeAdbd(Collections.emptyList(), false, 4096)) {
            AdbConnectionException e = assertThrows(AdbConnectionException.class,
                    () -> AdbConnection.open("127.0.0.1", d.port(), tls, 10_000));
            assertEquals(AdbConnectionException.Reason.PROTOCOL, e.reason);
        }
    }

    @Test
    public void localhostConnectsThroughTheVerifiedAddress() throws Exception {
        for (String host : new String[] {" localhost. ", "127.0.0.1", "[::ffff:7f00:1]"}) {
            try (TestTls.FakeAdbd d = new TestTls.FakeAdbd(ME)) {
                try (AdbConnection c = AdbConnection.open(host, d.port(), tls, 10_000)) {
                    assertEquals(host, "ok\n", c.exec("echo ok").readText());
                }
                d.awaitSessionEnd();
                assertNull(host, d.error);
            }
        }
    }

    @Test
    public void hostileLookalikeHostsAreRejectedBeforeConnecting() {
        for (String host : new String[] {"127.evil.com", "127.0.0.1.example.com", "evil.localhost", "::ffff:192.0.2.1", "0x7f000001", "2130706433"}) {
            AdbConnectionException e = assertThrows(host, AdbConnectionException.class,
                    () -> AdbConnection.open(host, 5555, tls, 50));
            assertEquals(host, AdbConnectionException.Reason.NOT_LOCAL, e.reason);
        }
    }

    @Test
    public void connectFailure() throws Exception {
        int port;
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        int p = port;
        AdbConnectionException e = assertThrows(AdbConnectionException.class, () -> AdbConnection.open("127.0.0.1", p, tls, 2000));
        assertEquals(AdbConnectionException.Reason.CONNECT_FAILED, e.reason);
    }

    @Test
    public void connectionLossEndsStreams() throws Exception {
        try (TestTls.FakeAdbd d = new TestTls.FakeAdbd(ME)) {
            AdbConnection c = AdbConnection.open("127.0.0.1", d.port(), tls, 10_000);
            AdbConnection.Stream s = c.exec("cat");
            d.dropClients();
            assertNull(s.read());
            assertTrue(s.isRemoteClosed());
            assertThrows(IOException.class, () -> s.write(new byte[] {1}));
            assertThrows(IOException.class, () -> c.exec("echo x"));
            assertTrue(c.isClosed());
        }
    }

    @Test
    public void readIsInterruptible() throws Exception {
        try (TestTls.FakeAdbd d = new TestTls.FakeAdbd(ME);
             AdbConnection c = AdbConnection.open("127.0.0.1", d.port(), tls, 10_000)) {
            AdbConnection.Stream s = c.exec("cat");
            Thread.currentThread().interrupt();
            assertThrows(java.io.InterruptedIOException.class, s::read);
            assertTrue(Thread.interrupted());
        }
    }

    @Test
    public void messageHeaderLittleEndianWithChecksumAndMagic() throws Exception {
        AdbMessage m = new AdbMessage(AdbMessage.OPEN, 1, 0, "exec:id\u0000".getBytes(StandardCharsets.US_ASCII));
        byte[] b = m.encode();
        assertEquals(24 + 8, b.length);
        assertArrayEquals("OPEN".getBytes(StandardCharsets.US_ASCII), Arrays.copyOf(b, 4));
        assertArrayEquals(new byte[] {1, 0, 0, 0}, Arrays.copyOfRange(b, 4, 8));
        assertArrayEquals(new byte[] {8, 0, 0, 0}, Arrays.copyOfRange(b, 12, 16));
        int sum = 0;
        for (char ch : "exec:id".toCharArray()) sum += ch;
        assertEquals(sum, (b[16] & 0xff) | ((b[17] & 0xff) << 8));
        assertArrayEquals(new byte[] {(byte) 0xb0, (byte) 0xaf, (byte) 0xba, (byte) 0xb1}, Arrays.copyOfRange(b, 20, 24));
        AdbMessage back = AdbMessage.read(new DataInputStream(new ByteArrayInputStream(b)), AdbMessage.MAX_PAYLOAD, true);
        assertNotNull(back);
        assertEquals(AdbMessage.OPEN, back.command);
        assertArrayEquals(m.data, back.data);
        assertEquals("OPEN", AdbMessage.name(AdbMessage.OPEN));
        assertEquals("STLS", AdbMessage.name(AdbMessage.STLS));
        assertEquals("0x00000001", AdbMessage.name(1));
    }

    @Test
    public void messageRejectsCorruptPackets() throws Exception {
        byte[] b = new AdbMessage(AdbMessage.WRTE, 1, 2, new byte[] {1, 2, 3}).encode();
        byte[] badMagic = b.clone();
        badMagic[20] = 0;
        assertThrows(IOException.class, () -> AdbMessage.read(new DataInputStream(new ByteArrayInputStream(badMagic))));
        byte[] badSum = b.clone();
        badSum[24] = 9;
        assertThrows(IOException.class, () -> AdbMessage.read(new DataInputStream(new ByteArrayInputStream(badSum)), AdbMessage.MAX_PAYLOAD, true));
        assertNotNull(AdbMessage.read(new DataInputStream(new ByteArrayInputStream(badSum)), AdbMessage.MAX_PAYLOAD, false));
        byte[] tooBig = new AdbMessage(AdbMessage.WRTE, 1, 2, new byte[10]).encode();
        assertThrows(IOException.class, () -> AdbMessage.read(new DataInputStream(new ByteArrayInputStream(tooBig)), 5, false));
        assertNull(AdbMessage.read(new DataInputStream(new ByteArrayInputStream(new byte[0]))));
    }

    // ---- AdbConnectPort ----

    private static final class MemCache implements AdbConnectPort.PortCache {
        Integer port;

        @Override
        public Integer load() {
            return port;
        }

        @Override
        public void save(int p) {
            port = p;
        }
    }

    private static AdbServiceFinder finder(Integer... ports) {
        return (type, timeout) -> {
            assertEquals(AdbServiceFinder.CONNECT, type);
            return Arrays.asList(ports);
        };
    }

    @Test
    public void connectPortTriesPropertyCacheMdnsManualInOrderAndCachesWinner() throws Exception {
        MemCache cache = new MemCache();
        cache.port = 1002;
        List<Integer> tried = new ArrayList<>();
        List<AdbConnectPort.Source> sources = new ArrayList<>();
        AdbConnectPort cp = new AdbConnectPort(() -> 1001, finder(1003, 1001, 1004), cache, () -> 1005, 10);
        String r = cp.connect((host, port, source) -> {
            assertEquals(AdbConnectPort.LOCALHOST, host);
            tried.add(port);
            sources.add(source);
            if (port == 1005) return "ok";
            throw new AdbConnectionException(AdbConnectionException.Reason.CONNECT_FAILED, "no");
        });
        assertEquals("ok", r);
        assertEquals(Arrays.asList(1001, 1002, 1003, 1004, 1005), tried);
        assertEquals(Arrays.asList(AdbConnectPort.Source.PROPERTY, AdbConnectPort.Source.CACHE, AdbConnectPort.Source.MDNS,
                AdbConnectPort.Source.MDNS, AdbConnectPort.Source.MANUAL), sources);
        assertEquals(Integer.valueOf(1005), cache.port);
    }

    @Test
    public void connectPortDoesNotRetryUnauthorizedOnSamePortButReportsIt() throws Exception {
        List<Integer> tried = new ArrayList<>();
        AdbConnectPort cp = new AdbConnectPort(() -> null, finder(2001, 2002), new MemCache(), () -> null, 10);
        AdbConnectionException e = assertThrows(AdbConnectionException.class, () -> cp.connect((host, port, src) -> {
            tried.add(port);
            if (port == 2001) throw new AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED, "rejected");
            throw new AdbConnectionException(AdbConnectionException.Reason.CONNECT_FAILED, "closed");
        }));
        assertEquals(AdbConnectionException.Reason.UNAUTHORIZED, e.reason);
        assertEquals(Arrays.asList(2001, 2002), tried);
    }

    /** 集成检视 A2：同一端口 TLS 失败不再立刻重握，接着试下一个候选（是否握手由调用方的闸门定）。 */
    @Test
    public void connectPortDoesNotRetryTlsFailureOnSamePort() throws Exception {
        List<Integer> tried = new ArrayList<>();
        AdbConnectPort cp = new AdbConnectPort(() -> 3001, finder(3002), new MemCache(), () -> null, 10);
        String r = cp.connect((host, port, src) -> {
            tried.add(port);
            if (port == 3001) throw new AdbConnectionException(AdbConnectionException.Reason.TLS_FAILED, "other service");
            return "ok";
        });
        assertEquals("ok", r);
        assertEquals(Arrays.asList(3001, 3002), tried);
    }

    /**
     * 复检 F4：明确拒绝也接着试别的候选（对端是谁还没确认，可能是冒充的）；都不行时报明确拒绝优先。闸门拦下立刻停。
     */
    @Test
    public void connectPortKeepsProbingAfterRejectionButStopsOnAbort() throws Exception {
        List<Integer> tried = new ArrayList<>();
        AdbConnectPort cp = new AdbConnectPort(() -> 5001, finder(5002), new MemCache(), () -> 5003, 10);
        AdbConnectionException e = assertThrows(AdbConnectionException.class, () -> cp.connect((h, port, src) -> {
            tried.add(port);
            if (port == 5002) throw new AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED, "alert", null, true);
            throw new AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED, "closed");
        }));
        assertEquals(AdbConnectionException.Reason.UNAUTHORIZED, e.reason);
        assertTrue(e.definite);
        assertEquals(Arrays.asList(5001, 5002, 5003), tried);

        tried.clear();
        AdbConnectionException a = assertThrows(AdbConnectionException.class, () -> cp.connect((h, port, src) -> {
            tried.add(port);
            if (port == 5001) throw new AdbConnectionException(AdbConnectionException.Reason.CONNECT_FAILED, "refused");
            throw new AdbConnectionException(AdbConnectionException.Reason.ABORTED, "backoff");
        }));
        assertEquals(AdbConnectionException.Reason.ABORTED, a.reason);
        assertEquals(Arrays.asList(5001, 5002), tried);
    }

    /** 复检 F2：连上但对端身份没通过的候选不写缓存，接着试后面的；通过的那个才写缓存。 */
    @Test
    public void connectPortCachesOnlyAVerifiedPeer() throws Exception {
        MemCache cache = new MemCache();
        cache.port = 6001;
        List<String> closed = new ArrayList<>();
        AdbConnectPort cp = new AdbConnectPort(() -> null, finder(6002, 6003), cache, () -> null, 10);
        String r = cp.connect((h, port, src) -> "p" + port, (res, port, src) -> {
            if (port != 6003) {
                closed.add(res);
                assertEquals(Integer.valueOf(6001), cache.port);
                return false;
            }
            return true;
        }, null);
        assertEquals("p6003", r);
        assertEquals(Arrays.asList("p6001", "p6002"), closed);
        assertEquals(Integer.valueOf(6003), cache.port);

        // 一个都没通过：缓存不动，报身份没确认
        MemCache c2 = new MemCache();
        c2.port = 6101;
        AdbConnectPort cp2 = new AdbConnectPort(() -> null, finder(6102), c2, () -> null, 10);
        AdbConnectionException e = assertThrows(AdbConnectionException.class,
                () -> cp2.connect((h, port, src) -> "p" + port, (res, port, src) -> false, null));
        assertEquals(AdbConnectionException.Reason.PROTOCOL, e.reason);
        assertEquals(Integer.valueOf(6101), c2.port);
    }

    /** 复检 F4：最近握手失败过的端口排到最后试（缓存的坏端口不会总挡在前面）。 */
    @Test
    public void connectPortTriesRecentlyFailedPortsLast() throws Exception {
        MemCache cache = new MemCache();
        cache.port = 7001;
        List<Integer> tried = new ArrayList<>();
        AdbConnectPort cp = new AdbConnectPort(() -> 7001, finder(7002, 7003), cache, () -> null, 10);
        String r = cp.connect((h, port, src) -> {
            tried.add(port);
            if (port == 7003) return "ok";
            throw new AdbConnectionException(AdbConnectionException.Reason.TLS_FAILED, "x");
        }, null, port -> port == 7001);
        assertEquals("ok", r);
        assertEquals(Arrays.asList(7002, 7003), tried);
        // 后面的都不行时，排后的端口最后还是会试
        tried.clear();
        assertThrows(AdbConnectionException.class, () -> cp.connect((h, port, src) -> {
            tried.add(port);
            throw new AdbConnectionException(AdbConnectionException.Reason.TLS_FAILED, "x");
        }, null, port -> port == 7001));
        // 上一次连上的 7003 已写进缓存，排在前面；7001 仍然最后
        assertEquals(Arrays.asList(7003, 7002, 7001), tried);
    }

    @Test
    public void handshakeFailureCategories() {
        assertTrue(new AdbConnectionException(AdbConnectionException.Reason.TLS_FAILED, "").handshakeFailure());
        assertTrue(new AdbConnectionException(AdbConnectionException.Reason.PROTOCOL, "").handshakeFailure());
        assertTrue(new AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED, "").handshakeFailure());
        assertFalse(new AdbConnectionException(AdbConnectionException.Reason.CONNECT_FAILED, "").handshakeFailure());
        assertFalse(new AdbConnectionException(AdbConnectionException.Reason.ABORTED, "").handshakeFailure());
        assertFalse(new AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED, "").definite);
    }

    @Test
    public void connectPortNotLocalStopsImmediatelyAndNothingFoundIsConnectFailed() throws Exception {
        AdbConnectPort cp = new AdbConnectPort(() -> 4001, finder(4002), new MemCache(), () -> null, 10);
        List<Integer> tried = new ArrayList<>();
        AdbConnectionException e = assertThrows(AdbConnectionException.class, () -> cp.connect((h, p, src) -> {
            tried.add(p);
            throw new AdbConnectionException(AdbConnectionException.Reason.NOT_LOCAL, "x");
        }));
        assertEquals(AdbConnectionException.Reason.NOT_LOCAL, e.reason);
        assertEquals(Collections.singletonList(4001), tried);

        AdbConnectPort none = new AdbConnectPort(() -> null, (t, ms) -> {
            throw new IllegalStateException("mdns unavailable");
        }, new MemCache(), () -> 0, 10);
        AdbConnectionException e2 = assertThrows(AdbConnectionException.class, () -> none.connect((h, p, src) -> "never"));
        assertEquals(AdbConnectionException.Reason.CONNECT_FAILED, e2.reason);
    }

    // ---- AdbHosts ----

    @Test
    public void hostsAcceptOnlyLoopbackAndOwnAddresses() throws Exception {
        InetAddress own = InetAddress.getByAddress(new byte[] {(byte) 192, (byte) 168, 6, 7});
        List<InetAddress> locals = Collections.singletonList(own);
        assertNotNull(AdbHosts.ownAddress("127.0.0.1", locals));
        assertNotNull(AdbHosts.ownAddress("127.5.6.7", locals));
        assertNotNull(AdbHosts.ownAddress("localhost", locals));
        assertNotNull(AdbHosts.ownAddress("::1", locals));
        assertNotNull(AdbHosts.ownAddress("[::1]", locals));
        assertNotNull(AdbHosts.ownAddress("192.168.6.7", locals));
        assertNull(AdbHosts.ownAddress("192.168.6.8", locals));
        for (String bad : new String[] {"", " ", "1.2.3", "1.2.3.4.5", "256.0.0.1", "01234.0.0.1", "0x7f.0.0.1",
                "127.0.0.1 x", "[127.0.0.1]", "example.com", "fe80::1%wlan0", "::ffff:127.0.0.1", "[::1", null}) {
            assertNull(String.valueOf(bad), AdbHosts.ownAddress(bad, locals));
        }
    }

    /** 走查：adbd 每次握手新签一张证书；同一把钥匙签出的两张不同证书，指纹要相同（固定公钥，不固定整张证书）。 */
    @Test
    public void sameKeyDifferentCertificatesHaveTheSameFingerprint() throws Exception {
        java.security.KeyPairGenerator g = java.security.KeyPairGenerator.getInstance("RSA");
        g.initialize(2048);
        java.security.PublicKey key = g.generateKeyPair().getPublic();
        java.security.PublicKey other = g.generateKeyPair().getPublic();
        java.security.cert.Certificate a = fakeCert(key, new byte[] {1, 2, 3});
        java.security.cert.Certificate b = fakeCert(key, new byte[] {4, 5, 6, 7});
        assertNotNull(AdbConnection.keyFingerprint(a));
        assertEquals(AdbConnection.keyFingerprint(a), AdbConnection.keyFingerprint(b));
        assertFalse(AdbConnection.keyFingerprint(a).equals(AdbConnection.keyFingerprint(fakeCert(other, new byte[] {1, 2, 3}))));
        assertNull(AdbConnection.keyFingerprint(null));
    }

    /** 公钥相同、编码（签发时间等）不同的证书。 */
    private static java.security.cert.Certificate fakeCert(java.security.PublicKey key, byte[] encoded) {
        return new java.security.cert.Certificate("X.509") {
            @Override public byte[] getEncoded() { return encoded.clone(); }
            @Override public void verify(java.security.PublicKey k) { }
            @Override public void verify(java.security.PublicKey k, String p) { }
            @Override public String toString() { return "fake"; }
            @Override public java.security.PublicKey getPublicKey() { return key; }
        };
    }
}
