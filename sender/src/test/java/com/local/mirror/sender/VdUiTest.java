package com.local.mirror.sender;

import static org.junit.Assert.*;

import com.local.mirror.proto.Protocol;
import com.local.mirror.sender.vd.ShizukuStatus;
import com.local.mirror.sender.vd.TouchMapper;
import com.local.mirror.sender.vd.VdAppState.Location;
import com.local.mirror.sender.vd.VdAppState.Playback;

import org.junit.Test;

public class VdUiTest {
    @Test public void startsTheSelectedModeOrShowsItsPrerequisite() {
        assertEquals(VdUi.Start.SCREEN, VdUi.start(false, 35, ShizukuStatus.READY, true, true));
        assertEquals(VdUi.Start.SETUP, VdUi.start(true, 29, ShizukuStatus.UNSUPPORTED_ANDROID, true, true));
        assertEquals(VdUi.Start.SETUP, VdUi.start(true, 33, ShizukuStatus.NOT_RUNNING, false, true));
        assertEquals(VdUi.Start.REACTIVATE, VdUi.start(true, 33, ShizukuStatus.NOT_RUNNING, true, true));
        assertEquals(VdUi.Start.PICK_APP, VdUi.start(true, 33, ShizukuStatus.READY, true, false));
        assertEquals(VdUi.Start.APP, VdUi.start(true, 33, ShizukuStatus.READY, true, true));
    }

    @Test public void setupTracksSystemAndShizukuState() {
        assertEquals(1, VdUi.setupStep(ShizukuStatus.NOT_INSTALLED, false, false));
        assertEquals(2, VdUi.setupStep(ShizukuStatus.NOT_RUNNING, false, false));
        assertEquals(3, VdUi.setupStep(ShizukuStatus.NOT_RUNNING, true, false));
        assertEquals(4, VdUi.setupStep(ShizukuStatus.NOT_RUNNING, true, true));
        assertEquals(5, VdUi.setupStep(ShizukuStatus.PERMISSION_DENIED, true, true));
        assertEquals(6, VdUi.setupStep(ShizukuStatus.READY, true, true));
        assertEquals(0, VdUi.setupStep(ShizukuStatus.SERVER_TOO_OLD, true, true));
    }

    @Test public void masksAreExclusiveAndCompatibilityWarningsRetainOrder() {
        VdUi.Live protectedFrame = TestExtras.VdCase.V25.live();
        assertEquals(VdUi.Mask.PROTECTED, protectedFrame.mask());
        assertTrue(protectedFrame.controls());
        assertEquals(SessionUi.CardAction.VD_MOVE, SessionUi.vdAppCard(protectedFrame).firstAction());
        VdUi.Live exited = TestExtras.VdCase.V26.live();
        assertFalse(exited.controls());
        assertEquals(SessionUi.CardAction.VD_RELAUNCH, SessionUi.vdAppCard(exited).firstAction());
        VdUi.Live phone = TestExtras.VdCase.V27.live();
        assertFalse(phone.controls());
        assertEquals(SessionUi.CardAction.VD_MOVE_BACK, SessionUi.vdAppCard(phone).firstAction());
        assertEquals(VdUi.Mask.PHONE, new VdUi.Live(TestExtras.APP, phone.touch, Location.PHONE,
                Playback.UNKNOWN, true, true, false, true, 31).mask());
        assertEquals("micoff", VdUi.infoRows(TestExtras.VdCase.V28.live(), true).get(0).icon);
        assertEquals("info", VdUi.infoRows(TestExtras.VdCase.V28.live(), true).get(1).icon);
        assertEquals("lock", VdUi.infoRows(TestExtras.VdCase.V30.live(), false).get(0).icon);
    }

    @Test public void mapsPreviewAndRotatedChildLocalCoordinates() {
        TouchMapper landscape = new TouchMapper(1920, 1080, 1920, 1080);
        assertArrayEquals(new float[] {6, 6, 0, 0}, VdUi.touchTransform(landscape, 320, 180, false), .001f);
        // View 分发先对旋转容器做逆矩阵，到达预览的仍是 512×288 的本地坐标。
        float[] rotatedChild = VdUi.touchTransform(landscape, 512, 288, false);
        assertArrayEquals(new float[] {960, 540}, landscape.map(256 * rotatedChild[0], 144 * rotatedChild[1]), .001f);
        TouchMapper portrait = new TouchMapper(1920, 1080, 1080, 1920);
        float[] zoom = VdUi.touchTransform(portrait, 270, 480, true);
        assertNull(portrait.map(15, 540));
        assertArrayEquals(new float[] {540, 960},
                portrait.map(135 * zoom[0] + zoom[2], 240 * zoom[1] + zoom[3]), .001f);
    }

    @Test public void unavailablePlaybackUsesGenericToggle() {
        assertEquals(Playback.UNKNOWN, Playback.fromAndroidState(0));
        assertEquals(Playback.UNKNOWN, Playback.fromAndroidState(6));
        assertEquals(Playback.PLAYING, Playback.fromAndroidState(3));
        assertEquals(Playback.PAUSED, Playback.fromAndroidState(2));
        assertEquals(Copy.VD_BAR_PP, VdUi.mediaLabel(Playback.UNKNOWN, false));
        assertEquals(Copy.VD_BAR_PLAY, VdUi.mediaLabel(Playback.PAUSED, false));
        assertEquals(Copy.N_ACT_VD_PAUSE, VdUi.mediaLabel(Playback.PLAYING, true));
        SessionUi.Notif note = SessionUi.notification(TestExtras.VdCase.V22.status(), TestExtras.VdCase.V22.live());
        assertEquals(3, note.actions.size());
        assertEquals(SessionUi.NotifAction.VD_PAUSE, note.actions.get(1));
        assertTrue(note.text.contains(TestExtras.APP.label));
    }

    @Test public void versionBoundariesIncludeAndroid12L() {
        assertFalse(VdUi.supported(29));
        assertTrue(VdUi.supported(30));
        assertTrue(VdUi.lockMayStop(30));
        assertTrue(VdUi.lockMayStop(32));
        assertEquals(12, VdUi.androidLockVersion(32));
        assertFalse(VdUi.lockMayStop(33));
        assertFalse(VdUi.hasPreview(33));
        assertTrue(VdUi.hasPreview(34));
        assertEquals(VdUi.Mask.NO_PREVIEW, TestExtras.VdCase.V29.live().mask());
        assertTrue(TestExtras.VdCase.V29.live().controls());
    }

    @Test public void rebindAttemptsAreBoundedAndRequireRecoverableError() {
        com.local.mirror.sender.vd.VdError gone = com.local.mirror.sender.vd.VdError.SERVICE_DIED;
        assertTrue(VdCaptureSources.canRebind(false, gone));
        assertFalse(VdCaptureSources.canRebind(true, gone));
        assertFalse(VdCaptureSources.canRebind(false, com.local.mirror.sender.vd.VdError.NO_PERMISSION));
    }

    @Test public void serviceLossAndScreenLockHaveExplicitActions() {
        EndReason lost = EndReason.of(EndReason.Kind.VD_LOST, TestExtras.TV, 4);
        assertEquals(Protocol.BYE_VD_LOST, lost.byeCodeForVd());
        SessionUi.Card result = SessionUi.resultCard(lost, 1080, 4);
        assertEquals(SessionUi.CardAction.VD_REACTIVATE, result.firstAction());
        assertEquals(SessionUi.CardAction.VD_USE_SCREEN, result.buttons.get(1).action);
        EndReason lock = EndReason.projectionStopped(TestExtras.TV, 4, true);
        assertEquals(SessionUi.CardAction.VD_SHOW_OPTIONS, SessionUi.resultCard(lock, 1080, 4).firstAction());
    }
}
