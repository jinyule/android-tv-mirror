package com.jinyule.mirror.proto;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.testing.Prop;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.Test;

/**
 * Suite 8（common）：协议帧编解码、KeyValues、DiscoveryQr、PairQr、TrustProof、ClockSync、TvLabel 的属性测试。
 */
public class ProtocolPropTest {

    private static final int[] ALL_TYPES = {
        Protocol.HELLO, Protocol.HELLO_ACK, Protocol.CAPS, Protocol.VIDEO_FORMAT,
        Protocol.VIDEO_DATA, Protocol.AUDIO_FORMAT, Protocol.AUDIO_DATA, Protocol.PING,
        Protocol.PONG, Protocol.RECV_REPORT, Protocol.KEYFRAME_REQUEST, Protocol.MODE,
        Protocol.VIEW, Protocol.TV_TIP, Protocol.STATS, Protocol.PAIR_QR,
        Protocol.PAIR_QR_STATE, Protocol.BYE
    };

    private static final String TOKEN_ALPHABET = "23456789ABCDEFGHJKMNPQRSTUVWXYZ";

    @Test
    public void framingRoundTripUnderArbitraryChunking() {
        Prop.forAll("framingRoundTrip", 200, rng -> {
            int msgCount = rng.nextInt(1, 12);
            List<Message> sent = new ArrayList<Message>(msgCount);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            MessageWriter writer = new MessageWriter(out);
            try {
                for (int i = 0; i < msgCount; i++) {
                    int type = ALL_TYPES[rng.nextInt(ALL_TYPES.length)];
                    int flags = rng.nextInt(0, 0xFF);
                    long pts = rng.nextLong();
                    int len = rng.nextInt(0, 512);
                    byte[] payload = rng.bytes(len);
                    Message m = new Message(type, flags, pts, payload);
                    sent.add(m);
                    writer.write(m);
                }
                byte[] wire = out.toByteArray();
                assertEquals(wire.length, writer.bytesWritten());

                final int[] chunkLens = new int[32];
                for (int i = 0; i < chunkLens.length; i++) chunkLens[i] = rng.nextInt(1, 17);
                InputStream chunked = new InputStream() {
                    int pos = 0;
                    int ci = 0;
                    @Override public int read() {
                        return pos < wire.length ? (wire[pos++] & 0xFF) : -1;
                    }
                    @Override public int read(byte[] b, int off, int len) {
                        if (pos >= wire.length) return -1;
                        int step = Math.min(len, Math.min(chunkLens[ci++ % chunkLens.length], wire.length - pos));
                        System.arraycopy(wire, pos, b, off, step);
                        pos += step;
                        return step;
                    }
                };

                MessageReader reader = new MessageReader(chunked);
                for (Message expected : sent) {
                    Message got = reader.read();
                    assertEquals(expected.type, got.type);
                    assertEquals(expected.flags, got.flags);
                    assertEquals(expected.ptsUs, got.ptsUs);
                    assertArrayEquals(expected.payloadCopy(), got.payloadCopy());
                }
                assertEquals(wire.length, reader.bytesRead());

                if (wire.length > 1) {
                    int cut = rng.nextInt(1, wire.length - 1);
                    MessageReader trunc = new MessageReader(new ByteArrayInputStream(wire, 0, cut));
                    boolean stoppedEarly = false;
                    int readCount = 0;
                    try {
                        for (int i = 0; i < msgCount; i++) {
                            if (trunc.read() == null) {
                                stoppedEarly = true;
                                break;
                            }
                            readCount++;
                        }
                    } catch (EOFException expected) {
                        stoppedEarly = true;
                    }
                    assertTrue("truncated stream must stop early with null or EOFException (read="
                            + readCount + "/" + msgCount + ")", stoppedEarly && readCount < msgCount);
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    @Test
    public void messageReaderRespectsMaxPayloadBound() {
        Prop.forAll("maxPayloadBound", 100, rng -> {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            MessageWriter writer = new MessageWriter(out);
            int limit = rng.nextInt(16, 4096);
            int over = limit + rng.nextInt(1, 256);
            try {
                writer.write(new Message(Protocol.HELLO_ACK, 0, 0, rng.bytes(over)));
                MessageReader reader = new MessageReader(new ByteArrayInputStream(out.toByteArray()));
                try {
                    reader.read(limit);
                    fail("Expected ProtocolException for payload > limit");
                } catch (MessageReader.ProtocolException expected) {
                    // pass
                }
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
    }

    @Test
    public void keyValuesWireCompatibility() {
        byte[] wire = "??a=旧\r\n=b\nb=值=2\r\r\nbad\na=新\rc\nempty=\r!!".getBytes(Protocol.UTF8);
        KeyValues kv = KeyValues.decode(wire, 2, wire.length - 4);
        assertEquals("新\rc", kv.get("a", null));
        assertEquals("值=2\r", kv.get("b", null));
        assertArrayEquals("a=新\rc\nb=值=2\r\nempty=\n".getBytes(Protocol.UTF8), kv.encode());
        assertArrayEquals("a=   \n".getBytes(Protocol.UTF8), new KeyValues().put("a", "\r\n\r").encode());
    }

    @Test
    public void keyValuesPreservesAllButOneTrailingCr() {
        byte[] two = "b=值=2\r\r\n".getBytes(Protocol.UTF8);
        assertEquals("值=2\r", KeyValues.decode(two).get("b", null));
        for (String terminator : new String[] {"", "\n"}) {
            char[] tail = new char[65536];
            java.util.Arrays.fill(tail, '\r');
            byte[] wire = ("k=" + new String(tail) + terminator).getBytes(Protocol.UTF8);
            assertEquals(new String(tail, 0, tail.length - 1), KeyValues.decode(wire).get("k", null));
        }
    }

    @Test
    public void keyValuesSanitizationAndIdempotence() {
        Prop.forAll("keyValuesIdempotence", 300, rng -> {
            byte[] raw = rng.noisyString(rng.nextInt(0, 120)).getBytes(Protocol.UTF8);
            KeyValues parsed = KeyValues.decode(raw, 0, raw.length);
            // 任意输入按旧版和 Swift 的规则只去一个行尾 CR；只有规范输出要求幂等。
            java.util.Map<String, String> expected = new java.util.LinkedHashMap<>();
            for (String line : new String(raw, Protocol.UTF8).split("\n")) {
                int eq = line.indexOf('=');
                if (eq > 0) expected.put(line.substring(0, eq),
                        line.substring(eq + 1, line.length() - (line.endsWith("\r") ? 1 : 0)));
            }
            assertEquals(expected, parsed.asMap());

            KeyValues clean = new KeyValues();
            int n = rng.nextInt(0, 8);
            for (int i = 0; i < n; i++) {
                String k = "k" + rng.alphaNum(rng.nextInt(1, 8));
                String v = new String(rng.noisyString(rng.nextInt(0, 20)).getBytes(Protocol.UTF8), Protocol.UTF8);
                clean.put(k, v);
                assertEquals(v.replace('\r', ' ').replace('\n', ' '), clean.get(k, null));
            }
            byte[] encClean = clean.encode();
            assertEquals(clean.asMap(), KeyValues.decode(encClean, 0, encClean.length).asMap());
        });
    }

    @Test
    public void discoveryQrRoundTripAndFuzzSafety() {
        Prop.forAll("discoveryQr", 300, rng -> {
            int hostCount = rng.nextInt(1, 2);
            List<String> hosts = new ArrayList<String>();
            for (int i = 0; i < hostCount; i++) {
                String ip = "192.168." + rng.nextInt(0, 255) + "." + rng.nextInt(1, 254);
                if (!hosts.contains(ip)) hosts.add(ip);
            }
            int port = rng.nextInt(1, 65535);
            StringBuilder tokSb = new StringBuilder();
            for (int i = 0; i < 8; i++) tokSb.append(TOKEN_ALPHABET.charAt(rng.nextInt(TOKEN_ALPHABET.length())));
            String token = rng.chance(0.8) ? tokSb.toString() : null;
            String tvId = rng.chance(0.8) ? ("tv" + rng.alphaNum(8)) : null;
            String name = rng.chance(0.8) ? ("客厅电视" + rng.alphaNum(4)) : null;

            String compact = DiscoveryQr.build(hosts, port, token);
            DiscoveryQr.Info p = DiscoveryQr.parse(compact);
            assertNotNull("compact QR must parse: " + compact, p);
            assertEquals(hosts, p.hosts);
            assertEquals(port, p.port);
            assertEquals(token, p.token);
            assertEquals(DiscoveryQr.Kind.DISCOVERY, DiscoveryQr.kindOf(compact));

            String legacy = DiscoveryQr.buildLegacy(hosts, port, tvId, name, token);
            DiscoveryQr.Info p2 = DiscoveryQr.parse(legacy);
            assertNotNull("legacy QR must parse: " + legacy, p2);
            assertEquals(hosts, p2.hosts);
            assertEquals(port, p2.port);
            assertEquals(tvId, p2.tvId);
            assertEquals(name, p2.name);
            assertEquals(token, p2.token);

            String noise = rng.noisyString(rng.nextInt(0, 80));
            DiscoveryQr.parse(noise);
            DiscoveryQr.kindOf(noise);
        });
    }

    @Test
    public void pairQrCharArrayMatchesStringWireFormat() {
        Prop.forAll("pairQrWireEquivalence", 150, rng -> {
            String sid = rng.alphaNum(rng.nextInt(8, 16)).toLowerCase();
            String phoneId = rng.alphaNum(rng.nextInt(4, 16));
            String name = "Phone" + rng.alphaNum(4);
            String qr = "WIFI:T:ADB;S:ADB-" + rng.alphaNum(6) + ";P:" + rng.alphaNum(8) + ";;";
            long ttlMs = rng.nextLong(10_000L, 300_000L);
            char[] qrChars = qr.toCharArray();
            Message m1 = PairQr.show(sid, phoneId, name, qr, ttlMs);
            Message m2 = PairQr.show(sid, phoneId, name, qrChars, ttlMs);
            assertEquals(m1.type, m2.type);
            assertArrayEquals(m1.payloadCopy(), m2.payloadCopy());
        });
    }

    @Test
    public void trustProofSoundnessAndTamperRejection() {
        Prop.forAll("trustProof", 200, rng -> {
            String key = TrustProof.newKey(new Random(rng.nextLong()));
            String tvId = rng.alphaNum(rng.nextInt(4, 16));
            String phoneId = rng.alphaNum(rng.nextInt(4, 16));
            long ctr = rng.nextLong(1, 1_000_000_000L);
            KeyValues hello = TrustProof.putProof(new KeyValues(), key, tvId, phoneId, ctr);
            TrustProof.Proof proof = TrustProof.read(hello);
            assertTrue(TrustProof.verify(proof, key, tvId, phoneId));

            // 篡改参数或 MAC 必须验签失败
            assertFalse(TrustProof.verify(proof, key, tvId + "x", phoneId));
            assertFalse(TrustProof.verify(proof, key, tvId, phoneId + "x"));
            String mac = hello.get(TrustProof.KEY_MAC, "");
            char[] badMac = mac.toCharArray();
            int flip = rng.nextInt(badMac.length);
            badMac[flip] = (badMac[flip] == '0') ? '1' : '0';
            hello.put(TrustProof.KEY_MAC, new String(badMac));
            assertFalse(TrustProof.verify(TrustProof.read(hello), key, tvId, phoneId));
        });
    }

    @Test
    public void clockSyncOverflowFreeAndOutlierImmune() {
        final BigInteger TWO = BigInteger.valueOf(2);
        Prop.forAll("clockSyncSafeMidpoint", 500, rng -> {
            long a = rng.nextBoolean() ? rng.nextLong()
                    : (rng.nextBoolean() ? Long.MAX_VALUE - rng.nextInt(0, 10) : Long.MIN_VALUE + rng.nextInt(0, 10));
            long b = rng.nextBoolean() ? rng.nextLong()
                    : (rng.nextBoolean() ? Long.MAX_VALUE - rng.nextInt(0, 10) : Long.MIN_VALUE + rng.nextInt(0, 10));
            BigInteger exact = BigInteger.valueOf(a).add(BigInteger.valueOf(b)).divide(TWO);
            assertEquals(exact.longValueExact(), ClockSync.safeMidpoint(a, b));
        });

        Prop.forAll("clockSyncOutlierAndAdaptation", 150, rng -> {
            ClockSync cs = new ClockSync();
            long baseRtt = rng.nextLong(200, 5_000);
            long trueOffset = rng.nextLong(-100_000_000L, 100_000_000L);
            assertTrue(cs.addSample(0, trueOffset + baseRtt / 2, trueOffset + baseRtt / 2, baseRtt) >= 0);
            long offsetBefore = cs.offsetUs();
            long spikeRtt = Math.max(3 * baseRtt, baseRtt + ClockSync.OUTLIER_MARGIN_US) + rng.nextLong(1, 500_000);
            for (int i = 0; i < ClockSync.MAX_CONSECUTIVE_REJECTS; i++) {
                assertEquals(-1, cs.addSample(0, trueOffset + spikeRtt, trueOffset + spikeRtt, spikeRtt));
                assertEquals(offsetBefore, cs.offsetUs());
            }
            assertEquals(spikeRtt, cs.addSample(0, trueOffset + spikeRtt, trueOffset + spikeRtt, spikeRtt));
            assertEquals(-1, cs.addSample(1000, 500, 600, 1050));
            ClockSync huge = new ClockSync();
            long hugeRtt = Long.MAX_VALUE / 2;
            assertEquals(hugeRtt, huge.addSample(0, 0, 0, hugeRtt));
            assertEquals(hugeRtt + 1, huge.addSample(0, 0, 0, hugeRtt + 1));
        });
    }

    @Test
    public void tvLabelPreservesShortIdSuffix() {
        Prop.forAll("tvLabelSuffix", 200, rng -> {
            String base = rng.noisyString(rng.nextInt(1, 40)).trim();
            String id = rng.alphaNum(rng.nextInt(6, 16));
            String code = TvLabel.code(id);
            String label = TvLabel.full(base, id);
            if (!code.isEmpty()) {
                assertTrue("label must end with code " + code + ": " + label, label.endsWith(code));
            }
        });
    }
}
