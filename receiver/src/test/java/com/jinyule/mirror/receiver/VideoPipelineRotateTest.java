package com.jinyule.mirror.receiver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.graphics.SurfaceTexture;
import android.view.Surface;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.Protocol;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.List;

/**
 * MediaCodec 管线（4.4 缺省管线）横竖屏切换：
 * - 播放页的画面框等新格式的第一帧解出来才改，不在 VIDEO_FORMAT 一到就改（否则旧格式的帧会被拉伸 / 压扁显示）；
 * - Surface 换了以后重建的解码器必须从关键帧开始（接着喂普通帧会缺参考帧而花屏）。
 * 用 Robolectric 的假 MediaCodec（输入原样拷到输出）。只跑 sdk 21：假 MediaCodec 在 sdk 19 的同步模式下会不停吐出空输出，
 * 测不了；被测的两条规则和系统版本无关。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 21)
public class VideoPipelineRotateTest {

    private static final class FakeHost implements VideoPipeline.Host {
        final List<String> sizes = new ArrayList<String>();
        final List<String> keyRequests = new ArrayList<String>();

        @Override
        public boolean isQualityMode() {
            return false;
        }

        @Override
        public synchronized void requestKeyframe(String why) {
            keyRequests.add(why);
        }

        @Override
        public synchronized void onVideoSize(int width, int height) {
            sizes.add(width + "x" + height);
        }

        @Override
        public void onNewPlayer() {
        }

        @Override
        public void onVideoLayerFailed(String reason) {
        }

        synchronized String lastSize() {
            return sizes.isEmpty() ? "" : sizes.get(sizes.size() - 1);
        }

        synchronized int sizeCalls() {
            return sizes.size();
        }

        synchronized boolean askedKeyframe() {
            return !keyRequests.isEmpty();
        }
    }

    private final FakeHost host = new FakeHost();
    private final Stats stats = new Stats();
    private VideoPipeline pipeline;
    private final List<Surface> surfaces = new ArrayList<Surface>();
    private long pts = 1000000L;

    @Before
    public void setUp() {
        pipeline = new VideoPipeline(host, stats, new PlayoutClock());
        pipeline.start();
    }

    @After
    public void tearDown() {
        pipeline.stop();
        for (Surface s : surfaces) s.release();
    }

    private Surface newSurface() {
        Surface s = new Surface(new SurfaceTexture(0));
        surfaces.add(s);
        return s;
    }

    private void format(int w, int h) {
        pipeline.onFormat(new KeyValues().put("codec", Protocol.CODEC_AVC).put("width", w).put("height", h).put("fps", 30));
        // 带 SPS / PPS 起始码的假配置（宽高不同的格式给不同内容）
        byte[] csd = {0, 0, 0, 1, 0x67, (byte) w, (byte) h, 0, 0, 0, 1, 0x68, 1};
        pipeline.enqueue(new Message(Protocol.VIDEO_DATA, Protocol.FLAG_CODEC_CONFIG, 0, csd));
    }

    private void frame(boolean key) {
        byte[] data = new byte[64];
        data[4] = (byte) (key ? 0x65 : 0x41);
        pipeline.enqueue(new Message(Protocol.VIDEO_DATA, key ? Protocol.FLAG_KEY_FRAME : 0, pts, data));
        pts += 33333L;
    }

    private void waitDecoded(long n) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (stats.decoded.get() < n && System.currentTimeMillis() < deadline) Thread.sleep(5);
        assertEquals("解码帧数", n, stats.decoded.get());
    }

    @Test(timeout = 20000)
    public void rotationResizesOnlyWhenNewFormatDecodes() throws Exception {
        pipeline.setSurface(newSurface());
        format(1920, 1080);
        assertEquals("第一份格式立即通知播放页", "1920x1080", host.lastSize());
        frame(true);
        frame(false);
        frame(false);
        waitDecoded(3);

        // 转成竖屏：VIDEO_FORMAT 到了，但竖屏的帧还没解出来，画面框不能先变
        format(608, 1072);
        Thread.sleep(300);
        assertEquals("新格式还没出帧，播放页仍按横屏摆框", "1920x1080", host.lastSize());

        frame(true);
        waitDecoded(4);
        Thread.sleep(50);
        assertEquals("竖屏第一帧解出后才改框", "608x1072", host.lastSize());

        // 转回横屏同理
        format(1920, 1080);
        Thread.sleep(300);
        assertEquals("608x1072", host.lastSize());
        frame(true);
        waitDecoded(5);
        Thread.sleep(50);
        assertEquals("1920x1080", host.lastSize());
        assertEquals("每次变化只通知一次", 3, host.sizeCalls());
    }

    @Test(timeout = 20000)
    public void surfaceChangeWaitsForKeyFrame() throws Exception {
        pipeline.setSurface(newSurface());
        format(1920, 1080);
        frame(true);
        frame(false);
        waitDecoded(2);
        assertTrue("从关键帧开始的正常流不请求关键帧", !host.askedKeyframe());

        // 换 Surface（如播放页重建 SurfaceView）：解码器要重建，之后的普通帧不能喂给新解码器
        pipeline.setSurface(newSurface());
        frame(false);
        frame(false);
        Thread.sleep(300);
        assertEquals("换 Surface 后的普通帧应丢掉，不能喂给新解码器", 2, stats.decoded.get());
        assertTrue("应请求关键帧", host.askedKeyframe());

        frame(true);
        frame(false);
        waitDecoded(4);
    }
}
