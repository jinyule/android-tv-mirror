package com.jinyule.mirror.sender.vd;

/**
 * 采音管道断开（EPIPE）时，先确认镜投主进程是不是死了，再决定撤不撤音频策略（复检 r1，真机走查 §6.3 第 2 条）。
 *
 * <p>主进程被杀时，管道往往先断，死亡通知后到。这时如果把它当「音频故障」立刻撤策略，还在虚拟屏上播放的 App
 * 会从手机外放。{@code isBinderAlive()} 读的是缓存标志，死亡通知没到时仍是 true，不可靠。所以：
 * <ol>
 *   <li>马上用 {@code pingBinder()}（真的发一次事务）探一次，对方没了 → 按「主进程已死」处理；</li>
 *   <li>探得通也不马上撤，等 {@link #RECHECK_MS} 再探一次（进程正在退出时，第一次可能还探得通）；
 *       仍然活着才按普通音频故障处理。</li>
 * </ol>
 * 纯逻辑，便于单测时序。
 */
final class PipeBreakCheck {
    static final long RECHECK_MS = 300;

    interface Probe {
        /** 镜投主进程是否还活着（实现用 pingBinder）。 */
        boolean alive();
    }

    interface Scheduler {
        void postDelayed(Runnable r, long delayMs);
    }

    private PipeBreakCheck() {
    }

    /**
     * @param clientDead  主进程已死：保留策略，等按 StopPlan 收尾（先暂停再撤）
     * @param audioFailed 主进程还活着：普通音频故障，撤策略并回报
     */
    static void onPipeBroken(Probe probe, Scheduler scheduler, Runnable clientDead, Runnable audioFailed) {
        if (!probe.alive()) {
            clientDead.run();
            return;
        }
        scheduler.postDelayed(() -> {
            if (probe.alive()) audioFailed.run();
            else clientDead.run();
        }, RECHECK_MS);
    }
}
