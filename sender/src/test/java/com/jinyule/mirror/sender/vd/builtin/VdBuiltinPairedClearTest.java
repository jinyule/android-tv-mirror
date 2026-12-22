package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;

import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.Pairing;

import org.junit.Test;

/** ENG-B 建议：刚配对成功、磁盘上旧的失败记录还没清掉时，快照不再显示「配对失效」。 */
public class VdBuiltinPairedClearTest {
    @Test
    public void staleFailureIsMaskedWhileClearing() {
        assertEquals(Pairing.REVOKED, VdBuiltinEngine.pairingOf(true, false, true, false));
        assertEquals(Pairing.KEY_BAD, VdBuiltinEngine.pairingOf(true, true, true, false));
        // 收到 PAIRED、还没写盘
        assertEquals(Pairing.PAIRED, VdBuiltinEngine.pairingOf(true, true, true, true));
        // 没配对仍是没配对
        assertEquals(Pairing.UNPAIRED, VdBuiltinEngine.pairingOf(false, false, true, true));
    }
}
