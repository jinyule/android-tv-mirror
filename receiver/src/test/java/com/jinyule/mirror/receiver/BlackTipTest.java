package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.MessageReader;
import com.jinyule.mirror.proto.MessageWriter;
import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.TvTip;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.TimeUnit;

/** 「电视上是黑的」写在电视上（BEHAVIOR-SPEC 第 60 节）：什么时候写、什么时候收、让着谁、收到乱七八糟的消息。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 33, qualifiers = "w1920dp-h1080dp-land-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class BlackTipTest {
    private static final long T0 = 100_000;

    private final PlayerModel m = new PlayerModel();
    private long now = T0;
    /** 手机最近一次说「黑着」的时刻，-1 = 没说。 */
    private long said = -1;
    /** 从哪一刻起一直说黑着（会话里也是这么记的），-1 = 没说。 */
    private long since = -1;
    private long sinceMsg;
    private TakeoverPolicy.Prompt prompt = TakeoverPolicy.Prompt.NONE;

    private void playing() {
        m.onSessionStarted("手机A", false, false, now);
        m.onFirstFrame(now);
        run(10_000, false);
    }

    /** 过一段时间；repeat = 手机照常每 2 秒重说。 */
    private void run(long ms, boolean repeat) {
        for (long end = now + ms; now < end; ) {
            now += 250;
            if (repeat && (said < 0 || now - said >= TvTip.REPEAT_MS)) said = now;
            since = said < 0 ? -1 : since < 0 ? said : since;
            m.blackTip(since, said, now);
            m.tick(now, sinceMsg, prompt, now * 1000L);
        }
    }

    private boolean shown() {
        return m.snapshot(now, prompt, now * 1000L).blackTip;
    }

    @Test
    public void shownWhilePhoneSaysSoAndGoneAtOnce() {
        playing();
        assertFalse(shown());
        run(250, true);
        assertTrue(shown());
        run(30_000, true);
        assertTrue(shown());
        said = -1;
        run(250, false);
        assertFalse("说收起就收起", shown());
    }

    /** 手机没来得及说收起：6 秒没再听到就自己收。 */
    @Test
    public void expiresWhenPhoneGoesQuiet() {
        playing();
        run(4_000, true);
        long last = said;
        run(last + TvTip.EXPIRE_MS - 250 - now, false);
        assertTrue(shown());
        run(250, false);
        assertFalse(shown());
        run(60_000, false);
        assertFalse(shown());
    }

    /** 手机一直说黑着，也只写 2 分钟；说过收起、又黑了，才再写。 */
    @Test
    public void neverHangsForever() {
        playing();
        run(PlayerModel.BLACK_TIP_MAX_MS - 1_000, true);
        assertTrue(shown());
        run(2_000, true);
        assertFalse(shown());
        run(600_000, true);
        assertFalse(shown());
        said = -1;
        run(PlayerModel.BLACK_TIP_GAP_MS, false);
        run(500, true);
        assertTrue(shown());
    }

    /** 到了 2 分钟以后，手机安静一阵再接着说、播放页重建接上同一个会话，都不重新算。 */
    @Test
    public void capIsNotRestarted() {
        playing();
        run(60_000, true);
        assertTrue(shown());
        run(8_000, false);
        assertFalse("太久没说", shown());
        said = now;
        run(PlayerModel.BLACK_TIP_MAX_MS - 68_000 - 250, true);
        assertTrue("没到 2 分钟，接着写", shown());
        run(500, true);
        assertFalse("从第一次说算起", shown());
        run(8_000, false);
        said = now;
        run(10_000, true);
        assertFalse("安静过也不重新算", shown());

        m.onSessionStarted("手机A", false, true, now); // 播放页重建：新的模型，同一个会话
        run(10_000, true);
        assertFalse(shown());
    }

    /** 来回说「写 / 收」：收起后 1 秒内不再写，不会一直闪。 */
    @Test
    public void floodDoesNotFlicker() {
        playing();
        int changes = 0;
        boolean last = false;
        for (int i = 0; i < 80; i++) { // 20 秒
            said = i % 2 == 0 ? now : -1;
            run(250, false);
            if (shown() != last) changes++;
            last = shown();
        }
        assertTrue("变了 " + changes + " 次", changes > 2 && changes <= 34);
    }

    @Test
    public void newSessionStartsClean() {
        playing();
        run(1_000, true);
        assertTrue(shown());
        m.onSessionStarted("手机B", false, false, now);
        assertFalse("新手机还没出画面", shown());
        m.onFirstFrame(now);
        assertFalse(shown());
        said = -1;
        run(250, false);
        assertFalse(shown());
    }

    @Test
    public void goneWhenCastingEnds() {
        playing();
        run(1_000, true);
        m.onSessionEnded(EndReason.peerBye(Protocol.BYE_USER), "手机A", now);
        assertFalse(shown());
    }

    /** 首帧前是整页的「正在接收」；断线重连还没画面时是「正在恢复画面」。 */
    @Test
    public void notBeforeThePictureIsThere() {
        m.onSessionStarted("手机A", false, false, now);
        run(1_000, true);
        assertFalse(shown());
        m.onSessionStarted("手机A", true, false, now);
        run(1_500, true);
        assertFalse(shown());
        m.onFirstFrame(now);
        assertTrue(shown());
    }

    @Test
    public void givesWayToStallAndTakeover() {
        playing();
        run(1_000, true);
        assertTrue(shown());
        sinceMsg = PlayerModel.STALL_AFTER_MS;
        run(250, true);
        assertFalse("断流", shown());
        sinceMsg = 0;
        run(250, true);
        assertTrue(shown());

        prompt = new TakeoverPolicy.Prompt(true, "手机B", now * 1000L, -1, now * 1000L, 1);
        assertFalse("换手机长条", shown());
        run(PlayerModel.PROMPT_COMPACT_MS, true);
        assertTrue("缩成角卡以后回来", shown());
    }

    /** 不碰遥控器：写着的时候按键判定和平常一样。 */
    @Test
    public void keysAreUntouched() {
        playing();
        for (PlayerKeys.Key k : PlayerKeys.Key.values()) {
            said = -1;
            run(2_000, false);
            PlayerKeys.Action before = PlayerKeys.decide(k, m.keyState(false));
            run(1_000, true);
            assertTrue(shown());
            assertEquals(before, PlayerKeys.decide(k, m.keyState(false)));
        }
    }

    // ---------------- 收消息 ----------------

    private static void await(String what, java.util.concurrent.Callable<Boolean> c) throws Exception {
        long end = System.currentTimeMillis() + 5_000;
        while (!c.call()) {
            if (System.currentTimeMillis() > end) throw new AssertionError("等待超时：" + what);
            Thread.sleep(10);
        }
    }

    /** 真的会话走回环：认得的才写，乱发、连发都不断开，应答里说自己认得。 */
    @Test(timeout = 30_000)
    public void sessionTakesOnlyKnownCodes() throws Exception {
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
             Socket phone = new Socket("127.0.0.1", server.getLocalPort())) {
            MessageWriter w = new MessageWriter(phone.getOutputStream());
            w.writePreamble();
            w.write(Message.kv(Protocol.HELLO, new KeyValues().put("proto", 1).put("name", "手机A")));
            final Session s = new Session(server.accept(), false);
            s.readHello();
            s.acceptHello(new TvIdentity("电视", "1920x1080", "avc", "tv-test-1"), 1_000_000);
            MessageReader r = new MessageReader(phone.getInputStream());
            r.readPreamble();
            assertTrue(TvTip.supported(r.read().kv()));
            assertTrue(s.start(null));
            try {
                w.write(TvTip.message(TvTip.BLACK));
                await("写", () -> s.blackTipUs() > 0);
                long first = s.blackTipUs();
                assertEquals(first, s.blackTipSinceUs());
                w.write(TvTip.message(TvTip.BLACK));
                await("重说", () -> s.blackTipUs() > first);
                assertEquals("重说不改起点", first, s.blackTipSinceUs());
                assertCapCountsFrom(s, first / 1000L);
                w.write(TvTip.message("任意文字"));
                await("不认识的代号 = 收起", () -> s.blackTipUs() == 0);
                w.write(TvTip.message(TvTip.BLACK));
                await("说过收起再写", () -> s.blackTipUs() > 0);
                assertTrue("重新算", s.blackTipSinceUs() > first);
                char[] big = new char[60_000];
                java.util.Arrays.fill(big, 'x');
                w.write(Message.kv(Protocol.TV_TIP, new KeyValues().put(TvTip.KEY, TvTip.BLACK).put("p", new String(big))));
                w.write(new Message(Protocol.TV_TIP, 0xFF, -1, new byte[] {-1, 0, 61, -2}));
                w.write(Message.empty(Protocol.TV_TIP));
                for (int i = 0; i < 2_000; i++) w.write(TvTip.message(i % 2 == 0 ? TvTip.BLACK : TvTip.NONE));
                // 后面这条能处理到，说明前面的都没让它断开
                w.write(Message.kv(Protocol.VIEW, new KeyValues().put("fit", Protocol.FIT_COVER)));
                await("还活着", () -> Protocol.FIT_COVER.equals(s.fit()));
                assertEquals(0, s.blackTipUs());
                assertFalse(s.isClosed());
            } finally {
                s.close("测试结束", false);
                s.awaitStopped(3000);
            }
        }
    }

    /** 播放页从会话取数：2 分钟从会话记的起点算，不从最近一次说算。 */
    private void assertCapCountsFrom(Session s, long first) {
        long real = s.blackTipUs();
        PlayerModel p = new PlayerModel();
        p.onSessionStarted("手机A", false, true, first);
        long t = first + PlayerModel.BLACK_TIP_MAX_MS - 250;
        ReflectionHelpers.setField(s, "blackTipUs", t * 1000L);
        PlayerActivity.feedBlackTip(p, s, t);
        assertTrue(p.snapshot(t, prompt, t * 1000L).blackTip);
        PlayerActivity.feedBlackTip(p, null, t);
        assertFalse("不是这一页的会话", p.snapshot(t, prompt, t * 1000L).blackTip);
        t += 2_000;
        ReflectionHelpers.setField(s, "blackTipUs", t * 1000L);
        PlayerActivity.feedBlackTip(p, s, t);
        assertFalse("到 2 分钟了", p.snapshot(t, prompt, t * 1000L).blackTip);
        ReflectionHelpers.setField(s, "blackTipUs", real);
    }

    // ---------------- 画面 ----------------

    private final PlayerOverlays o = new PlayerOverlays(RuntimeEnvironment.getApplication());

    private static void collect(View v, String text, View[] out) {
        if (v instanceof TextView && text.contentEquals(((TextView) v).getText())) out[0] = v;
        if (v instanceof ViewGroup) {
            for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) collect(((ViewGroup) v).getChildAt(i), text, out);
        }
    }

    private View tipBlock() {
        View[] t = new View[1];
        collect(o.content, TvText.TV_BLACK_TITLE, t);
        assertNotNull(t[0]);
        return (View) t[0].getParent();
    }

    private void draw(PlayerModel.Snapshot s, String name) throws Exception {
        if (o.content.getParent() == null) {
            android.app.Activity a = Robolectric.buildActivity(android.app.Activity.class).setup().get();
            a.setContentView(o.content, new ViewGroup.LayoutParams(1920, 1080));
        }
        for (int i = 0; i < 2; i++) { // 长条淡出完，下一次刷新才出角卡
            o.bind(s, null, now, 1920, 864);
            ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS);
        }
        String dir = System.getenv("RENDER_OUT");
        if (dir == null || dir.isEmpty()) return;
        new File(dir).mkdirs();
        for (int h : new int[] {1080, 720}) {
            Bitmap b = Bitmap.createBitmap(h * 16 / 9, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(b);
            c.drawColor(0xFF000000);
            c.scale(h / 1080f, h / 1080f);
            o.content.draw(c);
            try (OutputStream f = new FileOutputStream(new File(dir, name + "-" + h + ".png"))) {
                b.compress(Bitmap.CompressFormat.PNG, 100, f);
            }
        }
    }

    /** 放在正中、不截字、在安全区里，也不碰别的浮层。 */
    private void assertPlaced(boolean centered) {
        View b = tipBlock();
        assertEquals(View.VISIBLE, b.getVisibility());
        for (int i = 0; i < ((ViewGroup) b).getChildCount(); i++) {
            TextView t = (TextView) ((ViewGroup) b).getChildAt(i);
            assertTrue("截字了：" + t.getText(), t.getPaint().measureText(t.getText().toString())
                    <= t.getWidth() - t.getPaddingLeft() - t.getPaddingRight() + 1);
        }
        assertTrue(b.getLeft() >= TvTokens.Space.SAFE_X && b.getRight() <= 1920 - TvTokens.Space.SAFE_X);
        if (centered) assertEquals(540, (b.getTop() + b.getBottom()) / 2, 1);
        ViewGroup layer = (ViewGroup) b.getParent();
        for (int i = 0; i < layer.getChildCount(); i++) {
            View v = layer.getChildAt(i);
            if (v == b || v.getVisibility() != View.VISIBLE) continue;
            boolean apart = v.getRight() <= b.getLeft() || v.getLeft() >= b.getRight()
                    || v.getBottom() <= b.getTop() || v.getTop() >= b.getBottom();
            assertTrue("碰上了 " + v.getClass().getSimpleName(), apart);
        }
    }

    private PlayerModel.Snapshot snap() {
        return m.snapshot(now, prompt, now * 1000L);
    }

    @Test
    public void renderAlone() throws Exception {
        playing();
        run(1_000, true);
        draw(snap(), "black-tip");
        assertPlaced(true);
        said = -1;
        run(250, false);
        draw(snap(), "black-tip-gone");
        assertEquals(View.GONE, tipBlock().getVisibility());
    }

    /** 投屏结束、换了会话：界面上立刻没，不在结束卡或新画面上淡出。 */
    @Test
    public void goneFromTheScreenAtOnce() throws Exception {
        playing();
        run(1_000, true);
        draw(snap(), "black-tip-before-end");
        assertEquals(View.VISIBLE, tipBlock().getVisibility());
        o.onSessionChanged();
        assertEquals("换会话", View.GONE, tipBlock().getVisibility());

        draw(snap(), "black-tip-before-end");
        assertEquals(View.VISIBLE, tipBlock().getVisibility());
        assertTrue(m.onSessionEnded(EndReason.peerBye(Protocol.BYE_USER), "手机A", now));
        o.bind(snap(), null, now, 1920, 864);
        assertEquals("结束卡", View.GONE, tipBlock().getVisibility());
    }

    @Test
    public void renderWithOthers() throws Exception {
        playing();
        run(1_000, true);
        m.showKeyHint(now);
        draw(snap(), "black-tip-keys");
        assertPlaced(true);

        m.requestFit(true, Protocol.FIT_CONTAIN, now);
        assertTrue(snap().fill && snap().blackTip);
        draw(snap(), "black-tip-fill");
        assertPlaced(true);

        prompt = new TakeoverPolicy.Prompt(true, "客厅里那台特别特别长名字的手机", (now - 9_000) * 1000L, -1,
                (now - 9_000) * 1000L, 1);
        assertTrue(snap().blackTip && snap().promptCompact);
        draw(snap(), "black-tip-chip");
        assertPlaced(true);
    }

    /** 下面叠得很高时让开，不压在一起；详细档统计开着时也不碰。 */
    @Test
    public void movesAsideForTallOverlays() throws Exception {
        playing();
        run(1_000, true);
        m.showKeyHint(now);
        PlayerModel.Snapshot s = snap();
        s.fill = true;
        s.fillFit = Protocol.FIT_CONTAIN;
        draw(s, "black-tip-pushed");
        assertPlaced(false);
        assertTrue("往上让", tipBlock().getTop() < 480);
    }

    /** 挪开的算法：平常居中；碰上了放到离正中最近的空处；放不下就不画。 */
    @Test
    public void nearestCenter() {
        assertEquals(480, near());
        assertEquals("不挨着的不管", 480, near(54, 400, 700, 900));
        assertEquals("上面的压下来", 520, near(54, 520));
        assertEquals("下面的顶上来", 380, near(500, 1026));
        assertEquals("刚好夹得下", 400, near(54, 400, 520, 1026));
        assertEquals("放不下", -1, near(54, 401, 520, 1026));
        assertEquals("详细档下面挂着角卡：放到角卡下面", 745, near(30, 568, 544, 745));
        assertEquals("角卡下面也占了", -1, near(30, 568, 544, 745, 860, 1026));
        assertEquals("不出安全区", -1, near(150, 910));
    }

    /** 中间高 120 的一块；后面是要避开的各段上下边。 */
    private static int near(int... edges) {
        int n = edges.length / 2;
        int[] top = new int[n];
        int[] bottom = new int[n];
        for (int i = 0; i < n; i++) {
            top[i] = edges[2 * i];
            bottom[i] = edges[2 * i + 1];
        }
        return PlayerOverlays.OverlayLayer.nearestCenter(1080, 120, top, bottom, n);
    }
}
