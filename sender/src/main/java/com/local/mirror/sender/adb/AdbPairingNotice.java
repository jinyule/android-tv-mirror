/*
 * 改写自 Mika（https://github.com/wangzan101/Mika）app/src/main/java/com/wangzan101/mika/cap/phone/setup/PairingNotifier.kt@c1d5ff108，Kotlin→Java。
 * 删去/改动：只取其中的 PairingNotice 模型和再提醒间隔（REALERT_MS、realertAfter）；删去按引擎状态推算通知的 of/follow、
 * 无障碍读码的 delayBefore；P1 起改成镜投规格的 N1–N9（IMPL-SPEC §12.10.5），由配对会话推出，文案在 CopyPairNotif。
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

import com.local.mirror.sender.CopyPairNotif;

import java.util.Objects;

/**
 * 配对通知此刻该显示什么（IMPL-SPEC §12.10.5 的 N1–N9；纯逻辑，JVM 单测见 AdbPairingNoticeTest）。
 * 由 {@link #of(AdbPairingSession)} 从会话推出，{@link AdbPairingNotifier} 照着发。
 */
public final class AdbPairingNotice {
    public enum Kind {
        /** 会话开始、还没找到弹框：静静放进通知栏（单独分组、不响不弹）。 */
        N1_QUIET,
        /** 找到了本机的配对弹框：响、弹横幅，没人填 8、20、40 秒再提醒。 */
        N2_FOUND,
        /** P1 填的不是 6 位数字：不响。 */
        N3_BAD_FORMAT,
        /** P2 码不对或已失效（以及「这次没配上」）：响一次。 */
        N4_BAD_CODE,
        /** P3 填了码但没找到弹框：响一次。 */
        N5_NO_WINDOW,
        /** N5 变体（P3 锁屏）：锁过屏、弹框被系统关了。填码后才知道的响一次；锁屏当时改的不响。 */
        N5_LOCKED,
        /** 正在配对：不响。 */
        N6_WORKING,
        /** 配对好了，正在准备镜投助手：不响。 */
        N7_PREPARING,
        /** 镜投助手就绪：不响，8 秒后自动撤掉。 */
        N8_DONE,
        /** 配对好了但助手没起来 / 要回镜投处理：响一次。 */
        N9_PROBLEM
    }

    /** 填码通知弹出后没人填，依次隔这么久再弹一次；最多 {@link #MAX_REALERTS} 次，不刷屏。 */
    static final long[] REALERT_MS = {8_000L, 20_000L, 40_000L};
    public static final int MAX_REALERTS = REALERT_MS.length;
    /** N8 显示多久后撤掉。 */
    public static final long DONE_TIMEOUT_MS = 8_000L;
    /** N7 最多挂这么久：镜投被冻住、引擎结果迟迟不来时也不会一直挂着（最长准备约 2 分钟，留余量）。 */
    public static final long PREPARING_TIMEOUT_MS = 3 * 60_000L;

    public final Kind kind;
    /** 随填码带给 receiver 的配对端口（N2，或码错后保留的那个）；没有为 null。 */
    public final Integer port;
    /** 标题下面那行用的是「已找到」版本还是「静静备好」版本（N3–N5 标题「不变」：跟着找没找到弹框走）。 */
    public final boolean found;

    AdbPairingNotice(Kind kind, Integer port, boolean found) {
        this.kind = kind;
        this.port = port;
        this.found = found;
    }

    public static AdbPairingNotice of(Kind kind) {
        return new AdbPairingNotice(kind, null, false);
    }

    /**
     * 会话 → 通知；null = 撤掉通知（没有会话、会话因失败结束、用户点了「不配了」）。
     * 会话因失败结束时不留通知：P4 / P6 的说明在页面上（V45），用户回到镜投就看到。
     */
    public static AdbPairingNotice of(AdbPairingSession s) {
        if (s == null) return null;
        boolean found = s.phase == AdbPairingSession.Phase.FOUND;
        switch (s.phase) {
            case WAITING:
            case FOUND: {
                Kind k;
                if (s.failure == null || s.failure == AdbPairingFailure.NOTIF_LOW) k = found ? Kind.N2_FOUND : Kind.N1_QUIET;
                else if (s.failure == AdbPairingFailure.BAD_FORMAT) k = Kind.N3_BAD_FORMAT;
                else if (s.failure == AdbPairingFailure.NO_WINDOW) k = Kind.N5_NO_WINDOW;
                else if (s.failure == AdbPairingFailure.SCREEN_LOCKED) k = Kind.N5_LOCKED;
                else k = Kind.N4_BAD_CODE;
                return new AdbPairingNotice(k, s.port, found);
            }
            case PAIRING:
                return of(Kind.N6_WORKING);
            case PREPARING:
                return of(Kind.N7_PREPARING);
            case DONE:
                return of(Kind.N8_DONE);
            case PROBLEM:
                return of(Kind.N9_PROBLEM);
            case FAILED:
            case IDLE:
            default:
                return null;
        }
    }

    /** 带填码输入框（和「不配了」按钮）。 */
    public boolean hasInput() {
        return kind == Kind.N1_QUIET || kind == Kind.N2_FOUND || kind == Kind.N3_BAD_FORMAT || kind == Kind.N4_BAD_CODE
                || kind == Kind.N5_NO_WINDOW || kind == Kind.N5_LOCKED;
    }

    /** 发出时响不响、弹不弹（§12.10.5「响不响」列）。 */
    public boolean alerts() {
        return kind == Kind.N2_FOUND || kind == Kind.N4_BAD_CODE || kind == Kind.N5_NO_WINDOW || kind == Kind.N5_LOCKED
                || kind == Kind.N9_PROBLEM;
    }

    /** 常驻（用户划不掉）：会话里的那几条。 */
    public boolean ongoing() {
        return hasInput() || kind == Kind.N6_WORKING || kind == Kind.N7_PREPARING;
    }

    /** 到点自动撤掉（毫秒）；不撤为 0。填码通知最多挂一个窗口，镜投被杀了也不会一直挂着。 */
    public long timeoutMs() {
        if (hasInput()) return AdbPairingSession.WINDOW_MS;
        if (kind == Kind.N8_DONE) return DONE_TIMEOUT_MS;
        if (kind == Kind.N7_PREPARING || kind == Kind.N6_WORKING) return PREPARING_TIMEOUT_MS;
        return 0;
    }

    public String title() {
        switch (kind) {
            case N1_QUIET:
                return CopyPairNotif.N_PAIR_QUIET_TITLE;
            case N2_FOUND:
                return CopyPairNotif.N_PAIR_FOUND_TITLE;
            case N3_BAD_FORMAT:
            case N4_BAD_CODE:
            case N5_NO_WINDOW:
            case N5_LOCKED:
                return found ? CopyPairNotif.N_PAIR_FOUND_TITLE : CopyPairNotif.N_PAIR_QUIET_TITLE;
            case N6_WORKING:
                return CopyPairNotif.N_PAIR_WORKING;
            case N7_PREPARING:
                return CopyPairNotif.N_PAIR_PREPARING;
            case N8_DONE:
                return CopyPairNotif.N_PAIR_DONE_TITLE;
            case N9_PROBLEM:
            default:
                return CopyPairNotif.N_PAIR_PROBLEM_TITLE;
        }
    }

    /** 正文；N6、N7 没有正文（null）。 */
    public String text() {
        switch (kind) {
            case N1_QUIET:
                return CopyPairNotif.N_PAIR_QUIET_TEXT;
            case N2_FOUND:
                return CopyPairNotif.N_PAIR_FOUND_TEXT;
            case N3_BAD_FORMAT:
                return CopyPairNotif.N_PAIR_BAD_FORMAT;
            case N4_BAD_CODE:
                return CopyPairNotif.N_PAIR_BAD_CODE;
            case N5_NO_WINDOW:
                return CopyPairNotif.N_PAIR_NO_WINDOW;
            case N5_LOCKED:
                return CopyPairNotif.N_PAIR_LOCKED;
            case N8_DONE:
                return CopyPairNotif.N_PAIR_DONE_TEXT;
            case N9_PROBLEM:
                return CopyPairNotif.N_PAIR_PROBLEM_TEXT;
            case N6_WORKING:
            case N7_PREPARING:
            default:
                return null;
        }
    }

    /**
     * 已经再提醒过 {@code sent} 次，下一次隔多久（毫秒）；null 表示不再提醒。
     * 只对 N2（找到了弹框、会响的那条）再提醒；别的都不再提醒。
     */
    public static Long realertAfter(AdbPairingNotice notice, int sent) {
        if (notice == null || notice.kind != Kind.N2_FOUND) return null;
        if (sent < 0 || sent >= REALERT_MS.length) return null;
        return REALERT_MS[sent];
    }

    /** 日志里用的（不含任何秘密）。 */
    public String describe() {
        return kind + (port != null ? "（端口 " + port + "）" : "");
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof AdbPairingNotice)) return false;
        AdbPairingNotice n = (AdbPairingNotice) o;
        return kind == n.kind && found == n.found && Objects.equals(port, n.port);
    }

    @Override
    public int hashCode() {
        return Objects.hash(kind, port, found);
    }

    @Override
    public String toString() {
        return describe();
    }
}
