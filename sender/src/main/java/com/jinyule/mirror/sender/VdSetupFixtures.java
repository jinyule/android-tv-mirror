package com.jinyule.mirror.sender;

import com.jinyule.mirror.sender.VdBuiltinUi.Helper;
import com.jinyule.mirror.sender.VdBuiltinUi.Notif;
import com.jinyule.mirror.sender.VdBuiltinUi.Pair;
import com.jinyule.mirror.sender.VdSetupFlow.Flow;
import com.jinyule.mirror.sender.vd.VdRoute.Wd;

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
        java.util.List<VdBuiltinUi.QrTv> qrTvs = java.util.Collections.emptyList();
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

    /** 每个变体名（单测逐个渲染、截图脚本照这个表拍）。第一个是默认变体，用空串表示。 */
    /** V24 的内部变体：给 V59 夹具当首页背景（不进 reasons 表，单独由 {@link VdHelperFixture} 用）。 */
    static final String HELPER_LOST = "helper_lost";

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

    private static VdBuiltinUi.Sys sys(boolean wifi, boolean dev, Wd wd) { return new VdBuiltinUi.Sys(wifi, dev, wd); }

    private static final VdBuiltinUi.Sys GOOD = sys(true, true, Wd.ON);

    /** 已配对的默认状态。 */
    private static VdBuiltinUi.Builder paired() { return new VdBuiltinUi.Builder().paired(true); }

    /** null = 这个状态是 Shizuku 那套（内置不可用），照旧走原来的夹具。 */
    static Fixture of(TestExtras.VdCase c, String reason) {
        String r = reason == null ? "" : reason.trim().toLowerCase(Locale.ROOT);
        Fixture f;
        switch (c) {
            case V01: {
                f = new Fixture(new VdBuiltinUi.Builder().build(), sys(true, false, Wd.OFF), null);
                f.options = true;
                return f;
            }
            case V02: {
                if (!r.equals("nowd")) return null;
                f = new Fixture(new VdBuiltinUi.Builder().noWd(true).build(), GOOD, null);
                f.options = true;
                return f;
            }
            case V37:
                return new Fixture(paired().helper(Helper.PREPARING).build(), GOOD, null);
            case V38:
                switch (r) {
                    case "wifi": return new Fixture(paired().build(), sys(false, true, Wd.OFF), null);
                    case "repair": return new Fixture(paired().revoked(true).build(), GOOD, null);
                    case "dev": return new Fixture(paired().build(), sys(true, false, Wd.OFF), null);
                    case "failed": return new Fixture(paired().helper(Helper.FAILED).build(), GOOD, null);
                    default: return new Fixture(paired().autoOn(false).build(), sys(true, true, Wd.OFF), null);
                }
            case V39: {
                f = new Fixture(new VdBuiltinUi.Builder().build(), sys(true, false, Wd.OFF), Flow.SETUP);
                f.shizukuWasReady = r.equals("shizuku");
                return f;
            }
            case V40:
                switch (r) {
                    case "nowifi": return new Fixture(new VdBuiltinUi.Builder().build(), sys(false, true, Wd.OFF), Flow.SETUP);
                    case "unread": return new Fixture(new VdBuiltinUi.Builder().build(), sys(true, true, Wd.UNKNOWN), Flow.SETUP);
                    default: return new Fixture(new VdBuiltinUi.Builder().build(), sys(true, true, Wd.OFF), Flow.SETUP);
                }
            case V41: {
                // 默认：没找到能显示二维码的电视（用户 12-19 拍板 Q4-A：配对码版下面一行「没找到… · 找电视」）
                f = pairing(Pair.NONE, Notif.OK);
                if (r.equals("qr_back")) {
                    f.qrTvs = java.util.Collections.singletonList(TestExtras.QR_TV);
                    f.codeChosen = true;
                }
                return f;
            }
            case V62: {
                f = qr(new VdBuiltinUi.Builder().pair(Pair.NONE), r.equals("multi"));
                if (r.equals("repair")) return repairQr(f);
                return f;
            }
            case V63:
                return qr(qrState(Pair.TV_PENDING), false);
            case V64:
                // stuck：点了 3 次「扫完二维码后点这里」还在等（协调者 12-19 裁定 4）
                return qr(qrState(Pair.QR_WAITING).qrLocked(r.equals("locked")).qrForeign(r.equals("foreign"))
                        .qrKicks(r.equals("stuck") ? 3 : 0), false);
            case V65:
                return qr(qrState(Pair.QR_WORKING), false);
            case V66: {
                Pair p;
                switch (r) {
                    case "failed": p = Pair.ERR_QR_FAILED; break;
                    case "hijack": p = Pair.ERR_QR_HIJACK; break;
                    case "tvclosed": p = Pair.ERR_QR_TVCLOSED; break;
                    case "tvlost": p = Pair.ERR_QR_TVLOST; break;
                    case "nowifi": p = Pair.ERR_QR_NOWIFI; break;
                    case "tvoff": p = Pair.ERR_QR_TVOFF; break;
                    case "tvold": p = Pair.ERR_QR_TVOLD; break;
                    case "tvbusy": p = Pair.ERR_QR_TVBUSY; break;
                    default: p = Pair.ERR_QR_TIMEOUT; break;
                }
                f = qr(qrState(p).qrDeadline(0), false);
                if (p == Pair.ERR_QR_NOWIFI) {
                    Fixture g = new Fixture(f.engine.state, sys(false, true, Wd.ON), Flow.SETUP);
                    g.shizukuInstalled = true;
                    g.qrTvs = f.qrTvs;
                    return g;
                }
                return f;
            }
            case V67: {
                VdBuiltinUi.Builder b;
                switch (r) {
                    case "working": b = qrState(Pair.QR_WORKING); break;
                    case "done": b = paired().helper(Helper.PREPARING).justPaired(true); break;
                    case "failed": b = qrState(Pair.ERR_QR_FAILED).qrDeadline(0); break;
                    // 刚进小窗的第一帧：还剩 5:00（协调者 12-19 裁定 3）
                    case "full": b = qrState(Pair.QR_WAITING).qrDeadline(QR_CLOCK + com.jinyule.mirror.proto.Protocol.PAIR_QR_TTL_MS); break;
                    default: b = qrState(Pair.QR_WAITING); break;
                }
                f = qr(b, false);
                f.pip = true;
                return f;
            }
            case V68: {
                f = qr(new VdBuiltinUi.Builder().pair(Pair.NONE), true);
                f.qrPick = true;
                return f;
            }
            case V42:
                return pairing(Pair.WAITING, Notif.OK);
            case V43:
                return pairing(Pair.FOUND, Notif.OK);
            case V44:
                return pairing(Pair.WORKING, Notif.OK);
            case V45:
                switch (r) {
                    case "window": return pairing(Pair.ERR_WINDOW, Notif.OK);
                    case "locked": return pairing(Pair.ERR_LOCKED, Notif.OK);
                    case "timeout": return pairing(Pair.ERR_TIMEOUT, Notif.OK);
                    case "nowifi": return pairing(Pair.ERR_NOWIFI, Notif.OK);
                    case "unknown": return pairing(Pair.ERR_UNKNOWN, Notif.OK);
                    default: return pairing(Pair.ERR_CODE, Notif.OK);
                }
            case V46:
                switch (r) {
                    case "off": return pairing(Pair.NONE, Notif.OFF);
                    // 二维码版的 V46（协调者 12-19 裁定 1）
                    case "qr": return qr(new VdBuiltinUi.Builder().pair(Pair.NONE).notif(Notif.PERM), false);
                    case "qr_off": return qr(new VdBuiltinUi.Builder().pair(Pair.NONE).notif(Notif.OFF), false);
                    case "low": return pairing(Pair.NONE, Notif.LOW);
                    default: return pairing(Pair.NONE, Notif.PERM);
                }
            case V47: {
                f = new Fixture(new VdBuiltinUi.Builder().pair(r.equals("port") ? Pair.ERR_WINDOW : Pair.WAITING)
                        .askPort(r.equals("port")).build(), GOOD, Flow.SETUP);
                f.manual = true;
                return f;
            }
            case V48:
                switch (r) {
                    case "retry": return new Fixture(paired().helper(Helper.PREPARING).attempt(3).build(), GOOD, Flow.SETUP);
                    case "confirm": return new Fixture(paired().helper(Helper.CONFIRMING).build(), GOOD, Flow.SETUP);
                    default: return new Fixture(paired().helper(Helper.PREPARING).build(), GOOD, Flow.SETUP);
                }
            case V49:
                switch (r) {
                    case "stopped": return new Fixture(paired().helper(Helper.FAILED_STOPPED).build(), GOOD, Flow.SETUP);
                    case "home": {
                        f = new Fixture(paired().helper(Helper.FAILED).build(), GOOD, Flow.FAILED);
                        f.fromStart = true;
                        return f;
                    }
                    default: return new Fixture(paired().helper(Helper.FAILED).build(), GOOD, Flow.SETUP);
                }
            case V50:
                if (r.equals("na")) return new Fixture(paired().notAllowed(true).build(), sys(true, true, Wd.OFF), Flow.WIRELESS);
                return new Fixture(paired().autoOn(false).build(), sys(true, true, Wd.OFF), Flow.WIRELESS);
            case V51:
                return new Fixture(paired().hotspot(Boolean.TRUE).build(), sys(false, true, Wd.OFF), Flow.WIFI);
            case V52:
                if (r.equals("qr")) return repairQr(qr(new VdBuiltinUi.Builder().pair(Pair.NONE), false));
                return new Fixture(paired().revoked(!r.equals("key")).keyBad(r.equals("key")).build(), GOOD, Flow.REPAIR);
            case V53:
                return new Fixture(paired().build(), sys(true, false, Wd.OFF), Flow.DEV);
            case V24:
                // V59（UI-B 夹具）的首页背景：经镜投助手投屏中途助手没了。不带这个变体时还是原来的 Shizuku 版 V24。
                // 集成时加：否则首页底部提示按 Shizuku 画成「Shizuku 没在运行，要先重新激活」
                if (!r.equals(HELPER_LOST)) return null;
                return new Fixture(paired().helper(Helper.IDLE).build(), GOOD, null);
            case V10:
                switch (r) {
                    case "repair": return new Fixture(paired().helper(Helper.READY).build(), GOOD, Flow.REPAIR);
                    case "refused": return new Fixture(paired().helper(Helper.READY).autoRefused(true).build(), GOOD, Flow.SETUP);
                    default: return new Fixture(paired().helper(Helper.READY).build(), GOOD, Flow.SETUP);
                }
            default:
                return null;
        }
    }

    /** 二维码会话中的状态：在「示例电视」上，还剩 2:41。 */
    private static VdBuiltinUi.Builder qrState(Pair p) {
        return new VdBuiltinUi.Builder().pair(p).qrTv(TestExtras.QR_TV.name).qrDeadline(QR_CLOCK + QR_LEFT_MS);
    }

    /** 二维码版第 3 步当前；{@code multi}：有两台能显示二维码的电视（出现「换一台」）。 */
    private static Fixture qr(VdBuiltinUi.Builder b, boolean multi) {
        Fixture f = new Fixture(b.build(), GOOD, Flow.SETUP);
        f.shizukuInstalled = true;
        f.qrTvs = multi ? java.util.Arrays.asList(TestExtras.QR_TV, TestExtras.QR_TV2)
                : java.util.Collections.singletonList(TestExtras.QR_TV);
        return f;
    }

    /** 同一个二维码夹具放进 V52 重新配对页（配对失效了）。 */
    private static Fixture repairQr(Fixture q) {
        Fixture f = new Fixture(q.engine.state.toBuilder().paired(true).revoked(true).build(), GOOD, Flow.REPAIR);
        f.qrTvs = q.qrTvs;
        return f;
    }

    /** 第 3 步当前（开发者选项、无线调试都好、没配对）；装了 Shizuku（「遇到问题？」里多一条）。 */
    private static Fixture pairing(Pair pair, Notif notif) {
        Fixture f = new Fixture(new VdBuiltinUi.Builder().pair(pair).notif(notif).build(), GOOD, Flow.SETUP);
        f.shizukuInstalled = true;
        return f;
    }
}
