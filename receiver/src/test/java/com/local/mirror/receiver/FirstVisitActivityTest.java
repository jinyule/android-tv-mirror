package com.local.mirror.receiver;

import static org.junit.Assert.*;

import android.content.Intent;
import android.os.SystemClock;
import android.view.KeyEvent;

import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.Message;
import com.local.mirror.proto.MessageWriter;
import com.local.mirror.proto.Protocol;
import com.local.mirror.proto.TrustProof;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.Shadows;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.TimeUnit;

/** 第一次来访确认页的按键和进出（BEHAVIOR-SPEC 第 51 节），4.4 和 5.0 各跑一遍。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21}, qualifiers = "w1920dp-h1080dp-land-mdpi")
public class FirstVisitActivityTest {
    private static final TvIdentity TV = new TvIdentity("电视", "1920x1080", "avc", "tv-test-1");
    private static final String ID = "11111111-2222-3333-4444-555555555555";
    private ServerSocket server;
    private Session last;
    private ActivityController<FirstVisitActivity> page;

    @Before
    public void setUp() throws IOException {
        server = new ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"));
        MirrorHub.resetTakeoverForTest();
        MirrorHub.playerVisible = false;
        // 上一个用例留下的
        while (Shadows.shadowOf(RuntimeEnvironment.getApplication()).getNextStartedActivity() != null) { }
    }

    @After
    public void tearDown() throws IOException {
        if (page != null && !page.get().isDestroyed()) page.pause().stop().destroy();
        server.close();
        MirrorHub.playerVisible = false;
    }

    /** 手机请求一次；返回电视的判定。 */
    private TakeoverPolicy.Decision request(String id) throws IOException {
        try (Socket c = new Socket("127.0.0.1", server.getLocalPort())) {
            MessageWriter w = new MessageWriter(c.getOutputStream());
            w.writePreamble();
            w.write(Message.kv(Protocol.HELLO, new KeyValues().put("proto", Protocol.VERSION).put("name", "小明的手机")
                    .put("id", id).put(TrustProof.KEY_V, 1)));
            Session s = new Session(server.accept());
            s.readHello();
            last = s;
            TakeoverPolicy.Decision d = MirrorHub.admit(s);
            if (d.accepted()) MirrorHub.cancelAdmit(s);
            else MirrorHub.reject(s, TV, 1000000, d);
            s.close("测试", false);
            return d;
        }
    }

    private void open() {
        page = Robolectric.buildActivity(FirstVisitActivity.class).setup();
        idle(0);
    }

    private static void idle(long ms) {
        ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS);
    }

    private void press(int key) {
        page.get().dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_DOWN, key));
        page.get().dispatchKeyEvent(new KeyEvent(KeyEvent.ACTION_UP, key));
    }

    private Intent launched() {
        return Shadows.shadowOf(RuntimeEnvironment.getApplication()).getNextStartedActivity();
    }

    @Test
    public void confirmAllows() throws IOException {
        assertFalse(request(ID).accepted());
        open();
        idle(FirstVisitActivity.ARM_MS + 50);
        press(KeyEvent.KEYCODE_DPAD_CENTER);
        assertFalse("同意后等它连上来，先不关", page.get().isFinishing());
        assertTrue(request(ID).accepted());
    }

    @Test
    public void backDenies() throws IOException {
        request(ID);
        open();
        idle(FirstVisitActivity.ARM_MS + 50);
        press(KeyEvent.KEYCODE_BACK);
        assertTrue(page.get().isFinishing());
        assertTrue(request(ID).denied());
    }

    /** 弹出来的一瞬间手正好在按遥控器。 */
    @Test
    public void keyRightAfterPageAppearsDoesNotCount() throws IOException {
        request(ID);
        open();
        press(KeyEvent.KEYCODE_DPAD_CENTER);
        TakeoverPolicy.Decision d = request(ID);
        assertFalse(d.accepted());
        assertFalse(d.denied());
        press(KeyEvent.KEYCODE_BACK);
        assertFalse(page.get().isFinishing());
        assertFalse(request(ID).denied());
    }

    /** 按住不放（长按重复）不算。 */
    @Test
    public void heldKeyDoesNotCount() throws IOException {
        request(ID);
        open();
        idle(FirstVisitActivity.ARM_MS + 50);
        long t = SystemClock.uptimeMillis();
        page.get().dispatchKeyEvent(new KeyEvent(t, t, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_CENTER, 3));
        assertFalse(request(ID).accepted());
    }

    /** 主页键：离开确认页当作不允许。 */
    @Test
    public void leavingThePageDenies() throws IOException {
        request(ID);
        open();
        page.pause().stop();
        assertTrue(request(ID).denied());
        assertTrue(page.get().isFinishing());
    }

    /** 手机不等了：页面自己关，不记成拒绝。 */
    @Test
    public void closesWhenPhoneGivesUp() throws IOException {
        request(ID);
        open();
        MirrorHub.cancelRequest(last);
        idle(300);
        assertFalse("留一小会儿", page.get().isFinishing());
        idle(FirstVisitActivity.GONE_GRACE_MS + 300);
        assertTrue(page.get().isFinishing());
        page.pause().stop();
        assertFalse(request(ID).denied());
    }

    /** 同意了，手机却没再来。 */
    @Test
    public void closesWhenAllowedPhoneNeverComes() throws IOException {
        request(ID);
        open();
        idle(FirstVisitActivity.ARM_MS + 50);
        press(KeyEvent.KEYCODE_DPAD_CENTER);
        idle(FirstVisitActivity.ALLOWED_WAIT_MS + 500);
        assertTrue(page.get().isFinishing());
    }

    @Test
    public void volumeKeyIsLeftToTheSystem() throws IOException {
        request(ID);
        open();
        assertFalse(page.get().onKeyDown(KeyEvent.KEYCODE_VOLUME_UP,
                new KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP)));
    }

    @Test
    public void serviceOpensPageOnlyForFirstVisit() throws IOException {
        FirstVisitActivity.showIfNeeded(RuntimeEnvironment.getApplication());
        assertNull("没人来", launched());
        request(ID);
        MirrorHub.playerVisible = true;
        FirstVisitActivity.showIfNeeded(RuntimeEnvironment.getApplication());
        assertNull("播放页（结束卡）还在，等它走完", launched());
        MirrorHub.playerVisible = false;
        FirstVisitActivity.showIfNeeded(RuntimeEnvironment.getApplication());
        Intent i = launched();
        assertNotNull(i);
        assertEquals(FirstVisitActivity.class.getName(), i.getComponent().getClassName());
        assertTrue((i.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK) != 0);
        assertNull("内容不经 Intent 传", i.getExtras());
        FirstVisitActivity.showIfNeeded(RuntimeEnvironment.getApplication());
        assertNull("刚拉过，不连着拉", launched());
    }
}
