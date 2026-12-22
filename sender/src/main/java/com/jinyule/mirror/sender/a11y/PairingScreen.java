/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）core/src/main/kotlin/com/wangzan101/mika/core/device/shell/PairingScreen.kt，
 * Kotlin→Java。删去/改动：「该不该配」只看有码、有端口（或已找到端口）、这个码没试过（助手状态由调用方判断）。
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
package com.jinyule.mirror.sender.a11y;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 从系统配对码弹框的全部文字里认出配对码和「IP:端口」。只看文字的样子，不靠控件 id、界面语言或布局：
 * 配对码是整段文字恰好 6 位数字（中间可以有空格）；端口取「IPv4:端口」或「[IPv6]:端口」冒号后的数字。
 * 同一窗口里出现两个不同的码或端口就当没读到，宁可退回让用户自己填。读到的码只交给配对，不写日志、不落地。
 */
public final class PairingScreen {
    private PairingScreen() {}

    private static final Pattern CODE = Pattern.compile("\\d{6}");
    private static final Pattern IPV4_PORT = Pattern.compile(
            "(?<![\\w.:])(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3})\\.(\\d{1,3}):(\\d{1,5})(?![\\w.:])");
    private static final Pattern IPV6_PORT = Pattern.compile(
            "\\[[0-9A-Fa-f]*:[0-9A-Fa-f:.]*(?:%[\\w.]+)?]:(\\d{1,5})(?![\\w.:])");

    /** 一个窗口里读到的；没读到或有歧义时对应项为 null。 */
    public static final class Reading {
        public final String code;
        public final Integer port;

        Reading(String code, Integer port) {
            this.code = code;
            this.port = port;
        }
    }

    public static Reading read(List<String> texts) {
        Set<String> codes = new LinkedHashSet<>();
        Set<Integer> ports = new LinkedHashSet<>();
        for (String t : texts) {
            if (t == null) continue;
            String compact = t.replaceAll("\\s", "");
            if (CODE.matcher(compact).matches()) codes.add(compact);
            ports(t, ports);
        }
        return new Reading(codes.size() == 1 ? codes.iterator().next() : null,
                ports.size() == 1 ? ports.iterator().next() : null);
    }

    private static void ports(String text, Set<Integer> out) {
        Matcher m = IPV4_PORT.matcher(text);
        while (m.find()) {
            boolean ok = true;
            for (int i = 1; i <= 4; i++) if (Integer.parseInt(m.group(i)) > 255) ok = false;
            if (ok) addPort(m.group(5), out);
        }
        Matcher v6 = IPV6_PORT.matcher(text);
        while (v6.find()) addPort(v6.group(1), out);
    }

    private static void addPort(String p, Set<Integer> out) {
        try {
            int v = Integer.parseInt(p);
            if (v >= 1 && v <= 65535) out.add(v);
        } catch (NumberFormatException ignored) {
            // 超长数字：不是端口
        }
    }

    /**
     * 该不该拿读到的码去配：有码、有端口（屏上读到，或已找到配对服务）、这个码没试过。码不对时同一个码不再试，
     * 等弹框换新码。返回要用的码，不该配返回 null。
     */
    public static String attempt(Reading r, boolean portFound, Set<String> tried) {
        if (r == null || r.code == null) return null;
        if (tried.contains(r.code)) return null;
        if (r.port == null && !portFound) return null;
        return r.code;
    }
}
