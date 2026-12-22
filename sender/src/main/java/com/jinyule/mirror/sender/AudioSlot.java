package com.jinyule.mirror.sender;

/**
 * 会话里声音采集的生命周期（纯逻辑，便于单测）：采集对象在投屏开始时创建（只是建好 AudioRecord，
 * 不录音），第一次连上才启动，断线时摘掉输出，会话结束时释放——没启动过也要释放，否则 AudioRecord 和
 * PlaybackCapture 策略只能等 GC。只在控制线程上调用。
 */
final class AudioSlot {
    /** 声音采集（实现是 {@link AudioPipeline}）。stop() 同时释放底层 AudioRecord，没启动过也可以调。 */
    interface Capture {
        void setSink(AudioPipeline.Sink s);

        void start();

        void stop();

        /**
         * 会话结束时调用（已摘掉 sink）。投影录音可直接停止；虚拟屏适配器可由采集来源
         * 统一释放，等到虚拟屏销毁以后再撤掉音频策略。
         */
        default void endSession() {
            stop();
        }
    }

    private volatile Capture capture;
    private boolean started;
    private RuntimeException startError;
    private boolean released;

    AudioSlot(Capture capture) {
        this.capture = capture;
    }

    /** 有声音可投（有权限、采集对象创建成功、没有因启动失败被放弃）。 */
    boolean available() {
        return capture != null;
    }

    /** 连上后调用：接到新连接上，第一次时启动采集。启动失败就放弃声音、只投画面，返回 false。 */
    boolean attach(AudioPipeline.Sink sink) {
        Capture c = capture;
        if (c == null) return false;
        c.setSink(sink);
        if (started) return true;
        try {
            c.start();
            started = true;
            return true;
        } catch (RuntimeException e) {
            startError = e;
            c.setSink(null);
            // 当场释放 AudioRecord（连同注册的采集策略），不等会话结束
            capture = null;
            c.stop();
            return false;
        }
    }

    /**
     * A28 c：会话开始时没有采集对象（没有录音权限），中途授权后装上新建的采集对象。已经有采集对象、
     * 或已经释放（会话结束）时不替换，返回 false，调用方负责释放传入的对象。
     */
    boolean install(Capture c) {
        if (c == null || capture != null || released) return false;
        capture = c;
        started = false;
        startError = null;
        return true;
    }

    /** attach() 返回 false 时的原因（调用方记日志）。 */
    RuntimeException startError() {
        return startError;
    }

    /** 断线：摘掉输出，采集继续（重连后接上）。 */
    void detach() {
        Capture c = capture;
        if (c != null) c.setSink(null);
    }

    /** 来源报告策略已停止。只断开 PCM；清理由来源按 StopPlan 执行。 */
    void disable() {
        detach();
        capture = null;
    }

    /** 会话结束：无论启动过没有都释放（从未连上、等待中点停止也要释放），只释放一次。 */
    void release() {
        released = true;
        Capture c = capture;
        capture = null;
        if (c != null) {
            c.setSink(null);
            c.endSession();
        }
    }
}
