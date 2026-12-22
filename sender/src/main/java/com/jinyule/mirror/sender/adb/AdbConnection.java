/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/adb/AdbConnection.kt@c1d5ff108，Kotlin→Java。
 * 删去/改动：删去老式 RSA 认证（adb tcpip 端口，legacyAuth/offerKey）和 LegacyAuth.kt，只保留无线调试的 STLS；内部类 AdbStream 改名 Stream；read 在线程被中断时抛 InterruptedIOException；加 isRemoteClosed。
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

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;

/**
 * 到 adbd 的一条连接。握手：发 CNXN → 设备回 STLS → 回 STLS 并以已配对的证书做 TLS 1.3 →
 * 设备在 TLS 上发 CNXN（横幅）。之后在其上多路复用流：OPEN → OKAY，WRTE 每包都要等对方 OKAY。
 * 不声明任何 feature（不用 delayed ack），OPEN 的 arg1 因此为 0。
 */
public final class AdbConnection implements Closeable {
    private static final byte[] EOF = new byte[0];
    private static final byte[] HOST_BANNER = "host::\u0000".getBytes(StandardCharsets.US_ASCII);

    private final Socket socket;
    private final DataInputStream input;
    private final OutputStream output;
    private final String banner;
    private final int peerVersion;
    private final int peerMaxData;
    private final int timeoutMs;
    private final ConcurrentHashMap<Integer, Stream> streams = new ConcurrentHashMap<>();
    private final AtomicInteger nextId = new AtomicInteger(1);
    private volatile boolean closed;

    private AdbConnection(Socket socket, DataInputStream input, OutputStream output, String banner,
            int peerVersion, int peerMaxData, int timeoutMs) {
        this.socket = socket;
        this.input = input;
        this.output = output;
        this.banner = banner;
        this.peerVersion = peerVersion;
        this.peerMaxData = peerMaxData;
        this.timeoutMs = timeoutMs;
        Thread reader = new Thread(this::readLoop, "adb-reader");
        reader.setDaemon(true);
        reader.start();
    }

    /** 设备横幅，如 {@code device::ro.product.name=…;features=…}。 */
    public String banner() {
        return banner;
    }

    public boolean isClosed() {
        return closed;
    }

    /** 运行 {@code exec:} 服务：命令的原始标准输出（不经 pty），写入的数据进它的标准输入。 */
    public Stream exec(String command) throws IOException {
        return open("exec:" + command);
    }

    public Stream open(String destination) throws IOException {
        if (closed) throw new IOException("adb connection closed");
        Stream s = new Stream(nextId.getAndIncrement());
        streams.put(s.localId, s);
        send(new AdbMessage(AdbMessage.OPEN, s.localId, 0, (destination + "\u0000").getBytes(StandardCharsets.UTF_8)));
        boolean ok;
        try {
            ok = s.opened.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            streams.remove(s.localId);
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("open interrupted");
        } catch (Exception e) {
            streams.remove(s.localId);
            throw new IOException("open '" + firstWord(destination) + "' timed out", e);
        }
        if (!ok) {
            streams.remove(s.localId);
            throw new IOException("device refused '" + firstWord(destination) + "'");
        }
        return s;
    }

    /** 日志里只写服务名和命令的第一个词，不把整条命令（可能很长）写出去。 */
    private static String firstWord(String destination) {
        int sp = destination.indexOf(' ');
        return sp < 0 ? destination : destination.substring(0, sp) + " …";
    }

    @Override
    public void close() {
        closed = true;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
        for (Stream s : streams.values()) s.remoteClosed();
        streams.clear();
    }

    private void send(AdbMessage m) throws IOException {
        byte[] bytes = m.encode();
        synchronized (output) {
            output.write(bytes);
            output.flush();
        }
    }

    private void readLoop() {
        try {
            while (!closed) {
                AdbMessage m = AdbMessage.read(input, AdbMessage.MAX_PAYLOAD, peerVersion < AdbMessage.VERSION_SKIP_CHECKSUM);
                if (m == null) break;
                Stream s = streams.get(m.arg1);
                if (s == null) continue;
                switch (m.command) {
                    case AdbMessage.OKAY:
                        if (s.remoteId == 0) {
                            s.remoteId = m.arg0;
                            s.opened.complete(true);
                        } else {
                            s.acks.release();
                        }
                        break;
                    case AdbMessage.WRTE:
                        s.incoming.add(m.data);
                        send(new AdbMessage(AdbMessage.OKAY, s.localId, s.remoteId));
                        break;
                    case AdbMessage.CLSE:
                        streams.remove(s.localId);
                        s.opened.complete(false);
                        s.remoteClosed();
                        break;
                    default:
                        // 连接建立后的 CNXN/AUTH 等不处理
                        break;
                }
            }
        } catch (IOException ignored) {
            // 连接断了：下面统一关掉所有流
        } finally {
            close();
        }
    }

    /** 一条流。{@link #read()} 阻塞到有数据，流结束返回 null。 */
    public final class Stream implements Closeable {
        final int localId;
        volatile int remoteId;
        final CompletableFuture<Boolean> opened = new CompletableFuture<>();
        final Semaphore acks = new Semaphore(0);
        final LinkedBlockingQueue<byte[]> incoming = new LinkedBlockingQueue<>();
        private volatile boolean remoteGone;
        private volatile boolean localClosed;

        Stream(int localId) {
            this.localId = localId;
        }

        public byte[] read() throws IOException {
            byte[] b;
            try {
                b = incoming.take();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new InterruptedIOException("read interrupted");
            }
            if (b == EOF) {
                incoming.add(EOF);
                return null;
            }
            return b;
        }

        /** 读到对方关闭为止。 */
        public byte[] readAll() throws IOException {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] b;
            while ((b = read()) != null) out.write(b, 0, b.length);
            return out.toByteArray();
        }

        public String readText() throws IOException {
            return new String(readAll(), StandardCharsets.UTF_8);
        }

        public void write(byte[] data) throws IOException {
            int pos = 0;
            while (pos < data.length) {
                if (remoteGone || localClosed) throw new IOException("stream closed");
                int n = Math.min(peerMaxData, data.length - pos);
                send(new AdbMessage(AdbMessage.WRTE, localId, remoteId, Arrays.copyOfRange(data, pos, pos + n)));
                try {
                    if (!acks.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS)) throw new IOException("write not acknowledged");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedIOException("write interrupted");
                }
                if (remoteGone) throw new IOException("stream closed");
                pos += n;
            }
        }

        public boolean isRemoteClosed() {
            return remoteGone;
        }

        public InputStream inputStream() {
            return new InputStream() {
                private byte[] buf = new byte[0];
                private int off;

                @Override
                public int read() throws IOException {
                    byte[] one = new byte[1];
                    return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
                }

                @Override
                public int read(byte[] b, int o, int len) throws IOException {
                    if (len == 0) return 0;
                    while (off >= buf.length) {
                        byte[] next = Stream.this.read();
                        if (next == null) return -1;
                        buf = next;
                        off = 0;
                    }
                    int n = Math.min(len, buf.length - off);
                    System.arraycopy(buf, off, b, o, n);
                    off += n;
                    return n;
                }
            };
        }

        void remoteClosed() {
            remoteGone = true;
            opened.complete(false);
            acks.release();
            incoming.add(EOF);
        }

        @Override
        public void close() {
            if (localClosed) return;
            localClosed = true;
            if (!remoteGone && !closed) {
                try {
                    send(new AdbMessage(AdbMessage.CLSE, localId, remoteId));
                } catch (IOException ignored) {
                }
            }
            streams.remove(localId);
            remoteClosed();
        }
    }

    /**
     * TCP 连上以后、开始握手之前调一次（集成检视 A2、A3）：调用方在这里复核退避和剩余时间，不行就抛
     * {@link AdbConnectionException.Reason#ABORTED}，这次不握手。
     */
    public interface HandshakeHook {
        void beforeHandshake() throws AdbConnectionException;
    }

    /** 对端（adbd）的 TLS 证书 SHA-256（小写十六进制）；拿不到时 null。集成检视 A1 用它固定对端。 */
    public String peerCertSha256() {
        return peerCert;
    }

    private volatile String peerCert;

    /** 连上本机 host:port 的 adbd（无线调试端口，走 TLS）。校验结果同时就是实际连接地址，不再解析原 host。 */
    public static AdbConnection open(String host, int port, AdbTls tls, int timeoutMs) throws AdbConnectionException {
        return open(host, port, tls, timeoutMs, null);
    }

    public static AdbConnection open(String host, int port, AdbTls tls, int timeoutMs, HandshakeHook hook)
            throws AdbConnectionException {
        InetSocketAddress target = AdbHosts.ownSocketAddress(host, port);
        if (target == null) {
            throw new AdbConnectionException(AdbConnectionException.Reason.NOT_LOCAL,
                    "refusing to connect to " + host + ": adb is only reachable on this device");
        }
        return open(target, new Socket(), host, port, tls, timeoutMs, hook);
    }

    private static AdbConnection open(InetSocketAddress target, Socket plain, String host, int port, AdbTls tls,
            int timeoutMs, HandshakeHook hook) throws AdbConnectionException {
        try {
            plain.setTcpNoDelay(true);
            plain.connect(target, timeoutMs);
            plain.setSoTimeout(timeoutMs);
        } catch (IOException e) {
            closeQuietly(plain);
            throw new AdbConnectionException(AdbConnectionException.Reason.CONNECT_FAILED, "cannot connect to " + host + ":" + port, e);
        }
        if (hook != null) {
            try {
                hook.beforeHandshake();
            } catch (AdbConnectionException | RuntimeException e) {
                closeQuietly(plain);
                throw e;
            }
        }
        try {
            return handshake(plain, target, tls, timeoutMs);
        } catch (AdbConnectionException e) {
            closeQuietly(plain);
            throw e;
        } catch (IOException | RuntimeException e) {
            closeQuietly(plain);
            throw new AdbConnectionException(AdbConnectionException.Reason.PROTOCOL, "handshake failed: " + e, e);
        }
    }

    private static final java.util.concurrent.ScheduledExecutorService DEADLINE =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "adb-连接截止");
                t.setDaemon(true);
                return t;
            });

    /**
     * 同 {@link #open(String, int, AdbTls, int, HandshakeHook)}，但 totalMs 是整个连接（TCP、STLS、TLS、首包）的硬上限
     * （复检 F5）：到点就关掉 socket，抛 {@link AdbConnectionException.Reason#ABORTED}（不算握手失败，不记退避）。
     */
    public static AdbConnection openWithin(String host, int port, AdbTls tls, int totalMs, HandshakeHook hook)
            throws AdbConnectionException {
        InetSocketAddress target = AdbHosts.ownSocketAddress(host, port);
        if (target == null) {
            throw new AdbConnectionException(AdbConnectionException.Reason.NOT_LOCAL,
                    "refusing to connect to " + host + ": adb is only reachable on this device");
        }
        Socket plain = new Socket();
        java.util.concurrent.atomic.AtomicBoolean expired = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.concurrent.ScheduledFuture<?> timer = DEADLINE.schedule(() -> {
            expired.set(true);
            closeQuietly(plain);
        }, totalMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        try {
            return open(target, plain, host, port, tls, totalMs, hook);
        } catch (AdbConnectionException e) {
            if (expired.get() && e.reason != AdbConnectionException.Reason.ABORTED) {
                throw new AdbConnectionException(AdbConnectionException.Reason.ABORTED,
                        "deadline reached while connecting to port " + port, e);
            }
            throw e;
        } finally {
            timer.cancel(false);
        }
    }

    private static AdbConnection handshake(Socket plain, InetSocketAddress target, AdbTls tls, int timeoutMs) throws IOException {
        OutputStream out = plain.getOutputStream();
        out.write(new AdbMessage(AdbMessage.CNXN, AdbMessage.VERSION, AdbMessage.MAX_PAYLOAD, HOST_BANNER).encode());
        out.flush();
        AdbMessage first = AdbMessage.read(new DataInputStream(plain.getInputStream()));
        if (first == null) throw new AdbConnectionException(AdbConnectionException.Reason.PROTOCOL, "device closed the connection");
        if (first.command == AdbMessage.CNXN) {
            // 检视 m1：无线调试的 adbd 一定先要 STLS。回明文 CNXN 的不是它（可能是本机别的 App 在 NSD 上冒充），
            // 不接受，免得把启动口令交出去、或者读到伪造的命令输出
            throw new AdbConnectionException(AdbConnectionException.Reason.PROTOCOL, "device skipped TLS (not wireless debugging adbd)");
        }
        if (first.command == AdbMessage.AUTH) {
            // 老式 RSA 认证是 adb tcpip 端口；POC 只连无线调试端口，不支持（Mika 的 legacyAuth 已删去）
            throw new AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED, "legacy adb auth is not supported");
        }
        if (first.command != AdbMessage.STLS) {
            throw new AdbConnectionException(AdbConnectionException.Reason.PROTOCOL, "unexpected " + first);
        }
        out.write(new AdbMessage(AdbMessage.STLS, AdbMessage.STLS_VERSION, 0).encode());
        out.flush();
        SSLSocket ssl;
        try {
            ssl = tls.wrap(plain, target, true);
        } catch (IOException e) {
            throw new AdbConnectionException(AdbConnectionException.Reason.TLS_FAILED, "TLS handshake failed", e);
        }
        try {
            return afterTls(ssl, timeoutMs);
        } catch (IOException | RuntimeException e) {
            // 检视 m12：握手成功以后的失败路径要关 SSLSocket，不然 native SSL 要等 GC 才释放
            try {
                ssl.close();
            } catch (IOException ignored) {
            }
            throw e;
        }
    }

    private static AdbConnection afterTls(SSLSocket ssl, int timeoutMs) throws IOException {
        DataInputStream in = new DataInputStream(ssl.getInputStream());
        // 握手刚完成就记下对端证书（之后对方断开或发告警，会话可能拿不到证书了）
        String peer = peerFingerprint(ssl);
        // TLS 1.3 里设备拒绝客户端证书发生在握手之后，表现为读第一个包时出错或断开。
        // 客户端分不清是 adbd 不认这把钥匙，还是另一个服务接住了这次握手，由调用方再试（见 AdbConnectPort）
        AdbMessage cnxn;
        try {
            cnxn = AdbMessage.read(in);
        } catch (SSLException e) {
            // 复检 F4：只有证书类的 TLS 告警才算「对方拒绝了这张证书」；别的 TLS 错误（连接被重置、协议错误）只是握手失败。
            // 对端是谁这时还没确认，带上它的证书指纹，由调用方对照固定的指纹决定能不能推出配对被收回
            if (certificateRejected(e)) {
                throw new AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED,
                        "TLS rejected our certificate (key not paired, or another service took the handshake)", e, true, peer);
            }
            throw new AdbConnectionException(AdbConnectionException.Reason.TLS_FAILED, "TLS error after handshake", e,
                    false, peer);
        } catch (SocketTimeoutException e) {
            throw new AdbConnectionException(AdbConnectionException.Reason.PROTOCOL, "no CNXN from device", e);
        } catch (IOException e) {
            cnxn = null;
        }
        if (cnxn == null) {
            throw new AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED,
                    "device closed the connection after TLS (key not paired?)", null, false, peer);
        }
        if (cnxn.command != AdbMessage.CNXN) {
            throw new AdbConnectionException(AdbConnectionException.Reason.PROTOCOL, "expected CNXN, got " + cnxn);
        }
        AdbConnection c = finish(ssl, in, ssl.getOutputStream(), cnxn, timeoutMs);
        c.peerCert = peer;
        return c;
    }

    /** 证书类的 TLS 告警名（BoringSSL / Conscrypt 写成 SSLV3_ALERT_CERTIFICATE_UNKNOWN，JDK 写成 fatal alert: certificate_unknown）。 */
    private static final String[] CERT_ALERTS = {"certificate_unknown", "bad_certificate", "certificate_required",
            "certificate_revoked", "certificate_expired", "unsupported_certificate", "unknown_ca", "access_denied"};

    /** 复检 F4：是不是对方用证书类告警明确拒绝了我们的证书。 */
    static boolean certificateRejected(Throwable e) {
        int depth = 0;
        for (Throwable c = e; c != null && depth < 8; c = c.getCause(), depth++) {
            String m = c.getMessage();
            if (m == null) continue;
            String n = m.toLowerCase(java.util.Locale.ROOT).replace(' ', '_');
            if (!n.contains("alert")) continue;
            for (String a : CERT_ALERTS) {
                if (n.contains(a)) return true;
            }
        }
        return false;
    }

    static String peerFingerprint(SSLSocket ssl) {
        try {
            java.security.cert.Certificate[] chain = ssl.getSession().getPeerCertificates();
            if (chain == null || chain.length == 0) return null;
            return keyFingerprint(chain[0]);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 对端身份的指纹：证书里公钥（SubjectPublicKeyInfo）的 SHA-256 十六进制。走查实测（WALK-P1-device）adbd 每次握手都
     * 新签一张证书（签发时间不同），整张证书的指纹永远对不上；钥匙不变，所以固定公钥。以前存的整证书指纹自然对不上，
     * 照常走一次确认后改存这个（迁移）。
     */
    static String keyFingerprint(java.security.cert.Certificate cert) {
        try {
            java.security.PublicKey k = cert == null ? null : cert.getPublicKey();
            byte[] spki = k == null ? null : k.getEncoded();
            if (spki == null) return null;
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(spki);
            StringBuilder sb = new StringBuilder(d.length * 2);
            for (byte b : d) sb.append(String.format(java.util.Locale.ROOT, "%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static AdbConnection finish(Socket socket, DataInputStream in, OutputStream out, AdbMessage cnxn, int timeoutMs)
            throws IOException {
        socket.setSoTimeout(0);
        String banner = new String(cnxn.data, StandardCharsets.UTF_8);
        int nul = banner.indexOf('\u0000');
        if (nul >= 0) banner = banner.substring(0, nul);
        int maxData = cnxn.arg1 >= 1 && cnxn.arg1 <= AdbMessage.MAX_PAYLOAD ? cnxn.arg1 : 4096;
        return new AdbConnection(socket, in, out, banner, cnxn.arg0, maxData, timeoutMs);
    }

    private static void closeQuietly(Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }
}
