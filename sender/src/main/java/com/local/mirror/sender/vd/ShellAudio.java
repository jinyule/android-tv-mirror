// 部分写法参照 scrcpy v5.1（Copyright (C) 2018 Genymobile，Copyright (C) 2018-2026 Romain Vimont，Apache-2.0）
// https://github.com/Genymobile/scrcpy/tree/v5.1 的 server/src/main/java/com/genymobile/scrcpy/audio/AudioPlaybackCapture.java，按镜投需要重新编写、有修改；详见仓库根目录 THIRD_PARTY_NOTICES.md。
package com.local.mirror.sender.vd;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Method;

/**
 * shell 进程里按 UID 的音频回环采集（调研 §1.4）：隐藏 API AudioPolicy + AudioMix(ROUTE_FLAG_LOOP_BACK) +
 * RULE_MATCH_UID，需要 MODIFY_AUDIO_ROUTING（shell 有）。只有目标 App 的声音进采集、手机不外放；用户在手机上
 * 用的其他 App 照常从手机出声。写法参照 scrcpy AudioPlaybackCapture（Apache-2.0），把按 usage 匹配改成按 UID。
 *
 * <p>撤销策略时正在播放的音轨会落回手机扬声器（调研 §5），所以调用方要先暂停 / 销毁虚拟屏再 {@link #stop}。
 */
@SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi"})
final class ShellAudio implements Runnable, ParkedAppWatcher.Held {
    private static final String TAG = "镜投.虚拟屏服务";

    interface StopListener {
        void onAudioStopped(VdError error, String detail);
    }

    private final Context ctx;
    private final int uid;
    private final OutputStream out;
    private final ParcelFileDescriptor sink;
    private final StopListener stopListener;
    private Object policy;
    private Class<?> policyClass;
    private AudioRecord record;
    private Thread thread;
    private volatile boolean stopped;
    /** 客户端已经不读了（{@link #detach()}）：接着读回环、丢掉，不写管道。 */
    private volatile boolean discard;
    /** startRecording 返回的时刻（System.nanoTime），开头积压按它核对。 */
    private long recordStartNs;

    ShellAudio(Context shellContext, int uid, ParcelFileDescriptor sink, StopListener stopListener) {
        this.ctx = shellContext;
        this.uid = uid;
        this.sink = sink;
        this.out = new BufferedOutputStream(new ParcelFileDescriptor.AutoCloseOutputStream(sink), 8 * 1024);
        this.stopListener = stopListener;
    }

    static AudioFormat format() {
        return new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(PcmFraming.RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build();
    }

    void start() throws VdError.VdException {
        Object mix;
        try {
            Class<?> ruleClass = Class.forName("android.media.audiopolicy.AudioMixingRule");
            Class<?> ruleBuilderClass = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
            Object rb = ruleBuilderClass.getConstructor().newInstance();
            int rolePlayers = ruleClass.getField("MIX_ROLE_PLAYERS").getInt(null);
            ruleBuilderClass.getMethod("setTargetMixRole", int.class).invoke(rb, rolePlayers);
            int matchUid = ruleClass.getField("RULE_MATCH_UID").getInt(null);
            ruleBuilderClass.getMethod("addMixRule", int.class, Object.class).invoke(rb, matchUid, uid);
            Object rule = ruleBuilderClass.getMethod("build").invoke(rb);

            Class<?> mixClass = Class.forName("android.media.audiopolicy.AudioMix");
            Class<?> mixBuilderClass = Class.forName("android.media.audiopolicy.AudioMix$Builder");
            Object mb = mixBuilderClass.getConstructor(ruleClass).newInstance(rule);
            mixBuilderClass.getMethod("setFormat", AudioFormat.class).invoke(mb, format());
            int loopBack = mixClass.getField("ROUTE_FLAG_LOOP_BACK").getInt(null);
            mixBuilderClass.getMethod("setRouteFlags", int.class).invoke(mb, loopBack);
            mix = mixBuilderClass.getMethod("build").invoke(mb);

            policyClass = Class.forName("android.media.audiopolicy.AudioPolicy");
            Class<?> policyBuilderClass = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
            Object pb = policyBuilderClass.getConstructor(Context.class).newInstance(ctx);
            policyBuilderClass.getMethod("addMix", mixClass).invoke(pb, mix);
            policy = policyBuilderClass.getMethod("build").invoke(pb);
        } catch (ReflectiveOperationException | RuntimeException e) {
            close();
            throw new VdError.VdException(VdError.classify(e) == VdError.HIDDEN_API ? VdError.AUDIO_UNSUPPORTED
                    : VdError.AUDIO_POLICY_FAILED, "构造策略：" + e, e);
        }
        int r = register();
        if (r != 0) {
            policy = null;
            close();
            throw new VdError.VdException(VdError.AUDIO_POLICY_FAILED, "registerAudioPolicy 返回 " + r);
        }
        try {
            Method sinkMethod = policyClass.getMethod("createAudioRecordSink", mix.getClass());
            record = (AudioRecord) sinkMethod.invoke(policy, mix);
            if (record == null || record.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new IllegalStateException("AudioRecord 未初始化");
            }
            record.startRecording();
            recordStartNs = System.nanoTime();
        } catch (ReflectiveOperationException | RuntimeException e) {
            stop();
            throw new VdError.VdException(VdError.AUDIO_RECORD_FAILED, e.toString(), e);
        }
        thread = new Thread(this, "镜投-虚拟屏采音");
        thread.setPriority(Thread.MAX_PRIORITY);
        thread.start();
        Log.i(TAG, "按 uid " + uid + " 的回环采集已开始");
    }

    /** 优先用 AudioManager.registerAudioPolicyStatic（13+），没有再用实例方法 registerAudioPolicy（SystemApi）。 */
    private int register() throws VdError.VdException {
        try {
            Method m = AudioManager.class.getDeclaredMethod("registerAudioPolicyStatic", policyClass);
            m.setAccessible(true);
            return (int) m.invoke(null, policy);
        } catch (NoSuchMethodException e) {
            Log.i(TAG, "没有 registerAudioPolicyStatic，改用实例方法");
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new VdError.VdException(VdError.AUDIO_POLICY_FAILED, e.toString(), e);
        }
        try {
            AudioManager am = ctx.getSystemService(AudioManager.class);
            Method m = AudioManager.class.getMethod("registerAudioPolicy", policyClass);
            return (int) m.invoke(am, policy);
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new VdError.VdException(VdError.classify(e) == VdError.HIDDEN_API ? VdError.AUDIO_UNSUPPORTED
                    : VdError.AUDIO_POLICY_FAILED, e.toString(), e);
        }
    }

    @Override
    public void run() {
        AudioTimestamp ts = new AudioTimestamp();
        byte[] block = new byte[PcmFraming.BLOCK_BYTES];
        long framesRead = 0;
        long lastTsQueryNs = 0;
        boolean haveTs = false;
        StartBacklog backlog = new StartBacklog(recordStartNs, PcmFraming.RATE);
        boolean backlogLogged = false;
        VdError err = null;
        String detail = null;
        try {
            while (!stopped) {
                int off = 0;
                while (off < block.length && !stopped) {
                    int n = record.read(block, off, block.length - off, AudioRecord.READ_BLOCKING);
                    if (n < 0) throw new IOException("AudioRecord.read 返回 " + n);
                    off += n;
                }
                if (stopped) break;
                long nowNs = System.nanoTime();
                // 刚开始录时时间戳常常还拿不到：拿到之前每块都再问一次（否则头 200ms 都按「刚读到」打时间）
                if (!haveTs || nowNs - lastTsQueryNs > 200_000_000L) {
                    haveTs = record.getTimestamp(ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS;
                    lastTsQueryNs = nowNs;
                }
                long ptsUs = haveTs
                        ? (ts.nanoTime + (framesRead - ts.framePosition) * 1_000_000_000L / PcmFraming.RATE) / 1000
                        : nowNs / 1000 - 10_000;
                framesRead += PcmFraming.BLOCK_FRAMES;
                if (discard) continue;
                // DAY2 问题 D：开头一口气交出的积压是过去的声音，丢掉（帧位置照常累计，时间戳不受影响）
                boolean stale = backlog.drop(nowNs, PcmFraming.BLOCK_FRAMES);
                if (!backlogLogged && backlog.done()) {
                    backlogLogged = true;
                    Log.i(TAG, "采音开头 1 秒：读到 " + backlog.readMs() + "ms 声音，最多领先墙钟 " + backlog.maxAheadMs()
                            + "ms，丢掉开头积压 " + backlog.dropped() + " 块");
                }
                if (stale) continue;
                try {
                    PcmFraming.write(out, block, block.length, ptsUs);
                    out.flush();
                } catch (IOException | RuntimeException e) {
                    // detach 和写撞上：管道是我们自己关的（别的线程关流也可能抛运行时异常），接着读回环
                    if (discard) continue;
                    throw e;
                }
            }
        } catch (IOException e) {
            if (!stopped) {
                // 管道断了多半是 App 那头关了读端（App 退出）
                err = e.getMessage() != null && e.getMessage().startsWith("AudioRecord")
                        ? VdError.AUDIO_RECORD_FAILED : VdError.AUDIO_PIPE_BROKEN;
                detail = e.toString();
            }
        } catch (RuntimeException e) {
            if (!stopped) {
                err = VdError.AUDIO_RECORD_FAILED;
                detail = e.toString();
            }
        }
        if (err != null) {
            Log.w(TAG, "采音线程出错：" + detail);
            stopListener.onAudioStopped(err, detail);
        }
    }

    /**
     * 停止投屏但还要留着策略的时候（DAY2 新问题 A）：不再往管道写（客户端已经不读了），回环接着读、读到的丢掉。
     * 这时被投的 App 再出声也只进回环、不落到手机扬声器；确认它停稳后再 {@link #stop()}。
     */
    @Override
    public void detach() {
        discard = true;
        close();
    }

    @Override
    public int uid() {
        return uid;
    }

    /** 停止并撤销策略（调用方保证此前已暂停 / 移走播放）。 */
    @Override
    public void stop() {
        stopped = true;
        AudioRecord r = record;
        record = null;
        if (r != null) {
            try {
                r.stop();
            } catch (RuntimeException ignored) {
            }
        }
        Thread t = thread;
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (r != null) r.release();
        if (policy != null) {
            try {
                Method m = AudioManager.class.getDeclaredMethod("unregisterAudioPolicyAsyncStatic", policyClass);
                m.setAccessible(true);
                m.invoke(null, policy);
            } catch (ReflectiveOperationException | RuntimeException e) {
                try {
                    AudioManager am = ctx.getSystemService(AudioManager.class);
                    AudioManager.class.getMethod("unregisterAudioPolicyAsync", policyClass).invoke(am, policy);
                } catch (ReflectiveOperationException | RuntimeException e2) {
                    Log.w(TAG, "撤销音频策略失败", e2);
                }
            }
            policy = null;
            Log.i(TAG, "已撤销 uid " + uid + " 的音频策略");
        }
        close();
    }

    private void close() {
        try {
            out.close();
        } catch (IOException ignored) {
        }
        try {
            sink.close();
        } catch (IOException ignored) {
        }
    }
}
