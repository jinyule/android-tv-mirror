package com.jinyule.mirror.sender.vd;

/**
 * 单独投走哪条路（IMPL-SPEC §12.10.2，开发能力 #20）。纯函数：输入全部由调用方给（系统版本、引擎状态、系统开关、
 * Shizuku 状态），每次回前台、引擎回调、网络回调、设置变化时重算。
 *
 * <p>顺序：不支持 → 镜投助手 → Shizuku（仅已授权）→ Android 11 / 内置不可用走原 Shizuku 流程 → 12+ 内置各支。
 */
public final class VdRoute {
    private VdRoute() {}

    public enum Route {
        /** Android 10 及以下（V02）。 */
        UNSUPPORTED,
        /** 这台手机没有「无线调试」（V02 变体）。 */
        NO_WIRELESS,
        /** 镜投助手就绪（V03）。 */
        READY_HELPER,
        /** Shizuku 在运行、版本够、已授权镜投（V03，静默）。 */
        READY_SHIZUKU,
        /** Android 11 或内置不可用的 ROM：原 Shizuku 流程（§12.3）。 */
        SHIZUKU_LEGACY,
        /** 没配对过：首次设置（V39–V49 → V10）。 */
        SETUP,
        /** 配对失效 / 钥匙读不出来：重新配对（V52）。 */
        REPAIR,
        /** 正在启动镜投助手（V37 / V48）。 */
        PREPARING,
        /** 不在 Wi‑Fi（V51）。 */
        NEED_WIFI,
        /** 开发者选项关了（V53）。 */
        NEED_DEV,
        /** 无线调试关着，能自动打开：写开后 → PREPARING。 */
        AUTO_ENABLE,
        /** 无线调试关着，要用户亲手打开（V50）。 */
        NEED_WIRELESS,
        /** 这一轮 5 次都没起来（V38 failed / V49）。 */
        LAUNCH_FAILED,
        /** 条件都满足，启动镜投助手 → PREPARING。 */
        LAUNCH;

        /** 能直接开始单独投。 */
        public boolean ready() { return this == READY_HELPER || this == READY_SHIZUKU; }

        /** 镜投正在 / 马上要自己准备（不要用户做什么，首页用 text2 不用琥珀色）。 */
        public boolean preparing() { return this == PREPARING || this == AUTO_ENABLE || this == LAUNCH; }

        /** 要用户做一步（首页 V38，琥珀色）。 */
        public boolean needsStep() {
            return this == NEED_WIRELESS || this == NEED_WIFI || this == REPAIR || this == NEED_DEV
                    || this == LAUNCH_FAILED;
        }

        /** Android 12+ 内置路径上的一支（SETUP 及以后），首页和面板用 §12.10 的新文案。 */
        public boolean builtin() { return ordinal() >= SETUP.ordinal(); }

        /** 选项不可用（置灰）。 */
        public boolean disabled() { return this == UNSUPPORTED || this == NO_WIRELESS; }
    }

    /** 无线调试开关：读不到（普通 App 没权限读、或厂商改了键）时是 {@link #UNKNOWN}。 */
    public enum Wd { ON, OFF, UNKNOWN }

    /** 选路的全部输入（§12.10.2「输入」表），用 {@link Builder} 造。 */
    public static final class Input {
        public final int sdk;
        public final boolean noWd, helper, shizuku, paired, keyBad, revoked, launching, launchFailed;
        public final boolean wifi, dev, autoOn, notAllowed, romBlocked;
        public final Wd wd;

        private Input(Builder b) {
            sdk = b.sdk;
            noWd = b.noWd;
            helper = b.helper;
            shizuku = b.shizuku;
            paired = b.paired;
            keyBad = b.keyBad;
            revoked = b.revoked;
            launching = b.launching;
            launchFailed = b.launchFailed;
            wifi = b.wifi;
            dev = b.dev;
            wd = b.wd == null ? Wd.UNKNOWN : b.wd;
            autoOn = b.autoOn;
            notAllowed = b.notAllowed;
            romBlocked = b.romBlocked;
        }

        public Builder toBuilder() {
            return new Builder().sdk(sdk).noWd(noWd).helper(helper).shizuku(shizuku).paired(paired).keyBad(keyBad)
                    .revoked(revoked).launching(launching).launchFailed(launchFailed).wifi(wifi).dev(dev).wd(wd)
                    .autoOn(autoOn).notAllowed(notAllowed).romBlocked(romBlocked);
        }

        @Override public boolean equals(Object o) {
            if (!(o instanceof Input)) return false;
            Input x = (Input) o;
            return sdk == x.sdk && noWd == x.noWd && helper == x.helper && shizuku == x.shizuku && paired == x.paired
                    && keyBad == x.keyBad && revoked == x.revoked && launching == x.launching
                    && launchFailed == x.launchFailed && wifi == x.wifi && dev == x.dev && wd == x.wd
                    && autoOn == x.autoOn && notAllowed == x.notAllowed && romBlocked == x.romBlocked;
        }

        @Override public int hashCode() {
            return java.util.Objects.hash(sdk, noWd, helper, shizuku, paired, keyBad, revoked, launching,
                    launchFailed, wifi, dev, wd, autoOn, notAllowed, romBlocked);
        }
    }

    public static final class Builder {
        private int sdk = 34;
        private boolean noWd, helper, shizuku, paired, keyBad, revoked, launching, launchFailed;
        private boolean wifi, dev, autoOn, notAllowed, romBlocked;
        private Wd wd = Wd.UNKNOWN;

        public Builder sdk(int v) { sdk = v; return this; }
        public Builder noWd(boolean v) { noWd = v; return this; }
        public Builder helper(boolean v) { helper = v; return this; }
        public Builder shizuku(boolean v) { shizuku = v; return this; }
        public Builder paired(boolean v) { paired = v; return this; }
        public Builder keyBad(boolean v) { keyBad = v; return this; }
        public Builder revoked(boolean v) { revoked = v; return this; }
        public Builder launching(boolean v) { launching = v; return this; }
        public Builder launchFailed(boolean v) { launchFailed = v; return this; }
        public Builder wifi(boolean v) { wifi = v; return this; }
        public Builder dev(boolean v) { dev = v; return this; }
        public Builder wd(Wd v) { wd = v; return this; }
        public Builder autoOn(boolean v) { autoOn = v; return this; }
        public Builder notAllowed(boolean v) { notAllowed = v; return this; }
        public Builder romBlocked(boolean v) { romBlocked = v; return this; }
        public Input build() { return new Input(this); }
    }

    /** §12.10.2 判定顺序。 */
    public static Route of(Input in) {
        if (in.sdk <= 29) return Route.UNSUPPORTED;
        if (in.helper) return Route.READY_HELPER;
        if (in.shizuku) return Route.READY_SHIZUKU;
        // 集成检视 M1：「没有无线调试」只拦内置路径，排在 Shizuku 之后（已授权的 Shizuku 用户照常单独投）
        if (in.noWd) return Route.NO_WIRELESS;
        if (in.sdk == 30 || in.romBlocked) return Route.SHIZUKU_LEGACY;
        // 以下只在 Android 12+ 且内置可用时
        if (!in.paired) return Route.SETUP;
        if (in.keyBad || in.revoked) return Route.REPAIR;
        if (in.launching) return Route.PREPARING;
        if (!in.wifi) return Route.NEED_WIFI;
        if (!in.dev) return Route.NEED_DEV;
        // 读不到无线调试开关时按「开着」处理，直接启动；连不上由引擎报错，再落到 V50
        if (in.wd == Wd.OFF) return in.autoOn && !in.notAllowed ? Route.AUTO_ENABLE : Route.NEED_WIRELESS;
        if (in.launchFailed) return Route.LAUNCH_FAILED;
        return Route.LAUNCH;
    }
}
