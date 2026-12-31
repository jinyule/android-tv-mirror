package com.jinyule.mirror.sender;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.sender.VdBuiltinUi.Builder;
import com.jinyule.mirror.sender.VdBuiltinUi.Helper;
import com.jinyule.mirror.sender.VdBuiltinUi.Notif;
import com.jinyule.mirror.sender.VdBuiltinUi.Pair;
import com.jinyule.mirror.sender.VdSetupFlow.Flow;
import com.jinyule.mirror.sender.vd.VdRoute.Wd;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Android 12+ 内置路径的 debug 夹具（IMPL-SPEC §12.10.11、开发能力 #30）：{@code --es vd_state Vxx --es vd_reason <变体>}。
 * 只在 debug 构建里由 {@link TestExtras#vdCase} 放行。原型条件：Android 14、内置助手、选的是「哔哩哔哩」。
 */
final class VdSetupFixtures {
    private VdSetupFixtures() {}

    static final class Fixture {
        final VdBuiltinUi.Fake engine;
        final VdBuiltinUi.Sys sys;
        /** 打开哪一整页；null = 停在首页（或面板）。 */
        final Flow open;
        int sdk = 34;
        boolean options, manual, wdAck, fromStart, prepTarget, shizukuWasReady, shizukuInstalled;
        /** 能显示二维码的电视（空 = 没找到，第 3 步是配对码版）。 */
        List<VdBuiltinUi.QrTv> qrTvs = Collections.emptyList();
        /** 倒计时用的固定时刻（elapsedRealtime）。 */
        long clock = QR_CLOCK;
        /** V68：打开选电视面板。 */
        boolean qrPick;
        /** V41 qr_back：用户点过「用配对码」。 */
        boolean codeChosen;
        /** V67：画中画小窗。 */
        boolean pip;

        Fixture(VdBuiltinUi.State state, VdBuiltinUi.Sys sys, Flow open) {
            this.engine = new VdBuiltinUi.Fake(state);
            this.sys = sys;
            this.open = open;
        }
    }

    /** V24 的内部变体：给 V59 夹具当首页背景（不进 reasons 表，单独由 {@link VdHelperFixture} 用）。 */
    static final String HELPER_LOST = "helper_lost";

    /** 测试和截图共用的变体表，空串表示默认变体。 */
    static String[] reasons(TestExtras.VdCase c) {
        switch (c) {
            case V38: return new String[] {"", "wifi", "repair", "dev", "failed"};
            case V39: return new String[] {"", "shizuku"};
            case V40: return new String[] {"", "nowifi", "unread"};
            case V45: return new String[] {"", "window", "locked", "timeout", "nowifi", "unknown"};
            case V46: return new String[] {"", "off", "low", "qr", "qr_off"};
            case V47: return new String[] {"", "port"};
            case V48: return new String[] {"", "retry", "confirm"};
            case V49: return new String[] {"", "stopped", "home"};
            case V50: return new String[] {"", "na"};
            case V52: return new String[] {"", "key", "qr"};
            case V41: return new String[] {"", "qr_back"};
            case V62: return new String[] {"", "multi", "repair"};
            case V64: return new String[] {"", "locked", "foreign", "stuck"};
            case V66: return new String[] {"", "failed", "hijack", "tvclosed", "tvlost", "nowifi", "tvoff", "tvold", "tvbusy"};
            case V67: return new String[] {"", "full", "working", "done", "failed"};
            case V10: return new String[] {"", "repair", "refused"};
            case V02: return new String[] {"nowd"};
            default: return new String[] {""};
        }
    }

    /** 二维码夹具的固定时刻和到点（还剩 2:41；显示期 5 分钟，用户 12-19 拍板）。 */
    static final long QR_CLOCK = 10_000_000L;
    static final long QR_LEFT_MS = 161_000L;

    private static final VdBuiltinUi.Sys GOOD = new VdBuiltinUi.Sys(true, true, Wd.ON);
    private static final VdBuiltinUi.Sys NO_DEV = new VdBuiltinUi.Sys(true, false, Wd.OFF);
    private static final VdBuiltinUi.Sys NO_WIFI = new VdBuiltinUi.Sys(false, true, Wd.OFF);
    private static final VdBuiltinUi.Sys WD_OFF = new VdBuiltinUi.Sys(true, true, Wd.OFF);

    private static Builder paired() { return new Builder().paired(true); }

    /** null = 这个状态用原来的 Shizuku 夹具。 */
    static Fixture of(TestExtras.VdCase c, String reason) {
        String r = reason == null ? "" : reason.trim().toLowerCase(Locale.ROOT);
        Fixture f = switch (c) {
            case V01 -> new Fixture(new Builder().build(), NO_DEV, null);
            case V02 -> r.equals("nowd") ? new Fixture(new Builder().noWd(true).build(), GOOD, null) : null;
            case V10 -> new Fixture(paired().helper(Helper.READY).autoRefused(r.equals("refused")).build(),
                    GOOD, r.equals("repair") ? Flow.REPAIR : Flow.SETUP);
            // V59 的首页背景：助手在投屏中退出。默认 V24 仍走原 Shizuku 路径。
            case V24 -> r.equals(HELPER_LOST) ? new Fixture(paired().build(), GOOD, null) : null;
            case V37 -> new Fixture(paired().helper(Helper.PREPARING).build(), GOOD, null);
            case V38 -> switch (r) {
                case "wifi" -> new Fixture(paired().build(), NO_WIFI, null);
                case "repair" -> new Fixture(paired().revoked(true).build(), GOOD, null);
                case "dev" -> new Fixture(paired().build(), NO_DEV, null);
                case "failed" -> new Fixture(paired().helper(Helper.FAILED).build(), GOOD, null);
                default -> new Fixture(paired().autoOn(false).build(), WD_OFF, null);
            };
            case V39 -> new Fixture(new Builder().build(), NO_DEV, Flow.SETUP);
            case V40 -> new Fixture(new Builder().build(), switch (r) {
                case "nowifi" -> NO_WIFI;
                case "unread" -> new VdBuiltinUi.Sys(true, true, Wd.UNKNOWN);
                default -> WD_OFF;
            }, Flow.SETUP);
            case V41 -> pairing(Pair.NONE, Notif.OK);
            case V42 -> pairing(Pair.WAITING, Notif.OK);
            case V43 -> pairing(Pair.FOUND, Notif.OK);
            case V44 -> pairing(Pair.WORKING, Notif.OK);
            case V45 -> pairing(switch (r) {
                case "window" -> Pair.ERR_WINDOW;
                case "locked" -> Pair.ERR_LOCKED;
                case "timeout" -> Pair.ERR_TIMEOUT;
                case "nowifi" -> Pair.ERR_NOWIFI;
                case "unknown" -> Pair.ERR_UNKNOWN;
                default -> Pair.ERR_CODE;
            }, Notif.OK);
            case V46 -> switch (r) {
                case "off" -> pairing(Pair.NONE, Notif.OFF);
                case "qr" -> qr(new Builder().notif(Notif.PERM), false);
                case "qr_off" -> qr(new Builder().notif(Notif.OFF), false);
                case "low" -> pairing(Pair.NONE, Notif.LOW);
                default -> pairing(Pair.NONE, Notif.PERM);
            };
            case V47 -> new Fixture(new Builder().pair(r.equals("port") ? Pair.ERR_WINDOW : Pair.WAITING)
                    .askPort(r.equals("port")).build(), GOOD, Flow.SETUP);
            case V48 -> new Fixture(paired().helper(r.equals("confirm") ? Helper.CONFIRMING : Helper.PREPARING)
                    .attempt(r.equals("retry") ? 3 : 1).build(), GOOD, Flow.SETUP);
            case V49 -> new Fixture(paired().helper(r.equals("stopped") ? Helper.FAILED_STOPPED : Helper.FAILED)
                    .build(), GOOD, r.equals("home") ? Flow.FAILED : Flow.SETUP);
            case V50 -> new Fixture(paired().notAllowed(r.equals("na")).autoOn(r.equals("na")).build(), WD_OFF, Flow.WIRELESS);
            case V51 -> new Fixture(paired().hotspot(true).build(), NO_WIFI, Flow.WIFI);
            case V52 -> r.equals("qr") ? repairQr()
                    : new Fixture(paired().revoked(!r.equals("key")).keyBad(r.equals("key")).build(), GOOD, Flow.REPAIR);
            case V53 -> new Fixture(paired().build(), NO_DEV, Flow.DEV);
            case V62 -> r.equals("repair") ? repairQr() : qr(new Builder(), r.equals("multi"));
            case V63 -> qr(qrState(Pair.TV_PENDING), false);
            case V64 -> qr(qrState(Pair.QR_WAITING).qrLocked(r.equals("locked")).qrForeign(r.equals("foreign"))
                    .qrKicks(r.equals("stuck") ? 3 : 0), false);
            case V65 -> qr(qrState(Pair.QR_WORKING), false);
            case V66 -> qr(qrState(switch (r) {
                case "failed" -> Pair.ERR_QR_FAILED;
                case "hijack" -> Pair.ERR_QR_HIJACK;
                case "tvclosed" -> Pair.ERR_QR_TVCLOSED;
                case "tvlost" -> Pair.ERR_QR_TVLOST;
                case "nowifi" -> Pair.ERR_QR_NOWIFI;
                case "tvoff" -> Pair.ERR_QR_TVOFF;
                case "tvold" -> Pair.ERR_QR_TVOLD;
                case "tvbusy" -> Pair.ERR_QR_TVBUSY;
                default -> Pair.ERR_QR_TIMEOUT;
            }).qrDeadline(0), false);
            case V67 -> qr(switch (r) {
                case "working" -> qrState(Pair.QR_WORKING);
                case "done" -> paired().helper(Helper.PREPARING).justPaired(true);
                case "failed" -> qrState(Pair.ERR_QR_FAILED).qrDeadline(0);
                // 刚进小窗的第一帧还剩 5:00
                case "full" -> qrState(Pair.QR_WAITING).qrDeadline(QR_CLOCK + Protocol.PAIR_QR_TTL_MS);
                default -> qrState(Pair.QR_WAITING);
            }, false);
            case V68 -> qr(new Builder(), true);
            default -> null;
        };
        if (f == null) return null;
        // 展示层动作单列，避免为同一份引擎状态重新构造夹具。
        switch (c) {
            case V01, V02 -> f.options = true;
            case V39 -> f.shizukuWasReady = r.equals("shizuku");
            case V41 -> {
                f.codeChosen = r.equals("qr_back");
                if (f.codeChosen) f.qrTvs = Collections.singletonList(TestExtras.QR_TV);
            }
            case V47 -> f.manual = true;
            case V49 -> f.fromStart = r.equals("home");
            case V67 -> f.pip = true;
            case V68 -> f.qrPick = true;
        }
        return f;
    }

    /** 二维码会话中的状态：在「示例电视」上，还剩 2:41。 */
    private static Builder qrState(Pair p) {
        return new Builder().pair(p).qrTv(TestExtras.QR_TV.name).qrDeadline(QR_CLOCK + QR_LEFT_MS);
    }

    /** 二维码版第 3 步当前；{@code multi}：有两台能显示二维码的电视（出现「换一台」）。 */
    private static Fixture qr(Builder b, boolean multi) {
        VdBuiltinUi.Sys sys = b.pair == Pair.ERR_QR_NOWIFI ? new VdBuiltinUi.Sys(false, true, Wd.ON) : GOOD;
        Fixture f = new Fixture(b.build(), sys, Flow.SETUP);
        f.shizukuInstalled = true;
        f.qrTvs = multi ? Arrays.asList(TestExtras.QR_TV, TestExtras.QR_TV2) : Collections.singletonList(TestExtras.QR_TV);
        return f;
    }

    /** 同一个二维码夹具放进 V52 重新配对页（配对失效了）。 */
    private static Fixture repairQr() {
        Fixture f = new Fixture(paired().revoked(true).build(), GOOD, Flow.REPAIR);
        f.qrTvs = Collections.singletonList(TestExtras.QR_TV);
        return f;
    }

    /** 第 3 步当前（开发者选项、无线调试都好、没配对）；装了 Shizuku（「遇到问题？」里多一条）。 */
    private static Fixture pairing(Pair pair, Notif notif) {
        Fixture f = new Fixture(new Builder().pair(pair).notif(notif).build(), GOOD, Flow.SETUP);
        f.shizukuInstalled = true;
        return f;
    }
}
