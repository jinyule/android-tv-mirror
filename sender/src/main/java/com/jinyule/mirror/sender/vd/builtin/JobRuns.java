package com.jinyule.mirror.sender.vd.builtin;

import java.util.HashMap;
import java.util.Map;

/**
 * 复检 F6：定时任务每次运行的可撤销状态，按 job id 记（onStartJob 和 onStopJob 收到的 JobParameters 是跨 Binder 各自
 * 反序列化出来的不同对象，不能当键）。onStartJob 返回之前就 {@link #start} 登记好；后台线程拿到凭据后 {@link #attach}，
 * 先到的停止会让它拿到就撤；结束时 {@link #finish} 只有这次运行仍是当前的、也没被停止才该 jobFinished。纯逻辑，任何线程。
 *
 * @param <T> 凭据类型（正式是 {@link AdbdGate.Ticket}）
 */
final class JobRuns<T> {
    static final class Run<T> {
        final int jobId;
        private boolean stopped;
        private T ticket;

        private Run(int jobId) {
            this.jobId = jobId;
        }
    }

    /** 运行结束时要做的事。 */
    static final class Finish<T> {
        /** 要撤销的凭据，没有为 null。 */
        final T ticket;
        /** 是否该调 jobFinished（被系统停掉的、或被同一 id 的新运行顶替的不调）。 */
        final boolean reportFinished;

        Finish(T ticket, boolean reportFinished) {
            this.ticket = ticket;
            this.reportFinished = reportFinished;
        }
    }

    private final Map<Integer, Run<T>> runs = new HashMap<>();

    /** onStartJob 里、返回之前调。同一 id 还有旧的运行时把它标成已停止。 */
    synchronized Run<T> start(int jobId) {
        Run<T> r = new Run<>(jobId);
        Run<T> old = runs.put(jobId, r);
        if (old != null) old.stopped = true;
        return r;
    }

    /** 拿到凭据后登记；这次运行已被停止时返回 false，调用方马上撤销凭据，不再做事。 */
    synchronized boolean attach(Run<T> r, T ticket) {
        if (r.stopped) return false;
        r.ticket = ticket;
        return true;
    }

    synchronized boolean stopped(Run<T> r) {
        return r.stopped;
    }

    /** onStopJob：标成已停止，返回要撤销的凭据（后台线程还没拿到时为 null，它 attach 时会被拒）。 */
    synchronized T stop(int jobId) {
        Run<T> r = runs.remove(jobId);
        if (r == null) return null;
        r.stopped = true;
        T t = r.ticket;
        r.ticket = null;
        return t;
    }

    /** 后台线程结束时调。 */
    synchronized Finish<T> finish(Run<T> r) {
        boolean current = runs.get(r.jobId) == r;
        if (current) runs.remove(r.jobId);
        T t = r.ticket;
        r.ticket = null;
        return new Finish<>(t, current && !r.stopped);
    }

    synchronized int running() {
        return runs.size();
    }

    /**
     * 复检 m2：后台做完时不在后台线程判定，而是把「判定 + 回报」排到停止回调所在的线程（主线程）：判定和 onStopJob 按处理
     * 顺序结算，不会出现「判定要回报 → 期间 onStopJob 查不到这次运行 → 仍回报 jobFinished」。
     */
    void settle(Run<T> r, java.util.concurrent.Executor stopThread, java.util.function.Consumer<Finish<T>> report) {
        stopThread.execute(() -> report.accept(finish(r)));
    }
}
