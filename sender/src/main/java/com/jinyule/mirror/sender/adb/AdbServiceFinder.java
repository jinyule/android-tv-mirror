/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/adb/AdbPairing.kt（AdbServiceTypes、AdbServiceFinder 部分）@c1d5ff108，Kotlin→Java。
 * 删去/改动：suspend 接口改成阻塞接口，服务类型常量并进接口。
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

import java.util.List;

/**
 * 找本机 adbd 公布的服务端口。同一服务可能查到好几条（关了又开无线调试后，旧的那条可能还留在 mDNS 里，新的改名带上序号），
 * 全部交出，先查到的在前，由调用方挨个试。
 */
public interface AdbServiceFinder {
    /** 「使用配对码配对」对话框开着时才公布。 */
    String PAIRING = "_adb-tls-pairing._tcp";
    /** 无线调试开着时公布；端口每次开关无线调试都会变。 */
    String CONNECT = "_adb-tls-connect._tcp";

    /** 只返回本机网卡地址公布的端口，先查到的在前；超时返回已找到的（可能为空）。阻塞。 */
    List<Integer> findPorts(String serviceType, long timeoutMs) throws InterruptedException;

    /** 按名字找时，看到的别的服务（二维码配对的陌生服务检测，DESIGN-qr-pairing §8.3）。 */
    interface OtherListener {
        /** 本机冒出了一个名字对不上的服务（只报本机地址的；配对码弹框的 adb- 服务也报，由调用方区分）。 */
        void onOther(String serviceName);
    }

    /**
     * 只找实例名是 {@code name}（或 mDNS 改名后的「name (2)」，{@link AdbQrPayload#matches}）、地址是本机的服务
     * （二维码配对，DESIGN-qr-pairing §10.3）。名字对不上的本机服务报给 {@code others}（可为 null）。阻塞；
     * 超时返回已找到的（可能为空）。默认实现什么都找不到（不能退回 {@link #findPorts}：那会配上别人的服务）。
     */
    default List<Integer> findByName(String serviceType, String name, long timeoutMs, OtherListener others)
            throws InterruptedException {
        return java.util.Collections.emptyList();
    }
}
