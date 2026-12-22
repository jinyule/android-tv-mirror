/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/adb/AdbPairing.kt（AdbPairingException 部分）@c1d5ff108，Kotlin→Java。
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

public final class AdbPairingException extends IOException {
    public enum Reason {
        /** 目标不是本机自己的地址：建 Socket 前拒绝，不能按网络故障重试。 */
        NOT_LOCAL,
        CONNECT_FAILED, TLS_FAILED, WRONG_CODE, PROTOCOL,
    }

    /**
     * 这一下和对端走到了哪一步（复检 REVIEW-tonight-engine M6；DESIGN-qr-pairing §5.2、§8.2）。二维码配对靠它判断
     * 「可能被抢先」：一个配对服务只接受一次成功配对，自己的服务连不上、或者密钥交换完成前对方就关了连接，都是
     * 别人先配上的迹象；本地根本没开始的（退避、截止时间、已撤掉）不是。配对码版不看它。
     */
    public enum Peer {
        /** 没碰到对端：本地就没开始（握手退避、截止时间不够、已撤掉、地址不是本机）。 */
        NONE,
        /** TCP 没连上（端口没在监听、被拒）。 */
        UNREACHABLE,
        /** TCP 连上了，对端在密钥交换完成前关了连接或重置（TLS 中途、SPAKE2 回包之前）。 */
        CLOSED_EARLY,
        /** 其余：超时、读不懂对端的包、密钥交换之后出的错。 */
        OTHER,
    }

    public final Reason reason;
    public final Peer peer;

    public AdbPairingException(Reason reason, String message) {
        this(reason, message, null);
    }

    public AdbPairingException(Reason reason, String message, Throwable cause) {
        this(reason, defaultPeer(reason), message, cause);
    }

    public AdbPairingException(Reason reason, Peer peer, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
        this.peer = peer;
    }

    /** 没写明时：连不上算 TCP 没连上，地址不对算没碰到对端，其余算「其余」。 */
    static Peer defaultPeer(Reason reason) {
        if (reason == Reason.CONNECT_FAILED) return Peer.UNREACHABLE;
        if (reason == Reason.NOT_LOCAL) return Peer.NONE;
        return Peer.OTHER;
    }
}
