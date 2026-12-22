package com.jinyule.mirror.sender.adb;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import com.jinyule.mirror.sender.vd.builtin.VdBuiltin;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/**
 * 接缝（WP-P1-int 检视修复合并）：ENG-B 的 {@code commitPairing} 回调写已配对标记时用 ENG-A 的 {@code setPairedFor}，
 * 标记和写它的配对会话号一起落盘；恢复时 {@code pairedDuring} 只认这次会话写的标记；解除配对把两者一起清掉。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class AdbPairingCommitSeamTest {
    @Test public void successWritesPairedMarkWithItsSession() throws Exception {
        VdBuiltin.get(RuntimeEnvironment.getApplication());
        AdbPairingCoordinator c = AdbSeamAccess.freshCoordinator(RuntimeEnvironment.getApplication());
        Context app = AdbSeamAccess.appOf(c);
        AdbSeamAccess.MemKeys keys = new AdbSeamAccess.MemKeys();
        Runnable restore = AdbSeamAccess.useMemoryKeys(keys);
        try {
            AndroidAdb.forget(app);
            assertEquals(-1, AndroidAdb.pairedSession(app));

            AdbSeamAccess.InFlight f = AdbSeamAccess.startBlockedPairing(c);
            // 这时被杀的话，进程再起来读回的就是这一份
            java.util.Map<String, String> killed = new java.util.HashMap<>();
            for (java.util.Map.Entry<String, ?> e : app.getSharedPreferences("adb_pairing_session", Context.MODE_PRIVATE)
                    .getAll().entrySet()) {
                killed.put(e.getKey(), String.valueOf(e.getValue()));
            }
            AdbIdentitySource.PairingKey key = AndroidAdb.pairingKey(app);
            assertTrue(AdbSeamAccess.deliverSuccess(c, f.session, f.gen, key));
            assertTrue(AndroidAdb.paired(app));
            assertEquals(f.session, AndroidAdb.pairedSession(app));
            assertFalse("钥匙已落盘", keys.empty());
            // 配上了：会话进「准备助手」（N7）
            AdbPairingSession.Phase after = c.session().phase;
            assertEquals(AdbPairingSession.Phase.PREPARING, after);

            // 恢复判定：只有这次会话写的标记才算「中途被杀但配上了」
            AdbPairingSession pairing = AdbPairingSession.fromMap(killed);
            assertEquals(AdbPairingSession.Phase.PAIRING, pairing.phase);
            assertEquals(f.session, pairing.id);
            assertTrue(AdbPairingSession.pairedDuring(pairing, AndroidAdb.paired(app), AndroidAdb.pairedSession(app)));
            killed.put("id", String.valueOf(f.session + 1));
            AdbPairingSession other = AdbPairingSession.fromMap(killed);
            assertEquals(f.session + 1, other.id);
            assertFalse("旧的已配对标记不能让新的一次重配算成功",
                    AdbPairingSession.pairedDuring(other, AndroidAdb.paired(app), AndroidAdb.pairedSession(app)));

            // 卡着的那次放行：会话已经不是 PAIRING，它的失败结果丢掉，不把配上了改成失败
            f.release();
            try {
                f.job.get(5, TimeUnit.SECONDS);
            } catch (CancellationException | ExecutionException ignored) {
                // 取消或失败都行，要看的是会话
            }
            Thread.sleep(100);
            AdbSeamAccess.idleAll();
            assertEquals(after, c.session().phase);
            assertNull(c.session().failure);
            assertTrue(AndroidAdb.paired(app));

            AndroidAdb.forget(app);
            assertFalse(AndroidAdb.paired(app));
            assertEquals(-1, AndroidAdb.pairedSession(app));
            assertTrue(keys.empty());
        } finally {
            restore.run();
            AdbSeamAccess.dropCoordinator();
            c.end();
            AdbSeamAccess.idleAll();
        }
    }
}
