package com.jinyule.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Base64;
import java.util.LinkedHashSet;

import org.junit.Test;

public class AdbPairingCleanupTest {
    @Test
    public void fingerprintMatchesAndroidMd5Format() {
        String key = Base64.getEncoder().encodeToString(new byte[300]);
        assertEquals("4A:A0:9C:46:DB:22:8E:7F:61:0A:D4:40:CD:89:C1:03",
                AdbPairingCleanup.fingerprint(key));
    }

    private static final String FP = "01:23:45:67:89:AB:CD:EF:01:23:45:67:89:AB:CD:EF";
    private static final String OTHER = "FE:DC:BA:98:76:54:32:10:FE:DC:BA:98:76:54:32:10";
    private static final String NAME = "jingtou@TestPhone";
    private static final String SPACED_NAME = "jingtou@Test Phone 16";

    private static java.util.Set<String> history(String... fps) {
        return new LinkedHashSet<>(java.util.Arrays.asList(fps));
    }

    @Test
    public void historyFingerprintWithExactNameIsRemovable() {
        assertTrue(AdbPairingCleanup.removable(
                AdbPairingCleanup.pairedDevices(FP + "\t" + NAME), history(FP), FP, NAME));
        assertTrue(AdbPairingCleanup.removable(
                AdbPairingCleanup.pairedDevices(FP + "\t" + NAME), history(FP.toLowerCase()), FP, NAME));
    }

    @Test
    public void fingerprintNotInHistoryIsNotRemoved() {
        // 系统里有一条同名记录，但指纹不在镜投历史里（比如别的设备上同名）：不删。
        java.util.Map<String, String> paired = AdbPairingCleanup.pairedDevices(
                FP + "\t" + NAME + "\n" + OTHER + "\t" + NAME);
        assertFalse(AdbPairingCleanup.removable(paired, history(), FP, NAME));
        assertFalse(AdbPairingCleanup.removable(paired, history(FP), OTHER, NAME));
        assertEquals(java.util.Collections.singletonList(FP),
                AdbPairingCleanup.toRemove(paired, history(FP), null, NAME));
        assertTrue(AdbPairingCleanup.toRemove(paired, history(), null, NAME).isEmpty());
    }

    @Test
    public void nameOnlyConfirmsAndCannotWidenMatch() {
        assertFalse(AdbPairingCleanup.removable(
                AdbPairingCleanup.pairedDevices(FP + "\tjingtou@TestPhone-old"), history(FP), FP, NAME));
        // 历史指纹已不在系统列表里：无事可做。
        assertFalse(AdbPairingCleanup.removable(
                AdbPairingCleanup.pairedDevices(OTHER + "\t" + NAME), history(FP), FP, NAME));
    }

    @Test
    public void currentKeyIsSkipped() {
        java.util.Map<String, String> paired = AdbPairingCleanup.pairedDevices(
                FP + "\t" + NAME + "\n" + OTHER + "\t" + NAME);
        assertEquals(java.util.Collections.singletonList(OTHER),
                AdbPairingCleanup.toRemove(paired, history(FP, OTHER), FP, NAME));
    }

    @Test
    public void spacedModelNameUsesNormalizedPairingName() {
        String normalized = AdbIdentity.normalizePairingName(SPACED_NAME);
        assertEquals("jingtou@Test_Phone_16", normalized);
        assertTrue(AdbPairingCleanup.removable(
                AdbPairingCleanup.pairedDevices(FP + "\t" + normalized), history(FP), FP, normalized));
    }

    @Test
    public void unavailableManagerDoesNotDelete() {
        // 助手拿不到 IAdbManager：读列表返回 null、删除直接返回 false，调用方据此一条都不删。
        com.jinyule.mirror.sender.vd.AdbManagerBridge m =
                com.jinyule.mirror.sender.vd.AdbManagerBridge.unavailableForTest();
        assertNull(m.pairedDevices());
        assertFalse(m.unpair(FP));
        java.util.Map<String, String> paired = AdbPairingCleanup.pairedDevices(null);
        assertNull(paired);
        assertFalse(AdbPairingCleanup.removable(paired, history(FP), FP, NAME));
        assertTrue(AdbPairingCleanup.toRemove(paired, history(FP, OTHER), null, NAME).isEmpty());
    }

    @Test
    public void goneOnlyConfirmedWhenListReadable() {
        assertTrue(AdbPairingCleanup.confirmedGone(AdbPairingCleanup.pairedDevices(""), FP));
        assertFalse(AdbPairingCleanup.confirmedGone(AdbPairingCleanup.pairedDevices(FP + "\t" + NAME), FP));
        assertFalse(AdbPairingCleanup.confirmedGone(null, FP));
    }

    @Test
    public void recordFingerprintPrefersGuid() {
        // Android 16 真机：keyFingerprint 是整把公钥，guid 是冒号指纹。
        String key = Base64.getEncoder().encodeToString(new byte[300]) + " " + NAME;
        assertEquals(FP, AdbPairingCleanup.recordFingerprint(key, FP));
        assertEquals(FP, AdbPairingCleanup.recordFingerprint(key, FP.toLowerCase()));
    }

    @Test
    public void recordFingerprintFallsBackToKeyField() {
        String key = Base64.getEncoder().encodeToString(new byte[300]);
        // guid 不是冒号指纹（比如 mDNS 名字）时，用公钥算出的指纹，和系统显示的一致。
        assertEquals("4A:A0:9C:46:DB:22:8E:7F:61:0A:D4:40:CD:89:C1:03",
                AdbPairingCleanup.recordFingerprint(key + " " + NAME, "adb-EXAMPLEDEVICE0001-UzMaWT"));
        assertEquals("4A:A0:9C:46:DB:22:8E:7F:61:0A:D4:40:CD:89:C1:03",
                AdbPairingCleanup.recordFingerprint(key + " " + NAME, null));
        // keyFingerprint 本身就是冒号指纹（AOSP 字段名的本意）。
        assertEquals(FP, AdbPairingCleanup.recordFingerprint(FP.toLowerCase(), null));
        // 都认不出来：不进候选。
        assertNull(AdbPairingCleanup.recordFingerprint("garbage", "also-garbage"));
        assertNull(AdbPairingCleanup.recordFingerprint(null, null));
    }
}
