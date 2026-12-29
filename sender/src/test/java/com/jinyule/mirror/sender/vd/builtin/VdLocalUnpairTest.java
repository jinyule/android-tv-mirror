package com.jinyule.mirror.sender.vd.builtin;

import static org.junit.Assert.assertEquals;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import com.jinyule.mirror.sender.adb.AdbKeyStore.ClearResult;
import com.jinyule.mirror.sender.adb.AdbPairingCoordinator;
import com.jinyule.mirror.sender.adb.AdbSeamAccess;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinActions.UnpairIssue;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;

/** 真实的解除步骤、锁和结果聚合。标记、文件、别名和会话句柄均在内存中。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class VdLocalUnpairTest {
    private enum Step {
        CLEARED, ABSENT, FAILED, UNKNOWN, THROWS, MISSING_RESULT;

        ClearResult run() {
            if (this == THROWS) throw new IllegalStateException("模拟清除异常");
            return this == MISSING_RESULT ? null : ClearResult.valueOf(name());
        }
    }

    private static Context marker(Step mark, List<String> order) {
        return new ContextWrapper(null) {
            @Override public Context getApplicationContext() { return this; }

            @Override public SharedPreferences getSharedPreferences(String name, int mode) {
                Class<?> editor = SharedPreferences.Editor.class;
                Object edits = Proxy.newProxyInstance(editor.getClassLoader(), new Class<?>[]{editor}, (o, m, args) -> {
                    if ("remove".equals(m.getName())) return o;
                    if ("commit".equals(m.getName())) {
                        order.add("marker");
                        return mark.run() == ClearResult.CLEARED;
                    }
                    throw new AssertionError(m);
                });
                Class<?> prefs = SharedPreferences.class;
                return (SharedPreferences) Proxy.newProxyInstance(prefs.getClassLoader(), new Class<?>[]{prefs},
                        (o, m, args) -> {
                            if ("edit".equals(m.getName())) return edits;
                            throw new AssertionError(m);
                        });
            }
        };
    }

    private static EnumSet<UnpairIssue> run(Step mark, Step file, Step alias, boolean combo, boolean recordsThrow) {
        List<String> order = new ArrayList<>();
        EnumSet<UnpairIssue> issues = EnumSet.noneOf(UnpairIssue.class);
        AdbPairingCoordinator.Unpairing hold = new AdbPairingCoordinator.Unpairing() {
            @Override public void seal() { order.add("seal"); }
            @Override public void close() { order.add("release"); }
        };
        Runnable restore = AdbSeamAccess.useClearSteps(() -> {
            order.add("file");
            return file.run();
        }, () -> {
            order.add("alias");
            return alias.run();
        });
        try {
            var steps = VdBuiltinEngine.realUnpairSteps(marker(mark, order), hold, () -> {
                order.add("revoke");
                if (combo) issues.add(UnpairIssue.EXPIRY);
                return combo;
            }, () -> {
                order.add("stop");
                if (combo) throw new IllegalStateException();
            }, () -> {
                order.add("records");
                if (recordsThrow) throw new IllegalStateException();
                if (combo) issues.add(UnpairIssue.STORAGE);
            });
            boolean partial = VdBuiltinEngine.unpairSteps(steps, issues);
            assertEquals(List.of("seal", "revoke", "stop", "marker", "file", "alias", "records", "release"), order);
            assertEquals(!issues.isEmpty(), partial);
            return issues;
        } finally {
            restore.run();
        }
    }

    /** 供 V57 用例把真实清理返回的集合送到假引擎，避免在界面测试里指定分类。 */
    public static EnumSet<UnpairIssue> throwingMarker(boolean fileFails, boolean aliasFails, boolean combo) {
        return run(Step.THROWS, fileFails ? Step.FAILED : Step.CLEARED, aliasFails ? Step.FAILED : Step.CLEARED,
                combo, false);
    }

    @Test public void failuresBeatUnknownAndUnknownNeverCountsAsSuccess() {
        for (Step mark : new Step[]{Step.CLEARED, Step.FAILED, Step.THROWS}) {
            for (Step file : Step.values()) for (Step alias : Step.values()) {
                List<Step> inputs = List.of(mark, file, alias);
                EnumSet<UnpairIssue> expected = EnumSet.noneOf(UnpairIssue.class);
                if (inputs.contains(Step.FAILED)) expected.add(UnpairIssue.LOCAL_FAILED);
                else if (inputs.contains(Step.UNKNOWN) || inputs.contains(Step.THROWS)
                        || inputs.contains(Step.MISSING_RESULT)) expected.add(UnpairIssue.LOCAL_UNKNOWN);
                assertEquals(inputs.toString(), expected, run(mark, file, alias, false, false));
            }
        }
    }

    @Test public void recordsExceptionCannotMaskLocalOutcome() {
        assertEquals(EnumSet.of(UnpairIssue.STORAGE, UnpairIssue.LOCAL_FAILED),
                run(Step.CLEARED, Step.UNKNOWN, Step.FAILED, false, true));
        assertEquals(EnumSet.of(UnpairIssue.STORAGE, UnpairIssue.LOCAL_UNKNOWN),
                run(Step.THROWS, Step.CLEARED, Step.ABSENT, false, true));
        assertEquals(EnumSet.of(UnpairIssue.STORAGE), run(Step.CLEARED, Step.ABSENT, Step.ABSENT, false, true));
    }
}
