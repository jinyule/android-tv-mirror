package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.graphics.SurfaceTexture;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.sender.vd.TouchMapper;
import com.jinyule.mirror.sender.vd.VdError;
import com.jinyule.mirror.sender.vd.VdStateMachine.State;
import com.jinyule.mirror.sender.vd.VirtualDisplaySource;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * 用户 12-20 反馈：单独投停止后再投，App 从首页重新开始。开始投屏和镜投助手 / 后台服务重启后的恢复，都要请来源
 * 复用 App 已有的任务（reuseExisting=true），不重新启动；停止投屏按 stop(false)（暂停 + 退到手机后台）收尾。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class VdResumeTest {
    private static final String YT = "com.google.android.youtube";

    @Test
    public void castAndRecoverReuseExistingTaskAndStopParks() throws Exception {
        FakeSource fake = new FakeSource();
        VdCaptureSources vd = new VdCaptureSources(RuntimeEnvironment.getApplication(), YT, "YouTube", false,
                h -> fake);
        MirrorSession session = new MirrorSession(null, null, Protocol.MODE_QUALITY, Protocol.FIT_CONTAIN, 1080, true,
                new MirrorSession.Callback() {
                    @Override public void onStateChanged(MirrorSession s) {}
                    @Override public void onSessionEnded(MirrorSession s, EndReason reason) {}
                });
        vd.start(session);
        assertTrue("来源已启动", fake.started.await(3, TimeUnit.SECONDS));
        vd.configure(1920, 1080);
        Surface surface = new Surface(new SurfaceTexture(0));
        vd.createFrameSource().bind(surface, 1920, 1080, 240);
        // 再投（停止投屏时任务已退到手机后台）：复用同一个任务
        assertEquals("[" + YT + " reuse=true]", fake.launches.toString());

        // 镜投助手意外退出、自愈：恢复时同样请求复用，不从首页重开
        vd.onStateChanged(State.FAILED, VdError.SERVICE_DIED);
        assertEquals("[" + YT + " reuse=true, " + YT + " reuse=true]", fake.launches.toString());
        assertEquals(1, fake.resets);

        // 停止投屏：stop(false) = 暂停、退到手机后台、释放虚拟屏
        vd.release(false);
        assertEquals("[stop(false), close]", fake.ends.toString());
        surface.release();
    }

    /**
     * DAY2 问题 D：重绑后先接上的（暂用、还没确认的）助手在确认窗口里又死了，按同一次重绑回滚：撤掉、再接，
     * 不另扣 60 秒 1 次的重绑额度；同一次重绑只回滚一次，再断照旧结束投屏。
     */
    @Test
    public void provisionalHelperDyingRollsBackWithoutUsingRebind() throws Exception {
        FakeSource fake = new FakeSource();
        VdCaptureSources vd = new VdCaptureSources(RuntimeEnvironment.getApplication(), YT, "YouTube", false,
                h -> fake);
        List<EndReason> ended = new CopyOnWriteArrayList<>();
        MirrorSession session = new MirrorSession(stubEnv(), null, Protocol.MODE_QUALITY, Protocol.FIT_CONTAIN, 1080,
                true, new MirrorSession.Callback() {
                    @Override public void onStateChanged(MirrorSession s) {}
                    @Override public void onSessionEnded(MirrorSession s, EndReason reason) { ended.add(reason); }
                });
        vd.start(session);
        assertTrue(fake.started.await(3, TimeUnit.SECONDS));
        vd.configure(1920, 1080);
        Surface surface = new Surface(new SurfaceTexture(0));
        vd.createFrameSource().bind(surface, 1920, 1080, 240);
        assertEquals(1, fake.launches.size());

        // 助手就绪后丢了：重绑（用掉这 60 秒里唯一的一次）
        vd.onStateChanged(State.FAILED, VdError.SERVICE_DIED);
        assertEquals(2, fake.launches.size());
        assertEquals(1, fake.resets);

        // 重绑后先接上的助手确认前又死了：回滚再接，不算第二次重绑
        fake.unconfirmed = true;
        vd.onStateChanged(State.FAILED, VdError.SERVICE_DIED);
        assertEquals(2, fake.resets);
        assertEquals(3, fake.launches.size());

        // 同一次重绑里第二次回滚不行：60 秒内再断照旧结束投屏（不再重开 App）
        vd.onStateChanged(State.FAILED, VdError.SERVICE_DIED);
        assertEquals(2, fake.resets);
        assertEquals(3, fake.launches.size());
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertTrue("投屏结束：" + ended, waitEnded(ended));
        assertEquals(EndReason.Kind.VD_LOST, ended.get(0).kind);
        vd.release(false);
        surface.release();
    }

    /** 第 57 节：App 没有媒体会话时播放键没发出去，要告诉用户改在画面上点；发出去了不提示。 */
    @Test
    public void playPauseNotDeliveredTellsUser() throws Exception {
        FakeSource fake = new FakeSource();
        VdCaptureSources vd = new VdCaptureSources(RuntimeEnvironment.getApplication(), YT, "YouTube", false,
                h -> fake);
        MirrorSession session = new MirrorSession(stubEnv(), null, Protocol.MODE_QUALITY, Protocol.FIT_CONTAIN, 1080,
                true, new MirrorSession.Callback() {
                    @Override public void onStateChanged(MirrorSession s) {}
                    @Override public void onSessionEnded(MirrorSession s, EndReason reason) {}
                });
        vd.start(session);
        assertTrue(fake.started.await(3, TimeUnit.SECONDS));
        vd.key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
        Thread.sleep(200);
        assertEquals(null, session.notice());
        fake.keysAccepted = false;
        vd.key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE);
        for (int i = 0; i < 200 && session.notice() == null; i++) Thread.sleep(10);
        assertEquals(CopyMediaKey.VD_NO_SESSION, session.notice().text);

        // 从通知上按的（镜投页面多半没开着）：原因交给通知那边用系统轻提示说，每按一次只说一句
        List<String> told = new CopyOnWriteArrayList<>();
        vd.key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, told::add);
        for (int i = 0; i < 200 && told.isEmpty(); i++) Thread.sleep(10);
        assertEquals(List.of(CopyMediaKey.VD_NO_SESSION), told);

        // 助手没连上（或还没有虚拟屏）时按键也发不出去，不能说成「这个 App 不能用按钮」
        told.clear();
        fake.helperReady = false;
        vd.key(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, told::add);
        for (int i = 0; i < 200 && told.isEmpty(); i++) Thread.sleep(10);
        assertEquals(List.of(Copy.VD_SNACK_BUSY), told);
        told.clear();
        vd.key(KeyEvent.KEYCODE_MEDIA_PAUSE, told::add);
        Thread.sleep(200);
        assertEquals("暂停键没发出去照旧不说", List.of(), told);
        vd.release(false);
    }

    private static boolean waitEnded(List<EndReason> ended) throws InterruptedException {
        for (int i = 0; i < 200 && ended.isEmpty(); i++) {
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
            Thread.sleep(10);
        }
        return !ended.isEmpty();
    }

    /** 只给 onVdLost 用的会话环境：时钟取 0，其余都是空实现。 */
    private static MirrorSession.Env stubEnv() {
        return (MirrorSession.Env) java.lang.reflect.Proxy.newProxyInstance(MirrorSession.Env.class.getClassLoader(),
                new Class<?>[] {MirrorSession.Env.class}, (proxy, method, args) -> {
                    Class<?> r = method.getReturnType();
                    if (r == long.class) return 0L;
                    if (r == int.class) return 0;
                    if (r == boolean.class) return false;
                    return null;
                });
    }

    private static final class FakeSource implements VirtualDisplaySource {
        final CountDownLatch started = new CountDownLatch(1);
        final List<String> launches = new CopyOnWriteArrayList<>();
        final List<String> ends = new CopyOnWriteArrayList<>();
        volatile int resets;
        volatile boolean unconfirmed;
        private volatile State state = State.IDLE;

        @Override public boolean unconfirmedLoss() { return unconfirmed; }

        @Override public void start(Listener listener) {
            state = State.READY;
            listener.onStateChanged(State.READY, null);
            started.countDown();
        }
        @Override public State state() { return state; }
        @Override public int bindSurface(Surface surface, int width, int height, int dpi) {
            state = State.DISPLAY;
            return 7;
        }
        @Override public boolean setPreviewSurface(Surface surface, int width, int height) { return true; }
        @Override public String launchApp(String packageName, boolean reuseExisting) {
            launches.add(packageName + " reuse=" + reuseExisting);
            state = State.RUNNING;
            return packageName + "/.Main";
        }
        @Override public void parkApp(String packageName) {}
        @Override public void moveToDisplay(String packageName) {}
        @Override public void resetService() { resets++; }
        @Override public void startAudio(String packageName, PcmSink sink) {}
        @Override public void stopAudio() {}
        @Override public boolean injectTouch(MotionEvent surfaceEvent) { return true; }
        volatile boolean keysAccepted = true;
        @Override public boolean injectKey(KeyEvent event) { return keysAccepted; }
        volatile boolean helperReady = true;
        @Override public boolean canReceiveKeys() { return helperReady; }
        @Override public TouchMapper touchMapper() { return null; }
        @Override public void stop(boolean moveToPhone) { ends.add("stop(" + moveToPhone + ")"); }
        @Override public void close() { ends.add("close"); }
        @Override public String describe() { return "fake"; }
    }
}
