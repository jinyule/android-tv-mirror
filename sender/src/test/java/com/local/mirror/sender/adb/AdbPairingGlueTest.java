package com.local.mirror.sender.adb;

import static org.junit.Assert.assertEquals;

import android.content.pm.ServiceInfo;

import com.local.mirror.sender.adb.AdbPairingHelperBridge.Stage;
import com.local.mirror.sender.vd.VdHelperConnector;
import com.local.mirror.sender.vd.builtin.VdBuiltin;
import com.local.mirror.sender.vd.builtin.VdBuiltinSnapshot;

import org.junit.Test;

/** 几处接缝的纯函数：热点（#27）、防冻结前台服务类型、助手结果（N7–N9）、回报给引擎的环境字段。 */
public class AdbPairingGlueTest {
    @Test public void hotspotStates() {
        assertEquals(HotspotProbe.State.ON, HotspotProbe.ofApState(HotspotProbe.AP_ENABLED));
        assertEquals(HotspotProbe.State.ON, HotspotProbe.ofApState(HotspotProbe.AP_ENABLING));
        assertEquals(HotspotProbe.State.OFF, HotspotProbe.ofApState(HotspotProbe.AP_DISABLED));
        assertEquals(HotspotProbe.State.OFF, HotspotProbe.ofApState(HotspotProbe.AP_DISABLING));
        assertEquals(HotspotProbe.State.OFF, HotspotProbe.ofApState(HotspotProbe.AP_FAILED));
        assertEquals(HotspotProbe.State.UNKNOWN, HotspotProbe.ofApState(-1));
        assertEquals(HotspotProbe.State.UNKNOWN, HotspotProbe.ofApState(99));
    }

    @Test public void hotspotCombineFallsBackToReflectionThenUnknown() {
        assertEquals(HotspotProbe.State.ON, HotspotProbe.combine(HotspotProbe.State.ON, false));
        assertEquals(HotspotProbe.State.OFF, HotspotProbe.combine(HotspotProbe.State.UNKNOWN, false));
        assertEquals(HotspotProbe.State.ON, HotspotProbe.combine(null, true));
        assertEquals(HotspotProbe.State.UNKNOWN, HotspotProbe.combine(HotspotProbe.State.UNKNOWN, null));
    }

    @Test public void keepAliveTypes() {
        assertEquals(0, AdbPairingKeepAlive.typeFor(AdbPairingKeepAlive.MODE_OFF, 36));
        assertEquals(0, AdbPairingKeepAlive.typeFor("whatever", 36));
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE, AdbPairingKeepAlive.typeFor(AdbPairingKeepAlive.MODE_AUTO, 34));
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, AdbPairingKeepAlive.typeFor(AdbPairingKeepAlive.MODE_AUTO, 33));
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, AdbPairingKeepAlive.typeFor(AdbPairingKeepAlive.MODE_CONNECTED, 36));
        // 短时前台服务在系统 3 分钟上限之前自己停
        assertEquals(true, AdbPairingKeepAlive.SHORT_SELF_STOP_MS < 180_000L);
    }

    @Test public void pocConnectorStates() {
        assertEquals(Stage.READY, AdbPairingHelperBridge.map(VdHelperConnector.State.READY, null));
        assertEquals(Stage.FAILED, AdbPairingHelperBridge.map(VdHelperConnector.State.FAILED, "状态：FAILED（连不上）"));
        assertEquals(Stage.REVOKED, AdbPairingHelperBridge.map(VdHelperConnector.State.FAILED, "UNAUTHORIZED"));
        for (VdHelperConnector.State s : new VdHelperConnector.State[] {VdHelperConnector.State.CONNECTING, VdHelperConnector.State.LAUNCHING,
                VdHelperConnector.State.WAITING_HANDOFF, VdHelperConnector.State.VERIFYING, VdHelperConnector.State.RETRY_WAIT}) {
            assertEquals(s.name(), Stage.PREPARING, AdbPairingHelperBridge.map(s, null));
        }
        assertEquals(Stage.IDLE, AdbPairingHelperBridge.map(VdHelperConnector.State.IDLE, null));
        assertEquals(Stage.IDLE, AdbPairingHelperBridge.map(VdHelperConnector.State.STOPPED, null));
        assertEquals(Stage.IDLE, AdbPairingHelperBridge.map(null, null));
    }

    private static VdBuiltinSnapshot helper(VdBuiltinSnapshot.Helper h, VdBuiltinSnapshot.FailCause c) {
        return VdBuiltinSnapshot.initial().toBuilder().helper(h, 1, false, false, c).build();
    }

    @Test public void engineSnapshotStages() {
        assertEquals(Stage.READY, AdbPairingHelperBridge.ofSnapshot(helper(VdBuiltinSnapshot.Helper.READY, VdBuiltinSnapshot.FailCause.NONE)));
        assertEquals(Stage.PREPARING, AdbPairingHelperBridge.ofSnapshot(helper(VdBuiltinSnapshot.Helper.PREPARING, VdBuiltinSnapshot.FailCause.NONE)));
        assertEquals(Stage.FAILED_STOPPED, AdbPairingHelperBridge.ofSnapshot(
                helper(VdBuiltinSnapshot.Helper.FAILED, VdBuiltinSnapshot.FailCause.STOPPED_AGAIN)));
        assertEquals(Stage.REVOKED, AdbPairingHelperBridge.ofSnapshot(helper(VdBuiltinSnapshot.Helper.FAILED, VdBuiltinSnapshot.FailCause.REVOKED)));
        assertEquals(Stage.FAILED, AdbPairingHelperBridge.ofSnapshot(
                helper(VdBuiltinSnapshot.Helper.FAILED, VdBuiltinSnapshot.FailCause.CONNECT_FAILED)));
        assertEquals(Stage.IDLE, AdbPairingHelperBridge.ofSnapshot(VdBuiltinSnapshot.initial()));
        assertEquals(Stage.IDLE, AdbPairingHelperBridge.ofSnapshot(null));
        // 引擎有结果听引擎的；占位实现（IDLE）时听 POC 连接器的
        assertEquals(Stage.READY, AdbPairingHelperBridge.combine(Stage.READY, Stage.FAILED));
        assertEquals(Stage.PREPARING, AdbPairingHelperBridge.combine(Stage.IDLE, Stage.PREPARING));
        assertEquals(AdbPairingFailure.HELPER_STOPPED, AdbPairingHelperBridge.failureOf(Stage.FAILED_STOPPED));
        assertEquals(AdbPairingFailure.REVOKED, AdbPairingHelperBridge.failureOf(Stage.REVOKED));
        assertEquals(AdbPairingFailure.HELPER_FAILED, AdbPairingHelperBridge.failureOf(Stage.FAILED));
    }

    @Test public void environmentReports() {
        assertEquals(VdBuiltinSnapshot.NotifUsable.OK, AdbPairingEnv.notif(AdbPairingNotifCheck.Result.OK));
        assertEquals(VdBuiltinSnapshot.NotifUsable.NO_PERMISSION, AdbPairingEnv.notif(AdbPairingNotifCheck.Result.NO_PERMISSION));
        assertEquals(VdBuiltinSnapshot.NotifUsable.PERMISSION_DENIED_FOREVER, AdbPairingEnv.notif(AdbPairingNotifCheck.Result.PERMISSION_BLOCKED));
        assertEquals(VdBuiltinSnapshot.NotifUsable.CHANNEL_OFF, AdbPairingEnv.notif(AdbPairingNotifCheck.Result.OFF));
        assertEquals(VdBuiltinSnapshot.NotifUsable.CHANNEL_LOW, AdbPairingEnv.notif(AdbPairingNotifCheck.Result.LOW));
        assertEquals(VdBuiltinSnapshot.NotifUsable.UNKNOWN, AdbPairingEnv.notif(null));
        assertEquals(VdBuiltinSnapshot.Tri.ON, AdbPairingEnv.tri(HotspotProbe.State.ON));
        assertEquals(VdBuiltinSnapshot.Tri.OFF, AdbPairingEnv.tri(HotspotProbe.State.OFF));
        assertEquals(VdBuiltinSnapshot.Tri.UNKNOWN, AdbPairingEnv.tri(HotspotProbe.State.UNKNOWN));
        assertEquals(VdBuiltinSnapshot.Tri.UNKNOWN, AdbPairingEnv.tri(null));
        assertEquals(VdBuiltin.WirelessAutoOn.Outcome.ON, AdbPairingEnv.outcome(WirelessDebugAutoOn.Outcome.ON));
        assertEquals(VdBuiltin.WirelessAutoOn.Outcome.NOT_ALLOWED, AdbPairingEnv.outcome(WirelessDebugAutoOn.Outcome.NOT_ALLOWED));
        assertEquals(VdBuiltin.WirelessAutoOn.Outcome.NOT_ALLOWED, AdbPairingEnv.outcome(WirelessDebugAutoOn.Outcome.REFUSED));
        assertEquals(VdBuiltin.WirelessAutoOn.Outcome.SKIPPED, AdbPairingEnv.outcome(WirelessDebugAutoOn.Outcome.WAIT));
        assertEquals(VdBuiltin.WirelessAutoOn.Outcome.SKIPPED, AdbPairingEnv.outcome(WirelessDebugAutoOn.Outcome.NO_WIFI));
        assertEquals(VdBuiltin.WirelessAutoOn.Outcome.FAILED, AdbPairingEnv.outcome(null));
    }
}
