package com.jinyule.mirror.sender.vd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.sender.vd.VdRoute.Route;
import com.jinyule.mirror.sender.vd.VdRoute.Wd;

import org.junit.Test;

/** IMPL-SPEC §12.10.2 选路：每一支、每一个先后关系。 */
public class VdRouteTest {
    /** 已配对、Wi‑Fi、开发者选项、无线调试都好的 Android 14：应该直接启动。 */
    private static VdRoute.Builder good() {
        return new VdRoute.Builder().sdk(34).paired(true).wifi(true).dev(true).wd(Wd.ON).autoOn(true);
    }

    private static Route of(VdRoute.Builder b) { return VdRoute.of(b.build()); }

    @Test public void baseline() {
        assertEquals(Route.LAUNCH, of(good()));
    }

    @Test public void unsupportedBeforeEverything() {
        assertEquals(Route.UNSUPPORTED, of(good().sdk(29).helper(true).shizuku(true).noWd(true)));
        assertEquals(Route.UNSUPPORTED, of(good().sdk(28)));
    }

    /** 集成检视 M1：「没有无线调试」只拦内置路径；助手、已授权的 Shizuku 照常就绪，Android 11 / 厂商名单也照旧走 Shizuku 引导之前先看它。 */
    @Test public void noWirelessOnlyBlocksBuiltin() {
        assertEquals(Route.READY_HELPER, of(good().noWd(true).helper(true).shizuku(true)));
        assertEquals(Route.READY_SHIZUKU, of(good().noWd(true).shizuku(true)));
        assertEquals(Route.NO_WIRELESS, of(good().noWd(true)));
        assertEquals(Route.NO_WIRELESS, of(good().noWd(true).romBlocked(true)));
        assertEquals(Route.NO_WIRELESS, of(good().noWd(true).paired(false)));
    }

    @Test public void helperBeforeShizuku() {
        assertEquals(Route.READY_HELPER, of(good().helper(true).shizuku(true)));
        // 助手就绪时其他条件都不看
        assertEquals(Route.READY_HELPER, of(new VdRoute.Builder().sdk(34).helper(true)));
    }

    @Test public void shizukuOnlyWhenReadyAndBeforeBuiltin() {
        assertEquals(Route.READY_SHIZUKU, of(good().shizuku(true)));
        // 已授权的 Shizuku 和内置钥匙同时成立：用 Shizuku，不看 Wi‑Fi 等
        assertEquals(Route.READY_SHIZUKU, of(new VdRoute.Builder().sdk(34).paired(true).shizuku(true)));
        // Android 11 上 Shizuku 就绪也是 READY_SHIZUKU
        assertEquals(Route.READY_SHIZUKU, of(new VdRoute.Builder().sdk(30).shizuku(true)));
    }

    @Test public void android11AndBlockedRomGoLegacy() {
        assertEquals(Route.SHIZUKU_LEGACY, of(new VdRoute.Builder().sdk(30)));
        assertEquals(Route.SHIZUKU_LEGACY, of(good().sdk(30)));
        assertEquals(Route.SHIZUKU_LEGACY, of(good().romBlocked(true)));
        assertEquals(Route.SHIZUKU_LEGACY, of(new VdRoute.Builder().sdk(34).romBlocked(true)));
        // 12L（32）走内置
        assertEquals(Route.LAUNCH, of(good().sdk(32)));
        assertEquals(Route.SETUP, of(new VdRoute.Builder().sdk(31)));
    }

    @Test public void setupWhenNotPaired() {
        assertEquals(Route.SETUP, of(good().paired(false)));
        // 没配对时钥匙坏了、没 Wi‑Fi 都先首次设置（四步里会处理）
        assertEquals(Route.SETUP, of(good().paired(false).keyBad(true).wifi(false).dev(false)));
    }

    @Test public void repairBeforePreparing() {
        assertEquals(Route.REPAIR, of(good().revoked(true)));
        assertEquals(Route.REPAIR, of(good().keyBad(true)));
        assertEquals(Route.REPAIR, of(good().revoked(true).launching(true).wifi(false)));
    }

    @Test public void preparingBeforeWifiAndDev() {
        assertEquals(Route.PREPARING, of(good().launching(true)));
        assertEquals(Route.PREPARING, of(good().launching(true).wifi(false).dev(false).wd(Wd.OFF)));
    }

    @Test public void wifiBeforeDev() {
        assertEquals(Route.NEED_WIFI, of(good().wifi(false)));
        assertEquals(Route.NEED_WIFI, of(good().wifi(false).dev(false).wd(Wd.OFF).launchFailed(true)));
    }

    @Test public void devBeforeWireless() {
        assertEquals(Route.NEED_DEV, of(good().dev(false)));
        assertEquals(Route.NEED_DEV, of(good().dev(false).wd(Wd.OFF).launchFailed(true)));
    }

    @Test public void previouslyPairedWirelessOffUsesRecoveryBeforeSetup() {
        // 已经配对过的手机只需重新打开无线调试，不能被当成首次设置。
        assertEquals(Route.NEED_WIRELESS, of(good().wd(Wd.OFF).autoOn(false)));
        assertTrue(Route.NEED_WIRELESS != Route.SETUP);
    }

    @Test public void wirelessOffAutoOrAsk() {
        assertEquals(Route.AUTO_ENABLE, of(good().wd(Wd.OFF)));
        assertEquals(Route.NEED_WIRELESS, of(good().wd(Wd.OFF).autoOn(false)));
        assertEquals(Route.NEED_WIRELESS, of(good().wd(Wd.OFF).notAllowed(true)));
        // 无线调试关着比「这一轮失败」先处理
        assertEquals(Route.AUTO_ENABLE, of(good().wd(Wd.OFF).launchFailed(true)));
        assertEquals(Route.NEED_WIRELESS, of(good().wd(Wd.OFF).autoOn(false).launchFailed(true)));
    }

    @Test public void unknownWirelessCountsAsOn() {
        assertEquals(Route.LAUNCH, of(good().wd(Wd.UNKNOWN)));
        assertEquals(Route.LAUNCH, of(good().wd(null)));
        assertEquals(Route.LAUNCH_FAILED, of(good().wd(Wd.UNKNOWN).launchFailed(true)));
    }

    @Test public void launchFailedThenLaunch() {
        assertEquals(Route.LAUNCH_FAILED, of(good().launchFailed(true)));
        assertEquals(Route.LAUNCH, of(good().launchFailed(false)));
    }

    @Test public void routeGroups() {
        for (Route r : Route.values()) {
            int groups = (r.ready() ? 1 : 0) + (r.preparing() ? 1 : 0) + (r.needsStep() ? 1 : 0)
                    + (r.disabled() ? 1 : 0);
            assertTrue(r.name(), groups <= 1);
        }
        assertTrue(Route.AUTO_ENABLE.preparing());
        assertTrue(Route.LAUNCH.preparing());
        assertTrue(Route.LAUNCH_FAILED.needsStep());
        assertFalse(Route.SETUP.needsStep());
        assertTrue(Route.SETUP.builtin());
        assertFalse(Route.SHIZUKU_LEGACY.builtin());
        assertFalse(Route.READY_HELPER.builtin());
    }

    @Test public void inputRoundTrip() {
        VdRoute.Input in = good().launchFailed(true).notAllowed(true).build();
        assertEquals(in, in.toBuilder().build());
        assertEquals(in.hashCode(), in.toBuilder().build().hashCode());
        assertFalse(in.equals(in.toBuilder().wifi(false).build()));
    }
}
