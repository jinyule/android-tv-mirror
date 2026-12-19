/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/adb/AdbIdentity.kt（AdbKeyUnreadableException 部分）@c1d5ff108，Kotlin→Java。
 * 删去/改动：无。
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

/** 已存的钥匙在，却读不出来（解不开或解析不了）。不能悄悄换新的：设备只认配对时那一把。 */
public final class AdbKeyUnreadableException extends Exception {
    public AdbKeyUnreadableException(String message) {
        super(message);
    }

    public AdbKeyUnreadableException(String message, Throwable cause) {
        super(message, cause);
    }
}
