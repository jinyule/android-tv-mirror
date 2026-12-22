/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/shell/BuiltinShell.kt@c1d5ff108，Kotlin→Java。
 * 删去/改动：只取其中的 PairingCode（normalize、port），文件里的其他类型没搬；行为不变。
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

/** 用户填的配对码和端口的整理（纯逻辑，JVM 单测见 PairingCodeTest）。 */
public final class PairingCode {
    public static final int LENGTH = 6;

    /** 输入法可能打出的各种横线：半角、全角、连字号、不断行连字号、短横、长横。 */
    private static final String DASHES = "-－‐‑–—";

    private PairingCode() {
    }

    /**
     * 去掉空白（含全角空格）和横线，全角数字换成半角；结果恰好是 6 位 0–9 数字才返回，否则 null。
     * 例如「１２３ ４５６」「123-456」都得到 "123456"。
     */
    public static String normalize(String input) {
        if (input == null) return null;
        StringBuilder sb = new StringBuilder(input.length());
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (Character.isWhitespace(c) || Character.isSpaceChar(c) || DASHES.indexOf(c) >= 0) continue;
            if (c >= '０' && c <= '９') c = (char) ('0' + (c - '０'));
            sb.append(c);
        }
        if (sb.length() != LENGTH) return null;
        for (int i = 0; i < sb.length(); i++) {
            char c = sb.charAt(i);
            if (c < '0' || c > '9') return null;
        }
        return sb.toString();
    }

    /** 手动输入的端口：去掉首尾空白后是 1–65535 的整数才返回，否则 null。 */
    public static Integer port(String input) {
        if (input == null) return null;
        String s = input.trim();
        if (s.isEmpty() || s.length() > 5) return null;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') return null;
        }
        int p = Integer.parseInt(s);
        return p >= 1 && p <= 65535 ? p : null;
    }
}
