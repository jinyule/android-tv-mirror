/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/adb/AdbTls.kt@c1d5ff108，Kotlin→Java。
 * 删去/改动：KeyingMaterialExporter 改成嵌套接口 AdbTls.Exporter；lazy SSLContext 改为同步懒加载；其余不变。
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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.Provider;
import java.security.cert.X509Certificate;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLException;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * adb 用的 TLS 1.3：双方都出示自签名证书，互不校验证书链。
 * 配对时身份由 SPAKE2 绑定到导出密钥上；连接时由设备比对我们证书里的公钥。只连本机自己的地址。
 */
public final class AdbTls {
    /** TLS 导出密钥（RFC 8446 §7.5）。JDK 没有公开接口，由平台提供：Android 上是 {@code SSLSockets.exportKeyingMaterial}。 */
    public interface Exporter {
        byte[] export(SSLSocket socket, String label, int length) throws SSLException;
    }

    private static final String ALIAS = "adb";

    private final AdbIdentity identity;
    private final Exporter exporter;
    private final Provider provider;
    private SSLContext context;

    public AdbTls(AdbIdentity identity, Exporter exporter) {
        this(identity, exporter, null);
    }

    public AdbTls(AdbIdentity identity, Exporter exporter, Provider provider) {
        this.identity = identity;
        this.exporter = exporter;
        this.provider = provider;
    }

    public AdbIdentity identity() {
        return identity;
    }

    synchronized SSLContext context() throws IOException {
        if (context == null) {
            try {
                SSLContext ctx = provider == null ? SSLContext.getInstance("TLS") : SSLContext.getInstance("TLS", provider);
                ctx.init(new KeyManager[] {new FixedKeyManager(identity.keyPair().getPrivate(), identity.certificate())},
                        new TrustManager[] {new TrustAll()}, null);
                context = ctx;
            } catch (GeneralSecurityException e) {
                throw new SSLException("cannot set up TLS", e);
            }
        }
        return context;
    }

    /** 用调用方已核对的 target 新建 TCP 连接并完成 TLS 握手；不重新解析主机名。 */
    public SSLSocket connect(InetSocketAddress target, int timeoutMs) throws IOException {
        Socket plain = new Socket();
        try {
            plain.setTcpNoDelay(true);
            plain.connect(target, timeoutMs);
            plain.setSoTimeout(timeoutMs);
        } catch (IOException | RuntimeException e) {
            plain.close();
            throw e;
        }
        return wrap(plain, target, true);
    }

    /**
     * 在已有连接上做 TLS 握手；client = false 只给测试里的假服务端用。集成检视 a5：从拿到原始 socket 到 TLS socket 接手，
     * 任何一步失败（建 TLS context、createSocket、握手）都关掉连接，抛出第一个异常。
     */
    public SSLSocket wrap(Socket plain, InetSocketAddress target, boolean client) throws IOException {
        SSLSocket s = null;
        try {
            if (target.getAddress() == null) throw new IllegalArgumentException("ADB address must be resolved");
            String host = target.getAddress().getHostAddress();
            s = (SSLSocket) context().getSocketFactory().createSocket(plain, host, target.getPort(), true);
            s.setEnabledProtocols(new String[] {"TLSv1.3"});
            s.setUseClientMode(client);
            if (!client) s.setNeedClientAuth(true);
            s.startHandshake();
            return s;
        } catch (IOException | RuntimeException e) {
            closeQuietly(s != null ? s : plain, e);
            throw e;
        }
    }

    private static void closeQuietly(Socket socket, Throwable first) {
        try {
            socket.close();
        } catch (IOException | RuntimeException c) {
            first.addSuppressed(c);
        }
    }

    public byte[] exportKeyingMaterial(SSLSocket socket, String label, int length) throws SSLException {
        return exporter.export(socket, label, length);
    }

    private static final class FixedKeyManager extends X509ExtendedKeyManager {
        private final PrivateKey key;
        private final X509Certificate cert;

        FixedKeyManager(PrivateKey key, X509Certificate cert) {
            this.key = key;
            this.cert = cert;
        }

        @Override
        public String[] getClientAliases(String keyType, Principal[] issuers) {
            return new String[] {ALIAS};
        }

        @Override
        public String chooseClientAlias(String[] keyType, Principal[] issuers, Socket socket) {
            return ALIAS;
        }

        @Override
        public String chooseEngineClientAlias(String[] keyType, Principal[] issuers, SSLEngine engine) {
            return ALIAS;
        }

        @Override
        public String[] getServerAliases(String keyType, Principal[] issuers) {
            return new String[] {ALIAS};
        }

        @Override
        public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
            return ALIAS;
        }

        @Override
        public String chooseEngineServerAlias(String keyType, Principal[] issuers, SSLEngine engine) {
            return ALIAS;
        }

        @Override
        public X509Certificate[] getCertificateChain(String alias) {
            return new X509Certificate[] {cert};
        }

        @Override
        public PrivateKey getPrivateKey(String alias) {
            return key;
        }
    }

    /**
     * 不校验对方证书：adb 的 TLS 两端都是自签名证书，配对时身份靠 SPAKE2 绑定导出密钥，连接时由 adbd 核对我们的公钥；
     * 而且只连本机地址（AdbHosts）。
     */
    @android.annotation.SuppressLint({"CustomX509TrustManager", "TrustAllX509TrustManager"})
    private static final class TrustAll extends X509ExtendedTrustManager {
        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, Socket socket) {
        }

        @Override
        public void checkClientTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, Socket socket) {
        }

        @Override
        public void checkServerTrusted(X509Certificate[] chain, String authType, SSLEngine engine) {
        }

        @Override
        public X509Certificate[] getAcceptedIssuers() {
            return new X509Certificate[0];
        }
    }
}
