// 部分写法参照 scrcpy v5.1（Copyright (C) 2018 Genymobile，Copyright (C) 2018-2026 Romain Vimont，Apache-2.0）
// https://github.com/Genymobile/scrcpy/tree/v5.1 的 server/src/main/java/com/genymobile/scrcpy/wrappers/ActivityManager.java，按镜投需要重新编写、有修改；详见仓库根目录 THIRD_PARTY_NOTICES.md。
package com.local.mirror.sender.vd;

import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.IBinder;
import android.util.Log;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * shell 进程里的「在虚拟屏上启动 App」和「把任务移回主屏」。shell 有 INTERNAL_SYSTEM_WINDOW，不受
 * allowEmbedded 限制（调研 §1.1、§2.1）。启动优先用 IActivityManager.startActivityAsUser（scrcpy 的做法），
 * 反射失败时退回 {@code am start --display}。
 */
@SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "BlockedPrivateApi", "SoonBlockedPrivateApi"})
final class ShellActivities {
    private static final String TAG = "镜投.虚拟屏服务";
    /** UserHandle.USER_CURRENT */
    private static final int USER_CURRENT = -2;

    private final Context ctx;
    private final PackageManager pm;

    ShellActivities(Context shellContext) {
        ctx = shellContext;
        pm = shellContext.getPackageManager();
    }

    int resolveUid(String pkg) throws VdError.VdException {
        try {
            return pm.getApplicationInfo(pkg, 0).uid;
        } catch (PackageManager.NameNotFoundException e) {
            throw new VdError.VdException(VdError.APP_NOT_FOUND, pkg);
        }
    }

    /**
     * 在 displayId 上启动 pkg 的启动 Activity，返回组件名。
     *
     * @param reuseExisting 已有任务移过来就不再 startActivity（停止投屏后再投、重绑后恢复：保留 App 原来的页面和播放位置）
     */
    String startApp(String pkg, int displayId, boolean reuseExisting) throws VdError.VdException {
        Intent intent = pm.getLaunchIntentForPackage(pkg);
        if (intent == null || intent.getComponent() == null) throw new VdError.VdException(VdError.APP_NOT_FOUND, pkg);
        ComponentName comp = intent.getComponent();
        // 应用已有任务在别的屏（多半是手机主屏）上：先整个移过来，否则启动可能只是把主屏上的任务拉到前台
        List<Integer> existing = tasksToBring(tasks(), pkg, displayId);
        for (int taskId : existing) {
            Log.i(TAG, pkg + " 已有任务 " + taskId + "，先移到虚拟屏 " + displayId);
            moveTask(taskId, displayId);
        }
        if (!needLaunch(!existing.isEmpty(), reuseExisting)) {
            Log.i(TAG, pkg + " 的已有任务已移回虚拟屏，不重新启动");
            return comp.flattenToShortString();
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        Bundle options = ActivityOptions.makeBasic().setLaunchDisplayId(displayId).toBundle();
        try {
            int r = startActivityAsUser(intent, options);
            if (r >= 0) {
                Log.i(TAG, "startActivityAsUser " + comp.flattenToShortString() + " 屏 " + displayId + " 结果 " + r);
                return comp.flattenToShortString();
            }
            Log.w(TAG, "startActivityAsUser 返回 " + r + "，改用 am start");
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "startActivityAsUser 不可用，改用 am start", e);
        }
        String out = exec("am", "start", "--display", String.valueOf(displayId), "-a", Intent.ACTION_MAIN,
                "-c", Intent.CATEGORY_LAUNCHER, "-f", String.valueOf(Intent.FLAG_ACTIVITY_NEW_TASK),
                "-n", comp.flattenToShortString());
        if (out == null || out.contains("Error")) {
            throw new VdError.VdException(VdError.START_APP_FAILED, out == null ? "am start 无输出" : out.trim());
        }
        return comp.flattenToShortString();
    }

    private static int startActivityAsUser(Intent intent, Bundle options) throws ReflectiveOperationException {
        Object am = ActivityManager.class.getMethod("getService").invoke(null);
        Class<?> appThread = Class.forName("android.app.IApplicationThread");
        Class<?> profiler = Class.forName("android.app.ProfilerInfo");
        Method m = am.getClass().getMethod("startActivityAsUser", appThread, String.class, Intent.class, String.class,
                IBinder.class, String.class, int.class, int.class, profiler, Bundle.class, int.class);
        return (int) m.invoke(am, null, ShellEnv.SHELL_PACKAGE, intent, null, null, null, 0, 0, null, options, USER_CURRENT);
    }

    /** 把 displayId 上的所有任务移回主屏，返回移动成功的个数。 */
    @SuppressLint("MissingPermission") // UserService 的 shell uid 有 REORDER_TASKS。
    int moveAllToMain(int displayId) throws VdError.VdException {
        int n = 0;
        int frontTask = -1;
        VdError.VdException last = null;
        for (TaskRef t : tasks()) {
            if (t.displayId != displayId) continue;
            try {
                moveTask(t.taskId, 0);
                if (frontTask < 0) frontTask = t.taskId;
                n++;
            } catch (VdError.VdException e) {
                last = e;
            }
        }
        if (n == 0 && last != null) throw last;
        if (frontTask >= 0) {
            // OriginOS 把任务移到主屏后可能保留桌面焦点，需要再将原前台任务拉到最上面。
            moveTaskToFront(frontTask);
        }
        return n;
    }

    /** 该包在别的屏上的任务（要移到 displayId）。纯逻辑，单测用。 */
    static List<Integer> tasksToBring(List<TaskRef> tasks, String pkg, int displayId) {
        List<Integer> out = new ArrayList<>();
        for (TaskRef t : tasks) {
            if (pkg.equals(t.pkg) && t.displayId != displayId) out.add(t.taskId);
        }
        return out;
    }

    /** 移过已有任务、又要求复用时不再启动；没有已有任务（被系统清掉了）才启动。 */
    static boolean needLaunch(boolean moved, boolean reuseExisting) {
        return !(moved && reuseExisting);
    }

    /** 停止投屏时要退到手机后台的任务，以及之后要拉回前台的手机原前台任务（-1 = 不用拉）。 */
    static final class Park {
        final List<Integer> move;
        final int front;

        Park(List<Integer> move, int front) {
            this.move = move;
            this.front = front;
        }
    }

    interface TaskMover {
        void move(int taskId) throws VdError.VdException;
    }

    static final class MoveResult {
        final int taskId;
        final int attempts;
        final boolean moved;
        final VdError.VdException error;

        MoveResult(int taskId, int attempts, boolean moved, VdError.VdException error) {
            this.taskId = taskId;
            this.attempts = attempts;
            this.moved = moved;
            this.error = error;
        }
    }

    /** 每个任务最多重试一次，返回逐任务结果供收尾记录和调用方判定。 */
    static List<MoveResult> moveEach(List<Integer> taskIds, TaskMover mover) {
        List<MoveResult> out = new ArrayList<>();
        for (int taskId : taskIds) {
            VdError.VdException last = null;
            int attempts = 0;
            boolean moved = false;
            while (attempts < 2 && !moved) {
                attempts++;
                try {
                    mover.move(taskId);
                    moved = true;
                } catch (VdError.VdException e) {
                    last = e;
                }
            }
            out.add(new MoveResult(taskId, attempts, moved, last));
        }
        return out;
    }

    /**
     * 纯逻辑：displayId 上的任务全部移回主屏；主屏原来最上面的任务（getRunningTasks 按从上到下排）记下来，
     * 移完再拉回前台，App 就留在它下面（后台）。读不到屏号（-1）的任务不动。
     */
    static Park parkPlan(List<TaskRef> tasks, int displayId) {
        List<Integer> move = new ArrayList<>();
        int front = -1;
        for (TaskRef t : tasks) {
            if (t.displayId == displayId) move.add(t.taskId);
            else if (t.displayId == 0 && front < 0) front = t.taskId;
        }
        return new Park(move, move.isEmpty() ? -1 : front);
    }

    /**
     * 停止投屏（用户 12-20 反馈）：虚拟屏上的任务移回手机主屏、留在后台，手机原来的前台拉回最上面。
     * 返回移动成功的个数。每个任务失败重试一次，仍失败时抛异常让调用方知道部分收尾失败。
     */
    @SuppressLint("MissingPermission") // shell 有 REORDER_TASKS
    int moveAllToMainBackground(int displayId) throws VdError.VdException {
        Park park = parkPlan(tasks(), displayId);
        List<MoveResult> results = moveEach(park.move, taskId -> moveTask(taskId, 0));
        int n = 0;
        StringBuilder failed = new StringBuilder();
        VdError.VdException last = null;
        for (MoveResult result : results) {
            if (result.moved) {
                n++;
                Log.i(TAG, "停止投屏：任务 " + result.taskId + " 移回手机成功（尝试 " + result.attempts + " 次）");
            } else {
                if (failed.length() > 0) failed.append(',');
                failed.append(result.taskId);
                last = result.error;
                Log.w(TAG, "停止投屏：任务 " + result.taskId + " 两次移回手机都失败");
            }
        }
        if (n > 0 && park.front >= 0) {
            try {
                moveTaskToFront(park.front);
            } catch (VdError.VdException e) {
                Log.w(TAG, "恢复主屏前台任务失败", e);
            }
        }
        Log.i(TAG, "停止投屏：" + n + " 个任务退到手机后台，前台恢复为任务 " + park.front);
        if (failed.length() > 0) {
            throw new VdError.VdException(VdError.MOVE_FAILED, "任务移回手机失败：" + failed, last);
        }
        return n;
    }

    int movePackage(String pkg, int from, int to) throws VdError.VdException {
        int count = 0;
        for (TaskRef task : tasks()) {
            if (task.displayId == from && pkg.equals(task.pkg)) {
                moveTask(task.taskId, to);
                count++;
            }
        }
        return count;
    }

    /** 移根任务后恢复主屏原前台任务（不启动新 Activity，也不结束旧任务）。 */
    @SuppressLint("MissingPermission") // shell 有 REORDER_TASKS
    void moveToMainBackground(String pkg, int from) throws VdError.VdException {
        int front = -1;
        for (TaskRef task : tasks()) {
            if (task.displayId == 0 && !pkg.equals(task.pkg)) {
                front = task.taskId;
                break;
            }
        }
        if (movePackage(pkg, from, 0) == 0 || front < 0) return;
        try {
            moveTaskToFront(front);
        } catch (VdError.VdException e) {
            Log.w(TAG, "恢复主屏前台任务失败", e);
        }
    }

    /**
     * 把任务拉到前台，以 com.android.shell 的身份直接调 IActivityTaskManager.moveTaskToFront。
     * 不能用 Context 上的 ActivityManager：UserService 的系统服务都挂在 system context 上，调用方包名是 android，
     * 和 uid 2000 对不上（真机走查 WP-V-verify §6.3 第 1 条：SecurityException package=android does not belong to uid=2000）。
     */
    static void moveTaskToFront(int taskId) throws VdError.VdException {
        try {
            Object atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
            for (Method m : atm.getClass().getMethods()) {
                if (!m.getName().equals("moveTaskToFront")) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 5 && p[1] == String.class && p[2] == int.class) {
                    // Android 10+：(IApplicationThread caller, String callingPackage, int task, int flags, Bundle options)
                    m.invoke(atm, null, ShellEnv.SHELL_PACKAGE, taskId, 0, null);
                    return;
                }
                if (p.length == 3 && p[0] == int.class) {
                    m.invoke(atm, taskId, 0, null);
                    return;
                }
            }
            throw new NoSuchMethodException("IActivityTaskManager.moveTaskToFront");
        } catch (ReflectiveOperationException | RuntimeException e) {
            Throwable cause = e instanceof java.lang.reflect.InvocationTargetException && e.getCause() != null
                    ? e.getCause() : e;
            throw new VdError.VdException(VdError.classify(e) == VdError.HIDDEN_API ? VdError.HIDDEN_API
                    : VdError.MOVE_FAILED, "将任务 " + taskId + " 拉到手机前台", cause);
        }
    }

    private static void moveTask(int taskId, int displayId) throws VdError.VdException {
        try {
            Object atm = Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null);
            Method m;
            try {
                m = atm.getClass().getMethod("moveRootTaskToDisplay", int.class, int.class); // Android 12+
            } catch (NoSuchMethodException e) {
                m = atm.getClass().getMethod("moveStackToDisplay", int.class, int.class); // Android 10、11
            }
            m.invoke(atm, taskId, displayId);
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new VdError.VdException(VdError.classify(e) == VdError.HIDDEN_API ? VdError.HIDDEN_API
                    : VdError.MOVE_FAILED, "任务 " + taskId + " → 屏 " + displayId, e);
        }
    }

    static final class TaskRef {
        final int taskId;
        final int displayId;
        final String pkg;

        TaskRef(int taskId, int displayId, String pkg) {
            this.taskId = taskId;
            this.displayId = displayId;
            this.pkg = pkg;
        }

        @Override
        public String toString() {
            return taskId + "@" + displayId + ":" + pkg;
        }
    }

    /** 所有屏上的运行中任务（shell 有 REAL_GET_TASKS）。TaskInfo.displayId 是隐藏字段，读不到时记 -1。 */
    @SuppressWarnings("deprecation")
    List<TaskRef> tasks() {
        List<TaskRef> out = new ArrayList<>();
        try {
            ActivityManager am = ctx.getSystemService(ActivityManager.class);
            Field displayField = null;
            for (ActivityManager.RunningTaskInfo ti : am.getRunningTasks(64)) {
                int display = -1;
                try {
                    if (displayField == null) displayField = ti.getClass().getField("displayId");
                    display = displayField.getInt(ti);
                } catch (ReflectiveOperationException e) {
                    // 读不到就当不知道在哪个屏
                }
                ComponentName c = ti.baseActivity != null ? ti.baseActivity : ti.topActivity;
                out.add(new TaskRef(ti.taskId, display, c != null ? c.getPackageName() : null));
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "列任务失败", e);
        }
        return out;
    }

    /** 跑一条 shell 命令（本进程就是 shell 身份），返回标准输出 + 错误输出；超时 / 失败返回 null。 */
    static String exec(String... cmd) {
        try {
            Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line).append('\n');
            }
            if (!p.waitFor(5, TimeUnit.SECONDS)) {
                p.destroy();
                return null;
            }
            Log.i(TAG, String.join(" ", cmd) + " → " + sb.toString().trim());
            return sb.toString();
        } catch (Exception e) {
            Log.w(TAG, "执行失败: " + String.join(" ", cmd), e);
            return null;
        }
    }
}
