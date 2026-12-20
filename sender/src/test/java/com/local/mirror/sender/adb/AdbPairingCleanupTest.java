package com.local.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Base64;
import java.util.Set;

import org.junit.Test;

public class AdbPairingCleanupTest {
    @Test
    public void fingerprintMatchesAndroidMd5Format() {
        String key = Base64.getEncoder().encodeToString(new byte[300]);
        assertEquals("4A:A0:9C:46:DB:22:8E:7F:61:0A:D4:40:CD:89:C1:03",
                AdbPairingCleanup.fingerprint(key));
    }

    @Test
    public void onlyExactNameRecordsAreSelected() {
        String name = "jingtou@TestPhone";
        String key = Base64.getEncoder().encodeToString(new byte[300]);
        String dump = "user_keys:\n" + key + " " + name + "\n" + key + " jingtou@TestPhone-old\n"
                + "fingerprint=01:23:45:67:89:AB:CD:EF:01:23:45:67:89:AB:CD:EF " + name + "\n";
        Set<String> found = AdbPairingCleanup.fingerprintsForExactName(dump, name);
        assertTrue(found.contains("01:23:45:67:89:AB:CD:EF:01:23:45:67:89:AB:CD:EF"));
        assertEquals(2, found.size());
    }
}
