package com.local.mirror.sender.vd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import com.local.mirror.sender.LogFile;

import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.ZoneId;

/** 助手进程的日志文件（DAY2-logcat）：logcat 看不到助手时，debug 构建另有一份文件可查。 */
public class HelperLogFileTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final String PKG = "com.local.mirror.sender";

    @After
    public void tearDown() {
        Log.setFile(null);
    }

    private static String read(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    @Test
    public void fileNameIsPerPackageUnderShellTmp() {
        assertEquals("/data/local/tmp", HelperLogFile.DIR.getPath());
        assertEquals("com.local.mirror.sender.vdhelper.log", HelperLogFile.fileName(PKG));
    }

    @Test
    public void debugBuildWritesLinesFromBeforeDecideWithPid() throws IOException {
        File dir = tmp.newFolder("tmp");
        LogFile lf = HelperLogFile.begin(dir, PKG, 14666, ZONE);
        assertSame(lf, Log.file());
        // 包信息拿到之前打的行（助手进程起来了……）先排队
        Log.i(VdHelperMain.TAG, "助手进程起来了：pid 14666");
        Log.w("别的Tag", "不是镜投的 tag，不写");
        assertTrue(HelperLogFile.decide(lf, true));
        Log.i("镜投.虚拟屏服务", "停止后盯 x 结束：一直没在播");
        lf.close();
        String text = read(new File(dir, HelperLogFile.fileName(PKG)));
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
        LogFile lf = HelperLogFile.begin(dir, PKG, 21201, ZONE);
        Log.i(VdHelperMain.TAG, "助手进程起来了");
        assertFalse(HelperLogFile.decide(lf, false));
        assertNull("release 构建断开文件", Log.file());
        Log.i(VdHelperMain.TAG, "之后的行");
        lf.start();
        lf.writePending();
        lf.close();
        assertFalse("release 构建不建文件", new File(dir, HelperLogFile.fileName(PKG)).exists());
        assertEquals(0, dir.list().length);
    }

    @Test
    public void decideWithoutFileIsNoop() {
        assertFalse(HelperLogFile.decide(null, true));
        assertNull(Log.file());
    }
}
