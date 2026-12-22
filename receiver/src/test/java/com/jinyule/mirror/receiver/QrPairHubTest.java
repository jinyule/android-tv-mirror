package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.PairQr;
import com.jinyule.mirror.proto.Protocol;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * {@link QrPairHub}：用假时钟、假计时器、假连接走 DESIGN-qr-pairing §6 的时序表和 §7.3 / §7.4 的规则
 * （含用户 12-19 拍板 Q3-A 的「一个码、别人换不掉、写来自谁、限频」和 Q2-B 的 5 分钟）。
 */
public class QrPairHubTest {
    static final String QR = "WIFI:T:ADB;S:studio-k3j9x;P:Xy7Qp2Lm9Rt4;;";

    /** 假连接：记下收到的 PAIR_QR_STATE。 */
    static final class FakePeer implements QrPairHub.Peer {
        final List<PairQr.State> got = new ArrayList<PairQr.State>();
        boolean closed;

        @Override
        public void send(Message m) {
            assertEquals(Protocol.PAIR_QR_STATE, m.type);
            if (!closed) got.add(PairQr.parseState(m.kv()));
        }

        @Override
        public void close() {
            closed = true;
        }

        PairQr.State last() {
            return got.isEmpty() ? null : got.get(got.size() - 1);
        }
    }

    /** 假环境：手动拨的时钟和计时器；postUi 立即执行；launchUi 记次数。 */
    static final class FakeEnv implements QrPairHub.Env {
        long now = 1_000_000;
        boolean prompt;
        boolean casting;
        /** 正在投屏的手机 id（第 33 轮）；null = 投屏会话没带 id（按「另一台」处理）。 */
        String castingPhone = "other-phone";
        boolean launchOk = true;
        int launches;
        final List<long[]> due = new ArrayList<long[]>();
        final List<Runnable> tasks = new ArrayList<Runnable>();

        @Override
        public long nowMs() {
            return now;
        }

        @Override
        public boolean takeoverPromptVisible() {
            return prompt;
        }

        @Override
        public boolean casting() {
            return casting;
        }

        @Override
        public String castingPhoneId() {
            if (!casting) return null;
            return castingPhone == null ? "" : castingPhone;
        }

        @Override
        public boolean launchUi() {
            launches++;
            return launchOk;
        }

        @Override
        public QrPairHub.Cancellable schedule(final Runnable r, long delayMs) {
            final long[] slot = {now + delayMs, 0};
            due.add(slot);
            tasks.add(r);
            return new QrPairHub.Cancellable() {
                @Override
                public void cancel() {
                    slot[1] = 1;
                }
            };
        }

        @Override
        public void postUi(Runnable r) {
            r.run();
        }

        /** 时钟拨到 now + ms，按到点顺序执行到期的计时。 */
        void advance(long ms) {
            long target = now + ms;
            while (true) {
                int best = -1;
                for (int i = 0; i < due.size(); i++) {
                    long[] s = due.get(i);
                    if (s[1] == 0 && s[0] <= target && (best < 0 || s[0] < due.get(best)[0])) best = i;
                }
                if (best < 0) break;
                long[] s = due.get(best);
                s[1] = 1;
                now = Math.max(now, s[0]);
                tasks.get(best).run();
            }
            now = target;
        }
    }

    /** 假页面：记下收到的 View。 */
    static final class FakeUi implements QrPairHub.UiListener {
        final List<QrPairHub.View> views = new ArrayList<QrPairHub.View>();

        @Override
        public void onQrView(QrPairHub.View v) {
            views.add(v);
        }

        QrPairHub.View last() {
            return views.get(views.size() - 1);
        }
    }

    FakeEnv env;
    QrPairHub hub;
    FakeUi ui;
    final Object page = new Object();

    @Before
    public void setUp() {
        env = new FakeEnv();
        hub = new QrPairHub(env);
        ui = new FakeUi();
        hub.setUiListener(ui);
    }

    @After
    public void tearDown() {
        QrPairHub.setPageWatcher(null);
    }

    /** 假等待页：记下「二维码页在不在」的变化。 */
    static final class FakeWatcher implements QrPairHub.PageWatcher {
        final List<Boolean> got = new ArrayList<Boolean>();

        @Override
        public void onQrPage(boolean up) {
            got.add(up);
        }
    }

    static PairQr.Show show(String sid, String id, String name) {
        return new PairQr.Show(sid, id, name, QR, Protocol.PAIR_QR_TTL_MS);
    }

    static QrMatrix matrix() {
        return QrMatrix.encode(QR, QrPairPolicy.MAX_QR_VERSION);
    }

    /** show 后页面 onResume，返回连接。 */
    FakePeer showAndResume(String sid, String id, String name) {
        FakePeer p = new FakePeer();
        hub.onShow(p, show(sid, id, name), matrix());
        hub.uiResumed(page);
        return p;
    }

    // ---------------- 显示 ----------------

    @Test
    public void shownOnlyAfterPageResumes() {
        FakePeer p = new FakePeer();
        hub.onShow(p, show("sid0000a", "A", "iQOO 12"), matrix());
        assertEquals("拉起页面", 1, env.launches);
        assertTrue("onResume 之前不回 shown", p.got.isEmpty());
        assertSame(QrPairHub.View.Phase.QR, ui.last().phase);
        assertEquals("iQOO 12", ui.last().name);
        assertNotNull(ui.last().matrix);
        env.advance(500);
        QrPairHub.View v = hub.uiResumed(page);
        assertSame(QrPairHub.View.Phase.QR, v.phase);
        PairQr.State st = p.last();
        assertTrue(st.isShown());
        assertEquals("sid0000a", st.sid);
        assertEquals("5 分钟（Q2-B）", 300_000L, st.ttlMs);
        assertFalse(p.closed);
        // 显示期从显示出来那一刻起算
        assertEquals(env.now + 300_000L, hub.view().deadlineMs);
        // 再 resume 一次不重复回
        hub.uiPaused(page);
        hub.uiResumed(page);
        assertEquals(1, p.got.size());
    }

    @Test
    public void nameIsSanitizedForFromLine() {
        FakePeer p = new FakePeer();
        hub.onShow(p, show("sid0000a", "A", "  我的\u200b手机\t很长很长很长很长很长很长很长很长很长很长很长很长很长很长 "), matrix());
        String n = hub.view().name;
        assertTrue(n, n.startsWith("我的 手机 很长"));
        assertTrue(n.codePointCount(0, n.length()) <= TakeoverPolicy.MAX_NAME_CHARS + 1);
        hub.onShow(new FakePeer(), show("sid0000b", "A", ""), matrix());
        assertEquals("没名字：页面用 _noname", "", hub.view().name);
    }

    @Test
    public void pageNotResumedInTwoSecondsRefusesError() {
        FakePeer p = new FakePeer();
        hub.onShow(p, show("sid0000a", "A", "x"), matrix());
        env.advance(QrPairHub.SHOWN_WAIT_MS);
        assertTrue(p.last().isRefused());
        assertEquals(Protocol.PAIR_QR_WHY_ERROR, p.last().why);
        assertTrue(p.closed);
        assertSame(QrPairHub.View.Phase.NONE, ui.last().phase);
        // 晚到的 onResume 什么都不发
        assertSame(QrPairHub.View.Phase.NONE, hub.uiResumed(page).phase);
        assertEquals(1, p.got.size());
    }

    @Test
    public void launchFailureRefusesErrorImmediately() {
        env.launchOk = false;
        FakePeer p = new FakePeer();
        hub.onShow(p, show("sid0000a", "A", "x"), matrix());
        assertTrue(p.last().isRefused());
        assertEquals(Protocol.PAIR_QR_WHY_ERROR, p.last().why);
        assertTrue(p.closed);
        assertSame(QrPairHub.View.Phase.NONE, hub.view().phase);
    }

    @Test
    public void castingFlagPicksT53() {
        env.casting = true;
        showAndResume("sid0000a", "A", "x");
        assertTrue(hub.view().casting);
    }

    /** 第 33 轮：要配对的就是正在投屏的这台手机 → T52 整页大码；别的手机在投、或判断不了 → T53 卡片。 */
    @Test
    public void samePhoneCastingGetsFullPageOtherPhoneGetsCard() {
        env.casting = true;
        env.castingPhone = "A";
        FakePeer a = showAndResume("sid0000a", "A", "x");
        assertFalse("同一台手机在投：整页版", hub.view().casting);
        assertTrue(a.last().isShown());
        // 之后投屏结束、播放页关掉：本来就是整页版，什么都不换
        int views = ui.views.size();
        env.casting = false;
        hub.onPlayerGone(false);
        hub.uiTick();
        tickSeconds(3);
        assertEquals(views, ui.views.size());
        hub.uiBack(page);

        env.casting = true;
        env.castingPhone = "B";
        showAndResume("sid0000b", "A", "x");
        assertTrue("别的手机在投：卡片版", hub.view().casting);
        hub.uiBack(page);

        env.castingPhone = "";
        showAndResume("sid0000c", "A", "x");
        assertTrue("投屏的手机没带 id：判断不了，按别的手机", hub.view().casting);
        hub.uiBack(page);

        env.castingPhone = "A";
        showAndResume("sid0000d", "", "x");
        assertTrue("要配对的手机没带 id：按别的手机", hub.view().casting);
    }

    // ---------------- 第 32 轮：投屏中叠码时会话中途结束 ----------------

    /** 页面每秒刷新一次：拨 1 秒、tick。 */
    void tickSeconds(int n) {
        for (int i = 0; i < n; i++) {
            env.advance(1000);
            hub.uiTick();
        }
    }

    @Test
    public void castEndSwitchesToIdleAfterTwoSeconds() {
        env.casting = true;
        FakePeer a = showAndResume("sid0000a", "A", "手机A");
        QrPairHub.View before = hub.view();
        hub.uiTick();
        tickSeconds(3);
        assertTrue("一直在投屏：不换", hub.view().casting);
        env.casting = false;
        hub.uiTick(); // 第一次看到不在投屏：开始数
        assertTrue(hub.view().casting);
        tickSeconds(1);
        assertTrue("才 1 秒：不换", hub.view().casting);
        tickSeconds(1);
        QrPairHub.View v = hub.view();
        assertFalse("连续 2 秒不在投屏：换成不在投屏版（T52）", v.casting);
        assertFalse(ui.last().casting);
        assertSame(QrPairHub.View.Phase.QR, v.phase);
        assertSame("码不变", before.matrix, v.matrix);
        assertEquals("显示期不变", before.deadlineMs, v.deadlineMs);
        assertEquals("sid0000a", v.sid);
        assertEquals("手机A", v.name);
        int views = ui.views.size();
        tickSeconds(3);
        assertEquals("换过就不再换", views, ui.views.size());
        // 之后配好：T54 用不在投屏版
        hub.onHide(a, new PairQr.Hide("sid0000a", "A", Protocol.PAIR_QR_WHY_PAIRED));
        assertSame(QrPairHub.View.Phase.PAIRED, hub.view().phase);
        assertFalse(hub.view().casting);
    }

    @Test
    public void playerGoneSwitchesAtOnceAndCodeStays() {
        env.casting = true;
        FakePeer a = showAndResume("sid0000a", "A", "x");
        QrPairHub.View before = hub.view();
        // 会话结束，播放页结束卡 2 秒到点只关自己：二维码页当场换成 T52，码、显示期不变，手机不收到任何撤码
        env.casting = false;
        env.advance(2000);
        hub.onPlayerGone(false);
        assertFalse(hub.view().casting);
        assertSame(QrPairHub.View.Phase.QR, hub.view().phase);
        assertSame(before.matrix, hub.view().matrix);
        assertEquals(before.deadlineMs, hub.view().deadlineMs);
        assertTrue("只回过 shown", a.last().isShown());
        assertEquals(1, a.got.size());
        assertFalse(a.closed);
        // 再来一次不动
        int views = ui.views.size();
        hub.onPlayerGone(false);
        tickSeconds(3);
        assertEquals(views, ui.views.size());
        // 之后配好：T54 不在投屏版，2 秒关页
        hub.onHide(a, new PairQr.Hide("sid0000a", "A", Protocol.PAIR_QR_WHY_PAIRED));
        assertFalse(hub.view().casting);
        env.advance(TvTokens.Motion.QR_DONE_MS);
        assertSame(QrPairHub.View.Phase.NONE, hub.view().phase);
    }

    @Test
    public void playerGoneNoOpWhenCastingOrIdleOrNoPage() {
        hub.onPlayerGone(false);
        assertSame(QrPairHub.View.Phase.NONE, hub.view().phase);
        showAndResume("sid0000a", "A", "x");
        int views = ui.views.size();
        hub.onPlayerGone(false);
        assertEquals("不在投屏版：不动", views, ui.views.size());
        hub.uiBack(page);
        env.casting = true;
        showAndResume("sid0000b", "A", "x");
        views = ui.views.size();
        hub.onPlayerGone(false);
        assertTrue("还在投屏（新会话）：不换", hub.view().casting);
        assertEquals(views, ui.views.size());
    }

    @Test
    public void castBackWithinOneSecondDoesNotSwitch() {
        env.casting = true;
        showAndResume("sid0000a", "A", "x");
        int views = ui.views.size();
        // 换手机接管的空档：旧会话关了，1 秒内新会话建起来
        env.casting = false;
        hub.uiTick();
        env.advance(1000);
        env.casting = true;
        hub.uiTick();
        tickSeconds(1);
        // 又断一下、又投上：重新数，不累计
        env.casting = false;
        hub.uiTick();
        env.advance(1000);
        hub.uiTick();
        env.casting = true;
        tickSeconds(3);
        assertTrue("一直是投屏版", hub.view().casting);
        assertEquals("页面没收到新内容（没闪）", views, ui.views.size());
    }

    @Test
    public void idleQrNeverSwitches() {
        showAndResume("sid0000a", "A", "x");
        int views = ui.views.size();
        hub.uiTick();
        tickSeconds(3);
        assertFalse(hub.view().casting);
        assertEquals(views, ui.views.size());
    }

    @Test
    public void castT55SwitchesAndStillClosesOnTime() {
        env.casting = true;
        showAndResume("sid0000a", "A", "x");
        env.advance(Protocol.PAIR_QR_TTL_MS);
        assertSame(QrPairHub.View.Phase.EXPIRED, hub.view().phase);
        assertTrue(hub.view().casting);
        env.casting = false;
        hub.uiTick();
        tickSeconds(2);
        assertSame("投屏版 T55 换成不在投屏版", QrPairHub.View.Phase.EXPIRED, hub.view().phase);
        assertFalse(hub.view().casting);
        env.advance(TvTokens.Motion.QR_GONE_MS - 2000);
        assertSame("换了版也照样 3 秒到点关页", QrPairHub.View.Phase.NONE, hub.view().phase);
    }

    // ---------------- 第 34 轮：播放页是任务的根时也只关播放页，二维码页关掉时先拉起等待页 ----------------

    /** 投屏中叠码（samePhone：同一台手机 → 整页版；否则卡片版），会话结束、播放页只关自己（root：播放页是任务的根）。 */
    FakePeer castThenPlayerGone(String sid, boolean samePhone, boolean root) {
        env.casting = true;
        env.castingPhone = samePhone ? "A" : "other-phone";
        FakePeer a = showAndResume(sid, "A", "x");
        assertEquals(!samePhone, hub.view().casting);
        env.casting = false;
        env.advance(2000);
        hub.onPlayerGone(root);
        assertSame("码还在", QrPairHub.View.Phase.QR, hub.view().phase);
        assertFalse("不在投屏版", hub.view().casting);
        return a;
    }

    /** 根 / 非根 × 配好 / 返回 / 到时（× 整页版 / 卡片版）：只有根才让页面先拉起等待页；hub 里存的还是普通的 NONE。 */
    @Test
    public void closingAfterRootPlayerGoneLaunchesWaiting() {
        String[] hows = {"配好", "返回", "到时"};
        int n = 0;
        for (boolean root : new boolean[] {false, true}) {
            for (boolean same : new boolean[] {false, true}) {
                for (String how : hows) {
                    setUp();
                    String sid = "sid000" + (char) ('a' + n++) + "x";
                    String what = (root ? "播放页是根" : "等待页在下面") + (same ? "、整页版" : "、卡片版") + "、" + how;
                    FakePeer a = castThenPlayerGone(sid, same, root);
                    int views = ui.views.size();
                    if (how.equals("配好")) {
                        hub.onHide(a, new PairQr.Hide(sid, "A", Protocol.PAIR_QR_WHY_PAIRED));
                        assertSame(what, QrPairHub.View.Phase.PAIRED, ui.last().phase);
                        env.advance(TvTokens.Motion.QR_DONE_MS);
                    } else if (how.equals("返回")) {
                        hub.uiBack(page);
                    } else {
                        env.advance(Protocol.PAIR_QR_TTL_MS);
                        assertSame(what, QrPairHub.View.Phase.EXPIRED, ui.last().phase);
                        env.advance(TvTokens.Motion.QR_GONE_MS);
                    }
                    assertTrue(what, ui.views.size() > views);
                    assertSame(what, QrPairHub.View.Phase.NONE, ui.last().phase);
                    assertEquals(what + "：先拉起等待页", root, ui.last().thenWaiting());
                    assertSame(what + "：hub 里存的是普通 NONE", QrPairHub.View.NONE, hub.view());
                    for (int i = views; i < ui.views.size() - 1; i++) {
                        assertFalse(what + "：只在最后关页那一下", ui.views.get(i).thenWaiting());
                    }
                }
            }
        }
    }

    /** 标志关一次页就清掉：下一个码（没有播放页在它下面结束过）关页时不再拉起等待页。 */
    @Test
    public void rootFlagClearsAfterOneClose() {
        castThenPlayerGone("sid0000a", true, true);
        hub.uiBack(page);
        assertTrue(ui.last().thenWaiting());
        showAndResume("sid0000b", "A", "x");
        hub.uiBack(page);
        assertSame(QrPairHub.View.Phase.NONE, ui.last().phase);
        assertFalse(ui.last().thenWaiting());
    }

    /** 被切走（主页键、屏保、新的播放页盖上来）不拉起等待页；关页时又在投屏（新播放页会盖上来）也不拉。 */
    @Test
    public void rootFlagIgnoredWhenPageLeftOrCastingAgain() {
        castThenPlayerGone("sid0000a", false, true);
        hub.uiPaused(page);
        hub.uiStopped(page);
        assertSame(QrPairHub.View.Phase.NONE, ui.last().phase);
        assertFalse("被切走：不把镜投拉回前台", ui.last().thenWaiting());

        setUp();
        castThenPlayerGone("sid0000b", false, true);
        env.casting = true;
        hub.uiBack(page);
        assertFalse("新的投屏已经开始：播放页会盖上来", ui.last().thenWaiting());
    }

    /**
     * 第 35 轮（DAY2-review5 m1）：页面已 onPause、还没 onStop（按了主页键还没切走、系统弹窗盖在上面）时到点关页，
     * 不拉起等待页；又 onResume 回到前台后到点关页照旧拉起。
     */
    @Test
    public void rootFlagIgnoredWhenPagePausedButNotStopped() {
        // 配好后 T54 到点
        FakePeer a = castThenPlayerGone("sid0000a", true, true);
        hub.onHide(a, new PairQr.Hide("sid0000a", "A", Protocol.PAIR_QR_WHY_PAIRED));
        hub.uiPaused(page);
        env.advance(TvTokens.Motion.QR_DONE_MS);
        assertSame(QrPairHub.View.Phase.NONE, ui.last().phase);
        assertFalse("T54 到点时页面已 onPause：不拉起等待页", ui.last().thenWaiting());

        // 显示期到点后 T55 到点
        setUp();
        castThenPlayerGone("sid0000b", false, true);
        hub.uiPaused(page);
        env.advance(Protocol.PAIR_QR_TTL_MS);
        env.advance(TvTokens.Motion.QR_GONE_MS);
        assertSame(QrPairHub.View.Phase.NONE, ui.last().phase);
        assertFalse("T55 到点时页面已 onPause：不拉", ui.last().thenWaiting());

        // 手机撤码
        setUp();
        FakePeer c = castThenPlayerGone("sid0000c", true, true);
        hub.uiPaused(page);
        hub.onHide(c, new PairQr.Hide("sid0000c", "A", Protocol.PAIR_QR_WHY_CANCEL));
        assertSame(QrPairHub.View.Phase.NONE, ui.last().phase);
        assertFalse("手机撤码时页面已 onPause：不拉", ui.last().thenWaiting());

        // onPause 之后又 onResume（弹窗收起）：回到前台，到点照旧拉起
        setUp();
        FakePeer d = castThenPlayerGone("sid0000d", true, true);
        hub.uiPaused(page);
        hub.uiResumed(page);
        hub.onHide(d, new PairQr.Hide("sid0000d", "A", Protocol.PAIR_QR_WHY_PAIRED));
        env.advance(TvTokens.Motion.QR_DONE_MS);
        assertTrue("回到前台后 T54 到点：先拉起等待页", ui.last().thenWaiting());
    }

    /** 二维码页已经关了才收到播放页结束（没码）：什么都不记，下一个码照常。 */
    @Test
    public void playerGoneWithoutPageRecordsNothing() {
        hub.onPlayerGone(true);
        showAndResume("sid0000a", "A", "x");
        hub.uiBack(page);
        assertFalse(ui.last().thenWaiting());
    }

    // ---------------- Q3-A：一个码、别人换不掉、限频 ----------------

    @Test
    public void otherPhoneIsRefusedBusyAndCurrentCodeStays() {
        FakePeer a = showAndResume("sid0000a", "A", "手机A");
        FakePeer b = new FakePeer();
        hub.onShow(b, show("sid0000b", "B", "手机B"), matrix());
        assertTrue(b.last().isRefused());
        assertEquals(Protocol.PAIR_QR_WHY_BUSY, b.last().why);
        assertTrue(b.closed);
        assertEquals("当前的码没变", "sid0000a", hub.view().sid);
        assertEquals("手机A", hub.view().name);
        assertEquals("A 没收到任何撤码", 1, a.got.size());
        assertFalse(a.closed);
    }

    @Test
    public void samePhoneReplacesOnNewConnection() {
        FakePeer a1 = showAndResume("sid0000a", "A", "手机A");
        FakePeer a2 = new FakePeer();
        hub.onShow(a2, show("sid0000c", "A", "手机A"), matrix());
        // 旧 sid 收 hidden replaced 后关；页面已在前台，同一个页面直接换码并回 shown
        assertTrue(a1.last().isHidden());
        assertEquals(Protocol.PAIR_QR_WHY_REPLACED, a1.last().why);
        assertTrue(a1.closed);
        assertTrue(a2.last().isShown());
        assertEquals("sid0000c", a2.last().sid);
        assertEquals("sid0000c", hub.view().sid);
        assertEquals("没有重新拉起页面", 1, env.launches);
    }

    @Test
    public void samePhoneReplacesOnSameConnectionWithoutClosingIt() {
        FakePeer a = showAndResume("sid0000a", "A", "手机A");
        hub.onShow(a, show("sid0000c", "A", "手机A"), matrix());
        assertEquals(3, a.got.size());
        assertEquals(Protocol.PAIR_QR_WHY_REPLACED, a.got.get(1).why);
        assertEquals("sid0000a", a.got.get(1).sid);
        assertTrue(a.got.get(2).isShown());
        assertFalse("同一条连接上换码不关连接", a.closed);
    }

    @Test
    public void rateLimitedAfterFiveShows() {
        FakePeer a = showAndResume("sid0000a", "A", "x");
        for (int i = 0; i < 4; i++) hub.onShow(a, show("sid0001" + i, "A", "x"), matrix());
        FakePeer extra = new FakePeer();
        hub.onShow(extra, show("sid00099", "A", "x"), matrix());
        assertEquals(Protocol.PAIR_QR_WHY_RATE, extra.last().why);
        assertTrue(extra.closed);
        env.advance(QrPairPolicy.RATE_WINDOW_MS);
    }

    @Test
    public void takeoverPromptVisibleRefusesPrompt() {
        env.prompt = true;
        FakePeer p = new FakePeer();
        hub.onShow(p, show("sid0000a", "A", "x"), matrix());
        assertEquals(Protocol.PAIR_QR_WHY_PROMPT, p.last().why);
        assertEquals(0, env.launches);
    }

    @Test
    public void atMostTwoConnections() {
        assertTrue(hub.openChannel());
        assertTrue(hub.openChannel());
        assertFalse(hub.openChannel());
        hub.onPeerClosed(new FakePeer());
        assertTrue(hub.openChannel());
    }

    // ---------------- 等待页暗场接缝（合并 scan-tv 0269c19） ----------------

    @Test
    public void showWakesWaitingPageAndStaysUpUntilAfterPageCloses() {
        FakeWatcher w = new FakeWatcher();
        QrPairHub.setPageWatcher(w);
        FakePeer a = new FakePeer();
        hub.onShow(a, show("sid0000a", "A", "手机A"), matrix());
        assertEquals("show 一到（拉起页面之前）就叫醒等待页", java.util.Arrays.asList(true), w.got);
        hub.uiResumed(page);
        // 同一台手机再显示一次：页面还在，不重复通知
        hub.onShow(a, show("sid0000b", "A", "手机A"), matrix());
        hub.onHide(a, new PairQr.Hide("sid0000b", "A", Protocol.PAIR_QR_WHY_PAIRED));
        assertEquals("T54 后续页也算开着", java.util.Arrays.asList(true), w.got);
        env.advance(TvTokens.Motion.QR_DONE_MS);
        assertSame(QrPairHub.View.Phase.NONE, hub.view().phase);
        assertEquals("关页时通知一次", java.util.Arrays.asList(true, false), w.got);
    }

    @Test
    public void refusedShowDoesNotWakeAndLaunchFailureClosesAgain() {
        FakeWatcher w = new FakeWatcher();
        QrPairHub.setPageWatcher(w);
        env.prompt = true;
        FakePeer p = new FakePeer();
        hub.onShow(p, show("sid0000a", "A", "x"), matrix());
        assertTrue(p.last().isRefused());
        assertTrue("被拒的 show 不叫醒", w.got.isEmpty());
        env.prompt = false;
        env.launchOk = false;
        hub.onShow(new FakePeer(), show("sid0000b", "B", "y"), matrix());
        assertEquals("拉不起页面：叫醒后马上放回", java.util.Arrays.asList(true, false), w.got);
    }

    @Test
    public void pageWatcherAndPageUpFollowInstalledHub() {
        QrPairHub old = QrPairHub.get();
        try {
            QrPairHub.install(hub);
            assertFalse(QrPairHub.pageUp());
            FakeWatcher stale = new FakeWatcher();
            FakeWatcher w = new FakeWatcher();
            QrPairHub.setPageWatcher(stale);
            QrPairHub.setPageWatcher(w);
            QrPairHub.clearPageWatcher(stale);
            showAndResume("sid0000a", "A", "x");
            assertTrue("等待页新建时据此对齐", QrPairHub.pageUp());
            assertTrue("被换掉的旧页面实例收不到", stale.got.isEmpty());
            assertEquals(java.util.Arrays.asList(true), w.got);
            QrPairHub.clearPageWatcher(w);
            hub.uiStopped(page);
            assertFalse(QrPairHub.pageUp());
            assertEquals("撤掉以后不再通知", java.util.Arrays.asList(true), w.got);
            QrPairHub.install(null);
            assertFalse("hub 没装", QrPairHub.pageUp());
        } finally {
            QrPairHub.install(old);
        }
    }

    // ---------------- §6 撤码时序 ----------------

    @Test
    public void pairedHidesInSameFrameThenT54ForTwoSeconds() {
        FakePeer a = showAndResume("sid0000a", "A", "手机A");
        hub.onHide(a, new PairQr.Hide("sid0000a", "A", Protocol.PAIR_QR_WHY_PAIRED));
        assertSame("码卡同一帧消失，换成 T54", QrPairHub.View.Phase.PAIRED, ui.last().phase);
        assertNull("T54 不带矩阵", ui.last().matrix);
        assertTrue(a.last().isHidden());
        assertEquals(Protocol.PAIR_QR_WHY_PHONE, a.last().why);
        assertTrue(a.closed);
        env.advance(TvTokens.Motion.QR_DONE_MS - 1);
        assertSame(QrPairHub.View.Phase.PAIRED, hub.view().phase);
        env.advance(1);
        assertSame("2 秒后关页", QrPairHub.View.Phase.NONE, hub.view().phase);
    }

    @Test
    public void failedShowsT55ForThreeSecondsAndAnyKeyCloses() {
        FakePeer a = showAndResume("sid0000a", "A", "x");
        hub.onHide(a, new PairQr.Hide("sid0000a", "A", Protocol.PAIR_QR_WHY_FAILED));
        assertSame(QrPairHub.View.Phase.FAILED, hub.view().phase);
        env.advance(1000);
        hub.uiOtherKey(page);
        assertSame("期间按任意键立即关", QrPairHub.View.Phase.NONE, hub.view().phase);
    }

    @Test
    public void cancelFallbackTimeoutCloseDirectly() {
        String[] whys = {Protocol.PAIR_QR_WHY_CANCEL, Protocol.PAIR_QR_WHY_FALLBACK, Protocol.PAIR_QR_WHY_TIMEOUT};
        int i = 0;
        for (String why : whys) {
            env.advance(QrPairPolicy.RATE_WINDOW_MS);
            String sid = "sid000a" + (i++);
            FakePeer a = showAndResume(sid, "A", "x");
            hub.onHide(a, new PairQr.Hide(sid, "A", why));
            assertSame(why, QrPairHub.View.Phase.NONE, hub.view().phase);
            assertEquals(Protocol.PAIR_QR_WHY_PHONE, a.last().why);
        }
    }

    @Test
    public void ttlExpiresAtFiveMinutesThenT55() {
        FakePeer a = showAndResume("sid0000a", "A", "x");
        env.advance(Protocol.PAIR_QR_TTL_MS - 1);
        assertSame(QrPairHub.View.Phase.QR, hub.view().phase);
        env.advance(1);
        assertSame(QrPairHub.View.Phase.EXPIRED, hub.view().phase);
        assertEquals(Protocol.PAIR_QR_WHY_TTL, a.last().why);
        assertTrue(a.closed);
        env.advance(TvTokens.Motion.QR_GONE_MS);
        assertSame(QrPairHub.View.Phase.NONE, hub.view().phase);
        // 手机晚到的 hide timeout：码已撤，回 hidden gone
        FakePeer late = new FakePeer();
        hub.onHide(late, new PairQr.Hide("sid0000a", "A", Protocol.PAIR_QR_WHY_TIMEOUT));
        assertEquals(Protocol.PAIR_QR_WHY_GONE, late.last().why);
        assertTrue(late.closed);
        // 撤码后别的手机可以显示了
        FakePeer b = showAndResume("sid0000b", "B", "y");
        assertTrue(b.last().isShown());
    }

    @Test
    public void backKeyClosesWithUser() {
        FakePeer a = showAndResume("sid0000a", "A", "x");
        hub.uiBack(page);
        assertSame(QrPairHub.View.Phase.NONE, hub.view().phase);
        assertEquals(Protocol.PAIR_QR_WHY_USER, a.last().why);
        assertTrue(a.closed);
    }

    @Test
    public void otherKeysAreSwallowedWhileShowing() {
        FakePeer a = showAndResume("sid0000a", "A", "x");
        hub.uiOtherKey(page);
        assertSame(QrPairHub.View.Phase.QR, hub.view().phase);
        assertEquals(1, a.got.size());
    }

    @Test
    public void pageStoppedClosesWithLeft() {
        FakePeer a = showAndResume("sid0000a", "A", "x");
        hub.uiPaused(page);
        hub.uiStopped(page);
        assertSame(QrPairHub.View.Phase.NONE, hub.view().phase);
        assertEquals(Protocol.PAIR_QR_WHY_LEFT, a.last().why);
    }

    @Test
    public void staleOnStopFromOldPageIsIgnored() {
        FakePeer a = showAndResume("sid0000a", "A", "x");
        hub.onHide(a, new PairQr.Hide("sid0000a", "A", Protocol.PAIR_QR_WHY_CANCEL));
        // 页面在关；新 show 拉起新的页面实例
        FakePeer b = new FakePeer();
        hub.onShow(b, show("sid0000b", "B", "y"), matrix());
        Object page2 = new Object();
        hub.uiResumed(page2);
        assertTrue(b.last().isShown());
        // 旧实例晚到的 onStop 不能把新码撤掉
        hub.uiStopped(page);
        assertSame(QrPairHub.View.Phase.QR, hub.view().phase);
        assertEquals(1, b.got.size());
        hub.uiStopped(page2);
        assertEquals(Protocol.PAIR_QR_WHY_LEFT, b.last().why);
    }

    @Test
    public void takeoverPromptHidesWithBusy() {
        env.casting = true;
        FakePeer a = showAndResume("sid0000a", "A", "x");
        hub.onTakeoverPrompt();
        assertSame(QrPairHub.View.Phase.NONE, hub.view().phase);
        assertEquals(Protocol.PAIR_QR_WHY_BUSY, a.last().why);
        assertTrue(a.closed);
        // 没有码时什么都不做
        hub.onTakeoverPrompt();
        assertEquals(2, a.got.size());
    }

    @Test
    public void connectionDropKeepsCodeUntilTtl() {
        // 第 29 轮 N1：OriginOS 冻结镜投时手机系统把连接重置，电视不撤码，留到原定的显示期到点
        FakePeer a = showAndResume("sid0000a", "A", "x");
        long deadline = hub.view().deadlineMs;
        env.advance(5_500);
        hub.onPeerClosed(a);
        assertSame("码还在", QrPairHub.View.Phase.QR, hub.view().phase);
        assertEquals("显示期不动", deadline, hub.view().deadlineMs);
        env.advance(deadline - env.now - 1);
        assertSame(QrPairHub.View.Phase.QR, hub.view().phase);
        env.advance(2);
        assertSame("到点照常 T55", QrPairHub.View.Phase.EXPIRED, hub.view().phase);
        // 到点后手机才重连上来：照实告诉它是到点撤的
        FakePeer late = new FakePeer();
        hub.onShow(late, show("sid0000a", "A", "x"), matrix());
        assertTrue(late.last().isHidden());
        assertEquals(Protocol.PAIR_QR_WHY_TTL, late.last().why);
        assertTrue(late.closed);
        assertEquals("不再拉起页面", 1, env.launches);
    }

    @Test
    public void sameSidReconnectResumesWithRemainingTtl() {
        FakePeer a = showAndResume("sid0000a", "A", "x");
        long deadline = hub.view().deadlineMs;
        env.advance(60_000);
        hub.onPeerClosed(a);
        FakePeer b = new FakePeer();
        hub.onShow(b, show("sid0000a", "A", "x"), matrix());
        PairQr.State st = b.last();
        assertTrue("接着管：当场回 shown", st.isShown());
        assertEquals("剩下的显示期", 240_000L, st.ttlMs);
        assertEquals("显示期不重新起算", deadline, hub.view().deadlineMs);
        assertEquals("不重新拉起页面", 1, env.launches);
        assertFalse(b.closed);
        assertEquals("旧连接只收过最初那条 shown", 1, a.got.size());
        // 新连接上的 hide paired 照常 → T54
        hub.onHide(b, new PairQr.Hide("sid0000a", "A", Protocol.PAIR_QR_WHY_PAIRED));
        assertSame(QrPairHub.View.Phase.PAIRED, hub.view().phase);
        assertEquals(Protocol.PAIR_QR_WHY_PHONE, b.last().why);
        assertTrue(b.closed);
    }

    @Test
    public void reconnectedPhoneGetsTvEvents() {
        FakePeer a = showAndResume("sid0000a", "A", "x");
        hub.onPeerClosed(a);
        FakePeer b = new FakePeer();
        hub.onShow(b, show("sid0000a", "A", "x"), matrix());
        hub.uiBack(page);
        assertEquals("遥控器返回告诉新连接", Protocol.PAIR_QR_WHY_USER, b.last().why);
        assertTrue(b.closed);
    }

    @Test
    public void tvEventsWhileDisconnectedAreToldOnReconnect() {
        FakePeer a = showAndResume("sid0000a", "A", "x");
        hub.onPeerClosed(a);
        hub.uiBack(page);
        assertSame(QrPairHub.View.Phase.NONE, hub.view().phase);
        assertEquals("断着的连接什么都收不到", 1, a.got.size());
        FakePeer b = new FakePeer();
        hub.onShow(b, show("sid0000a", "A", "x"), matrix());
        assertTrue(b.last().isHidden());
        assertEquals("按了返回就说按了返回", Protocol.PAIR_QR_WHY_USER, b.last().why);
        assertTrue(b.closed);
        assertSame("码不会再出来", QrPairHub.View.Phase.NONE, hub.view().phase);
        assertEquals(1, env.launches);

        FakePeer c = showAndResume("sid0000c", "A", "x");
        hub.onPeerClosed(c);
        hub.uiStopped(page);
        FakePeer d = new FakePeer();
        hub.onShow(d, show("sid0000c", "A", "x"), matrix());
        assertEquals("切走就说切走", Protocol.PAIR_QR_WHY_LEFT, d.last().why);
    }

    @Test
    public void reconnectBeforeShownGetsShownLater() {
        FakePeer a = new FakePeer();
        hub.onShow(a, show("sid0000a", "A", "x"), matrix());
        hub.onPeerClosed(a);
        FakePeer b = new FakePeer();
        hub.onShow(b, show("sid0000a", "A", "x"), matrix());
        assertTrue("页面还没显示出来：先不回", b.got.isEmpty());
        assertEquals(1, env.launches);
        hub.uiResumed(page);
        assertTrue(b.last().isShown());
        assertEquals(300_000L, b.last().ttlMs);
        assertTrue(a.got.isEmpty());
    }

    @Test
    public void reconnectWhileOldConnectionStillOpenClosesItQuietly() {
        FakePeer a = showAndResume("sid0000a", "A", "x");
        FakePeer b = new FakePeer();
        hub.onShow(b, show("sid0000a", "A", "x"), matrix());
        assertTrue(b.last().isShown());
        assertTrue("电视还没发现旧连接断了：悄悄关掉", a.closed);
        assertEquals("旧连接不收 hidden", 1, a.got.size());
        hub.onPeerClosed(a);
        assertSame("旧连接晚到的断开不影响新连接管的码", QrPairHub.View.Phase.QR, hub.view().phase);
        env.advance(300_001);
        assertEquals(Protocol.PAIR_QR_WHY_TTL, b.last().why);
    }

    @Test
    public void reconnectNeedsSameIdAndDoesNotUseRateQuota() {
        FakePeer a = showAndResume("sid0000a", "A", "x");
        hub.onPeerClosed(a);
        FakePeer evil = new FakePeer();
        hub.onShow(evil, show("sid0000a", "B", "y"), matrix());
        assertEquals("id 对不上不算重连", Protocol.PAIR_QR_WHY_BUSY, evil.last().why);
        // 冻结、解冻来回很多次：重连不占限频名额（每分钟 5 次）
        for (int i = 0; i < QrPairPolicy.MAX_SHOWS_PER_WINDOW + 2; i++) {
            FakePeer p = new FakePeer();
            hub.onShow(p, show("sid0000a", "A", "x"), matrix());
            assertTrue("第 " + i + " 次重连", p.last().isShown());
            hub.onPeerClosed(p);
        }
        assertSame(QrPairHub.View.Phase.QR, hub.view().phase);
    }

    @Test
    public void byeStillHides() {
        FakePeer a = showAndResume("sid0000a", "A", "x");
        hub.onBye(a);
        assertSame("BYE 是手机明说要走：撤码，不显示 T55", QrPairHub.View.Phase.NONE, hub.view().phase);
        hub.onBye(new FakePeer());
    }

    @Test
    public void endedMemoryIsBounded() {
        for (int i = 0; i <= QrPairHub.ENDED_MEMORY; i++) {
            env.advance(QrPairPolicy.RATE_WINDOW_MS); // 别撞限频
            FakePeer p = showAndResume("sidold0" + i, "A", "x");
            hub.onHide(p, new PairQr.Hide("sidold0" + i, "A", Protocol.PAIR_QR_WHY_CANCEL));
        }
        FakePeer newest = new FakePeer();
        hub.onShow(newest, show("sidold0" + QrPairHub.ENDED_MEMORY, "A", "x"), matrix());
        assertEquals(Protocol.PAIR_QR_WHY_PHONE, newest.last().why);
        // 最老的那个忘了：当新码显示（电视重启后也是这样，手机发的显示期是剩下的那段）
        env.advance(QrPairPolicy.RATE_WINDOW_MS);
        FakePeer oldest = new FakePeer();
        hub.onShow(oldest, show("sidold00", "A", "x"), matrix());
        assertSame(QrPairHub.View.Phase.QR, hub.view().phase);
        assertEquals("sidold00", hub.view().sid);
    }

    @Test
    public void hideOnReconnectMatchesBySidAndTellsOldConnectionToo() {
        FakePeer a = showAndResume("sid0000a", "A", "x");
        FakePeer again = new FakePeer();
        hub.onHide(again, new PairQr.Hide("sid0000a", "A", Protocol.PAIR_QR_WHY_CANCEL));
        assertEquals(Protocol.PAIR_QR_WHY_PHONE, again.last().why);
        assertTrue(again.closed);
        assertEquals(Protocol.PAIR_QR_WHY_PHONE, a.last().why);
        assertTrue(a.closed);
    }

    @Test
    public void forgedHideIsGone() {
        FakePeer a = showAndResume("sid0000a", "A", "x");
        FakePeer evil = new FakePeer();
        hub.onHide(evil, new PairQr.Hide("sid0000z", "A", Protocol.PAIR_QR_WHY_CANCEL));
        assertEquals(Protocol.PAIR_QR_WHY_GONE, evil.last().why);
        hub.onHide(evil, new PairQr.Hide("sid0000a", "B", Protocol.PAIR_QR_WHY_CANCEL));
        assertEquals(Protocol.PAIR_QR_WHY_GONE, evil.last().why);
        assertSame("猜不到 sid、冒用不了 id：码还在", QrPairHub.View.Phase.QR, hub.view().phase);
        assertEquals(1, a.got.size());
    }

    @Test
    public void newShowDuringT54ReplacesAfterState() {
        FakePeer a = showAndResume("sid0000a", "A", "x");
        hub.onHide(a, new PairQr.Hide("sid0000a", "A", Protocol.PAIR_QR_WHY_PAIRED));
        FakePeer b = new FakePeer();
        hub.onShow(b, show("sid0000b", "B", "y"), matrix());
        assertSame(QrPairHub.View.Phase.QR, hub.view().phase);
        assertTrue("页面还在前台：直接回 shown", b.last().isShown());
        env.advance(TvTokens.Motion.QR_DONE_MS + 10);
        assertSame("T54 的关页计时被新码取消", QrPairHub.View.Phase.QR, hub.view().phase);
    }

    @Test
    public void matrixIsDroppedFromViewsAfterHide() {
        FakePeer a = showAndResume("sid0000a", "A", "x");
        hub.onHide(a, new PairQr.Hide("sid0000a", "A", Protocol.PAIR_QR_WHY_PAIRED));
        env.advance(5000);
        for (Iterator<QrPairHub.View> it = ui.views.iterator(); it.hasNext(); ) {
            QrPairHub.View v = it.next();
            if (v.phase != QrPairHub.View.Phase.QR) assertNull(v.phase + " 不带矩阵", v.matrix);
        }
        assertNull(hub.view().matrix);
    }
}
