package com.jinyule.mirror.sender.adb;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStoreException;
import java.security.ProviderException;
import java.security.UnrecoverableKeyException;

import javax.crypto.AEADBadTagException;

/** 检视 M8：钥匙「暂时读不出」不能当成「钥匙坏了」；m13：配对导出标签带结尾的 NUL。 */
public class AdbKeyClassifyTest {
    @Test
    public void temporaryVsPermanent() {
        assertTrue(AdbKeyUnreadableException.isTemporary(new KeyStoreException("busy")));
        assertTrue(AdbKeyUnreadableException.isTemporary(new ProviderException("keystore2")));
        assertTrue(AdbKeyUnreadableException.isTemporary(new IOException("read failed")));
        assertTrue(AdbKeyUnreadableException.isTemporary(new RuntimeException(new KeyStoreException("x"))));
        assertFalse(AdbKeyUnreadableException.isTemporary(new AEADBadTagException("tag")));
        assertFalse(AdbKeyUnreadableException.isTemporary(new UnrecoverableKeyException("gone")));
        assertFalse(AdbKeyUnreadableException.isTemporary(new AdbKeyUnreadableException.TruncatedKeyFile("short")));
        assertFalse(AdbKeyUnreadableException.isTemporary(new IOException("wrap", new AEADBadTagException("t"))));
        assertFalse(AdbKeyUnreadableException.isTemporary(new IllegalStateException("?")));
        assertFalse(AdbKeyUnreadableException.isTemporary(null));
    }

    @Test
    public void constructorsDefaultToPermanent() {
        assertFalse(new AdbKeyUnreadableException("x").temporary);
        assertFalse(new AdbKeyUnreadableException("x", null).temporary);
        assertTrue(new AdbKeyUnreadableException("x", null, true).temporary);
    }

    @Test
    public void exportLabelBytesIncludeTrailingNul() {
        assertArrayEquals(new byte[] {0x61, 0x64, 0x62, 0x2d, 0x6c, 0x61, 0x62, 0x65, 0x6c, 0x00},
                AdbPairing.EXPORT_LABEL.getBytes(StandardCharsets.UTF_8));
    }
}
