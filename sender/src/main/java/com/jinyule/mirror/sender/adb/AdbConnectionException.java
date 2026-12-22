/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/adb/AdbConnection.kt（AdbConnectionException 部分）@c1d5ff108，Kotlin→Java。
 * 删去/改动：Kotlin 类改写成 Java；不变。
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

public final class AdbConnectionException extends IOException {
    public enum Reason {
        /** 目标不是本机自己的地址：建 Socket 前拒绝，不能按网络故障重试。 */
        NOT_LOCAL,
        CONNECT_FAILED,
        TLS_FAILED,
        /** 设备不认这把钥匙（没配对、被撤销或授权过期），要重新配对。 */
        UNAUTHORIZED,
        PROTOCOL,
        /**
         * 还没开始握手就被调用方的闸门拦下（退避中、窗口不够、凭据被撤销；集成检视 A2、A3）。不是这个端口的问题，
         * 不再试别的候选。
         */
        ABORTED,
    }

    public final Reason reason;
    /**
     * UNAUTHORIZED 时：对方在 TLS 里明确拒绝了我们的证书（收到证书类的 TLS 告警），而不是含糊地断开或别的 TLS 错误
     * （复检 F4）。对端是谁另由 {@link #peerCert} 判断。
     */
    public final boolean definite;

    public AdbConnectionException(Reason reason, String message) {
        this(reason, message, null);
    }

    public AdbConnectionException(Reason reason, String message, Throwable cause) {
        this(reason, message, cause, false);
    }

    public AdbConnectionException(Reason reason, String message, Throwable cause, boolean definite) {
        this(reason, message, cause, definite, null);
    }

    public AdbConnectionException(Reason reason, String message, Throwable cause, boolean definite, String peerCert) {
        super(message, cause);
        this.reason = reason;
        this.definite = definite;
        this.peerCert = peerCert;
    }

    /**
     * TLS 握手完成之后才失败时：对端证书的 SHA-256（小写十六进制），拿不到为 null。复检 F4：只有这张证书是已确认过的
     * adbd（等于固定的指纹）、并且是明确的证书类拒绝，调用方才能推出「配对被收回」。
     */
    public final String peerCert;

    /** 这一次失败是不是一次实际开始了的握手失败（要记进退避）。 */
    public boolean handshakeFailure() {
        return reason == Reason.TLS_FAILED || reason == Reason.PROTOCOL || reason == Reason.UNAUTHORIZED;
    }
}
