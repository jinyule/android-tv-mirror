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
package com.local.mirror.sender.adb;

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
    }

    public final Reason reason;

    public AdbConnectionException(Reason reason, String message) {
        this(reason, message, null);
    }

    public AdbConnectionException(Reason reason, String message, Throwable cause) {
        super(message, cause);
        this.reason = reason;
    }
}
