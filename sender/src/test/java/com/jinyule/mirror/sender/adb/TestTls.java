/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/test/kotlin/com/wangzan101/mika/core/device/adb/TestTls.kt、AdbConnectionTest.kt（FakeAdbd 部分）@c1d5ff108，Kotlin→Java。
 * 删去/改动：Kotlin→Java；FakeAdbd 删去老式认证模式。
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

import org.conscrypt.Conscrypt;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.Provider;
import java.security.cert.X509Certificate;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import javax.crypto.AEADBadTagException;
import javax.net.ssl.SSLSocket;

/** JVM 测试里的 TLS：与 Android 平台同源的 Conscrypt，提供 TLS 1.3 和导出密钥。 */
final class TestTls {
    private TestTls() {
    }

    static final Provider PROVIDER = Conscrypt.newProvider();
    static final AdbTls.Exporter EXPORTER = (s, label, len) -> Conscrypt.exportKeyingMaterial(s, label, null, len);

    /** 测试共用的钥匙（生成 RSA-2048 较慢，一次就够）。 */
    static final AdbIdentity CLIENT = AdbIdentity.generate("jingtou@test");
    static final AdbIdentity DEVICE = AdbIdentity.generate("device");

    static AdbTls tls(AdbIdentity identity) {
        return new AdbTls(identity, EXPORTER, PROVIDER);
    }

    static InetAddress loopback() {
        try {
            return InetAddress.getByAddress(new byte[] {127, 0, 0, 1});
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    /** 进程内的假配对服务端，按设备端的流程走一遍。 */
    static final class FakePairingServer implements AutoCloseable {
        enum Behavior {
            NORMAL, BAD_HEADER_VERSION, WRONG_TYPE, CLOSE_AFTER_SPAKE, STALL_AFTER_SPAKE,
            /** TCP 接受后立即关（TLS 之前；复检 M6：服务已被别人用掉的样子）。 */
            CLOSE_BEFORE_TLS,
            /** TLS 做完、收下客户端的 SPAKE2 后不回就关（复检 M6：密钥交换完成前断开）。 */
            CLOSE_BEFORE_SPAKE,
            /** TLS 做完、收下客户端的 SPAKE2 后不说话（超时；不是断开）。 */
            STALL_BEFORE_SPAKE,
        }

        private final String code;
        private final Behavior behavior;
        private final ServerSocket server;
        private final AdbTls tls = tls(DEVICE);
        private final Thread worker;
        volatile String receivedKey;
        volatile byte[] clientCertKey;
        volatile Throwable error;

        FakePairingServer(String code) throws IOException {
            this(code, Behavior.NORMAL);
        }

        FakePairingServer(String code, Behavior behavior) throws IOException {
            this.code = code;
            this.behavior = behavior;
            server = new ServerSocket(0, 1, loopback());
            worker = new Thread(() -> {
                try (Socket plain = server.accept()) {
                    serve(plain);
                } catch (Throwable t) {
                    error = t;
                }
            }, "fake-pairing");
            worker.setDaemon(true);
            worker.start();
        }

        int port() {
            return server.getLocalPort();
        }

        private void serve(Socket plain) throws Exception {
            if (behavior == Behavior.CLOSE_BEFORE_TLS) return;
            try (SSLSocket s = tls.wrap(plain, new InetSocketAddress(plain.getLocalAddress(), port()), false)) {
                clientCertKey = ((X509Certificate) s.getSession().getPeerCertificates()[0]).getPublicKey().getEncoded();
                byte[] exported = tls.exportKeyingMaterial(s, AdbPairing.EXPORT_LABEL, AdbPairing.EXPORT_LENGTH);
                byte[] c = code.getBytes(StandardCharsets.UTF_8);
                byte[] pw = Arrays.copyOf(c, c.length + exported.length);
                System.arraycopy(exported, 0, pw, c.length, exported.length);
                PairingAuth auth = PairingAuth.server(pw);
                DataInputStream input = new DataInputStream(s.getInputStream());
                OutputStream out = s.getOutputStream();
                byte[] clientMsg = AdbPairing.readPacket(input, AdbPairing.TYPE_SPAKE2);
                if (behavior == Behavior.CLOSE_BEFORE_SPAKE) return;
                if (behavior == Behavior.STALL_BEFORE_SPAKE) {
                    //noinspection ResultOfMethodCallIgnored
                    s.getInputStream().read();
                    return;
                }
                switch (behavior) {
                    case BAD_HEADER_VERSION:
                        byte[] bad = new byte[6 + 32];
                        bad[0] = 2;
                        bad[5] = 32;
                        out.write(bad);
                        out.flush();
                        return;
                    case WRONG_TYPE:
                        AdbPairing.writePacket(out, AdbPairing.TYPE_PEER_INFO, auth.message());
                        return;
                    default:
                        AdbPairing.writePacket(out, AdbPairing.TYPE_SPAKE2, auth.message());
                }
                auth.initCipher(clientMsg);
                byte[] sealed = AdbPairing.readPacket(input, AdbPairing.TYPE_PEER_INFO);
                if (behavior == Behavior.CLOSE_AFTER_SPAKE) return;
                if (behavior == Behavior.STALL_AFTER_SPAKE) {
                    // 收下 PeerInfo 不回话（检视 m3：客户端超时不该当成码错），等客户端自己断开
                    //noinspection ResultOfMethodCallIgnored
                    s.getInputStream().read();
                    return;
                }
                byte[] info;
                try {
                    info = auth.decrypt(sealed);
                } catch (AEADBadTagException e) {
                    return; // 和设备一样：解不开就断开
                }
                if (info.length != AdbPairing.PEER_INFO_SIZE || info[0] != AdbPairing.PEER_RSA_PUB_KEY) throw new IllegalStateException("bad info");
                int end = 1;
                while (end < info.length && info[end] != 0) end++;
                receivedKey = new String(info, 1, end - 1, StandardCharsets.UTF_8);
                byte[] mine = new byte[AdbPairing.PEER_INFO_SIZE];
                mine[0] = AdbPairing.PEER_DEVICE_GUID;
                byte[] guid = "adb-FAKE0001-abc123".getBytes(StandardCharsets.US_ASCII);
                System.arraycopy(guid, 0, mine, 1, guid.length);
                AdbPairing.writePacket(out, AdbPairing.TYPE_PEER_INFO, auth.encrypt(mine));
                //noinspection ResultOfMethodCallIgnored
                s.getInputStream().read(); // 等客户端关掉
            }
        }

        void join() throws InterruptedException {
            worker.join(10_000);
        }

        @Override
        public void close() throws IOException {
            server.close();
        }
    }

    /**
     * 进程内的假 adbd：CNXN → STLS → TLS（要求客户端证书，只认 authorized 里的公钥）→ CNXN，
     * 然后提供几个 exec 服务（echo、cat、big）。发出的每个 WRTE 都等客户端 OKAY 再发下一个。
     */
    static final class FakeAdbd implements AutoCloseable {
        private final List<AdbIdentity> authorized;
        private final boolean useTls;
        private final int maxData;
        private final ServerSocket server;
        private final AdbTls tls = tls(DEVICE);
        private final Thread worker;
        final CopyOnWriteArrayList<AdbMessage> received = new CopyOnWriteArrayList<>();
        private final LinkedBlockingQueue<Boolean> sessionsEnded = new LinkedBlockingQueue<>();
        volatile Throwable error;
        private volatile Socket current;

        private static final class St {
            final int local;
            final int remote;
            final String service;
            final ArrayDeque<byte[]> pending = new ArrayDeque<>();
            boolean awaitingAck;
            boolean closeWhenDrained;

            St(int local, int remote, String service) {
                this.local = local;
                this.remote = remote;
                this.service = service;
            }
        }

        FakeAdbd(List<AdbIdentity> authorized) throws IOException {
            this(authorized, true, 4096);
        }

        FakeAdbd(List<AdbIdentity> authorized, boolean useTls, int maxData) throws IOException {
            this.authorized = authorized;
            this.useTls = useTls;
            this.maxData = maxData;
            server = new ServerSocket(0, 4, loopback());
            worker = new Thread(() -> {
                try {
                    while (!server.isClosed()) {
                        Socket s = server.accept();
                        current = s;
                        try {
                            serve(s);
                        } catch (IOException e) {
                            // 客户端断开
                        } finally {
                            s.close();
                            sessionsEnded.add(true);
                        }
                    }
                } catch (IOException ignored) {
                } catch (Throwable t) {
                    error = t;
                }
            }, "fake-adbd");
            worker.setDaemon(true);
            worker.start();
        }

        int port() {
            return server.getLocalPort();
        }

        private AdbMessage readMsg(DataInputStream in) throws IOException {
            AdbMessage m = AdbMessage.read(in, 1 << 20, true);
            if (m != null) received.add(m);
            return m;
        }

        private void serve(Socket plain) throws IOException {
            DataInputStream input = new DataInputStream(plain.getInputStream());
            OutputStream out = plain.getOutputStream();
            AdbMessage cnxn = readMsg(input);
            if (cnxn == null) return;
            if (cnxn.command != AdbMessage.CNXN || cnxn.arg0 != AdbMessage.VERSION
                    || !new String(cnxn.data, StandardCharsets.US_ASCII).equals("host::\u0000")) throw new IllegalStateException("bad CNXN");
            if (useTls) {
                out.write(new AdbMessage(AdbMessage.STLS, AdbMessage.STLS_VERSION, 0).encode());
                out.flush();
                AdbMessage stls = readMsg(input);
                if (stls == null) return;
                if (stls.command != AdbMessage.STLS) throw new IllegalStateException("expected STLS");
                SSLSocket ssl = tls.wrap(plain, new InetSocketAddress(plain.getLocalAddress(), port()), false);
                byte[] key = ssl.getSession().getPeerCertificates()[0].getPublicKey().getEncoded();
                boolean ok = false;
                for (AdbIdentity id : authorized) ok |= Arrays.equals(id.publicKey().getEncoded(), key);
                if (!ok) {
                    ssl.close();
                    return;
                }
                input = new DataInputStream(ssl.getInputStream());
                out = ssl.getOutputStream();
            }
            final OutputStream o = out;
            send(o, new AdbMessage(AdbMessage.CNXN, AdbMessage.VERSION, maxData,
                    "device::ro.product.name=fake;features=shell_v2\u0000".getBytes(StandardCharsets.US_ASCII)));
            Map<Integer, St> streams = new HashMap<>();
            int nextId = 100;
            while (true) {
                AdbMessage m = readMsg(input);
                if (m == null) return;
                if (m.data.length > maxData) throw new IllegalStateException("client ignored maxdata");
                switch (m.command) {
                    case AdbMessage.OPEN: {
                        String dest = new String(m.data, StandardCharsets.UTF_8);
                        String cmd = dest.substring(0, dest.length() - 1).replaceFirst("^exec:", "");
                        if (!dest.startsWith("exec:") || !(cmd.equals("cat") || cmd.equals("big") || cmd.startsWith("echo "))) {
                            send(o, new AdbMessage(AdbMessage.CLSE, 0, m.arg0));
                            break;
                        }
                        St st = new St(nextId++, m.arg0, cmd);
                        streams.put(st.local, st);
                        send(o, new AdbMessage(AdbMessage.OKAY, st.local, st.remote));
                        if (cmd.startsWith("echo ")) {
                            st.pending.add((cmd.substring(5) + "\n").getBytes(StandardCharsets.UTF_8));
                            st.closeWhenDrained = true;
                        } else if (cmd.equals("big")) {
                            for (int i = 0; i < 3; i++) {
                                byte[] b = new byte[maxData];
                                Arrays.fill(b, (byte) (i + 1));
                                st.pending.add(b);
                            }
                            st.closeWhenDrained = true;
                        }
                        pump(o, st, streams);
                        break;
                    }
                    case AdbMessage.OKAY: {
                        St st = streams.get(m.arg1);
                        if (st != null) {
                            st.awaitingAck = false;
                            pump(o, st, streams);
                        }
                        break;
                    }
                    case AdbMessage.WRTE: {
                        St st = streams.get(m.arg1);
                        if (st != null) {
                            send(o, new AdbMessage(AdbMessage.OKAY, st.local, st.remote));
                            if (st.service.equals("cat")) {
                                st.pending.add(m.data);
                                pump(o, st, streams);
                            }
                        }
                        break;
                    }
                    case AdbMessage.CLSE: {
                        St st = streams.remove(m.arg1);
                        if (st != null) send(o, new AdbMessage(AdbMessage.CLSE, st.local, st.remote));
                        break;
                    }
                    default:
                        break;
                }
            }
        }

        private static void pump(OutputStream o, St st, Map<Integer, St> streams) throws IOException {
            if (st.awaitingAck) return;
            byte[] chunk = st.pending.poll();
            if (chunk != null) {
                send(o, new AdbMessage(AdbMessage.WRTE, st.local, st.remote, chunk));
                st.awaitingAck = true;
            } else if (st.closeWhenDrained) {
                send(o, new AdbMessage(AdbMessage.CLSE, st.local, st.remote));
                streams.remove(st.local);
            }
        }

        private static void send(OutputStream o, AdbMessage m) throws IOException {
            o.write(m.encode());
            o.flush();
        }

        void awaitSessionEnd() throws InterruptedException {
            if (sessionsEnded.poll(5, TimeUnit.SECONDS) == null) throw new IllegalStateException("fake adbd session did not end");
        }

        void dropClients() throws IOException {
            Socket s = current;
            if (s != null) s.close();
        }

        @Override
        public void close() throws Exception {
            server.close();
            dropClients();
            worker.join(5000);
        }
    }
}
