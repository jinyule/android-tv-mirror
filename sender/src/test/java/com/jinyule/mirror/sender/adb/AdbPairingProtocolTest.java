/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/test/kotlin/com/wangzan101/mika/core/device/adb/AdbPairingTest.kt（含 AdbIdentityTest）@c1d5ff108，Kotlin→Java。
 * 删去/改动：Kotlin→Java；删去 IPv4-mapped IPv6 字面量用例（AdbHosts 已删去这种写法）；证书 CN 改为 jingtou。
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

import org.conscrypt.Conscrypt;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.File;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;

import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.net.ssl.SSLSocket;

public class AdbPairingProtocolTest {
    private final AdbTls client = TestTls.tls(TestTls.CLIENT);

    @Test
    public void pairsWithFakeServer() throws Exception {
        try (TestTls.FakePairingServer server = new TestTls.FakePairingServer("123456")) {
            AdbPairing.PeerInfo peer = new AdbPairing(client).pair("127.0.0.1", server.port(), "123456");
            server.join();
            assertNull(server.error);
            assertEquals(1, peer.type);
            assertEquals("adb-FAKE0001-abc123", peer.data);
            assertEquals(TestTls.CLIENT.adbPublicKey(), server.receivedKey);
            assertArrayEquals(TestTls.CLIENT.publicKey().getEncoded(), server.clientCertKey);
        }
    }

    @Test
    public void wrongCodeIsReported() throws Exception {
        try (TestTls.FakePairingServer server = new TestTls.FakePairingServer("123456")) {
            AdbPairingException e = assertThrows(AdbPairingException.class,
                    () -> new AdbPairing(client).pair("127.0.0.1", server.port(), "654321"));
            assertEquals(AdbPairingException.Reason.WRONG_CODE, e.reason);
            server.join();
            assertNull(server.receivedKey);
        }
    }

    @Test
    public void deviceClosingAfterOurPeerInfoMeansWrongCode() throws Exception {
        try (TestTls.FakePairingServer server = new TestTls.FakePairingServer("1", TestTls.FakePairingServer.Behavior.CLOSE_AFTER_SPAKE)) {
            AdbPairingException e = assertThrows(AdbPairingException.class,
                    () -> new AdbPairing(client).pair("127.0.0.1", server.port(), "1"));
            assertEquals(AdbPairingException.Reason.WRONG_CODE, e.reason);
        }
    }

    /** 检视 REVIEW-p1-base-poc m3：发完 PeerInfo 后等超时，报 PROTOCOL，不说「配对码不对」。 */
    @Test
    public void timeoutAfterOurPeerInfoIsNotWrongCode() throws Exception {
        try (TestTls.FakePairingServer server = new TestTls.FakePairingServer("1", TestTls.FakePairingServer.Behavior.STALL_AFTER_SPAKE)) {
            AdbPairingException e = assertThrows(AdbPairingException.class,
                    () -> new AdbPairing(client).pair("127.0.0.1", server.port(), "1", 1_000));
            assertEquals(AdbPairingException.Reason.PROTOCOL, e.reason);
        }
    }

    @Test
    public void protocolViolationsAreRejected() throws Exception {
        for (TestTls.FakePairingServer.Behavior b : new TestTls.FakePairingServer.Behavior[] {
                TestTls.FakePairingServer.Behavior.BAD_HEADER_VERSION, TestTls.FakePairingServer.Behavior.WRONG_TYPE}) {
            try (TestTls.FakePairingServer server = new TestTls.FakePairingServer("1", b)) {
                AdbPairingException e = assertThrows(AdbPairingException.class,
                        () -> new AdbPairing(client).pair("127.0.0.1", server.port(), "1"));
                assertEquals(b.name(), AdbPairingException.Reason.PROTOCOL, e.reason);
            }
        }
    }

    @Test
    public void pairingRejectsHostileLookalikeHostsBeforeConnecting() {
        for (String host : new String[] {"127.evil.com", "127.0.0.1.example.com", "localhost.example.com", "192.0.2.1"}) {
            AdbPairingException e = assertThrows(host, AdbPairingException.class,
                    () -> new AdbPairing(client).pair(host, 5555, "123456", 50));
            assertEquals(host, AdbPairingException.Reason.NOT_LOCAL, e.reason);
        }
    }

    @Test
    public void connectFailureIsReported() throws Exception {
        // 端口一直占着但不监听：先放掉再连的话，空档里可能被电脑上别的程序拿去，变成连得上、TLS 失败
        try (Socket held = new Socket()) {
            held.bind(new InetSocketAddress(TestTls.loopback(), 0));
            int p = held.getLocalPort();
            AdbPairingException e = assertThrows(AdbPairingException.class,
                    () -> new AdbPairing(client).pair("127.0.0.1", p, "1", 2000));
            assertEquals(AdbPairingException.Reason.CONNECT_FAILED, e.reason);
        }
    }

    /** 两端导出一致，且空 context 与不带 context 相同（Android 端传空数组）。 */
    @Test
    public void tls13ExporterAgreesAndIgnoresEmptyContext() throws Exception {
        try (ServerSocket ss = new ServerSocket(0, 1, TestTls.loopback())) {
            AdbTls serverTls = TestTls.tls(TestTls.DEVICE);
            AtomicReference<byte[]> serverSide = new AtomicReference<>();
            Thread t = new Thread(() -> {
                try (Socket p = ss.accept()) {
                    SSLSocket s = serverTls.wrap(p, new InetSocketAddress(p.getLocalAddress(), ss.getLocalPort()), false);
                    serverSide.set(Conscrypt.exportKeyingMaterial(s, AdbPairing.EXPORT_LABEL, null, 64));
                    //noinspection ResultOfMethodCallIgnored
                    s.getInputStream().read();
                } catch (Exception ignored) {
                }
            });
            t.start();
            try (SSLSocket s = client.connect(new InetSocketAddress(TestTls.loopback(), ss.getLocalPort()), 5000)) {
                assertEquals("TLSv1.3", s.getSession().getProtocol());
                byte[] a = Conscrypt.exportKeyingMaterial(s, AdbPairing.EXPORT_LABEL, null, 64);
                byte[] b = Conscrypt.exportKeyingMaterial(s, AdbPairing.EXPORT_LABEL, new byte[0], 64);
                assertArrayEquals(a, b);
                assertFalse(Arrays.equals(a, Conscrypt.exportKeyingMaterial(s, "adb-label", null, 64)));
                s.getOutputStream().write(0);
                t.join(5000);
                assertArrayEquals(a, serverSide.get());
            }
        }
    }

    @Test
    public void packetFraming() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] payload = new byte[0x1234];
        Arrays.fill(payload, (byte) 7);
        AdbPairing.writePacket(out, AdbPairing.TYPE_PEER_INFO, payload);
        byte[] bytes = out.toByteArray();
        assertArrayEquals(new byte[] {1, 1, 0, 0, 0x12, 0x34}, Arrays.copyOf(bytes, 6));
        assertEquals(0x1234 + 6, bytes.length);
        byte[] back = AdbPairing.readPacket(new DataInputStream(new ByteArrayInputStream(bytes)), AdbPairing.TYPE_PEER_INFO);
        assertNotNull(back);
        assertEquals(0x1234, back.length);
        assertNull(AdbPairing.readPacket(new DataInputStream(new ByteArrayInputStream(new byte[0])), (byte) 0));
        byte[] tooBig = {1, 0, 0, 0, 0x40, 0x01};
        assertThrows(AdbPairingException.class, () -> AdbPairing.readPacket(new DataInputStream(new ByteArrayInputStream(tooBig)), (byte) 0));
    }

    @Test
    public void publicKeyStructure() {
        AdbIdentity id = TestTls.CLIENT;
        byte[] raw = AdbIdentity.AdbPublicKey.encode(id.publicKey());
        assertEquals(524, raw.length);
        ByteBuffer bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(64, bb.getInt());
        long n0inv = bb.getInt() & 0xffffffffL;
        BigInteger n = EdPoint.fromLe(Arrays.copyOfRange(raw, 8, 264));
        BigInteger rr = EdPoint.fromLe(Arrays.copyOfRange(raw, 264, 520));
        bb.position(520);
        assertEquals(65537, bb.getInt());
        assertEquals(id.publicKey().getModulus(), n);
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        assertEquals(r32.subtract(BigInteger.ONE), BigInteger.valueOf(n0inv).multiply(n).mod(r32));
        assertEquals(BigInteger.ONE.shiftLeft(4096).mod(n), rr);
        String[] parts = id.adbPublicKey().split(" ", 2);
        assertArrayEquals(raw, Base64.getDecoder().decode(parts[0]));
        assertEquals("jingtou@test", parts[1]);
    }

    @Test
    public void adbKeyNameHasNoWhitespace() {
        AdbIdentity id = new AdbIdentity(TestTls.CLIENT.keyPair(), "jingtou@Pixel 4\tXL");
        String key = id.adbPublicKey();
        assertEquals("jingtou@Pixel_4_XL", key.substring(key.indexOf(' ') + 1));
    }

    @Test
    public void selfSignedCertificateParsesAndVerifies() throws Exception {
        X509Certificate cert = TestTls.CLIENT.certificate();
        assertEquals(3, cert.getVersion());
        assertEquals("CN=jingtou", cert.getSubjectX500Principal().getName());
        assertEquals(cert.getSubjectX500Principal(), cert.getIssuerX500Principal());
        assertEquals("SHA256withRSA", cert.getSigAlgName());
        assertArrayEquals(TestTls.CLIENT.publicKey().getEncoded(), cert.getPublicKey().getEncoded());
        cert.verify(TestTls.CLIENT.publicKey());
        cert.checkValidity();
        assertEquals(0L, cert.getNotBefore().getTime());
    }

    @Test
    public void derLongLengths() {
        assertArrayEquals(new byte[] {4, (byte) 0x81, (byte) 0x80},
                Arrays.copyOf(AdbIdentity.SelfSignedCertificate.tlv(4, new byte[0x80]), 3));
        assertArrayEquals(new byte[] {4, (byte) 0x82, 1, 0},
                Arrays.copyOf(AdbIdentity.SelfSignedCertificate.tlv(4, new byte[0x100]), 4));
    }

    @Test
    public void pkcs8RoundTripRecoversPublicKey() throws Exception {
        byte[] pkcs8 = TestTls.CLIENT.keyPair().getPrivate().getEncoded();
        assertEquals(AdbIdentity.PUBLIC_EXPONENT, AdbIdentity.Pkcs8Rsa.publicExponent(pkcs8));
        AdbIdentity back = AdbIdentity.fromPkcs8(pkcs8, "x");
        assertEquals(TestTls.CLIENT.publicKey(), back.publicKey());
        assertThrows(AdbKeyUnreadableException.class, () -> AdbIdentity.fromPkcs8(new byte[] {1, 2, 3}, "x"));
    }

    private static SecretKey aes() throws Exception {
        KeyGenerator g = KeyGenerator.getInstance("AES");
        g.init(256);
        return g.generateKey();
    }

    @Test
    public void wrappedKeyFileRoundTripAndIdentitySource() throws Exception {
        File dir = Files.createTempDirectory("adbkey").toFile();
        SecretKey key = aes();
        File file = new File(dir, "k.bin");
        AdbKeyStore.WrappedKeyFile store = new AdbKeyStore.WrappedKeyFile(file, () -> key);
        assertNull(store.read());
        AdbIdentitySource src1 = new AdbIdentitySource(store, "jingtou@x");
        // 连接不造钥匙（检视 A8）；配对时一把都没有才新建并存下
        assertTrue(assertThrows(AdbKeyUnreadableException.class, src1::forConnect).missing());
        AdbIdentity a = src1.forPairing().identity;
        assertEquals(AdbIdentitySource.State.CREATED, src1.state());
        byte[] raw = Files.readAllBytes(file.toPath());
        String rawText = new String(raw, StandardCharsets.ISO_8859_1);
        String secret = new String(Arrays.copyOfRange(a.keyPair().getPrivate().getEncoded(), 30, 60), StandardCharsets.ISO_8859_1);
        assertFalse("not stored in clear", rawText.contains(secret));
        // 另一个进程（新的来源）读回同一把
        AdbIdentitySource src2 = new AdbIdentitySource(store, "jingtou@x");
        AdbIdentity b = src2.forConnect();
        assertEquals(AdbIdentitySource.State.LOADED, src2.state());
        assertEquals(a.publicKey(), b.publicKey());
        assertEquals(a.adbPublicKey(), b.adbPublicKey());

        // 换了包装密钥（如 Keystore 被清）就读不出：报出来，不换钥匙、不动文件
        SecretKey other = aes();
        AdbKeyStore.WrappedKeyFile otherStore = new AdbKeyStore.WrappedKeyFile(file, () -> other);
        assertThrows(AdbKeyUnreadableException.class, otherStore::read);
        AdbIdentitySource src = new AdbIdentitySource(otherStore, "jingtou@x");
        assertThrows(AdbKeyUnreadableException.class, src::forConnect);
        assertEquals(AdbIdentitySource.State.UNREADABLE, src.state());
        assertNotNull(src.problem());
        assertArrayEquals(raw, Files.readAllBytes(file.toPath()));
        // 配对时才换一把新的：先只在内存里，旧文件不动，配对成功提交后才替换（检视 A8）
        AdbIdentitySource.PairingKey fresh = src.forPairing();
        assertTrue(fresh.fresh);
        assertFalse(fresh.identity.publicKey().equals(a.publicKey()));
        assertArrayEquals(raw, Files.readAllBytes(file.toPath()));
        assertTrue(src.commitPairing(fresh, null));
        assertEquals(AdbIdentitySource.State.CREATED, src.state());
        assertEquals(fresh.identity.publicKey(), new AdbIdentitySource(otherStore, "jingtou@x").forConnect().publicKey());
        store.clear();
        assertNull(store.read());
        assertTrue(dir.delete());
    }

    @Test
    public void wrappedKeyFileThatIsEmptyOrTruncatedIsUnreadableNotAbsent() throws Exception {
        File dir = Files.createTempDirectory("adbkey").toFile();
        SecretKey key = aes();
        File file = new File(dir, "k.bin");
        AdbKeyStore.WrappedKeyFile store = new AdbKeyStore.WrappedKeyFile(file, () -> key);
        Files.write(file.toPath(), new byte[0]);
        assertThrows(AdbKeyUnreadableException.class, store::read);
        Files.write(file.toPath(), new byte[] {12, 1, 2, 3});
        assertThrows(AdbKeyUnreadableException.class, store::read);
    }
}
