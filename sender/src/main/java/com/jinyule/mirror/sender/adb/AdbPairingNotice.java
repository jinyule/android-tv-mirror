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
package com.jinyule.mirror.sender.adb;

import static com.jinyule.mirror.sender.CopyPairNotif.*;
import static com.jinyule.mirror.sender.adb.AdbPairingNotice.Kind.*;

import com.jinyule.mirror.sender.adb.AdbPairingSession.Phase;

import java.util.Objects;

/** 通知规格（IMPL-SPEC §12.10.5、DESIGN-qr-pairing §3.5）。系统调用只在 Notifier 中执行。 */
public final class AdbPairingNotice {
    // N3–N5 沿用原先的标题，N6/N7 只有进度和标题。
    public enum Kind {
        N1_QUIET(N_PAIR_QUIET_TITLE, N_PAIR_QUIET_TEXT),
        N2_FOUND(N_PAIR_FOUND_TITLE, N_PAIR_FOUND_TEXT),
        N3_BAD_FORMAT(null, N_PAIR_BAD_FORMAT),
        N4_BAD_CODE(null, N_PAIR_BAD_CODE),
        N5_NO_WINDOW(null, N_PAIR_NO_WINDOW),
        N5_LOCKED(null, N_PAIR_LOCKED),
        N6_WORKING(N_PAIR_WORKING, null),
        N7_PREPARING(N_PAIR_PREPARING, null),
        N8_DONE(N_PAIR_DONE_TITLE, N_PAIR_DONE_TEXT),
        N9_PROBLEM(N_PAIR_PROBLEM_TITLE, N_PAIR_PROBLEM_TEXT),
        N11_QR(N_PAIR_QR_TITLE, N_PAIR_QR_TEXT),
        N11_QR_RETRY(N_PAIR_QR_TITLE, N_PAIR_QR_RETRY),
        N11_QR_LOCKED(N_PAIR_QR_TITLE, N_PAIR_QR_LOCKED),
        N12_QR_FAILED(N_PAIR_QR_FAILED_TITLE, N_PAIR_QR_FAILED_TEXT),
        N12_QR_HIJACK(N_PAIR_QR_HIJACK_TITLE, N_PAIR_QR_HIJACK_TEXT);

        private final String title, text;

        Kind(String title, String text) {
            this.title = title;
            this.text = text;
        }
    }

    static final long[] REALERT_MS = {8_000L, 20_000L, 40_000L};
    public static final int MAX_REALERTS = REALERT_MS.length;
    public static final long DONE_TIMEOUT_MS = 8_000L;
    public static final long PREPARING_TIMEOUT_MS = 3 * 60_000L;
    public static final long QR_FAILED_TIMEOUT_MS = 10 * 60_000L;

    public final Kind kind;
    /** 随填码带给 receiver 的配对端口（N2，或码错后保留的那个）；没有为 null。 */
    public final Integer port;
    public final boolean found;

    AdbPairingNotice(Kind kind, Integer port, boolean found) {
        this.kind = kind;
        this.port = port;
        this.found = found;
    }

    public static AdbPairingNotice of(Kind kind) { return new AdbPairingNotice(kind, null, false); }

    /** null 表示撤通知。两种模式共用配对中和助手阶段，QR 只有扫后失败才留下 N12。 */
    public static AdbPairingNotice of(AdbPairingSession s) {
        if (s == null) return null;
        return switch (s.phase) {
            case WAITING, FOUND -> s.isQr() ? qrWaiting(s) : codeInput(s);
            case PAIRING -> of(N6_WORKING);
            case PREPARING -> of(N7_PREPARING);
            case DONE -> of(N8_DONE);
            case PROBLEM -> of(N9_PROBLEM);
            case FAILED -> {
                if (s.isQr() && s.failure == AdbPairingFailure.QR_HIJACK) yield of(N12_QR_HIJACK);
                if (s.isQr() && s.failure == AdbPairingFailure.QR_FAILED) yield of(N12_QR_FAILED);
                yield null;
            }
            case TV_PENDING, IDLE -> null;
        };
    }

    private static AdbPairingNotice qrWaiting(AdbPairingSession s) {
        if (s.phase != Phase.WAITING) return null;
        if (s.locked) return of(N11_QR_LOCKED);
        return of(s.failure == AdbPairingFailure.QR_NOT_FOUND ? N11_QR_RETRY : N11_QR);
    }

    private static AdbPairingNotice codeInput(AdbPairingSession s) {
        boolean found = s.phase == Phase.FOUND;
        Kind k = s.failure == null || s.failure == AdbPairingFailure.NOTIF_LOW
                ? (found ? N2_FOUND : N1_QUIET) : switch (s.failure) {
                    case BAD_FORMAT -> N3_BAD_FORMAT;
                    case NO_WINDOW -> N5_NO_WINDOW;
                    case SCREEN_LOCKED -> N5_LOCKED;
                    default -> N4_BAD_CODE;
                };
        return new AdbPairingNotice(k, s.port, found);
    }

    /** 二维码等扫码那条（N11 三个变体）：点正文是广播「我已扫码」。 */
    public boolean isQrWaiting() { return kind == N11_QR || kind == N11_QR_RETRY || kind == N11_QR_LOCKED; }

    public boolean hasInput() {
        return kind == N1_QUIET || kind == N2_FOUND || kind == N3_BAD_FORMAT || kind == N4_BAD_CODE
                || kind == N5_NO_WINDOW || kind == N5_LOCKED;
    }

    public boolean alerts() {
        return kind == N2_FOUND || kind == N4_BAD_CODE || kind == N5_NO_WINDOW || kind == N5_LOCKED
                || kind == N9_PROBLEM || qrFailed();
    }

    boolean progress() { return kind == N6_WORKING || kind == N7_PREPARING; }
    private boolean qrFailed() { return kind == N12_QR_FAILED || kind == N12_QR_HIJACK; }
    boolean autoCancel() { return kind == N8_DONE || kind == N9_PROBLEM || qrFailed(); }
    public boolean ongoing() { return hasInput() || isQrWaiting() || progress(); }

    /** 上限。实际填码窗口会滑动，N11 与电视共用固定截止时刻。 */
    public long timeoutMs() {
        if (hasInput()) return AdbPairingSession.WINDOW_MS;
        if (isQrWaiting()) return com.jinyule.mirror.proto.Protocol.PAIR_QR_TTL_MAX_MS;
        if (qrFailed()) return QR_FAILED_TIMEOUT_MS;
        if (kind == N8_DONE) return DONE_TIMEOUT_MS;
        return progress() ? PREPARING_TIMEOUT_MS : 0;
    }

    public String title() {
        if (kind.title != null) return kind.title;
        return found ? N_PAIR_FOUND_TITLE : N_PAIR_QUIET_TITLE;
    }

    public String text() { return kind.text; }

    /** 只对 N2 再提醒，返回 null 时停止。 */
    public static Long realertAfter(AdbPairingNotice notice, int sent) {
        if (notice == null || notice.kind != N2_FOUND) return null;
        if (sent < 0 || sent >= REALERT_MS.length) return null;
        return REALERT_MS[sent];
    }

    public String describe() { return kind + (port != null ? "（端口 " + port + "）" : ""); }

    @Override public boolean equals(Object o) {
        if (this == o) return true;
        return o instanceof AdbPairingNotice n && kind == n.kind && found == n.found && Objects.equals(port, n.port);
    }

    @Override public int hashCode() { return Objects.hash(kind, port, found); }
    @Override public String toString() { return describe(); }
}
