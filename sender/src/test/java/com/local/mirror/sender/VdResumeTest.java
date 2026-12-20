package com.local.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.graphics.SurfaceTexture;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import com.local.mirror.proto.Protocol;
import com.local.mirror.sender.vd.TouchMapper;
import com.local.mirror.sender.vd.VdError;
import com.local.mirror.sender.vd.VdStateMachine.State;
import com.local.mirror.sender.vd.VirtualDisplaySource;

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

    private static final class FakeSource implements VirtualDisplaySource {
        final CountDownLatch started = new CountDownLatch(1);
        final List<String> launches = new CopyOnWriteArrayList<>();
        final List<String> ends = new CopyOnWriteArrayList<>();
        volatile int resets;
        private volatile State state = State.IDLE;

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
        @Override public boolean injectKey(KeyEvent event) { return true; }
        @Override public TouchMapper touchMapper() { return null; }
        @Override public void stop(boolean moveToPhone) { ends.add("stop(" + moveToPhone + ")"); }
        @Override public void close() { ends.add("close"); }
        @Override public String describe() { return "fake"; }
    }
}
