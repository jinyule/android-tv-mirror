/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/adb/AdbIdentity.kt（AdbIdentitySource、AdbKeyState 部分）@c1d5ff108，Kotlin→Java。
 * 删去/改动：AdbKeyState 改为嵌套枚举 State；名字改成构造时给定的字符串；日志改用 AdbLog；其余不变。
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

/**
 * 一个进程里的 adb 身份只有一份：配对和连接拿到的一定是同一把钥匙，不会因为某次读失败各用各的。
 * 只有配对（{@link #forPairing()}）会在存着的钥匙读不出时换一把新的（配对本来就会把新钥匙交给设备）；
 * 连接（{@link #forConnect()}）遇到读不出就抛 {@link AdbKeyUnreadableException}，界面据此请用户重新配对。
 */
public final class AdbIdentitySource {
    public enum State {
        /** 这个进程里还没用过钥匙。 */
        NOT_LOADED,
        /** 读回了已存的那把。 */
        LOADED,
        /** 之前没有（或配对时换掉了读不出的那把），新建了一把并存下。 */
        CREATED,
        /** 存着一把却读不出来：要重新配对。 */
        UNREADABLE,
    }

    private static final String TAG = "镜投.adb钥匙";

    private final AdbKeyStore store;
    private final String name;
    private AdbIdentity cached;
    private volatile State state = State.NOT_LOADED;
    private volatile String problem;

    public AdbIdentitySource(AdbKeyStore store, String name) {
        this.store = store;
        this.name = name;
    }

    public State state() {
        return state;
    }

    /** 最近一次读不出的原因（诊断信息用）；读得出时为 null。 */
    public String problem() {
        return problem;
    }

    /** 连接用：已存的那把；一把都没有就新建并存下；存着却读不出就抛，不覆盖。 */
    public synchronized AdbIdentity forConnect() throws AdbKeyUnreadableException, IOException {
        return cached != null ? cached : load();
    }

    /** 配对用：和 forConnect 同一把；只有存着的读不出时，在这里换一把新的存下（随后的配对会把它交给设备）。 */
    public synchronized AdbIdentity forPairing() throws IOException {
        if (cached != null) return cached;
        try {
            return load();
        } catch (AdbKeyUnreadableException e) {
            AdbLog.w(TAG, "存着的 adb 钥匙读不出，配对时换一把新的", e);
            store.clear();
            return create();
        }
    }

    /** 解除配对：钥匙和缓存一起删掉，下次配对用新钥匙。 */
    public synchronized void forget() {
        cached = null;
        store.clear();
        state = State.NOT_LOADED;
        problem = null;
    }

    private AdbIdentity load() throws AdbKeyUnreadableException, IOException {
        byte[] bytes;
        try {
            bytes = store.read();
        } catch (AdbKeyUnreadableException e) {
            throw unreadable(e);
        }
        if (bytes == null) return create();
        AdbIdentity id;
        try {
            id = AdbIdentity.fromPkcs8(bytes, name);
        } catch (AdbKeyUnreadableException e) {
            throw unreadable(e);
        }
        state = State.LOADED;
        problem = null;
        cached = id;
        return id;
    }

    private AdbIdentity create() throws IOException {
        AdbIdentity id = AdbIdentity.generate(name);
        store.write(id.keyPair().getPrivate().getEncoded());
        state = State.CREATED;
        problem = null;
        cached = id;
        return id;
    }

    private AdbKeyUnreadableException unreadable(AdbKeyUnreadableException e) {
        state = State.UNREADABLE;
        StringBuilder sb = new StringBuilder();
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (sb.length() > 0) sb.append(" <- ");
            sb.append(t.getMessage() != null ? t.getMessage() : t.getClass().getSimpleName());
        }
        problem = sb.length() > 200 ? sb.substring(0, 200) : sb.toString();
        AdbLog.w(TAG, "存着的 adb 钥匙读不出，需要重新配对", e);
        return e;
    }
}
