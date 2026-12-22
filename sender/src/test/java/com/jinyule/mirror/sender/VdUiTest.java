package com.jinyule.mirror.sender;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.sender.vd.ShizukuStartWatch.Phase;
import com.jinyule.mirror.sender.vd.ShizukuStatus;
import com.jinyule.mirror.sender.vd.TouchMapper;
import com.jinyule.mirror.sender.vd.VdAppState.Location;
import com.jinyule.mirror.sender.vd.VdAppState.Playback;
import com.jinyule.mirror.sender.vd.VdRoute.Route;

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

    /** dev-verify-5-user B7：收到 binder 还在确认时不往下走；刚启动又停了 / 10 秒没起来按启动那一步引导。 */
    @Test public void setupWaitsForAStableBinder() {
        assertEquals(4, VdUi.setupStep(ShizukuStatus.READY, true, true, Phase.CONFIRMING));
        assertEquals(4, VdUi.setupStep(ShizukuStatus.NEED_PERMISSION, true, false, Phase.CONFIRMING));
        assertEquals(6, VdUi.setupStep(ShizukuStatus.READY, true, true, Phase.STABLE));
        assertEquals(5, VdUi.setupStep(ShizukuStatus.NEED_PERMISSION, true, true, Phase.STABLE));
        assertEquals(4, VdUi.setupStep(ShizukuStatus.NOT_RUNNING, true, true, Phase.STOPPED_AGAIN));
        assertEquals(4, VdUi.setupStep(ShizukuStatus.NOT_RUNNING, true, true, Phase.NOT_STARTED));
        assertEquals(0, VdUi.setupStep(ShizukuStatus.SERVER_TOO_OLD, true, true, Phase.CONFIRMING));
        assertFalse(VdUi.activated(ShizukuStatus.READY, Phase.CONFIRMING));
        assertFalse(VdUi.activated(ShizukuStatus.NOT_RUNNING, Phase.STOPPED_AGAIN));
        assertFalse(VdUi.activated(ShizukuStatus.NEED_PERMISSION, Phase.STABLE));
        assertTrue(VdUi.activated(ShizukuStatus.READY, Phase.STABLE));
    }

    @Test public void reactivationSteps() {
        // 阶段：1 开发者选项、2 无线调试、3 点启动、4 授权、5 好了
        assertEquals(VdUi.REACT_DEVELOPER, VdUi.reactStep(ShizukuStatus.NOT_RUNNING, false, false, Phase.NONE));
        assertEquals(VdUi.REACT_WIRELESS, VdUi.reactStep(ShizukuStatus.NOT_RUNNING, true, false, Phase.NONE));
        assertEquals(VdUi.REACT_START, VdUi.reactStep(ShizukuStatus.NOT_RUNNING, true, true, Phase.NONE));
        assertEquals(VdUi.REACT_START, VdUi.reactStep(ShizukuStatus.NOT_RUNNING, true, true, Phase.NOT_STARTED));
        assertEquals(VdUi.REACT_START, VdUi.reactStep(ShizukuStatus.READY, true, true, Phase.CONFIRMING));
        assertEquals(VdUi.REACT_START, VdUi.reactStep(ShizukuStatus.CONNECTING, true, true, Phase.CONFIRMING));
        // B7 第 1 步撤销过授权：重新激活后还要允许一次，不能停在「点启动」
        assertEquals(VdUi.REACT_GRANT, VdUi.reactStep(ShizukuStatus.NEED_PERMISSION, true, true, Phase.STABLE));
        assertEquals(VdUi.REACT_GRANT, VdUi.reactStep(ShizukuStatus.PERMISSION_DENIED, true, false, Phase.STABLE));
        assertEquals(VdUi.REACT_DONE, VdUi.reactStep(ShizukuStatus.READY, true, true, Phase.STABLE));
        assertEquals(0, VdUi.reactStep(ShizukuStatus.SERVER_TOO_OLD, true, true, Phase.STABLE));
        // 开发者选项开着时不显示那一步，序号前移
        assertEquals(1, VdUi.reactDisplay(VdUi.REACT_WIRELESS, true));
        assertEquals(2, VdUi.reactDisplay(VdUi.REACT_START, true));
        assertEquals(3, VdUi.reactDisplay(VdUi.REACT_START, false));
        assertEquals(1, VdUi.reactDisplay(VdUi.REACT_DEVELOPER, false));
        assertEquals(0, VdUi.reactDisplay(0, true));
    }

    /** 检视 M3：首页「开始投屏」「投什么」在确认中也进引导页，稳定且已授权才直接开始。 */
    @Test public void homeStartWaitsForConfirmation() {
        assertEquals(VdUi.Start.REACTIVATE, VdUi.start(true, 34, ShizukuStatus.READY, true, true, Phase.CONFIRMING));
        assertEquals(VdUi.Start.SETUP, VdUi.start(true, 34, ShizukuStatus.READY, false, true, Phase.CONFIRMING));
        assertEquals(VdUi.Start.REACTIVATE, VdUi.start(true, 34, ShizukuStatus.NEED_PERMISSION, true, true, Phase.CONFIRMING));
        assertEquals(VdUi.Start.REACTIVATE, VdUi.start(true, 34, ShizukuStatus.CONNECTING, true, true, Phase.CONFIRMING));
        assertEquals(VdUi.Start.APP, VdUi.start(true, 34, ShizukuStatus.READY, true, true, Phase.STABLE));
        assertEquals(VdUi.Start.PICK_APP, VdUi.start(true, 34, ShizukuStatus.READY, true, false, Phase.STABLE));
        assertEquals(VdUi.Start.SETUP, VdUi.start(true, 34, ShizukuStatus.SERVER_TOO_OLD, true, true, Phase.STABLE));
        assertEquals(VdUi.Start.SCREEN, VdUi.start(false, 34, ShizukuStatus.READY, true, true, Phase.CONFIRMING));
    }

    /** 检视 M5：这一轮收到过 binder 又马上停了，第一次设置停在第 4 步给重试，不退回「看配对步骤」。 */
    @Test public void stoppedAgainKeepsFirstSetupOnStartStep() {
        assertEquals(4, VdUi.setupStep(ShizukuStatus.NOT_RUNNING, true, false, Phase.STOPPED_AGAIN));
        assertEquals(3, VdUi.setupStep(ShizukuStatus.NOT_RUNNING, true, false, Phase.NONE));
        assertEquals(2, VdUi.setupStep(ShizukuStatus.NOT_RUNNING, false, false, Phase.STOPPED_AGAIN));
        assertTrue(VdUi.leavePair(3, 2));
        assertFalse(VdUi.leavePair(2, 2));
    }

    @Test public void startStepCopyFollowsTheVerdict() {
        assertEquals(Copy.VD_STEP4_BODY, VdUi.startBody(Phase.NONE));
        assertEquals(Copy.VD_STEP4_BODY, VdUi.startBody(Phase.STABLE));
        assertEquals(Copy.VD_START_WAITING, VdUi.startBody(Phase.WAITING));
        assertEquals(Copy.VD_START_CONFIRMING, VdUi.startBody(Phase.CONFIRMING));
        assertEquals(Copy.VD_START_STOPPED, VdUi.startBody(Phase.STOPPED_AGAIN));
        assertEquals(Copy.VD_START_NOT_STARTED, VdUi.startBody(Phase.NOT_STARTED));
        assertTrue(VdUi.startFailed(Phase.STOPPED_AGAIN));
        assertTrue(VdUi.startFailed(Phase.NOT_STARTED));
        assertFalse(VdUi.startFailed(Phase.WAITING));
        assertNull(VdUi.startButton(Phase.CONFIRMING));
        assertEquals(Copy.VD_START_STOPPED_BTN, VdUi.startButton(Phase.STOPPED_AGAIN));
        assertEquals(Copy.VD_STEP4_BTN, VdUi.startButton(Phase.NOT_STARTED));
        // 检视 M6：先重试启动，试了两次以上还没起来才强调重新配对
        assertFalse(VdUi.repairEmphasized(Phase.NOT_STARTED, 1));
        assertTrue(VdUi.repairEmphasized(Phase.NOT_STARTED, 2));
        assertFalse(VdUi.repairEmphasized(Phase.STOPPED_AGAIN, 3));
        assertFalse(VdUi.showRepair(Phase.CONFIRMING));
        assertFalse(VdUi.showRepair(Phase.STABLE));
        assertTrue(VdUi.showRepair(Phase.NOT_STARTED));
        // 检视 M6：没有 binder 不等于配对失效；确认中只说还在检查
        assertFalse(Copy.VD_START_NOT_STARTED.contains("一串英文"));
        assertTrue(Copy.VD_REPAIR_BODY.contains("可能"));
        assertFalse(Copy.VD_START_CONFIRMING.contains("秒"));
        // 重新激活页不再写「配对不用再做」（B7 卡点 1），并且指向重新配对
        assertFalse(Copy.VD_REACT_LEAD.contains("配对不用再做"));
        assertTrue(Copy.VD_REACT_LEAD.contains("重新配对"));
        assertEquals(Copy.VD_STEP4_BODY, Copy.VD_REACT2_BODY);
    }

    /** 产品原则（B7）：给只有一部手机的人看，引导里不出现电脑、adb。 */
    @Test public void shizukuGuideNeverAsksForAComputer() throws IllegalAccessException {
        for (CopyClasses.Entry f : CopyClasses.all("VD_")) {
            String v = f.value;
            // IMPL-SPEC §12.10.12 Q9：VD_HC_COST 讲的是代价（以前允许过的电脑也会一直被信任），唯一例外
            if (!f.name.equals("VD_HC_COST")) assertFalse(f.toString(), v.contains("电脑"));
            assertFalse(f.toString(), v.toLowerCase(java.util.Locale.ROOT).contains("adb"));
        }
    }

    /** B7 新状态的调试夹具：启动判定阶段和页面步骤。 */
    @Test public void b7Fixtures() {
        assertEquals(Phase.NOT_STARTED, TestExtras.VdCase.V32.startPhase());
        assertEquals(Phase.STOPPED_AGAIN, TestExtras.VdCase.V33.startPhase());
        assertEquals(Phase.CONFIRMING, TestExtras.VdCase.V35.startPhase());
        assertEquals(Phase.NOT_STARTED, TestExtras.VdCase.V36.startPhase());
        assertEquals(Phase.NONE, TestExtras.VdCase.V11.startPhase());
        for (TestExtras.VdCase c : new TestExtras.VdCase[] {TestExtras.VdCase.V32, TestExtras.VdCase.V33,
                TestExtras.VdCase.V34, TestExtras.VdCase.V35}) {
            assertTrue(c.name(), c.wasReady());
            assertEquals(c.name(), 2, c.setupStep());
        }
        assertFalse(TestExtras.VdCase.V36.wasReady());
        assertEquals(4, TestExtras.VdCase.V36.setupStep());
        assertEquals(ShizukuStatus.NOT_RUNNING, TestExtras.VdCase.V36.shizuku());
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

    /** 检视 m7 定论：60 秒内最多重绑 1 次（重绑本身又失败也算在内），整个会话最多 3 次。 */
    @Test public void rebindAttemptsAreBounded() {
        assertTrue(com.jinyule.mirror.sender.vd.VdError.SERVICE_DIED.retryable);
        assertFalse(com.jinyule.mirror.sender.vd.VdError.NO_PERMISSION.retryable);
        VdCaptureSources.RebindBudget b = new VdCaptureSources.RebindBudget();
        assertTrue(b.tryUse(0));
        assertFalse("重绑后马上又断（重绑失败）→ vd_lost", b.tryUse(5_000));
        assertFalse(b.tryUse(59_999));
        assertTrue(b.tryUse(60_000));
        assertTrue(b.tryUse(130_000));
        assertFalse("整个会话最多 3 次", b.tryUse(500_000));
    }

    /** DAY2 问题 D：乐观恢复回滚不另扣重绑额度，但每次重绑最多回滚一次；没重绑过不能回滚。 */
    @Test public void rollbackOfOptimisticRebindIsFreeButOncePerRebind() {
        VdCaptureSources.RebindBudget b = new VdCaptureSources.RebindBudget();
        assertFalse("还没重绑过", b.tryRollback());
        assertTrue(b.tryUse(0));
        assertTrue("重绑后先接上的助手确认前又死了：撤回，不扣额度", b.tryRollback());
        assertFalse("同一次重绑只回滚一次", b.tryRollback());
        assertFalse("60 秒内的真断开照旧结束", b.tryUse(5_000));
        assertTrue(b.tryUse(60_000));
        assertTrue(b.tryRollback());
    }

    @Test public void serviceLossAndScreenLockHaveExplicitActions() {
        EndReason lost = EndReason.of(EndReason.Kind.VD_LOST, TestExtras.TV, 4);
        assertEquals(Protocol.BYE_VD_LOST, lost.byeCodeForVd());
        SessionUi.Card result = SessionUi.resultCard(lost, 1080, 4);
        assertEquals(SessionUi.CardAction.VD_REACTIVATE, result.firstAction());
        assertEquals(SessionUi.CardAction.VD_USE_SCREEN, result.buttons.get(1).action);
        EndReason lock = EndReason.projectionStopped(TestExtras.TV, 4, true);
        assertEquals(SessionUi.CardAction.VD_SHOW_OPTIONS, SessionUi.resultCard(lock, 1080, 4, 33).firstAction());
        // 检视 m9：Android 10 及以下没有可用的去向，不出这个按钮
        assertTrue(SessionUi.resultCard(lock, 1080, 4, 29).buttons.isEmpty());
        assertEquals(Copy.P_END_LOCK_T, SessionUi.resultCard(lock, 1080, 4, 29).title);
    }

    /** 检视 m4 定论：首页行和操作坞的未就绪提示按 Shizuku 状态区分。 */
    @Test public void notReadyHintsFollowShizukuStatus() {
        assertEquals(Copy.VD_ROW_APP_SETUP, VdUi.rowSub(34, ShizukuStatus.NOT_INSTALLED, true));
        assertEquals(Copy.VD_ROW_APP_SETUP, VdUi.rowSub(34, ShizukuStatus.NOT_RUNNING, false));
        assertEquals(Copy.VD_ROW_APP_REACT, VdUi.rowSub(34, ShizukuStatus.NOT_RUNNING, true));
        assertEquals(Copy.VD_ROW_APP_UNAUTH, VdUi.rowSub(34, ShizukuStatus.NEED_PERMISSION, true));
        assertEquals(Copy.VD_ROW_APP_UNAUTH, VdUi.rowSub(34, ShizukuStatus.PERMISSION_DENIED, true));
        assertEquals(Copy.VD_ROW_APP_OLDSHIZUKU, VdUi.rowSub(34, ShizukuStatus.SERVER_TOO_OLD, true));
        assertEquals(Copy.VD_ROW_APP_SUB, VdUi.rowSub(34, ShizukuStatus.READY, true));
        assertEquals(Copy.VD_ROW_APP_SUB_A12, VdUi.rowSub(31, ShizukuStatus.CONNECTING, true));
        assertEquals(Copy.VD_DOCK_PRE_SETUP, VdUi.dock(34, ShizukuStatus.NOT_INSTALLED, false));
        assertEquals(Copy.VD_DOCK_PRE_REACT, VdUi.dock(34, ShizukuStatus.NOT_RUNNING, true));
        assertEquals(Copy.VD_DOCK_PRE_UNAUTH, VdUi.dock(34, ShizukuStatus.PERMISSION_DENIED, true));
        assertEquals(Copy.VD_DOCK_PRE_OLDSHIZUKU, VdUi.dock(34, ShizukuStatus.SERVER_TOO_OLD, true));
        assertEquals(Copy.VD_DOCK_PRE, VdUi.dock(34, ShizukuStatus.READY, true));
        // 提示和点开始后进的页面一致
        assertEquals(VdUi.Start.REACTIVATE, VdUi.start(true, 34, ShizukuStatus.NOT_RUNNING, true, true));
        assertEquals(VdUi.Start.SETUP, VdUi.start(true, 34, ShizukuStatus.PERMISSION_DENIED, true, true));
    }

    /** 检视 m3：文案里 **…** 标加粗，去掉标记后的文字和规格一致。 */
    @Test public void boldMarkersInCopy() {
        VdUi.Marked m = VdUi.marked(Copy.VD_SETUP_LEAD);
        assertFalse(m.text.contains("*"));
        assertEquals(4, m.bold.length);
        assertEquals("Shizuku", m.text.substring(m.bold[0], m.bold[1]));
        assertEquals("第一次约 5 分钟", m.text.substring(m.bold[2], m.bold[3]));
        VdUi.Marked r = VdUi.marked(Copy.VD_REACT_LEAD);
        assertEquals("每次重启都要重新激活一次", r.text.substring(r.bold[0], r.bold[1]));
        VdUi.Marked plain = VdUi.marked(Copy.VD_OLD_LEAD);
        assertEquals(Copy.VD_OLD_LEAD, plain.text);
        assertEquals(0, plain.bold.length);
        assertEquals("12 月 16 日", Copy.f(Copy.VD_APPS_RECENT_DATE, 12, 16));
    }

    /** 真机走查 §6.3 第 6 条：「在这里点一个视频」只对视频 App 显示；竖屏提示对所有 App；点过以后都不显示。 */
    @Test public void previewHintOnlyForVideoApps() {
        com.jinyule.mirror.sender.vd.TouchMapper land = new com.jinyule.mirror.sender.vd.TouchMapper(1920, 1080, 1920, 1080);
        com.jinyule.mirror.sender.vd.TouchMapper port = new com.jinyule.mirror.sender.vd.TouchMapper(1920, 1080, 1080, 2340);
        VdUi.App bili = new VdUi.App("tv.danmaku.bili", "哔哩哔哩");
        VdUi.App mail = new VdUi.App("com.google.android.gm", "Gmail");
        assertEquals(Copy.VD_PREV_HINT, VdUi.previewHint(live(bili, land, true)));
        assertNull(VdUi.previewHint(live(mail, land, true)));
        assertEquals(Copy.VD_PREV_HINT_PORT, VdUi.previewHint(live(mail, port, true)));
        assertNull(VdUi.previewHint(live(bili, land, false)));
    }

    private static VdUi.Live live(VdUi.App app, com.jinyule.mirror.sender.vd.TouchMapper touch, boolean hint) {
        return new VdUi.Live(app, touch, com.jinyule.mirror.sender.vd.VdAppState.Location.DISPLAY,
                com.jinyule.mirror.sender.vd.VdAppState.Playback.UNKNOWN, false, false, hint, false, 34);
    }

    /** dev-verify-4 A1：预览卡和全屏层底色永远是黑的，日间也用夜间 / 固定颜色；只有描边按主题。 */
    @Test
    public void previewColorsIgnoreDayScreenTokens() {
        VdUi.PreviewColors day = new VdUi.PreviewColors(PhoneColors.DAY);
        VdUi.PreviewColors night = new VdUi.PreviewColors(PhoneColors.NIGHT);
        assertEquals(0xFFF3B54A, day.eyebrow);
        assertEquals(night.eyebrow, day.eyebrow);
        assertEquals(0xFFEFEAE2, day.timer);
        assertEquals(0xFFA8A29A, day.maskText);
        assertEquals(0xFF8C877E, day.maskIcon);
        assertEquals(0xFF8C877E, day.fullLabel);
        assertEquals(0xFFEFEAE2, day.fullIcon);
        assertEquals(0xFF1E1D21, day.fullButton);
        assertNotEquals(PhoneColors.DAY.screenAmber, day.eyebrow);
        assertNotEquals(PhoneColors.DAY.screenText2, day.maskText);
        // 描边：夜间琥珀 55%，日间 rgba(176,116,20,.55)
        assertEquals(0x8CF3B54A, night.border);
        assertEquals(0x8CB07414, day.border);
        assertEquals(0x8CF3B54A, day.ripple);
    }

    /** dev-verify-4 C6：遮罩图标按原型。 */
    @Test
    public void maskIconsFollowPrototype() {
        assertEquals("shield", VdUi.maskIcon(VdUi.Mask.PROTECTED));
        assertEquals("tophone", VdUi.maskIcon(VdUi.Mask.PHONE));
        assertEquals("vd", VdUi.maskIcon(VdUi.Mask.EXITED));
        assertEquals("vd", VdUi.maskIcon(VdUi.Mask.NO_PREVIEW));
        assertEquals("vd", SessionUi.vdAppCard(TestExtras.VdCase.V26.live()).icon);
        assertEquals("tophone", SessionUi.vdAppCard(TestExtras.VdCase.V27.live()).icon);
        assertEquals("shield", SessionUi.vdAppCard(TestExtras.VdCase.V25.live()).icon);
    }

    /** dev-verify-4 C5：竖屏提示行用 info 图标。 */
    @Test
    public void portraitRowUsesInfoIcon() {
        assertEquals("info", VdUi.infoRows(TestExtras.VdCase.V19.live(), false).get(0).icon);
    }

    /** dev-verify-4 A4：路径小标签按「›」切段。 */
    @Test
    public void crumbsSplitPath() {
        assertEquals(java.util.Arrays.asList("设置", "系统管理", "开发者选项", "无线调试"), VdUi.crumbs(Copy.VD_REACT1_PATH));
        assertEquals(java.util.Arrays.asList("设置", "关于手机"), VdUi.crumbs(" 设置 ›› 关于手机 "));
        assertTrue(VdUi.crumbs(null).isEmpty());
    }

    /** dev-verify-4 A2：Shizuku 中途停止的结果卡是失败样式。 */
    @Test
    public void vdLostCardIsFailTone() {
        EndReason lost = EndReason.of(EndReason.Kind.VD_LOST, TestExtras.TV, 4);
        SessionUi.Card card = SessionUi.resultCard(lost, 1080, 0);
        assertEquals(SessionUi.CardTone.FAIL, card.tone);
        assertEquals(Copy.VD_END_LOST_EB, card.eyebrow);
        assertEquals(2, card.buttons.size());
    }

    /** dev-verify-4 D2 / D4：T50 夹具和 V24 一样是单独投 + Shizuku 没在运行；搜「视频」命中 3 个（同原型 V13）。 */
    @Test
    public void fixturesMatchPrototype() {
        assertTrue(TestExtras.VdCase.T50.single());
        assertEquals(ShizukuStatus.NOT_RUNNING, TestExtras.VdCase.T50.shizuku());
        assertTrue(TestExtras.VdCase.T50.wasReady());
        assertTrue(TestExtras.VdCase.V24.wasReady());
        int hits = 0;
        for (VdUi.App app : TestExtras.apps()) if (app.label.contains(Copy.VD_TEST_QUERY)) hits++;
        assertEquals(3, hits);
    }

    /** WP-V-verify §7.3 第 1 条：输入法弹着时第一次返回只收起输入法，再按才关页；什么都没开时交给系统。 */
    @Test
    public void backClosesImeBeforePage() {
        assertEquals(VdUi.Back.HIDE_IME, VdUi.back(true, false, true));
        assertEquals(VdUi.Back.CLOSE_PAGE, VdUi.back(false, false, true));
        assertEquals(VdUi.Back.CLOSE_FULL, VdUi.back(false, true, false));
        assertEquals(VdUi.Back.NONE, VdUi.back(true, false, false));
        assertEquals(VdUi.Back.NONE, VdUi.back(false, false, false));
    }

    /** dev-verify-4 R3-1：全屏层开着、要换上的不是它本身时，先关全屏（恢复系统栏）。 */
    @Test
    public void replacingFullscreenClosesIt() {
        assertTrue(VdUi.closesFull(true, false));
        assertFalse(VdUi.closesFull(true, true));
        assertFalse(VdUi.closesFull(false, false));
        assertFalse(VdUi.closesFull(false, true));
    }

    /** 用户 12-19 夜：选过 App 后「投什么」面板里给「换一个 App」；没选过、或这台手机单独投用不了时不给。 */
    @Test
    public void changeAppLinkOnlyAfterPickOnSupportedPhone() {
        VdUi.App bili = new VdUi.App("tv.danmaku.bili", "哔哩哔哩");
        for (Route r : Route.values()) {
            assertFalse(r.name(), VdUi.changeAppLink(r, null));
            assertEquals(r.name(), !r.disabled(), VdUi.changeAppLink(r, bili));
        }
        assertFalse(VdUi.changeAppLink(Route.UNSUPPORTED, bili));
        assertFalse(VdUi.changeAppLink(Route.NO_WIRELESS, bili));
        assertTrue(VdUi.changeAppLink(Route.READY_HELPER, bili));
        assertTrue(VdUi.changeAppLink(Route.READY_SHIZUKU, bili));
        assertTrue(VdUi.changeAppLink(Route.SHIZUKU_LEGACY, bili));
        assertTrue("要先设置时也能先换好 App", VdUi.changeAppLink(Route.SETUP, bili));
    }

    /** WP-V-verify §7.3 第 3 条：App 在手机上、声音转不到电视时，「电视上：X」行不再写「声音只从电视出」。 */
    @Test
    public void appRowSubFollowsAudioRoute() {
        assertEquals(Copy.VD_APP_ROW_SUB, VdUi.appRowSub(TestExtras.VdCase.V17.live()));
        assertEquals(Copy.VD_APP_ROW_SUB_ONPHONE, VdUi.appRowSub(TestExtras.VdCase.V27.live()));
        assertEquals(Copy.VD_APP_ROW_SUB_AUDIO_PHONE, VdUi.appRowSub(TestExtras.VdCase.V28.live()));
        // dev-verify-4 R3-2：副文单行，不比 V17 那条长（那条在 360 dp 宽单行放得下）
        int base = Copy.VD_APP_ROW_SUB.codePointCount(0, Copy.VD_APP_ROW_SUB.length());
        for (String sub : new String[] {Copy.VD_APP_ROW_SUB_ONPHONE, Copy.VD_APP_ROW_SUB_AUDIO_PHONE}) {
            assertTrue(sub, sub.codePointCount(0, sub.length()) <= base);
            assertTrue(sub, sub.endsWith(" · 点这里换一个 App"));
        }
    }

    /** 后台重新读的 App 列表和缓存的比较：包名和名字相同就算没变。 */
    @Test
    public void appEqualityByPackageAndLabel() {
        assertEquals(new VdUi.App("a.b", "甲"), new VdUi.App("a.b", "甲"));
        assertNotEquals(new VdUi.App("a.b", "甲"), new VdUi.App("a.b", "乙"));
        assertEquals(TestExtras.apps(), new java.util.ArrayList<>(TestExtras.apps()));
    }

    /** 复检 M3：面板副文按快照阶段，确认中不说「已设置好」。 */
    @Test public void optionStateWhileConfirming() {
        VdUi.App app = new VdUi.App("tv.example", "示例");
        assertEquals(Copy.VD_STATE_CONFIRMING,
                VdUi.optionState(34, ShizukuStatus.READY, Phase.CONFIRMING, true, app));
        assertEquals(Copy.f(Copy.VD_STATE_READY, "示例"),
                VdUi.optionState(34, ShizukuStatus.READY, Phase.STABLE, true, app));
        assertEquals(Copy.VD_STATE_OLDSHIZUKU,
                VdUi.optionState(34, ShizukuStatus.SERVER_TOO_OLD, Phase.CONFIRMING, true, app));
        assertFalse(Copy.VD_STATE_CONFIRMING.contains("秒"));
    }
}
