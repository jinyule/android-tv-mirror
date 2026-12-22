package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;

import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.Pairing;

import org.junit.Test;

/** 流程检视 m7：ROM 名单机型的引擎启动路径也不起助手。 */
public class VdBuiltinEngineStartTest {
    @Test
    public void romBlockedNeverStarts() {
        assertNotNull(VdBuiltinEngine.startBlocked(true, Pairing.PAIRED, true));
        assertNotNull(VdBuiltinEngine.startBlocked(false, Pairing.PAIRED, false));
        assertNotNull(VdBuiltinEngine.startBlocked(true, Pairing.UNPAIRED, false));
        assertNotNull(VdBuiltinEngine.startBlocked(true, Pairing.REVOKED, false));
        assertNull(VdBuiltinEngine.startBlocked(true, Pairing.PAIRED, false));
    }
}
