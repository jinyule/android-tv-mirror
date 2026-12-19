package com.local.mirror.sender;

import com.local.mirror.sender.VdBuiltinUi.Helper;
import com.local.mirror.sender.VdBuiltinUi.Notif;
import com.local.mirror.sender.VdBuiltinUi.Pair;
import com.local.mirror.sender.VdSetupFlow.Flow;
import com.local.mirror.sender.vd.VdRoute.Wd;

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
            case V46: return new String[] {"", "off", "low"};
            case V47: return new String[] {"", "port"};
            case V48: return new String[] {"", "retry", "confirm"};
            case V49: return new String[] {"", "stopped", "home"};
            case V50: return new String[] {"", "na"};
            case V52: return new String[] {"", "key"};
            case V10: return new String[] {"", "repair", "refused"};
            case V02: return new String[] {"nowd"};
            default: return new String[] {""};
        }
    }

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
            case V41:
                return pairing(Pair.NONE, Notif.OK);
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

    /** 第 3 步当前（开发者选项、无线调试都好、没配对）；装了 Shizuku（「遇到问题？」里多一条）。 */
    private static Fixture pairing(Pair pair, Notif notif) {
        Fixture f = new Fixture(new VdBuiltinUi.Builder().pair(pair).notif(notif).build(), GOOD, Flow.SETUP);
        f.shizukuInstalled = true;
        return f;
    }
}
