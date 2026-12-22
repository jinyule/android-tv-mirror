package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class AudioSlotTest {
    private static class FakeCapture implements AudioSlot.Capture {
        int starts;
        int stops;
        boolean failStart;
        AudioPipeline.Sink sink;

        @Override
        public void setSink(AudioPipeline.Sink s) {
            sink = s;
        }

        @Override
        public void start() {
            starts++;
            if (failStart) throw new IllegalStateException("startRecording() called on an uninitialized AudioRecord.");
        }

        @Override
        public void stop() {
            stops++;
        }
    }

    private static final AudioPipeline.Sink SINK = (pcm, ptsUs) -> { };

    @Test
    public void neverConnectedStillReleases() {
        // 电视没开、等满 120 秒放弃，或等待中点停止：从没 attach 过
        FakeCapture f = new FakeCapture();
        AudioSlot slot = new AudioSlot(f);
        slot.release();
        assertEquals("从未连上也要释放 AudioRecord", 1, f.stops);
        assertEquals(0, f.starts);
    }

    @Test
    public void startFailureReleasesImmediately() {
        FakeCapture f = new FakeCapture();
        f.failStart = true;
        AudioSlot slot = new AudioSlot(f);
        assertFalse(slot.attach(SINK));
        assertFalse(slot.available());
        assertNull(f.sink);
        assertEquals("启动失败要当场释放", 1, f.stops);
        slot.release();
        assertEquals("不能重复释放", 1, f.stops);
    }

    @Test
    public void startedOnceAcrossReconnectsAndReleasedOnce() {
        FakeCapture f = new FakeCapture();
        AudioSlot slot = new AudioSlot(f);
        assertTrue(slot.attach(SINK));
        slot.detach();
        assertNull(f.sink);
        assertTrue(slot.attach(SINK));
        assertEquals(SINK, f.sink);
        assertEquals("重连不重复启动", 1, f.starts);
        slot.release();
        slot.release();
        assertEquals(1, f.stops);
        assertFalse(slot.available());
    }

    @Test
    public void noCapture() {
        AudioSlot slot = new AudioSlot(null);
        assertFalse(slot.available());
        assertFalse(slot.attach(SINK));
        slot.detach();
        slot.release();
    }

    @Test
    public void sourceCanKeepAudioPolicyUntilDisplayTeardown() {
        int[] ended = {0};
        FakeCapture capture = new FakeCapture() {
            @Override
            public void endSession() {
                assertNull(sink);
                ended[0]++;
            }
        };
        AudioSlot slot = new AudioSlot(capture);
        assertTrue(slot.attach(SINK));
        slot.release();
        slot.release();
        assertEquals(1, ended[0]);
        assertEquals(0, capture.stops);
        assertFalse(slot.available());
    }

    @Test
    public void installMidSession() {
        // A28 c：开始时没有权限（没有采集对象），中途装上新建的采集对象
        AudioSlot slot = new AudioSlot(null);
        FakeCapture f = new FakeCapture();
        assertTrue(slot.install(f));
        assertTrue(slot.available());
        assertTrue(slot.attach(SINK));
        assertEquals(1, f.starts);
        FakeCapture g = new FakeCapture();
        assertFalse("已经有采集对象时不替换", slot.install(g));
        slot.release();
        assertEquals(1, f.stops);
        assertFalse("会话结束后不能再装（否则没人释放）", slot.install(new FakeCapture()));
        assertFalse(slot.install(null));
    }
}
