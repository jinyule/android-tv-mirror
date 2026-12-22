/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/adb/AdbMessage.kt@c1d5ff108，Kotlin→Java。
 * 删去/改动：删去老式 RSA 认证（AUTH）用到的常量以外不变；Kotlin 类改写成 Java。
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
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Locale;

/**
 * adb 传输层的一个包：24 字节小端头（命令、arg0、arg1、数据长度、数据校验和、命令按位取反）+ 数据。
 * 校验和是数据所有字节（无符号）之和；协议版本 ≥ {@link #VERSION_SKIP_CHECKSUM} 时接收方不再核对。
 */
final class AdbMessage {
    static final int CNXN = 0x4e584e43;
    static final int AUTH = 0x48545541;
    static final int OPEN = 0x4e45504f;
    static final int OKAY = 0x59414b4f;
    static final int CLSE = 0x45534c43;
    static final int WRTE = 0x45545257;
    static final int STLS = 0x534c5453;

    static final int VERSION = 0x01000001;
    static final int VERSION_SKIP_CHECKSUM = 0x01000001;
    static final int STLS_VERSION = 0x01000000;
    static final int MAX_PAYLOAD = 1024 * 1024;
    static final int HEADER_SIZE = 24;
    private static final byte[] EMPTY = new byte[0];

    final int command;
    final int arg0;
    final int arg1;
    final byte[] data;

    AdbMessage(int command, int arg0, int arg1) {
        this(command, arg0, arg1, EMPTY);
    }

    AdbMessage(int command, int arg0, int arg1, byte[] data) {
        this.command = command;
        this.arg0 = arg0;
        this.arg1 = arg1;
        this.data = data;
    }

    byte[] encode() {
        ByteBuffer bb = ByteBuffer.allocate(HEADER_SIZE + data.length).order(ByteOrder.LITTLE_ENDIAN);
        bb.putInt(command).putInt(arg0).putInt(arg1).putInt(data.length).putInt(checksum(data)).putInt(~command);
        bb.put(data);
        return bb.array();
    }

    @Override
    public String toString() {
        return name(command) + "(" + arg0 + ", " + arg1 + ", " + data.length + " bytes)";
    }

    static int checksum(byte[] data) {
        int sum = 0;
        for (byte b : data) sum += b & 0xff;
        return sum;
    }

    static String name(int cmd) {
        char[] c = new char[4];
        for (int i = 0; i < 4; i++) {
            c[i] = (char) ((cmd >>> (8 * i)) & 0xff);
            if (c[i] < 'A' || c[i] > 'Z') return String.format(Locale.ROOT, "0x%08x", cmd);
        }
        return new String(c);
    }

    static AdbMessage read(DataInputStream input) throws IOException {
        return read(input, MAX_PAYLOAD, false);
    }

    /** 读一个包；在包头之前遇到流结束返回 null，格式不对抛 IOException。 */
    static AdbMessage read(DataInputStream input, int maxData, boolean verifyChecksum) throws IOException {
        byte[] header = new byte[HEADER_SIZE];
        try {
            input.readFully(header);
        } catch (EOFException e) {
            return null;
        }
        ByteBuffer bb = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN);
        int cmd = bb.getInt();
        int a0 = bb.getInt();
        int a1 = bb.getInt();
        int len = bb.getInt();
        int sum = bb.getInt();
        int magic = bb.getInt();
        if (magic != ~cmd) throw new IOException("bad adb packet magic for " + name(cmd));
        if (len < 0 || len > maxData) throw new IOException("adb packet too large: " + len);
        byte[] data = EMPTY;
        if (len > 0) {
            data = new byte[len];
            input.readFully(data);
        }
        if (verifyChecksum && checksum(data) != sum) throw new IOException("bad adb packet checksum");
        return new AdbMessage(cmd, a0, a1, data);
    }
}
