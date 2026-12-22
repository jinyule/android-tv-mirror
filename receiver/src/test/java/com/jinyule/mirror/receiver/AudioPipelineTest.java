package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.Protocol;
import java.util.ArrayList;
import java.util.List;
import org.junit.After;
import org.junit.Test;

/** 音频线程的健壮性：R4（积压丢弃时遇到格式变化不能让线程退出）、Q2（AudioTrack 持续写错误要重建）。 */
public class AudioPipelineTest {

    /** 假输出：写入即"播放"，可以设置让 write 返回错误码。 */
    static class FakeSink implements AudioSink {
        volatile long bytes;
        volatile int writeCalls;
        volatile int failWith; // 非 0：write 返回这个错误码
        volatile boolean released;

        @Override
        public void play() {
        }

        @Override
        public void pause() {
        }

        @Override
        public void flush() {
        }

        @Override
        public void release() {
            released = true;
        }

        @Override
        public int write(byte[] b, int off, int len) {
            writeCalls++;
            if (failWith != 0) return failWith;
            bytes += len;
            return len;
        }

        @Override
        public long headFrames() {
            return bytes / 4;
        }

        @Override
        public boolean timestamp(long[] out) {
            return false;
        }

        @Override
        public int bufferFrames() {
            return 8192;
        }

        @Override
        public long halLatencyUs() {
            return 85000L;
        }
    }

    static class FakeFactory implements AudioSink.Factory {
        final List<FakeSink> created = new ArrayList<FakeSink>();
        volatile int failFirstWith;

        @Override
        public synchronized AudioSink create(int rate, int channels) {
            FakeSink s = new FakeSink();
            if (created.isEmpty()) s.failWith = failFirstWith;
            created.add(s);
            return s;
        }

        synchronized FakeSink get(int i) {
            return i < created.size() ? created.get(i) : null;
        }

        synchronized int count() {
            return created.size();
        }
    }

    private static final AudioPipeline.Host HOST = new AudioPipeline.Host() {
        @Override
        public boolean isQualityMode() {
            return false;
        }

        @Override
        public boolean audioIsMasterClock() {
            return false;
        }

        @Override
        public void onAudioPlaying() {
        }
    };

    private AudioPipeline pipeline;

    @After
    public void tearDown() {
        if (pipeline != null) pipeline.stop();
    }

    private static Message chunk(long ptsUs) {
        return new Message(Protocol.AUDIO_DATA, 0, ptsUs, new byte[480 * 4]);
    }

    private static PlayoutClock syncedClock() {
        PlayoutClock c = new PlayoutClock();
        long now = Protocol.nowUs();
        c.addPong(now, now, now, now); // 两端时钟相同
        return c;
    }

    private static boolean waitFor(java.util.concurrent.Callable<Boolean> cond, long ms) throws Exception {
        long end = System.currentTimeMillis() + ms;
        while (System.currentTimeMillis() < end) {
            if (cond.call()) return true;
            Thread.sleep(10);
        }
        return cond.call();
    }

    @Test
    public void formatChangeDuringBacklogDropKeepsAudioAlive() throws Exception {
        final FakeFactory f = new FakeFactory();
        pipeline = new AudioPipeline(HOST, new Stats(), syncedClock(), null, f);
        long old = Protocol.nowUs() - 10000000L;
        // 前两块是 10 秒前采集的：第二块触发"积压 > 目标 + 500ms 整段丢弃"，丢弃循环里会取到格式变化标记
        pipeline.enqueue(chunk(old));
        pipeline.enqueue(chunk(old + 10000));
        pipeline.enqueue(chunk(old + 20000));
        pipeline.onFormat(new KeyValues().put("encoding", Protocol.AUDIO_PCM_S16LE).put("rate", 48000).put("channels", 2));
        long now = Protocol.nowUs();
        for (int i = 0; i < 20; i++) pipeline.enqueue(chunk(now + i * 10000L));
        pipeline.start();
        boolean ok = waitFor(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                FakeSink s2 = f.get(1);
                return s2 != null && s2.bytes > 0;
            }
        }, 3000);
        assertTrue("格式变化后应重建 AudioTrack 并继续出声（创建了 " + f.count() + " 个）", ok);
    }

    @Test
    public void persistentWriteErrorRebuildsTrack() throws Exception {
        final FakeFactory f = new FakeFactory();
        f.failFirstWith = -6; // AudioTrack.ERROR_DEAD_OBJECT：mediaserver 重启后旧 track 失效
        pipeline = new AudioPipeline(HOST, new Stats(), syncedClock(), null, f);
        long now = Protocol.nowUs();
        for (int i = 0; i < 30; i++) pipeline.enqueue(chunk(now + i * 10000L));
        pipeline.start();
        boolean ok = waitFor(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                FakeSink s2 = f.get(1);
                return s2 != null && s2.bytes > 0;
            }
        }, 3000);
        assertTrue("AudioTrack 持续写错误时应重建（创建了 " + f.count() + " 个）", ok);
        assertTrue("旧 track 应被释放", f.get(0).released);
    }

    @Test
    public void unexpectedExceptionDoesNotKillThread() throws Exception {
        final FakeFactory f = new FakeFactory() {
            @Override
            public synchronized AudioSink create(int rate, int channels) {
                if (count() == 0) {
                    FakeSink bad = new FakeSink() {
                        @Override
                        public long headFrames() {
                            throw new IllegalStateException("模拟 AudioTrack 状态异常");
                        }
                    };
                    created.add(bad);
                    return bad;
                }
                return super.create(rate, channels);
            }
        };
        pipeline = new AudioPipeline(HOST, new Stats(), syncedClock(), null, f);
        long now = Protocol.nowUs();
        for (int i = 0; i < 30; i++) pipeline.enqueue(chunk(now + i * 10000L));
        pipeline.start();
        boolean ok = waitFor(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                FakeSink s2 = f.get(1);
                return s2 != null && s2.bytes > 0;
            }
        }, 3000);
        assertTrue("播放线程遇到运行时异常应重建输出继续，而不是退出（创建了 " + f.count() + " 个）", ok);
    }

    /** 检视 M3：只有真的写出了声音才回调「开始出声」，且只回调一次；建不了输出、格式不支持都不回调。 */
    @Test
    public void audioPlayingReportedOnceAfterFirstWrite() throws Exception {
        final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        AudioPipeline.Host host = new AudioPipeline.Host() {
            @Override
            public boolean isQualityMode() {
                return false;
            }

            @Override
            public boolean audioIsMasterClock() {
                return false;
            }

            @Override
            public void onAudioPlaying() {
                calls.incrementAndGet();
            }
        };
        final FakeFactory f = new FakeFactory();
        pipeline = new AudioPipeline(host, new Stats(), syncedClock(), null, f);
        long now = Protocol.nowUs();
        for (int i = 0; i < 10; i++) pipeline.enqueue(chunk(now + i * 10000L));
        pipeline.start();
        assertTrue(waitFor(new java.util.concurrent.Callable<Boolean>() {
            @Override
            public Boolean call() {
                FakeSink s = f.get(0);
                return s != null && s.bytes > 0 && calls.get() > 0;
            }
        }, 3000));
        Thread.sleep(200);
        assertEquals(1, calls.get());
    }

    @Test
    public void noAudioPlayingWhenOutputCannotBeCreatedOrFormatUnsupported() throws Exception {
        final java.util.concurrent.atomic.AtomicInteger calls = new java.util.concurrent.atomic.AtomicInteger();
        AudioPipeline.Host host = new AudioPipeline.Host() {
            @Override
            public boolean isQualityMode() {
                return false;
            }

            @Override
            public boolean audioIsMasterClock() {
                return false;
            }

            @Override
            public void onAudioPlaying() {
                calls.incrementAndGet();
            }
        };
        AudioSink.Factory none = new AudioSink.Factory() {
            @Override
            public AudioSink create(int rate, int channels) {
                return null; // 电视建轨失败
            }
        };
        pipeline = new AudioPipeline(host, new Stats(), syncedClock(), null, none);
        long now = Protocol.nowUs();
        for (int i = 0; i < 5; i++) pipeline.enqueue(chunk(now + i * 10000L));
        pipeline.start();
        Thread.sleep(500);
        assertEquals("建不了输出：不算接上声音", 0, calls.get());
        pipeline.stop();

        FakeFactory f = new FakeFactory();
        pipeline = new AudioPipeline(host, new Stats(), syncedClock(), null, f);
        pipeline.onFormat(new KeyValues().put("encoding", "opus").put("rate", 48000).put("channels", 2));
        for (int i = 0; i < 5; i++) pipeline.enqueue(chunk(now + i * 10000L));
        pipeline.start();
        Thread.sleep(500);
        assertEquals("格式不支持：不算接上声音", 0, calls.get());
    }

    /** 系统媒体服务卡死时 pause 不返回：收尾照样要结束，不然播放页回不去。 */
    @Test(timeout = 20000)
    public void stopReturnsEvenIfPauseHangs() throws Exception {
        final java.util.concurrent.CountDownLatch hang = new java.util.concurrent.CountDownLatch(1);
        final List<Thread> paused = new ArrayList<Thread>();
        AudioPipeline p = new AudioPipeline(HOST, new Stats(), syncedClock(), null, new AudioSink.Factory() {
            @Override
            public AudioSink create(int rate, int channels) {
                return new FakeSink() {
                    @Override
                    public void pause() {
                        synchronized (paused) {
                            paused.add(Thread.currentThread());
                        }
                        try {
                            hang.await();
                        } catch (InterruptedException ignored) {
                        }
                    }
                };
            }
        });
        p.start();
        for (int i = 0; i < 40; i++) {
            p.enqueue(chunk(Protocol.nowUs()));
            Thread.sleep(10);
        }
        long t0 = System.currentTimeMillis();
        p.stop();
        long ms = System.currentTimeMillis() - t0;
        synchronized (paused) {
            assertFalse("没走到 pause，白测", paused.isEmpty());
        }
        hang.countDown();
        assertTrue("用了 " + ms + "ms", ms < 5000);
    }
}
