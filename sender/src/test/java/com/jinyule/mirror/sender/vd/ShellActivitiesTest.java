package com.jinyule.mirror.sender.vd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.sender.vd.ShellActivities.TaskRef;

import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.ArrayList;

/** 用户 12-20 反馈：停止投屏后任务退到手机后台保留，再投时把同一个任务移回虚拟屏，不重新启动。 */
public class ShellActivitiesTest {
    private static final String YT = "com.google.android.youtube";
    private static final String MIRROR = "com.jinyule.mirror.sender";
    private static final String HOME = "com.bbk.launcher2";

    /** 停止投屏：虚拟屏上的任务全移回主屏，主屏原来最上面的任务（镜投自己）记下来、移完拉回前台。 */
    @Test
    public void parkMovesDisplayTasksAndRestoresPhoneFront() {
        List<TaskRef> tasks = Arrays.asList(
                new TaskRef(58088, 7, YT),
                new TaskRef(100, 0, MIRROR),
                new TaskRef(1, 0, HOME));
        ShellActivities.Park p = ShellActivities.parkPlan(tasks, 7);
        assertEquals(Collections.singletonList(58088), p.move);
        assertEquals(100, p.front);
    }

    /** 从通知停止、手机前台是桌面：拉回的是桌面。 */
    @Test
    public void parkRestoresHomeWhenPhoneWasOnHome() {
        List<TaskRef> tasks = Arrays.asList(new TaskRef(1, 0, HOME), new TaskRef(58088, 7, YT));
        ShellActivities.Park p = ShellActivities.parkPlan(tasks, 7);
        assertEquals(Collections.singletonList(58088), p.move);
        assertEquals(1, p.front);
    }

    /** 虚拟屏上没任务（App 已在手机上 / 已退出）：什么都不移、也不拉前台；读不到屏号的不动。 */
    @Test
    public void parkNothingWhenDisplayEmpty() {
        List<TaskRef> tasks = Arrays.asList(new TaskRef(58088, 0, YT), new TaskRef(9, -1, "x"));
        ShellActivities.Park p = ShellActivities.parkPlan(tasks, 7);
        assertTrue(p.move.isEmpty());
        assertEquals(-1, p.front);
    }

    /** 再投：手机上（后台）已有的任务移到新虚拟屏，复用时不再启动。 */
    @Test
    public void recastReusesSameTask() {
        List<TaskRef> tasks = Arrays.asList(new TaskRef(100, 0, MIRROR), new TaskRef(58088, 0, YT));
        List<Integer> bring = ShellActivities.tasksToBring(tasks, YT, 9);
        assertEquals(Collections.singletonList(58088), bring);
        assertFalse(ShellActivities.needLaunch(!bring.isEmpty(), true));
    }

    /** 任务不在了（被系统清掉、用户在最近任务里划掉）才启动。 */
    @Test
    public void launchOnlyWhenNoTask() {
        List<TaskRef> tasks = Collections.singletonList(new TaskRef(100, 0, MIRROR));
        List<Integer> bring = ShellActivities.tasksToBring(tasks, YT, 9);
        assertTrue(bring.isEmpty());
        assertTrue(ShellActivities.needLaunch(false, true));
        // 不要求复用（换 App 时恢复原 App 等旧路径）：移过来以后照旧启动一次，把它拉到前台
        assertTrue(ShellActivities.needLaunch(true, false));
    }

    /** 已经在这块虚拟屏上的任务不重复移动。 */
    @Test
    public void taskAlreadyOnDisplayIsNotMoved() {
        List<TaskRef> tasks = Collections.singletonList(new TaskRef(58088, 9, YT));
        assertTrue(ShellActivities.tasksToBring(tasks, YT, 9).isEmpty());
    }

    @Test
    public void failedTaskIsRetriedOnceAndReportedPerTask() {
        List<Integer> attempts = new ArrayList<>();
        List<ShellActivities.MoveResult> results = ShellActivities.moveEach(
                Arrays.asList(10, 11), taskId -> {
                    attempts.add(taskId);
                    if (taskId == 10 || attempts.stream().filter(id -> id == 11).count() == 1) {
                        throw new VdError.VdException(VdError.MOVE_FAILED, "task " + taskId);
                    }
                });
        assertEquals(Arrays.asList(10, 10, 11, 11), attempts);
        assertFalse(results.get(0).moved);
        assertTrue(results.get(1).moved);
        assertEquals(2, results.get(0).attempts);
        assertEquals(2, results.get(1).attempts);
    }
}
