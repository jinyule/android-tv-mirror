package com.jinyule.mirror.sender.vd;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;

public class VdHelperHandoffTest {
    private static final String PKG = "com.jinyule.mirror.sender";
    private static final String APK = "/data/app/~~x/com.jinyule.mirror.sender-1/base.apk";
    private static final String APK_SAME = APK;

    @Test
    public void authorityAndProcessName() {
        assertEquals("com.jinyule.mirror.sender.vdhelper", VdHelperHandoff.authority(PKG));
        assertEquals("com.jinyule.mirror.sender:vdhelper", VdHelperHandoff.processName(PKG));
    }

    @Test
    public void defaultCommandMatchesMikaShape() {
        assertEquals(VdHelperHandoff.Variant.MIKA, VdHelperHandoff.DEFAULT_VARIANT);
        String cmd = VdHelperHandoff.command(APK, PKG, 10234, "ab,cd");
        assertEquals("read n; (echo \"$n\" | CLASSPATH='" + APK + "' setsid app_process /system/bin"
                + " --nice-name='com.jinyule.mirror.sender:vdhelper' com.jinyule.mirror.sender.vd.VdHelperMain"
                + " 'com.jinyule.mirror.sender' 10234 'ab,cd' >/dev/null 2>&1 &); read _", cmd);
        // 口令不进命令行
        assertTrue(cmd.startsWith("read n;"));
    }

    @Test
    public void onlyMikaFormRemains() {
        // 检视 m11：nohup 等 POC 变体删掉；对照变体命令相同，只是关流时机不同
        assertEquals(2, VdHelperHandoff.Variant.values().length);
        assertEquals(VdHelperHandoff.command(VdHelperHandoff.Variant.MIKA, APK, PKG, 1, "p"),
                VdHelperHandoff.command(VdHelperHandoff.Variant.MIKA_CLOSE_ON_HANDOFF, APK, PKG, 1, "p"));
        assertFalse(VdHelperHandoff.command(VdHelperHandoff.Variant.MIKA, APK, PKG, 1, "p").contains("nohup"));
        assertTrue(VdHelperHandoff.Variant.MIKA.verifyBeforeClose);
        assertFalse(VdHelperHandoff.Variant.MIKA_CLOSE_ON_HANDOFF.verifyBeforeClose);
    }

    @Test
    public void quoteEscapesSingleQuotes() {
        assertEquals("'a'\\''b'", VdHelperHandoff.quote("a'b"));
        assertEquals("''", VdHelperHandoff.quote(""));
        assertEquals("'$n; rm -rf /'", VdHelperHandoff.quote("$n; rm -rf /"));
        String cmd = VdHelperHandoff.command("/data/it's/base.apk", PKG, 1, "p");
        assertTrue(cmd.contains("CLASSPATH='/data/it'\\''s/base.apk' "));
    }

    @Test
    public void stdinLineEndsWithNewline() {
        assertArrayEquals("abc\n".getBytes(StandardCharsets.UTF_8), VdHelperHandoff.stdinLine("abc"));
    }

    @Test
    public void certPinIsSortedLowercaseSha256() {
        assertNull(VdHelperHandoff.certPin(null));
        assertNull(VdHelperHandoff.certPin(Collections.emptyList()));
        // SHA-256("abc")
        String abc = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
        assertEquals(abc, VdHelperHandoff.certPin(Collections.singletonList("abc".getBytes(StandardCharsets.UTF_8))));
        // SHA-256("") = e3b0…，排在 ba78… 之后
        String empty = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
        assertEquals(abc + "," + empty, VdHelperHandoff.certPin(Arrays.asList(new byte[0], "abc".getBytes(StandardCharsets.UTF_8))));
        assertEquals(abc + "," + empty, VdHelperHandoff.certPin(Arrays.asList("abc".getBytes(StandardCharsets.UTF_8), new byte[0])));
    }

    @Test
    public void checkPassesForShellWithMatchingIds() {
        assertNull(VdHelperHandoff.check(2000, 4321, 2000, 4321, APK, APK_SAME, true));
    }

    @Test
    public void checkRejections() {
        assertEquals(VdHelperHandoff.Reject.NOT_SHELL, VdHelperHandoff.check(10234, 1, 10234, 1, APK, APK, true));
        assertEquals(VdHelperHandoff.Reject.NOT_SHELL, VdHelperHandoff.check(0, 1, 0, 1, APK, APK, true));
        // 另一个用户的 shell 也不收
        assertEquals(VdHelperHandoff.Reject.NOT_SHELL, VdHelperHandoff.check(1_002_000, 1, 1_002_000, 1, APK, APK, true));
        assertEquals(VdHelperHandoff.Reject.ID_MISMATCH, VdHelperHandoff.check(2000, 1, 2000, 2, APK, APK, true));
        assertEquals(VdHelperHandoff.Reject.ID_MISMATCH, VdHelperHandoff.check(2000, 1, -1, 1, APK, APK, true));
        assertEquals(VdHelperHandoff.Reject.STALE_APK, VdHelperHandoff.check(2000, 1, 2000, 1, "/data/app/old/base.apk", APK, true));
        assertEquals(VdHelperHandoff.Reject.STALE_APK, VdHelperHandoff.check(2000, 1, 2000, 1, null, APK, true));
        assertEquals(VdHelperHandoff.Reject.NO_BINDER, VdHelperHandoff.check(2000, 1, 2000, 1, APK, APK, false));
    }

    @Test
    public void checkServiceVersionAndUid() {
        assertNull(VdHelperHandoff.checkService(4, 2000, 77, 77, 4));
        assertEquals(VdHelperHandoff.Reject.WRONG_VERSION, VdHelperHandoff.checkService(3, 2000, 77, 77, 4));
        assertEquals(VdHelperHandoff.Reject.BINDER_ELSEWHERE, VdHelperHandoff.checkService(4, 0, 77, 77, 4));
        assertEquals(VdHelperHandoff.Reject.BINDER_ELSEWHERE, VdHelperHandoff.checkService(null, null, null, 77, 4));
        assertEquals(VdHelperHandoff.Reject.BINDER_ELSEWHERE, VdHelperHandoff.checkService(4, null, 77, 77, 4));
        // 检视 m7：Binder 所在进程的 pid 要等于来交接的调用方
        assertEquals(VdHelperHandoff.Reject.BINDER_ELSEWHERE, VdHelperHandoff.checkService(4, 2000, 78, 77, 4));
        assertEquals(VdHelperHandoff.Reject.BINDER_ELSEWHERE, VdHelperHandoff.checkService(4, 2000, null, 77, 4));
    }

    @Test
    public void parseArgs() {
        VdHelperHandoff.Args a = VdHelperHandoff.parseArgs(new String[]{PKG, "10234", "ab"});
        assertEquals(PKG, a.packageName);
        assertEquals(10234, a.appUid);
        assertEquals("ab", a.certPin);
        assertNull(VdHelperHandoff.parseArgs(null));
        assertNull(VdHelperHandoff.parseArgs(new String[]{PKG, "10234"}));
        assertNull(VdHelperHandoff.parseArgs(new String[]{PKG, "x", "ab"}));
        assertNull(VdHelperHandoff.parseArgs(new String[]{PKG, "-1", "ab"}));
        assertNull(VdHelperHandoff.parseArgs(new String[]{"", "1", "ab"}));
        assertNull(VdHelperHandoff.parseArgs(new String[]{PKG, "1", ""}));
    }

    @Test
    public void userIdAndRoot() {
        assertEquals(0, VdHelperHandoff.userId(10234));
        assertEquals(10, VdHelperHandoff.userId(1_010_234));
        assertTrue(VdHelperHandoff.isRoot(0));
        assertEquals(false, VdHelperHandoff.isRoot(2000));
    }

    @Test
    public void argv0StopsAtFirstNul() {
        byte[] cmdline = "com.jinyule.mirror.sender:vdhelper\0com.jinyule.mirror.sender\0".getBytes(StandardCharsets.UTF_8);
        assertEquals("com.jinyule.mirror.sender:vdhelper", VdHelperHandoff.argv0(cmdline));
        assertEquals("app_process", VdHelperHandoff.argv0("app_process".getBytes(StandardCharsets.UTF_8)));
        assertEquals("", VdHelperHandoff.argv0(new byte[0]));
        assertEquals("", VdHelperHandoff.argv0(null));
        // 前缀相同的进程名不算
        assertTrue(!VdHelperHandoff.processName(PKG).equals(
                VdHelperHandoff.argv0("com.jinyule.mirror.sender:vdhelper2\0".getBytes(StandardCharsets.UTF_8))));
    }
}
