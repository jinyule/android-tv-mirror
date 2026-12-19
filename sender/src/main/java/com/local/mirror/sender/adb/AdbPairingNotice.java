/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）app/src/main/java/com/wangzan101/mika/cap/phone/setup/PairingNotifier.kt@c1d5ff108，Kotlin→Java。
 * 删去/改动：只取其中的 PairingNotice 模型和再提醒间隔（REALERT_MS、realertAfter）；删去按引擎状态推算通知的 of/follow、
 * 无障碍读码的 delayBefore；文案从 Mika 的 values-zh/strings_phone.xml（phone_notify_*）改写成镜投的说法，放在这里。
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

import java.util.Objects;

/**
 * 配对通知此刻该显示什么（纯逻辑，JVM 单测见 AdbPairingNoticeTest）。
 * 四种：{@link EnterCode}（带输入框）、{@link #WORKING}（正在配对）、{@link #DONE}（配好了）、{@link Problem}（回镜投看）。
 */
public abstract class AdbPairingNotice {
    // —— 文案：大白话，不出现 adb、端口、shell ——
    public static final String CHANNEL_NAME = "配对码输入";
    public static final String CHANNEL_DESCRIPTION = "打开无线调试配对时，在这里填配对码";
    public static final String ENTER_TITLE = "输入配对码";
    public static final String ENTER_TEXT = "把屏幕上的 6 位数字填在这里，不用离开配对窗口";
    public static final String INPUT_LABEL = "6 位数字";
    public static final String ACTION = "填配对码";
    public static final String WINDOW_FOUND = "已找到配对窗口";
    public static final String WORKING_TITLE = "正在配对…";
    public static final String DONE_TITLE = "配对成功";
    public static final String DONE_TEXT = "设置好了，可以回到镜投了";
    public static final String PROBLEM_TEXT = "回到镜投查看怎么处理";
    /** 填的不是 6 位数字。 */
    public static final String CODE_INVALID = "要填 6 位数字，再填一次";
    /** 配对码不对（对方明确答复了码错）。 */
    public static final String WRONG_CODE = "配对码不对，请看清后重填";
    /** 候选端口都连不上，再找也没找到。 */
    public static final String WINDOW_NOT_FOUND = "没找到配对窗口，请重新点「使用配对码配对设备」";
    /** 连上了但没配成（握手失败、对方中途断开等）。 */
    public static final String PAIR_FAILED = "配对没成功：在配对窗口重新点「使用配对码配对设备」拿新的码，再填一次";
    /** 系统低于 Android 12。 */
    public static final String NEED_ANDROID_12 = "需要 Android 12 或更高版本";
    /** 配对用的钥匙准备不出来。 */
    public static final String KEY_FAILED = "没能准备配对用的钥匙";

    /** 填码通知弹出后没人填，依次隔这么久再弹一次；最多 {@link #MAX_REALERTS} 次，不刷屏。 */
    static final long[] REALERT_MS = {8_000L, 20_000L, 40_000L};
    public static final int MAX_REALERTS = REALERT_MS.length;

    public static final AdbPairingNotice WORKING = new Simple("Working");
    public static final AdbPairingNotice DONE = new Simple("Done");

    AdbPairingNotice() {
    }

    /** 日志里用的类型名（不含任何秘密）。 */
    public abstract String kind();

    /**
     * 已经再提醒过 {@code sent} 次，下一次隔多久（毫秒）；null 表示不再提醒。
     * 只对会弹出的 {@link EnterCode} 再提醒；静默备好的那个、正在配对、配好了、出问题都不再提醒。
     */
    public static Long realertAfter(AdbPairingNotice notice, int sent) {
        if (!(notice instanceof EnterCode) || ((EnterCode) notice).quiet) return null;
        if (sent < 0 || sent >= REALERT_MS.length) return null;
        return REALERT_MS[sent];
    }

    /** 带输入框的「输入配对码」。 */
    public static EnterCode enterCode(Integer port, String error, boolean quiet) {
        return new EnterCode(port, error, quiet);
    }

    /**
     * 带输入框的「输入配对码」；{@link #error} 是上一次没成功的原因和怎么办，输入框照样留着。
     * {@link #quiet} 为真时只放进通知栏、不响不弹：还没找到配对窗口时先备好（系统可能在用户切到系统设置后冻结镜投，
     * 等找到窗口再发就发不出去了，用户下拉通知栏要能找到它）。
     */
    public static final class EnterCode extends AdbPairingNotice {
        /** 已找到的配对端口，还没找到为 null；随填码一起带给 receiver。 */
        public final Integer port;
        public final String error;
        public final boolean quiet;

        public EnterCode(Integer port, String error, boolean quiet) {
            this.port = port;
            this.error = error;
            this.quiet = quiet;
        }

        /** 通知正文：有错误时显示错误，否则是填码说明。 */
        public String text() {
            return error != null ? error : ENTER_TEXT;
        }

        @Override
        public String kind() {
            return "EnterCode(" + (port != null ? "端口 " + port : "未找到端口") + (error != null ? "，带提示" : "")
                    + (quiet ? "，静默" : "") + ")";
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof EnterCode)) return false;
            EnterCode e = (EnterCode) o;
            return quiet == e.quiet && Objects.equals(port, e.port) && Objects.equals(error, e.error);
        }

        @Override
        public int hashCode() {
            return Objects.hash(port, error, quiet);
        }

        @Override
        public String toString() {
            return kind();
        }
    }

    /** 配对阶段之外的问题：回镜投看怎么处理。 */
    public static final class Problem extends AdbPairingNotice {
        public final String title;

        public Problem(String title) {
            this.title = title;
        }

        @Override
        public String kind() {
            return "Problem(" + title + ")";
        }

        @Override
        public boolean equals(Object o) {
            return this == o || (o instanceof Problem && Objects.equals(title, ((Problem) o).title));
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(title);
        }

        @Override
        public String toString() {
            return kind();
        }
    }

    /** Working / Done 这种不带参数的，用单例。 */
    private static final class Simple extends AdbPairingNotice {
        private final String name;

        Simple(String name) {
            this.name = name;
        }

        @Override
        public String kind() {
            return name;
        }

        @Override
        public String toString() {
            return name;
        }
    }
}
