/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/adb/AdbPairing.kt@c1d5ff108，Kotlin→Java。
 * 删去/改动：AdbServiceTypes、AdbServiceFinder 挪到 AdbServiceFinder.java；AdbPeerInfo 改为嵌套类 PeerInfo；其余不变。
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

import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;

import javax.crypto.AEADBadTagException;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;

/**
 * 无线调试的配对码配对（客户端）。流程：
 * TLS 1.3 → 导出 64 字节密钥（"adb-label\0"）→ 口令 = 配对码 + 导出密钥 → 交换 SPAKE2 消息 →
 * 用协商出的 AES-GCM 互换 8192 字节的 PeerInfo（我们发 adb 公钥，设备回 GUID）。
 * 每个包前有 6 字节头：版本(1)、类型(0=SPAKE2，1=PEER_INFO)、负载长度（大端 uint32）。
 */
public final class AdbPairing {
    static final String EXPORT_LABEL = "adb-label\u0000";
    static final int EXPORT_LENGTH = 64;
    static final int PEER_INFO_SIZE = 8192;
    static final int MAX_PAYLOAD = PEER_INFO_SIZE * 2;
    static final byte VERSION = 1;
    static final byte TYPE_SPAKE2 = 0;
    static final byte TYPE_PEER_INFO = 1;
    static final byte PEER_RSA_PUB_KEY = 0;
    static final byte PEER_DEVICE_GUID = 1;

    /** 配对成功时设备回报的身份（通常是 type=1 的设备 GUID）。 */
    public static final class PeerInfo {
        public final int type;
        public final String data;

        PeerInfo(int type, String data) {
            this.type = type;
            this.data = data;
        }
    }

    private final AdbTls tls;

    public AdbPairing(AdbTls tls) {
        this.tls = tls;
    }

    public PeerInfo pair(String host, int port, String code) throws AdbPairingException {
        return pair(host, port, code, 15_000);
    }

    /** 与本机设备配对；校验结果同时就是实际连接地址，不再解析原 host。 */
    public PeerInfo pair(String host, int port, String code, int timeoutMs) throws AdbPairingException {
        return pair(host, port, code, timeoutMs, AdbPairingDeadline.NONE);
    }

    /**
     * 同上，带一个绝对截止时间（集成复检 F5）：连接超时取 {@code timeoutMs} 和剩下的时间里小的那个；连接一建就登记到
     * {@code deadline}，截止时间被撤掉（填码广播结束）时马上关掉，正在进行的 TLS 握手和读写随之结束。
     * 撤掉之后抛出的异常由调用方按 {@link AdbPairingDeadline#cancelled()} 区分，不当成 adbd 的握手失败。
     */
    public PeerInfo pair(String host, int port, String code, int timeoutMs, AdbPairingDeadline deadline)
            throws AdbPairingException {
        return pairSecret(host, port, code.getBytes(StandardCharsets.UTF_8), timeoutMs, deadline);
    }

    /**
     * 同上，口令用 {@code char[]}（二维码配对的密码，DESIGN-qr-pairing §8.1）：只转成一份字节数组，用完清零；
     * {@code secret} 本身由调用方清零。
     */
    public PeerInfo pair(String host, int port, char[] secret, int timeoutMs, AdbPairingDeadline deadline)
            throws AdbPairingException {
        return pairSecret(host, port, AdbQrPayload.secretBytes(secret), timeoutMs, deadline);
    }

    /** {@code codeBytes} 用完清零。 */
    private PeerInfo pairSecret(String host, int port, byte[] codeBytes, int timeoutMs, AdbPairingDeadline deadline)
            throws AdbPairingException {
        try {
            return pairBytes(host, port, codeBytes, timeoutMs, deadline);
        } finally {
            java.util.Arrays.fill(codeBytes, (byte) 0);
        }
    }

    private PeerInfo pairBytes(String host, int port, byte[] code, int timeoutMs, AdbPairingDeadline deadline)
            throws AdbPairingException {
        InetSocketAddress target = AdbHosts.ownSocketAddress(host, port);
        if (target == null) {
            throw new AdbPairingException(AdbPairingException.Reason.NOT_LOCAL,
                    "refusing to pair with " + host + ": adb is only reachable on this device");
        }
        int t = deadline.stepTimeout(timeoutMs);
        // 这两种是本地没开始（M6：不算对端的迹象）
        if (t <= 0) {
            throw new AdbPairingException(AdbPairingException.Reason.CONNECT_FAILED, AdbPairingException.Peer.NONE,
                    "no time left before deadline", null);
        }
        java.net.Socket plain = new java.net.Socket();
        if (!deadline.register(plain)) {
            throw new AdbPairingException(AdbPairingException.Reason.CONNECT_FAILED, AdbPairingException.Peer.NONE,
                    "deadline cancelled", null);
        }
        try {
            SSLSocket socket;
            try {
                plain.setTcpNoDelay(true);
                plain.connect(target, t);
                plain.setSoTimeout(Math.max(1, deadline.stepTimeout(timeoutMs)));
            } catch (IOException | RuntimeException e) {
                closeQuietly(plain);
                throw new AdbPairingException(AdbPairingException.Reason.CONNECT_FAILED, connectPeer(e),
                        "cannot connect to " + host + ":" + port, e);
            }
            try {
                socket = tls.wrap(plain, target, true);
            } catch (SSLException e) {
                throw new AdbPairingException(AdbPairingException.Reason.TLS_FAILED, tlsPeer(e), "TLS handshake failed", e);
            } catch (IOException e) {
                throw new AdbPairingException(AdbPairingException.Reason.CONNECT_FAILED, tlsPeer(e),
                        "cannot connect to " + host + ":" + port, e);
            }
            try (SSLSocket s = socket) {
                return exchange(s, code);
            } catch (AdbPairingException e) {
                throw e;
            } catch (IOException e) {
                throw new AdbPairingException(AdbPairingException.Reason.PROTOCOL, "pairing I/O failed: " + e, e);
            }
        } finally {
            deadline.unregister(plain);
        }
    }

    /**
     * TLS 握手没成：对端在握手中途关了连接或重置算 {@link AdbPairingException.Peer#CLOSED_EARLY}（复检 M6）；
     * 超时（对端不说话）和收到 TLS 告警（对端照协议拒绝）算其余。本机的配对服务接受任何证书，握手不会因为证书失败。
     */
    static AdbPairingException.Peer tlsPeer(Throwable e) {
        boolean closed = false;
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof java.net.SocketTimeoutException) return AdbPairingException.Peer.OTHER;
            String m = t.getMessage();
            String lm = m == null ? "" : m.toLowerCase(java.util.Locale.ROOT);
            if (lm.contains("alert")) return AdbPairingException.Peer.OTHER;
            if (t instanceof java.io.EOFException || t instanceof java.net.SocketException || peerClosed(lm)) closed = true;
            if (t.getCause() == t) break;
        }
        // 今晚夜检 minor 3：只有看得出对端关了 / 重置了才算早断；其余（比如读不懂对方发的 TLS 包）算「其余」，
        // 不升成「可能被抢先」
        return closed ? AdbPairingException.Peer.CLOSED_EARLY : AdbPairingException.Peer.OTHER;
    }

    /** 异常说明里看得出对端关了连接或重置。 */
    private static boolean peerClosed(String lowerMessage) {
        for (String k : PEER_CLOSED) if (lowerMessage.contains(k)) return true;
        return false;
    }

    private static final String[] PEER_CLOSED = {
        "closed", "reset", "eof", "end of stream", "broken pipe", "terminated", "shut down", "shutdown",
    };

    /**
     * TCP 没连上（今晚夜检 minor 3）：连接超时不说明对端在不在（本机服务超时多半是本机忙），算「其余」；
     * 明确拒绝 / 不可达照旧算 {@link AdbPairingException.Peer#UNREACHABLE}（服务没了）。
     */
    static AdbPairingException.Peer connectPeer(Throwable e) {
        return e instanceof java.net.SocketTimeoutException ? AdbPairingException.Peer.OTHER
                : AdbPairingException.Peer.UNREACHABLE;
    }

    private static void closeQuietly(java.net.Socket s) {
        try {
            s.close();
        } catch (IOException ignored) {
            // 已经失败了，关不掉也只能这样
        }
    }

    private PeerInfo exchange(SSLSocket socket, byte[] codeBytes) throws IOException {
        byte[] exported = tls.exportKeyingMaterial(socket, EXPORT_LABEL, EXPORT_LENGTH);
        byte[] password = new byte[codeBytes.length + exported.length];
        System.arraycopy(codeBytes, 0, password, 0, codeBytes.length);
        System.arraycopy(exported, 0, password, codeBytes.length, exported.length);
        PairingAuth auth = PairingAuth.client(password);
        java.util.Arrays.fill(password, (byte) 0);
        DataInputStream input = new DataInputStream(socket.getInputStream());
        OutputStream output = socket.getOutputStream();

        // 复检 M6：SPAKE2 回包之前对方关了连接 / 重置 = 密钥交换完成前断开（二维码配对判「可能被抢先」）；
        // 超时和读不懂的包照旧
        byte[] theirMsg;
        try {
            writePacket(output, TYPE_SPAKE2, auth.message());
            theirMsg = readPacket(input, TYPE_SPAKE2);
        } catch (AdbPairingException e) {
            throw e;
        } catch (java.net.SocketTimeoutException e) {
            throw new AdbPairingException(AdbPairingException.Reason.PROTOCOL, "timed out waiting for key exchange", e);
        } catch (IOException e) {
            throw new AdbPairingException(AdbPairingException.Reason.PROTOCOL, AdbPairingException.Peer.CLOSED_EARLY,
                    "connection failed before key exchange: " + e, e);
        }
        if (theirMsg == null) {
            throw new AdbPairingException(AdbPairingException.Reason.PROTOCOL, AdbPairingException.Peer.CLOSED_EARLY,
                    "connection closed before key exchange", null);
        }
        try {
            auth.initCipher(theirMsg);
        } catch (IllegalArgumentException e) {
            throw protocol("bad key exchange message: " + e.getMessage());
        }

        byte[] info = new byte[PEER_INFO_SIZE];
        info[0] = PEER_RSA_PUB_KEY;
        byte[] key = tls.identity().adbPublicKey().getBytes(StandardCharsets.UTF_8);
        if (key.length >= PEER_INFO_SIZE - 1) throw new IllegalStateException("adb key too long");
        System.arraycopy(key, 0, info, 1, key.length);
        try {
            writePacket(output, TYPE_PEER_INFO, auth.encrypt(info));
        } catch (GeneralSecurityException e) {
            throw protocol("cannot encrypt peer info: " + e);
        }

        // 配对码不对时，设备解不开我们的 PeerInfo，直接断开（正常关闭：读到流结束）。
        // 只有这种和解密失败才算码错（检视 REVIEW-p1-base-poc m3）：超时、连接被重置这些照实报 PROTOCOL，
        // 不让用户以为是自己填错了
        byte[] sealed;
        try {
            sealed = readPacket(input, TYPE_PEER_INFO);
        } catch (AdbPairingException e) {
            throw e;
        } catch (java.net.SocketTimeoutException e) {
            throw new AdbPairingException(AdbPairingException.Reason.PROTOCOL, "timed out waiting for device info", e);
        } catch (IOException e) {
            throw new AdbPairingException(AdbPairingException.Reason.PROTOCOL, "connection failed while waiting for device info: " + e, e);
        }
        if (sealed == null) {
            throw new AdbPairingException(AdbPairingException.Reason.WRONG_CODE, "device closed the connection (wrong pairing code?)");
        }
        byte[] plain;
        try {
            plain = auth.decrypt(sealed);
        } catch (AEADBadTagException e) {
            throw new AdbPairingException(AdbPairingException.Reason.WRONG_CODE, "cannot decrypt device info (wrong pairing code?)", e);
        } catch (GeneralSecurityException e) {
            throw protocol("cannot decrypt device info: " + e);
        }
        if (plain.length != PEER_INFO_SIZE) throw protocol("peer info has " + plain.length + " bytes");
        int end = 1;
        while (end < plain.length && plain[end] != 0) end++;
        return new PeerInfo(plain[0] & 0xff, new String(plain, 1, end - 1, StandardCharsets.UTF_8));
    }

    private static AdbPairingException protocol(String msg) {
        return new AdbPairingException(AdbPairingException.Reason.PROTOCOL, msg);
    }

    static void writePacket(OutputStream out, byte type, byte[] payload) throws IOException {
        ByteBuffer bb = ByteBuffer.allocate(6 + payload.length);
        bb.put(VERSION).put(type).putInt(payload.length).put(payload);
        out.write(bb.array());
        out.flush();
    }

    /** 读一个包并核对类型；对方在包头之前断开返回 null。 */
    static byte[] readPacket(DataInputStream input, byte expectedType) throws IOException {
        byte[] header = new byte[6];
        try {
            input.readFully(header);
        } catch (EOFException e) {
            return null;
        }
        ByteBuffer bb = ByteBuffer.wrap(header);
        byte version = bb.get();
        byte type = bb.get();
        int len = bb.getInt();
        if (version != VERSION) throw protocol("unsupported pairing version " + version);
        if (type != expectedType) throw protocol("unexpected packet type " + type);
        if (len <= 0 || len > MAX_PAYLOAD) throw protocol("bad payload size " + len);
        byte[] out = new byte[len];
        input.readFully(out);
        return out;
    }
}
