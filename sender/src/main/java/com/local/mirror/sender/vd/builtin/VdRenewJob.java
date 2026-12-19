package com.local.mirror.sender.vd.builtin;

import android.app.job.JobInfo;
import android.app.job.JobParameters;
import android.app.job.JobScheduler;
import android.app.job.JobService;
import android.content.ComponentName;
import android.content.Context;
import android.os.SystemClock;

import com.local.mirror.sender.adb.AdbLog;

/**
 * 静默续期（#29）的定时检查：每天一次。用户 7 天没打开镜投时，靠它在第 5 天前后连一次本机无线调试刷新「最近连接时间」。
 * 判定在 {@link RecoveryPolicy#renew}；连接走引擎的闸门（定时任务给一个 {@link #WINDOW_MS} 的窗口）。
 * 是否真能续期以 POC-5 为准；OriginOS 冻结后台时定时任务能不能跑到，列进真机待确认。
 */
public final class VdRenewJob extends JobService {
    private static final String TAG = "镜投.续期";
    static final int JOB_ID = 0x76643239; // "vd29"
    static final long PERIOD_MS = 24L * 3600_000;
    /** 任务里尽力不被冻的窗口（JobScheduler 给的时间远长于这个）。 */
    static final long WINDOW_MS = 20_000;

    /** 幂等：已经排过就不重排。 */
    static void schedule(Context context) {
        JobScheduler js = context.getSystemService(JobScheduler.class);
        if (js == null || js.getPendingJob(JOB_ID) != null) return;
        JobInfo job = new JobInfo.Builder(JOB_ID, new ComponentName(context, VdRenewJob.class))
                .setPeriodic(PERIOD_MS)
                .setPersisted(true)
                .build();
        try {
            js.schedule(job);
        } catch (RuntimeException e) {
            AdbLog.w(TAG, "排定时检查失败", e);
        }
    }

    /** 每个正在跑的任务的凭据（onStopJob 时撤销，集成检视 A3）。 */
    private final java.util.Map<JobParameters, AdbdGate.Ticket> tickets = new java.util.concurrent.ConcurrentHashMap<>();

    @Override
    public boolean onStartJob(JobParameters params) {
        Context app = getApplicationContext();
        long until = SystemClock.elapsedRealtime() + WINDOW_MS;
        new Thread(() -> {
            AdbdGate.Ticket t = null;
            try {
                VdBuiltin.get(app);
                VdBuiltinEngine engine = VdBuiltinEngine.get(app);
                t = engine.openWindow("续期任务", until);
                tickets.put(params, t);
                engine.renewWithin(t);
            } catch (RuntimeException e) {
                AdbLog.w(TAG, "续期检查出错", e);
            } finally {
                AdbdGate.Ticket done = tickets.remove(params);
                if (done != null) VdBuiltinEngine.get(app).closeWindow(done);
                jobFinished(params, false);
            }
        }, "镜投-续期").start();
        return true;
    }

    /** 系统要停这个任务（可能马上冻住镜投）：撤销凭据，排着的等待和后续候选不再开始。 */
    @Override
    public boolean onStopJob(JobParameters params) {
        AdbdGate.Ticket t = tickets.remove(params);
        if (t != null) VdBuiltinEngine.get(getApplicationContext()).closeWindow(t);
        return false;
    }
}
