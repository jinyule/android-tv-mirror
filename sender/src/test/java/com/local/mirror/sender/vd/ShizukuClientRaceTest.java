package com.local.mirror.sender.vd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.content.Context;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

/**
 * 检视 WP-S-5 M1：binder 代次。旧 binder 迟到的死亡通知、ping 旧 binder 失败、旧代次的握手回复都不能影响新 binder；
 * 重复分发同一个 binder 不算新事件；收到时已经死掉的 binder 不替换当前的。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class ShizukuClientRaceTest {
    private final long[] now = {100_000};
    private ShizukuClient client;

    @Before public void setUp() {
        ShizukuClient.resetForTest();
        Context context = RuntimeEnvironment.getApplication();
        client = ShizukuClient.get(context);
        client.setClock(() -> now[0]);
    }

    @After public void tearDown() {
        ShadowLooper.idleMainLooper();
        ShizukuClient.resetForTest();
    }

    private ShizukuClient.Snapshot snap() {
        return client.snapshot(now[0]);
    }

    @Test public void lateDeathOfOldBinderDoesNotClearNewOne() {
        FakeShizukuBinder a = new FakeShizukuBinder();
        FakeShizukuBinder b = new FakeShizukuBinder();
        client.onBinderReceived(a);
        now[0] += 500;
        client.onBinderReceived(b);
        ShizukuTestHooks.bind(client, true);
        assertEquals(ShizukuStatus.READY, snap().status);
        // A 的死亡通知在 B 换上以后才送到
        now[0] += 500;
        a.deliverLateDeath();
        ShizukuClient.Snapshot s = snap();
        assertEquals(ShizukuStatus.READY, s.status);
        assertEquals(ShizukuStartWatch.Phase.CONFIRMING, s.phase);
        // B 的 2.5 秒确认不受影响
        now[0] += ShizukuStartWatch.CONFIRM_MS;
        assertEquals(ShizukuStartWatch.Phase.STABLE, snap().phase);
    }

    @Test public void failedPingOfOldBinderDoesNotClearNewOne() {
        FakeShizukuBinder a = new FakeShizukuBinder();
        FakeShizukuBinder b = new FakeShizukuBinder();
        client.onBinderReceived(a);
        // 复查 ping A 的过程中，B 换上并完成握手；A 的 ping 结果是「不通」
        a.onPing = () -> {
            a.killSilently();
            client.onBinderReceived(b);
            ShizukuTestHooks.bind(client, true);
        };
        client.recheck();
        ShizukuClient.Snapshot s = snap();
        assertEquals(ShizukuStatus.READY, s.status);
        assertEquals(ShizukuStartWatch.Phase.CONFIRMING, s.phase);
        assertEquals(2, s.received);
    }

    @Test public void staleHandshakeReplyIsIgnored() {
        FakeShizukuBinder a = new FakeShizukuBinder();
        client.onBinderReceived(a);
        int genA = client.generation();
        FakeShizukuBinder b = new FakeShizukuBinder();
        client.onBinderReceived(b);
        // A 的握手回复（已授权）晚到，不能让 B 显示成已就绪
        ShizukuTestHooks.bind(client, genA, true);
        assertEquals(ShizukuStatus.CONNECTING, snap().status);
        ShizukuTestHooks.bind(client, false);
        assertEquals(ShizukuStatus.NEED_PERMISSION, snap().status);
    }

    @Test public void sameBinderDispatchedTwiceIsOneEvent() {
        FakeShizukuBinder a = new FakeShizukuBinder();
        client.onBinderReceived(a);
        int gen = client.generation();
        now[0] += 2_000;
        client.onBinderReceived(a);
        assertEquals(gen, client.generation());
        assertEquals(1, snap().received);
        // 确认从第一次收到算起，不因重复分发重新计时
        now[0] += 500;
        assertEquals(ShizukuStartWatch.Phase.STABLE, snap().phase);
    }

    @Test public void deadBinderOnArrivalIsIgnored() {
        client.onBinderReceived(FakeShizukuBinder.dead());
        ShizukuClient.Snapshot s = snap();
        assertFalse(client.binderAlive());
        assertEquals(0, s.received);
        assertEquals(ShizukuStartWatch.Phase.NONE, s.phase);
        // 已经有活的 binder 时，再来一个死的也不替换
        FakeShizukuBinder a = new FakeShizukuBinder();
        client.onBinderReceived(a);
        ShizukuTestHooks.bind(client, true);
        client.onBinderReceived(FakeShizukuBinder.dead());
        assertEquals(ShizukuStatus.READY, snap().status);
        assertTrue(client.binderAlive());
    }

    @Test public void quickDeathIsStoppedAgainAndRecheckCatchesMissedDeath() {
        FakeShizukuBinder a = new FakeShizukuBinder();
        client.onBinderReceived(a);
        now[0] += 1_000;
        a.kill();
        assertEquals(ShizukuStartWatch.Phase.STOPPED_AGAIN, snap().phase);
        // 死亡通知没送到的情况：回前台复查时按断开处理
        FakeShizukuBinder b = new FakeShizukuBinder();
        client.onBinderReceived(b);
        now[0] += 500;
        b.killSilently();
        client.recheck();
        assertEquals(ShizukuStartWatch.Phase.STOPPED_AGAIN, snap().phase);
        assertFalse(client.binderAlive());
    }
}
