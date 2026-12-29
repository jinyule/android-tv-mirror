package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.Protocol;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class FrameQueueTest {

    private static Message video(long pts, boolean key) {
        return new Message(Protocol.VIDEO_DATA, key ? Protocol.FLAG_KEY_FRAME : 0, pts, new byte[1]);
    }

    private static Message csd() {
        return new Message(Protocol.VIDEO_DATA, Protocol.FLAG_CODEC_CONFIG, 0, new byte[1]);
    }

    private static final Object MARK = new Object();

    @Test
    public void putNeverBlocksAndReportsFull() throws Exception {
        FrameQueue q = new FrameQueue(3);
        assertTrue(q.put(video(1, true)));
        assertTrue(q.put(video(2, false)));
        assertTrue(q.put(video(3, false)));
        assertFalse(q.put(video(4, false)));
        assertEquals(3, q.size());
        assertEquals(1, ((Message) q.poll(0)).ptsUs);
        assertTrue("取走一个后又能放", q.put(video(4, false)));
    }

    @Test
    public void pollTimesOutWithNull() throws Exception {
        FrameQueue q = new FrameQueue(2);
        long t = System.nanoTime();
        assertNull(q.poll(30));
        assertTrue((System.nanoTime() - t) / 1000000L >= 25);
        assertNull(q.poll(0));
    }

    @Test
    public void stopWakesEmptyPollWithoutWaitingOutItsTimeout() throws Exception {
        FrameQueue q = new FrameQueue(2);
        CountDownLatch entered = new CountDownLatch(1);
        FutureTask<Object> poll = new FutureTask<>(() -> {
            synchronized (q) {
                entered.countDown();
                return q.poll(30000);
            }
        });
        Thread worker = new Thread(poll);
        worker.start();
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS));
            q.wakeAll(); // 只有 poll 真正 wait 释放锁后才能进来
            assertNull(poll.get(2, TimeUnit.SECONDS));
            assertTrue(q.put(MARK));
            assertSame(MARK, q.poll(0));
        } finally {
            poll.cancel(true);
            worker.join(2000);
            assertFalse(worker.isAlive());
        }
    }

    @Test
    public void wrapsAroundRing() throws Exception {
        FrameQueue q = new FrameQueue(3);
        for (int i = 0; i < 10; i++) {
            assertTrue(q.put(video(i, false)));
            assertEquals(i, ((Message) q.poll(0)).ptsUs);
        }
    }

    @Test
    public void videoSpanIgnoresMarksAndCodecConfig() {
        FrameQueue q = new FrameQueue(10);
        assertEquals(0, q.videoSpanUs());
        q.put(MARK);
        q.put(csd());
        q.put(video(1000, true));
        assertEquals(0, q.videoSpanUs());
        q.put(video(17000, false));
        q.put(MARK);
        q.put(video(51000, false));
        assertEquals(50000, q.videoSpanUs());
    }

    @Test
    public void dropBeforeLastKeyFrameKeepsMarksCsdAndOrder() throws Exception {
        FrameQueue q = new FrameQueue(10);
        q.put(video(1, true));
        q.put(video(2, false));
        q.put(MARK);
        q.put(csd());
        q.put(video(3, true));
        q.put(video(4, false));
        assertEquals("丢掉关键帧 3 之前的两个普通帧", 2, q.dropBeforeLastKeyFrame());
        assertSame(MARK, q.poll(0));
        assertTrue(((Message) q.poll(0)).hasFlag(Protocol.FLAG_CODEC_CONFIG));
        assertEquals(3, ((Message) q.poll(0)).ptsUs);
        assertEquals(4, ((Message) q.poll(0)).ptsUs);
        assertNull(q.poll(0));
    }

    @Test
    public void dropBeforeLastKeyFrameWithoutKeyOrKeyFirstDropsNothing() {
        FrameQueue q = new FrameQueue(5);
        q.put(video(1, false));
        q.put(video(2, false));
        assertEquals(0, q.dropBeforeLastKeyFrame());
        FrameQueue q2 = new FrameQueue(5);
        q2.put(video(1, true));
        q2.put(video(2, false));
        assertEquals(0, q2.dropBeforeLastKeyFrame());
        assertEquals(2, q2.size());
    }

    @Test
    public void dropAllFramesKeepsMarksAcrossWrap() throws Exception {
        FrameQueue q = new FrameQueue(4);
        // 先让 head 走到中间，验证环形下标
        q.put(video(0, false));
        q.put(video(0, false));
        q.poll(0);
        q.poll(0);
        q.put(video(1, false));
        q.put(MARK);
        q.put(new Message(Protocol.AUDIO_DATA, 0, 5, new byte[1]));
        q.put(csd());
        assertEquals("视频普通帧和音频块都算帧", 2, q.dropAllFrames());
        assertEquals(2, q.size());
        assertSame(MARK, q.poll(0));
        assertTrue(((Message) q.poll(0)).hasFlag(Protocol.FLAG_CODEC_CONFIG));
    }

    @Test
    public void clearEmpties() throws Exception {
        FrameQueue q = new FrameQueue(3);
        q.put(video(1, false));
        q.put(MARK);
        q.clear();
        assertEquals(0, q.size());
        assertNull(q.poll(0));
        assertTrue(q.put(video(2, false)));
    }
}
