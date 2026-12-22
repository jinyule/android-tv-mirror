package com.jinyule.mirror.sender.vd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.sender.LogFile;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermission;
import java.time.ZoneId;
import java.util.EnumSet;
import java.util.Set;

/** 助手进程的日志文件（DAY2-logcat）：logcat 看不到助手时，debug 构建另有一份文件可查。 */
public class HelperLogFileTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final String PKG = "com.jinyule.mirror.sender";
    /** 2026-12-21 16:30:05（上海）。 */
    private static final long START = 1797841805000L;

    @After
    public void tearDown() {
        Log.setFile(null);
    }

    private static String read(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    private static File own(File dir, int pid) {
        return new File(dir, HelperLogFile.fileName(PKG, START, pid, ZONE));
    }

    @Test
    public void fileNameIsPerProcessUnderShellTmp() {
        assertEquals("/data/local/tmp", HelperLogFile.DIR.getPath());
        assertEquals("com.jinyule.mirror.sender.vdhelper.20261221-163005-14666.log",
                HelperLogFile.fileName(PKG, START, 14666, ZONE));
    }

    @Test
    public void debugBuildWritesLinesFromBeforeDecideWithPid() throws IOException {
        File dir = tmp.newFolder("tmp");
        LogFile lf = HelperLogFile.begin(dir, PKG, 14666, START, ZONE);
        assertSame(lf, Log.file());
        // 包信息拿到之前打的行（助手进程起来了……）先排队
        Log.i(VdHelperMain.TAG, "助手进程起来了：pid 14666");
        Log.w("别的Tag", "不是镜投的 tag，不写");
        assertTrue(HelperLogFile.decide(lf, true));
        Log.i("镜投.虚拟屏服务", "停止后盯 x 结束：一直没在播");
        lf.close();
        String text = read(own(dir, 14666));
        String[] lines = text.split("\n");
        assertEquals(text, 2, lines.length);
        assertTrue(lines[0], lines[0].endsWith(" I/镜投.助手 [14666 " + Thread.currentThread().getName()
                + "] 助手进程起来了：pid 14666"));
        assertTrue(lines[1], lines[1].contains(" I/镜投.虚拟屏服务 [14666 "));
        assertTrue(lines[1], lines[1].endsWith("停止后盯 x 结束：一直没在播"));
    }

    @Test
    public void releaseBuildWritesNothingAndDetaches() throws IOException {
        File dir = tmp.newFolder("tmp");
        LogFile lf = HelperLogFile.begin(dir, PKG, 21201, START, ZONE);
        Log.i(VdHelperMain.TAG, "助手进程起来了");
        assertFalse(HelperLogFile.decide(lf, false));
        assertNull("release 构建断开文件", Log.file());
        Log.i(VdHelperMain.TAG, "之后的行");
        lf.start();
        lf.writePending();
        lf.close();
        assertFalse("release 构建不建文件", own(dir, 21201).exists());
        assertEquals(0, dir.list().length);
    }

    @Test
    public void decideWithoutFileIsNoop() {
        assertFalse(HelperLogFile.decide(null, true));
        assertNull(Log.file());
    }

    /** DAY2-review2 m4：文件建好就是 0600（助手和 adb shell 都是 shell 身份，照样能读）。 */
    @Test
    public void fileIsOwnerOnly() throws IOException {
        File dir = tmp.newFolder("tmp");
        LogFile lf = HelperLogFile.begin(dir, PKG, 300, START, ZONE);
        assertTrue(HelperLogFile.decide(lf, true));
        Log.i(VdHelperMain.TAG, "一行");
        lf.close();
        Set<PosixFilePermission> p = Files.getPosixFilePermissions(own(dir, 300).toPath());
        assertEquals(EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), p);
    }

    /** 包名不合法（会被拼进文件名）就不建文件、不接日志。 */
    @Test
    public void invalidPackageNameCreatesNoFile() throws IOException {
        File dir = tmp.newFolder("tmp");
        for (String bad : new String[] {"../../data/x", "com.local/../x", "nodot", "com..x", "1com.x", "com.x y", "",
                null}) {
            assertNull("不该建：" + bad, HelperLogFile.begin(dir, bad, 1, START, ZONE));
            assertNull(Log.file());
        }
        assertEquals(0, dir.list().length);
        assertTrue(HelperLogFile.validPackage(PKG));
        assertTrue(HelperLogFile.validPackage("com.jinyule.mirror.sender.debug_2"));
    }

    /**
     * DAY2-review2 M4：新助手交接、旧助手还在收尾，两个进程同时写、各自滚动。修前共用一个文件、各自按自己的计数滚动，
     * 会往已改名 / 删掉的旧文件里写，行就丢了；现在各写各的文件，两边的行一条不少、不串。
     */
    @Test
    public void twoWritersWithRotationLoseNoLines() throws Exception {
        File dir = tmp.newFolder("tmp");
        final int lines = 3000;
        // 每个文件 64KB：每个写者都会滚动几次，自己的 .1 加当前文件装得下最后约 1000 行
        LogFile a = HelperLogFile.create(dir, PKG, 1001, START, ZONE, 64 << 10);
        LogFile b = HelperLogFile.create(dir, PKG, 1002, START + 1000, ZONE, 64 << 10);
        assertTrue(HelperLogFile.decide(a, true));
        assertTrue(HelperLogFile.decide(b, true));
        Thread ta = writer(a, "甲", lines);
        Thread tb = writer(b, "乙", lines);
        ta.start();
        tb.start();
        ta.join();
        tb.join();
        a.close();
        b.close();
        for (Object[] w : new Object[][] {{1001, "甲", START}, {1002, "乙", START + 1000}}) {
            String name = HelperLogFile.fileName(PKG, (Long) w[2], (Integer) w[0], ZONE);
            String text = read(new File(dir, name + ".1")) + read(new File(dir, name));
            String[] got = text.split("\n");
            // 留下的是最后连续的一段：从某一行起到最后一行，一行不缺、不夹别人的行
            int first = Integer.parseInt(got[0].replaceAll(".* " + w[1] + " (\\d+)$", "$1"));
            for (int i = 0; i < got.length; i++) {
                assertTrue(got[i], got[i].endsWith(" " + w[1] + " " + (first + i)));
                assertTrue(got[i], got[i].contains("[" + w[0] + " "));
            }
            assertEquals("最后一行在", lines - 1, first + got.length - 1);
            assertTrue("留下的行数 " + got.length, got.length > 500);
        }
    }

    /** 每个写者模拟一个助手进程：不经过队列满丢弃（队列 4096 行，写线程跟得上时不会满；满了就等一下再交）。 */
    private static Thread writer(LogFile lf, String who, int lines) {
        return new Thread(() -> {
            for (int i = 0; i < lines; i++) {
                while (!lf.offer(System.currentTimeMillis(), 'I', "镜投.助手", "t", who + " " + i, null)) {
                    try {
                        Thread.sleep(1);
                    } catch (InterruptedException e) {
                        return;
                    }
                }
            }
        });
    }

    /** 旧文件（别的进程、修前共用的那个）按修改时间只留最近的几个、总大小有上限；自己正在写的不删。 */
    @Test
    public void oldFilesArePrunedByCountAndTotalSize() throws IOException {
        File dir = tmp.newFolder("tmp");
        byte[] mb = new byte[1 << 20];
        long now = System.currentTimeMillis();
        // 修前共用的文件 + 10 个旧进程的文件（各 1MB），越往后越新
        Files.write(new File(dir, PKG + ".vdhelper.log").toPath(), mb);
        new File(dir, PKG + ".vdhelper.log").setLastModified(now - 100_000);
        for (int i = 0; i < 10; i++) {
            File f = new File(dir, HelperLogFile.fileName(PKG, START - 3_600_000 + i * 60_000L, 500 + i, ZONE));
            Files.write(f.toPath(), mb);
            f.setLastModified(now - 50_000 + i * 1000L);
        }
        Files.write(new File(dir, "别的包.vdhelper.x.log").toPath(), mb);
        LogFile lf = HelperLogFile.begin(dir, PKG, 900, START, ZONE);
        assertTrue(HelperLogFile.decide(lf, true));
        Log.i(VdHelperMain.TAG, "新助手");
        lf.close();
        long total = 0;
        int count = 0;
        for (File f : dir.listFiles()) {
            if (!f.getName().startsWith(HelperLogFile.prefix(PKG))) continue;
            total += f.length();
            count++;
        }
        assertTrue("总大小不超过上限：" + total, total <= HelperLogFile.MAX_TOTAL_BYTES);
        assertTrue("个数不超过上限：" + count, count <= HelperLogFile.MAX_FILES);
        assertTrue("自己的文件在", own(dir, 900).exists());
        assertTrue("最新的旧文件留着", new File(dir, HelperLogFile.fileName(PKG, START - 3_600_000 + 9 * 60_000L, 509,
                ZONE)).exists());
        assertFalse("修前共用的那个最旧，删掉", new File(dir, PKG + ".vdhelper.log").exists());
        assertFalse("最旧的进程文件删掉", new File(dir, HelperLogFile.fileName(PKG, START - 3_600_000, 500, ZONE)).exists());
        assertTrue("别的包的不动", new File(dir, "别的包.vdhelper.x.log").exists());
    }
}
