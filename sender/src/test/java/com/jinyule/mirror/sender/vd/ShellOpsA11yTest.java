package com.jinyule.mirror.sender.vd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;

/** DAY-a11y-pairing「用时才打开」：助手只加、只删镜投自己这一项，别的服务原样保留，读回核对。 */
public class ShellOpsA11yTest {
    private static final String PKG = "com.jinyule.mirror.sender";
    private static final String ME = PKG + "/com.jinyule.mirror.sender.a11y.MirrorA11yService";
    private static final String OTHER = "com.example.reader/.ReaderService";

    private static final class Fake implements ShellOps.Runner {
        final List<List<String>> calls = new ArrayList<>();
        final Deque<ShellOps.Result> replies = new ArrayDeque<>();

        Fake reply(int exit, String out) {
            replies.add(new ShellOps.Result(exit, out));
            return this;
        }

        @Override
        public ShellOps.Result run(List<String> argv) {
            calls.add(argv);
            return replies.isEmpty() ? new ShellOps.Result(0, "") : replies.poll();
        }
    }

    @Test
    public void addKeepsOtherServicesAndTurnsMasterOn() throws Exception {
        Fake f = new Fake().reply(0, OTHER + "\n").reply(0, "").reply(0, "").reply(0, OTHER + ":" + ME + "\n");
        assertEquals(ShellOps.A11Y_OK, new ShellOps(f, PKG).setOwnAccessibility(true));
        assertEquals(Arrays.asList("settings", "get", "secure", "enabled_accessibility_services"), f.calls.get(0));
        assertEquals(Arrays.asList("settings", "put", "secure", "enabled_accessibility_services", OTHER + ":" + ME),
                f.calls.get(1));
        assertEquals(Arrays.asList("settings", "put", "secure", "accessibility_enabled", "1"), f.calls.get(2));
    }

    @Test
    public void removeOnlyOwnAndDeleteWhenEmpty() throws Exception {
        Fake f = new Fake().reply(0, ME + "\n").reply(0, "").reply(0, "").reply(0, "null\n");
        assertEquals(ShellOps.A11Y_OK, new ShellOps(f, PKG).setOwnAccessibility(false));
        assertEquals(Arrays.asList("settings", "delete", "secure", "enabled_accessibility_services"), f.calls.get(1));
        assertEquals(Arrays.asList("settings", "put", "secure", "accessibility_enabled", "0"), f.calls.get(2));

        Fake g = new Fake().reply(0, OTHER + ":" + PKG + "/.a11y.MirrorA11yService").reply(0, "").reply(0, OTHER);
        assertEquals(ShellOps.A11Y_OK, new ShellOps(g, PKG).setOwnAccessibility(false));
        // 短写法也认得；别的服务还在，总开关不动
        assertEquals(Arrays.asList("settings", "put", "secure", "enabled_accessibility_services", OTHER), g.calls.get(1));
        assertEquals(3, g.calls.size());
    }

    @Test
    public void readBackMismatchIsRefused() throws Exception {
        // 像 OriginOS 拦 adb_wifi_enabled 那样：写了读回还是旧值
        Fake f = new Fake().reply(0, "null").reply(0, "").reply(0, "").reply(0, "null");
        assertEquals(ShellOps.A11Y_REFUSED, new ShellOps(f, PKG).setOwnAccessibility(true));
    }

    @Test
    public void alreadyInWantedStateWritesNothingToList() throws Exception {
        Fake f = new Fake().reply(0, ME);
        assertEquals(ShellOps.A11Y_OK, new ShellOps(f, PKG).setOwnAccessibility(true));
        for (List<String> c : f.calls) assertTrue(!c.contains("enabled_accessibility_services") || c.get(1).equals("get"));
        Fake g = new Fake().reply(0, OTHER);
        assertEquals(ShellOps.A11Y_OK, new ShellOps(g, PKG).setOwnAccessibility(false));
        assertEquals(1, g.calls.size());
    }

    @Test
    public void readFailureFails() throws Exception {
        assertEquals(ShellOps.A11Y_FAILED, new ShellOps(new Fake().reply(1, "boom"), PKG).setOwnAccessibility(true));
    }
}
