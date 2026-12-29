package com.jinyule.mirror.receiver;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Process;
import android.util.Log;
import android.view.Surface;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.Protocol;

import java.nio.ByteBuffer;
import java.util.Arrays;

/**
 * 视频管线：队列 → 输入线程（喂解码器，管理解码器生命周期）→ 输出线程（按模式显示/丢弃）。
 *
 * - 读线程只调用 {@link #onFormat} / {@link #enqueue}，永不阻塞。
 * - 解码器只在输入线程里创建和释放；输出线程随解码器一起启停。
 * - 没有 Surface（播放页还没起来）时丢帧，等 Surface 就绪后从关键帧开始解码。
 */
final class VideoPipeline implements VideoSink {
    private static final String TAG = "MirrorVideo";
    private static final int QUEUE_CAPACITY = 240;
    /** low_latency 下队列积压超过这个跨度就跳到队列里最新的关键帧。 */
    private static final long LOW_LATENCY_MAX_BACKLOG_US = 300000L;
    /**
     * quality 下队列积压超过这个跨度也跳到最新关键帧：这些帧解出来也早已晚于 {@link LateFramePolicy#HARD_LATE_US}、
     * 会被整段丢掉，硬解只会拖长停顿。示例 4.4（V500）转屏时旧解码器释放约 0.9 秒、积压约 30 帧，
     * 而 1080p 只比实时快一点点，要 10 多秒才消化完，这期间画面一直不动。
     */
    static final long QUALITY_MAX_BACKLOG_US = 600000L;
    /**
     * 解码器卡死判断按"喂入帧数"而不是时间：海思解码器固定要攒约 4 帧才出帧，
     * 输入帧率低时（如手机画面静止时 10fps）单帧解码耗时可达 400ms，但并没有卡住。
     * 连续喂入 STUCK_FRAMES 帧都没有任何输出，才认为卡死；或喂入 STALL_FRAMES 帧且超过 STALL_US 没有输出。
     * 解码速度跟不上输入（如 1080 级 60fps）时解码器会阻塞输入，积压在 Java 队列里，由 enqueue 的跳关键帧规则处理，
     * 重建解码器并不能提高吞吐，所以不再因为"慢"而重建。
     */
    private static final int STUCK_FRAMES = 16;
    private static final int STALL_FRAMES = 8;
    private static final long STALL_US = 2000000L;

    interface Host {
        boolean isQualityMode();

        void requestKeyframe(String why);

        void onVideoSize(int width, int height);

        /**
         * 视频层起了一个新播放器（已绑上画面区域、已开始准备）：画面区域要再排一次版，它才知道画面该放在哪（BEHAVIOR-SPEC 第 66 节）。
         */
        void onNewPlayer();

        /** 视频层管线无法继续（出错、/proc/msp 读不到、追帧连续失败、mediaserver 挂住），要求退回 MediaCodec。 */
        void onVideoLayerFailed(String reason);
    }

    /** 格式变化标记（与帧保持顺序）。 */
    private static final class Format {
        final String codec;
        final int width;
        final int height;

        Format(String codec, int width, int height) {
            this.codec = codec;
            this.width = width;
            this.height = height;
        }
    }

    /** 队列溢出后插入的标记：之后必须从关键帧重新开始。 */
    private static final Object NEED_KEY = new Object();

    private final Host host;
    private final Stats stats;
    private final PlayoutClock clock;
    private final FrameQueue queue = new FrameQueue(QUEUE_CAPACITY);

    private volatile boolean running;
    private Thread inputThread;

    // Surface 由 UI 线程设置，输入线程按代数检测变化
    private final Object surfaceLock = new Object();
    private Surface surface;
    private int surfaceGen;
    private int decoderSurfaceGen = -1;

    // 以下只在输入线程访问
    private Format format;
    private byte[] csd;
    private byte[] decoderCsd;
    private MediaCodec decoder;
    /** API 19/20 没有 getInputBuffer(idx)：start 之后取一次整组输入缓冲（解码器的输入缓冲不会再换）。 */
    private ByteBuffer[] decoderInputs;
    private OutputLoop output;
    private boolean needKey = true;
    /** 调试开关：adb shell setprop debug.mirror.norender 1 时只解码不显示（测解码吞吐）。 */
    private static boolean noRender;
    // pts → 喂入时刻，用于统计解码耗时（输入线程写、输出线程读，按槽位覆盖，偶发错配无妨）
    private final long[] inPts = new long[64];
    private final long[] inTimeUs = new long[64];
    private int inNext;
    private volatile long lastDecodedPts = Long.MIN_VALUE;
    /** 上一次解码输出之后又喂入了多少帧（输出线程清零）。 */
    private final java.util.concurrent.atomic.AtomicInteger fedSinceOutput =
            new java.util.concurrent.atomic.AtomicInteger();
    private volatile long queuedInputs;
    private long lastInputUs;
    /**
     * 已经通知播放页的视频宽高（播放页按它摆 SurfaceView）。第一份格式立即通知；之后的格式变化（横竖屏切换）
     * 等新格式的解码器第一次显示帧时才通知——旧格式的帧还在队列和解码器里，先改框会把旧画面拉伸 / 压扁显示
     * 零点几秒（解码慢时更久）。读线程和输出线程都会访问，用 sizeLock 保护。
     */
    private final Object sizeLock = new Object();
    private int reportedW;
    private int reportedH;

    VideoPipeline(Host host, Stats stats, PlayoutClock clock) {
        this.host = host;
        this.stats = stats;
        this.clock = clock;
    }

    @Override
    public void start() {
        running = true;
        inputThread = new Thread(new Runnable() {
            @Override
            public void run() {
                inputLoop();
            }
        }, "镜投-视频输入");
        inputThread.start();
    }

    @Override
    public void stop() {
        running = false;
        queue.wakeAll();
        synchronized (surfaceLock) {
            surfaceLock.notifyAll();
        }
        if (inputThread != null) {
            try {
                inputThread.join(2000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
        queue.clear();
    }

    /** UI 线程调用。传 null 表示 Surface 被销毁：会等解码器释放后才返回。 */
    @Override
    public void setSurface(Surface s) {
        synchronized (surfaceLock) {
            surface = s;
            surfaceGen++;
            if (s == null && running) {
                long deadline = System.currentTimeMillis() + 1000;
                while (decoderSurfaceGen >= 0 && running) {
                    long left = deadline - System.currentTimeMillis();
                    if (left <= 0) {
                        Log.w(TAG, "等待解码器释放超时");
                        break;
                    }
                    queue.wakeAll();
                    try {
                        surfaceLock.wait(Math.min(left, 20));
                    } catch (InterruptedException e) {
                        break;
                    }
                }
            }
        }
        queue.wakeAll();
    }

    @Override
    public int queueSize() {
        return queue.size();
    }

    /** 解码器里尚未输出的帧数（估计）。 */
    @Override
    public long inDecoder() {
        // 海思解码器在输入帧率高于显示帧率时会在内部丢帧（喂 60 出 30），
        // 所以不能用"喂入数 - 输出数"，改为统计最近 2 秒内喂入、pts 比最后输出帧新的帧数
        long last = lastDecodedPts;
        long now = Protocol.nowUs();
        int n = 0;
        for (int i = 0; i < inPts.length; i++) {
            if (inTimeUs[i] > 0 && now - inTimeUs[i] < 2000000L && inPts[i] > last) n++;
        }
        return n;
    }

    // ---------------- 读线程调用 ----------------

    @Override
    public void onFormat(KeyValues kv) {
        String codec = kv.get("codec", Protocol.CODEC_AVC);
        int w = kv.getInt("width", 0);
        int h = kv.getInt("height", 0);
        stats.videoWidth = w;
        stats.videoHeight = h;
        stats.codec = codec;
        stats.senderFps = kv.getInt("fps", -1);
        stats.senderBitrate = kv.getLong("bitrate", -1);
        Log.i(TAG, "VIDEO_FORMAT " + kv);
        offer(new Format(codec, w, h));
        boolean first;
        synchronized (sizeLock) {
            first = reportedW <= 0 || reportedH <= 0;
        }
        if (first) reportVideoSize(w, h);
    }

    /** 通知播放页视频宽高（和上次通知的不同时）。 */
    private void reportVideoSize(int w, int h) {
        if (w <= 0 || h <= 0) return;
        synchronized (sizeLock) {
            if (w == reportedW && h == reportedH) return;
            reportedW = w;
            reportedH = h;
        }
        host.onVideoSize(w, h);
    }

    @Override
    public void enqueue(Message m) {
        boolean quality = host.isQualityMode();
        if (!m.hasFlag(Protocol.FLAG_CODEC_CONFIG)
                && queue.videoSpanUs() > (quality ? QUALITY_MAX_BACKLOG_US : LOW_LATENCY_MAX_BACKLOG_US)) {
            // 积压：新来的是关键帧就丢掉之前所有帧；否则跳到队列里最新的关键帧；
            // 队列里没有关键帧时立即请求一个（手机周期 IDR 要 10 秒）
            String what = quality ? "画质模式积压" : "低延迟模式积压";
            int n = m.hasFlag(Protocol.FLAG_KEY_FRAME) ? queue.dropAllFrames() : queue.dropBeforeLastKeyFrame();
            if (n > 0) {
                stats.dropped.addAndGet(n);
                Log.w(TAG, what + "，跳到最新关键帧，丢 " + n + " 帧");
            } else {
                host.requestKeyframe(what);
            }
        }
        offer(m);
    }

    private void offer(Object o) {
        if (queue.put(o)) return;
        // 队列满：丢掉所有普通帧，之后必须等关键帧
        int n = queue.dropAllFrames();
        stats.dropped.addAndGet(n);
        Log.w(TAG, "视频队列满，丢 " + n + " 帧并请求关键帧");
        queue.put(NEED_KEY);
        if (!queue.put(o)) Log.e(TAG, "视频队列仍然满（标记过多？）");
        host.requestKeyframe("队列溢出");
    }

    // ---------------- 输入线程 ----------------

    private void inputLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
        try {
            while (running) {
                Object item;
                try {
                    item = queue.poll(20);
                } catch (InterruptedException e) {
                    break;
                }
                Surface s;
                int gen;
                synchronized (surfaceLock) {
                    s = surface;
                    gen = surfaceGen;
                }
                if (decoder != null && gen != decoderSurfaceGen) {
                    // 新解码器必须从关键帧开始：接着喂普通帧会缺参考帧，花屏直到下一个周期关键帧（手机 10 秒一个）
                    Log.i(TAG, "Surface 变化，释放解码器，等关键帧");
                    releaseDecoder();
                    needKey = true;
                }
                if (decoder != null) checkStall();
                if (item == null) continue;
                if (item == NEED_KEY) {
                    needKey = true;
                    continue;
                }
                if (item instanceof Format) {
                    Format f = (Format) item;
                    if (decoder != null) releaseDecoder();
                    format = f;
                    csd = null;
                    needKey = true;
                    continue;
                }
                Message m = (Message) item;
                if (m.hasFlag(Protocol.FLAG_CODEC_CONFIG)) {
                    byte[] c = m.payloadCopy();
                    if (decoder != null && decoderCsd != null && !Arrays.equals(c, decoderCsd)) {
                        Log.i(TAG, "CODEC_CONFIG 变化，重建解码器");
                        releaseDecoder();
                        needKey = true;
                    }
                    csd = c;
                    continue;
                }
                boolean key = m.hasFlag(Protocol.FLAG_KEY_FRAME);
                if (s == null || format == null) {
                    stats.dropped.incrementAndGet();
                    needKey = true;
                    continue;
                }
                if (needKey && !key) {
                    stats.dropped.incrementAndGet();
                    host.requestKeyframe("等待关键帧");
                    continue;
                }
                if (decoder == null && !createDecoder(s, gen)) {
                    stats.dropped.incrementAndGet();
                    needKey = true;
                    host.requestKeyframe("创建解码器失败");
                    sleepQuietly(200);
                    continue;
                }
                needKey = false;
                if (!feed(m)) {
                    stats.dropped.incrementAndGet();
                }
            }
        } finally {
            releaseDecoder();
        }
    }

    private boolean createDecoder(Surface s, int gen) {
        Format f = format;
        String mime = Protocol.CODEC_HEVC.equals(f.codec) ? "video/hevc" : "video/avc";
        int w = f.width > 0 ? f.width : 1920;
        int h = f.height > 0 ? f.height : 1080;
        MediaFormat mf = MediaFormat.createVideoFormat(mime, w, h);
        if (csd != null) {
            if ("video/avc".equals(mime)) {
                byte[][] parts = splitAvcConfig(csd);
                if (parts != null) {
                    mf.setByteBuffer("csd-0", ByteBuffer.wrap(parts[0]));
                    mf.setByteBuffer("csd-1", ByteBuffer.wrap(parts[1]));
                } else {
                    mf.setByteBuffer("csd-0", ByteBuffer.wrap(csd));
                }
            } else {
                mf.setByteBuffer("csd-0", ByteBuffer.wrap(csd));
            }
        }
        MediaCodec c = null;
        try {
            c = MediaCodec.createDecoderByType(mime);
            c.configure(mf, s, null, 0);
            c.start();
        } catch (Exception e) {
            Log.e(TAG, "创建解码器失败 " + mime + " " + w + "x" + h, e);
            if (c != null) {
                try {
                    c.release();
                } catch (Exception ignored) {
                }
            }
            return false;
        }
        Log.i(TAG, "解码器已启动 " + safeName(c) + " " + mime + " " + w + "x" + h
                + (csd != null ? " csd=" + csd.length + "B" : " 无 csd"));
        decoder = c;
        decoderInputs = Build.VERSION.SDK_INT >= 21 ? null : legacyInputBuffers(c);
        decoderCsd = csd;
        if (BuildConfig.DEBUG) {
            noRender = "1".equals(sysProp("debug.mirror.norender"));
            if (noRender) Log.w(TAG, "调试：只解码不显示");
        }
        queuedInputs = stats.decoded.get();
        lastInputUs = 0;
        fedSinceOutput.set(0);
        synchronized (surfaceLock) {
            decoderSurfaceGen = gen;
        }
        output = new OutputLoop(c, f);
        output.start();
        return true;
    }

    @SuppressWarnings("deprecation")
    private static ByteBuffer[] legacyInputBuffers(MediaCodec c) {
        return c.getInputBuffers();
    }

    private static String safeName(MediaCodec c) {
        try {
            return c.getName();
        } catch (Exception e) {
            return "?";
        }
    }

    /** 把一帧喂给解码器。失败（解码器出错）时释放解码器并请求关键帧。 */
    private boolean feed(Message m) {
        MediaCodec c = decoder;
        try {
            int idx = -1;
            long waitStart = System.nanoTime();
            while (running) {
                idx = c.dequeueInputBuffer(10000);
                if (idx >= 0) break;
                if (output == null || !output.alive) throw new IllegalStateException("输出线程已退出");
                if (surfaceChanged()) return false;
                if (System.nanoTime() - waitStart > 3000000000L) {
                    throw new IllegalStateException("3 秒拿不到输入缓冲");
                }
            }
            if (idx < 0) return false;
            ByteBuffer buf = Build.VERSION.SDK_INT >= 21 ? c.getInputBuffer(idx) : decoderInputs[idx];
            if (buf == null || buf.capacity() < m.length) {
                Log.e(TAG, "输入缓冲太小 " + (buf == null ? 0 : buf.capacity()) + " < " + m.length);
                c.queueInputBuffer(idx, 0, 0, m.ptsUs, 0);
                needKey = true;
                host.requestKeyframe("帧过大");
                return false;
            }
            buf.clear();
            buf.put(m.payload, m.offset, m.length);
            c.queueInputBuffer(idx, 0, m.length, m.ptsUs, 0);
            queuedInputs++;
            fedSinceOutput.incrementAndGet();
            lastInputUs = Protocol.nowUs();
            int slot = inNext;
            inPts[slot] = m.ptsUs;
            inTimeUs[slot] = lastInputUs;
            inNext = (slot + 1) % inPts.length;
            return true;
        } catch (Exception e) {
            Log.e(TAG, "解码出错，重建解码器", e);
            stats.decoderResets.incrementAndGet();
            releaseDecoder();
            needKey = true;
            host.requestKeyframe("解码出错");
            return false;
        }
    }

    private boolean surfaceChanged() {
        synchronized (surfaceLock) {
            return surfaceGen != decoderSurfaceGen;
        }
    }

    private void checkStall() {
        if (output != null && !output.alive) {
            Log.e(TAG, "输出线程异常退出，重建解码器");
            stats.decoderResets.incrementAndGet();
            releaseDecoder();
            needKey = true;
            host.requestKeyframe("解码出错");
            return;
        }
        if (output == null) return;
        long now = Protocol.nowUs();
        int fed = fedSinceOutput.get();
        long silentUs = now - Math.max(output.lastOutputUs, output.startUs);
        if (fed >= STUCK_FRAMES || (fed >= STALL_FRAMES && silentUs > STALL_US)) {
            Log.e(TAG, "解码器卡住：上次输出后又喂入 " + fed + " 帧、" + silentUs / 1000
                    + "ms 没有输出（正常管线深度约 4 帧），重建");
            stats.decoderResets.incrementAndGet();
            releaseDecoder();
            needKey = true;
            host.requestKeyframe("解码器卡住");
        }
    }

    private void releaseDecoder() {
        if (output != null) {
            output.stopAndJoin();
            output = null;
        }
        if (decoder != null) {
            try {
                decoder.stop();
            } catch (Exception e) {
                Log.w(TAG, "decoder.stop 异常", e);
            }
            try {
                decoder.release();
            } catch (Exception e) {
                Log.w(TAG, "decoder.release 异常", e);
            }
            decoder = null;
            decoderInputs = null;
            decoderCsd = null;
            Log.i(TAG, "解码器已释放");
        }
        synchronized (surfaceLock) {
            decoderSurfaceGen = -1;
            surfaceLock.notifyAll();
        }
    }

    // ---------------- 输出线程 ----------------

    private final class OutputLoop implements Runnable {
        private final MediaCodec codec;
        /** 这个解码器对应的格式：第一次显示帧时把宽高通知播放页。 */
        private final Format format;
        private boolean sizeReported;
        private final Thread thread;
        volatile boolean alive = true;

        private volatile boolean stop;
        volatile long lastOutputUs;
        final long startUs = Protocol.nowUs();
        private final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        private final int[] burstIdx = new int[8];
        private final long[] burstPts = new long[8];
        /** quality 下迟到帧的取舍：偶发迟到丢，连续迟到照常显示（转屏重建解码器后不再整段冻住）。 */
        private final LateFramePolicy lateFrames = new LateFramePolicy();
        /** API 19/20 自己定时：目标时刻前这么久就交给 Surface 立即显示。 */
        private static final long LEGACY_LEAD_US = 4000L;

        OutputLoop(MediaCodec codec, Format format) {
            this.codec = codec;
            this.format = format;
            this.thread = new Thread(this, "镜投-视频输出");
        }

        void start() {
            thread.start();
        }

        void stopAndJoin() {
            stop = true;
            try {
                thread.join(1000);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            if (thread.isAlive()) Log.w(TAG, "输出线程 1 秒内没退出");
        }

        @Override
        public void run() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY);
            try {
                while (!stop) {
                    int idx = codec.dequeueOutputBuffer(info, 10000);
                    if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        onOutputFormat(codec.getOutputFormat());
                        continue;
                    }
                    if (idx < 0) continue;
                    onDecoded();
                    if (BuildConfig.DEBUG && noRender) {
                        beforeRender();
                        codec.releaseOutputBuffer(idx, false);
                        stats.onRendered(info.presentationTimeUs, clock.hasOffset()
                                ? Protocol.nowUs() - clock.senderToLocal(info.presentationTimeUs) : -1);
                        continue;
                    }
                    if (host.isQualityMode() && clock.hasOffset()) {
                        renderTimed(idx, info.presentationTimeUs);
                    } else {
                        renderLowLatency(idx, info.presentationTimeUs);
                    }
                }
            } catch (Exception e) {
                if (!stop) Log.e(TAG, "输出线程出错", e);
            } finally {
                alive = false;
            }
        }

        /**
         * 这个解码器第一次真正显示一帧之前调用：这时才让播放页按新宽高摆框。只解出来不算——
         * 解出来的帧可能因迟到被丢，屏幕上还是旧格式的最后一帧，先改框会把它拉伸 / 压扁好几秒（示例 4.4 实测）。
         */
        private void beforeRender() {
            if (sizeReported) return;
            sizeReported = true;
            reportVideoSize(format.width, format.height);
        }

        private void onDecoded() {
            stats.decoded.incrementAndGet();
            fedSinceOutput.set(0);
            lastOutputUs = Protocol.nowUs();
            long pts = info.presentationTimeUs;
            lastDecodedPts = pts;
            // quality 模式下输出线程会扣住缓冲等显示时刻，测到的耗时/深度含等待，不能用
            if (host.isQualityMode()) return;
            int depth = 0;
            for (int i = 0; i < inPts.length; i++) {
                if (inPts[i] == pts) {
                    stats.onDecodeDelay(lastOutputUs - inTimeUs[i]);
                } else if (inPts[i] > pts && inTimeUs[i] > 0 && lastOutputUs - inTimeUs[i] < 2000000L) {
                    depth++; // 比这一帧晚喂入、还在解码器里的帧
                }
            }
            stats.onDecodeDepth(depth + 1);
        }

        private void onOutputFormat(MediaFormat f) {
            Log.i(TAG, "解码输出格式 " + f);
        }

        /** low_latency：解出就显示；一次取出多于 2 帧时只显示最新一帧。 */
        private void renderLowLatency(int idx, long pts) {
            int n = 0;
            burstIdx[n] = idx;
            burstPts[n] = pts;
            n++;
            while (n < burstIdx.length) {
                int j = codec.dequeueOutputBuffer(info, 0);
                if (j == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    onOutputFormat(codec.getOutputFormat());
                    continue;
                }
                if (j < 0) break;
                onDecoded();
                burstIdx[n] = j;
                burstPts[n] = info.presentationTimeUs;
                n++;
            }
            boolean onlyLatest = n > 2;
            for (int i = 0; i < n; i++) {
                boolean render = !onlyLatest || i == n - 1;
                if (render) beforeRender();
                codec.releaseOutputBuffer(burstIdx[i], render);
                if (render) {
                    long now = Protocol.nowUs();
                    stats.onRendered(burstPts[i], clock.hasOffset() ? now - clock.senderToLocal(burstPts[i]) : -1);
                } else {
                    stats.dropped.incrementAndGet();
                }
            }
        }

        /**
         * quality：按播放时刻定时显示；提前不超过 30ms 时交给 Surface 定时，迟到超过 40ms 按 {@link LateFramePolicy} 取舍
         * （偶发迟到丢，连续迟到照常显示）。
         * API 19/20 没有带时间戳的 releaseOutputBuffer：自己睡到目标时刻前 {@link #LEGACY_LEAD_US} 再立即显示
         * （由下一个 vsync 上屏，比 Surface 定时多约半帧误差）。
         */
        private void renderTimed(int idx, long pts) throws InterruptedException {
            final boolean timedApi = Build.VERSION.SDK_INT >= 21;
            final long lead = timedApi ? 30000L : LEGACY_LEAD_US;
            while (!stop) {
                long now = Protocol.nowUs();
                long target = clock.videoPlayoutLocalUs(pts, now);
                long early = target - now;
                if (early > 1500000L) {
                    // 时钟异常（如 offset 跳变），不要长期占住缓冲
                    beforeRender();
                    codec.releaseOutputBuffer(idx, true);
                    stats.onRendered(pts, now - clock.senderToLocal(pts));
                    return;
                }
                if (early > lead) {
                    if (!host.isQualityMode()) break;
                    Thread.sleep(Math.min((early - lead) / 1000L + 1, 20));
                    continue;
                }
                // 迟到容忍：至少 40ms；输入帧率低时（如 10fps）放宽到 1.5 个输入帧间隔——
                // 下一帧要很久才来，与其丢掉不如晚一点显示
                long lateLimit = Math.max(40000L, stats.inputIntervalUs * 3 / 2);
                boolean wasShowingLate = lateFrames.showingLate();
                if (lateFrames.shouldDrop(-early, lateLimit)) {
                    codec.releaseOutputBuffer(idx, false);
                    stats.dropped.incrementAndGet();
                    return;
                }
                if (lateFrames.showingLate() != wasShowingLate) {
                    Log.w(TAG, lateFrames.showingLate()
                            ? "视频连续迟到（这一帧晚 " + (-early) / 1000 + "ms），迟到帧照常显示，不再丢"
                            : "视频恢复准时");
                }
                beforeRender();
                if (timedApi) codec.releaseOutputBuffer(idx, target * 1000L);
                else codec.releaseOutputBuffer(idx, true);
                stats.onRendered(pts, timedShownLatencyUs(target, Protocol.nowUs(), clock.senderToLocal(pts)));
                return;
            }
            if (stop) {
                codec.releaseOutputBuffer(idx, false);
            } else {
                // 等待期间切到了 low_latency：立即显示
                beforeRender();
                codec.releaseOutputBuffer(idx, true);
                long now = Protocol.nowUs();
                stats.onRendered(pts, now - clock.senderToLocal(pts));
            }
        }
    }

    // ---------------- 工具 ----------------

    /**
     * quality 定时显示的一帧实际的采集→显示延迟：提前交出去的按定的显示时刻 target 算；迟到（容忍范围内照常显示）的
     * 是现在才交给 Surface，按交出时刻 now 算。O7：原来一律按 target 算，迟到帧也报成「准时」，
     * 4.4 海思 V500 上解码要到采集后约 250ms 才出帧、比音频定的显示时刻晚约 30ms（在 40ms 容忍内），
     * quality 就一直报约 221ms，看起来比 low_latency（按交出时刻算，约 249ms）还快。
     */
    static long timedShownLatencyUs(long targetLocalUs, long nowUs, long captureLocalUs) {
        return Math.max(targetLocalUs, nowUs) - captureLocalUs;
    }

    static String sysProp(String key) {
        try {
            Class<?> c = Class.forName("android.os.SystemProperties");
            return (String) c.getMethod("get", String.class).invoke(null, key);
        } catch (Exception e) {
            return "";
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 把 Annex-B 的 AVC 配置（SPS/PPS，可能还有别的 NAL）拆成 csd-0（SPS）和 csd-1（PPS），
     * 各自保留起始码。拆不出来返回 null。
     */
    static byte[][] splitAvcConfig(byte[] data) {
        int[] starts = new int[16];
        int[] codeLens = new int[16];
        int n = 0;
        int i = 0;
        while (i + 3 <= data.length && n < starts.length) {
            if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 1) {
                boolean four = i > 0 && data[i - 1] == 0;
                starts[n] = four ? i - 1 : i;
                codeLens[n] = four ? 4 : 3;
                n++;
                i += 3;
            } else {
                i++;
            }
        }
        if (n == 0) return null;
        java.io.ByteArrayOutputStream sps = new java.io.ByteArrayOutputStream();
        java.io.ByteArrayOutputStream pps = new java.io.ByteArrayOutputStream();
        for (int k = 0; k < n; k++) {
            int s = starts[k];
            int e = k + 1 < n ? starts[k + 1] : data.length;
            int hdr = s + codeLens[k];
            if (hdr >= e) continue;
            int type = data[hdr] & 0x1F;
            if (type == 7) sps.write(data, s, e - s);
            else if (type == 8) pps.write(data, s, e - s);
        }
        if (sps.size() == 0 || pps.size() == 0) return null;
        return new byte[][] {sps.toByteArray(), pps.toByteArray()};
    }
}
