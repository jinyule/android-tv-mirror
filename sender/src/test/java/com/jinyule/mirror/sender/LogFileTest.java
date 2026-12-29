package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.sender.adb.AdbLog;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;

public class LogFileTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final long T = ZonedDateTime.of(2026, 12, 17, 18, 30, 1, 123_000_000, ZONE).toInstant().toEpochMilli();

    private static String read(File f) throws IOException {
        return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
    }

    @Test
    public void formatLine() {
        assertEquals("12-17 18:30:01.123 I/镜投.会话 [镜投-控制] 已连接\n",
                LogFile.format(T, 'I', "镜投.会话", "镜投-控制", "已连接", null, ZONE));
        String withTr = LogFile.format(T, 'E', "镜投.视频", "镜投-视频编码", "编码出错",
                new IllegalStateException("boom"), ZONE);
        assertTrue(withTr, withTr.startsWith("12-17 18:30:01.123 E/镜投.视频 [镜投-视频编码] 编码出错\n"));
        assertTrue(withTr, withTr.contains("java.lang.IllegalStateException: boom"));
        assertTrue(withTr, withTr.contains("\tat com.jinyule.mirror.sender.LogFileTest.formatLine"));
        assertTrue(withTr.endsWith("\n"));
    }

    @Test
    public void appFileAndDebugPageHaveSeparateDestinations() throws IOException {
        LogFile previous = Log.file;
        LogFile app = new LogFile(tmp.newFolder(), "mirror.log", 4096, 2, 10, ZONE);
        List<String> received = new ArrayList<>();
        AdbLog.Listener listener = received::add;
        Log.file = app;
        AdbLog.addListener(listener);
        try {
            Log.w("镜投.会话", "app", new IOException("diagnostic"));
            for (int i = 0; i <= 400; i++) AdbLog.i("镜投.配对", "line-" + i);
        } finally {
            AdbLog.removeListener(listener);
            Log.file = previous;
            app.close();
        }
        String text = read(app.file());
        assertTrue(text.contains(" W/镜投.会话 ["));
        assertTrue(text.contains("java.io.IOException: diagnostic"));
        assertFalse(text.contains("镜投.配对"));
        assertEquals(401, received.size());
        assertTrue(received.get(0).endsWith(" I 镜投.配对: line-0"));
        assertEquals(received.subList(1, 401), AdbLog.lines());
        AdbLog.d("镜投.配对", "detached");
        assertEquals(401, received.size());
    }

    @Test
    public void writesOnlyOwnTags() throws IOException {
        File dir = tmp.newFolder("logs");
        LogFile lf = new LogFile(dir, "mirror.log", 1 << 20, 2, 100, ZONE);
        assertTrue(lf.offer(T, 'I', "镜投.会话", "main", "第一行", null));
        assertFalse("别的 tag 不写", lf.offer(T, 'I', "OtherTag", "main", "x", null));
        lf.writePending();
        lf.close();
        assertEquals("12-17 18:30:01.123 I/镜投.会话 [main] 第一行\n", read(new File(dir, "mirror.log")));
    }

    @Test
    public void rotatesAndKeepsTwoFiles() throws IOException {
        File dir = tmp.newFolder("logs");
        // 单个文件 1000 字节，保留 2 个（mirror.log + mirror.log.1）
        LogFile lf = new LogFile(dir, "mirror.log", 1000, 2, 1000, ZONE);
        String msg = "0123456789012345678901234567890123456789"; // 每行约 80 字节
        for (int i = 0; i < 100; i++) {
            lf.offer(T, 'I', "镜投.测试", "t", i + " " + msg, null);
            if (i % 10 == 9) lf.writePending();
        }
        lf.writePending();
        lf.close();
        File cur = new File(dir, "mirror.log");
        File old = new File(dir, "mirror.log.1");
        assertTrue(cur.exists());
        assertTrue(old.exists());
        assertFalse("只保留 2 个文件", new File(dir, "mirror.log.2").exists());
        String[] names = dir.list();
        assertEquals(2, names.length);
        assertTrue("当前文件不超过上限 " + cur.length(), cur.length() <= 1000);
        assertTrue("旧文件不超过上限加一行 " + old.length(), old.length() <= 1100);
        // 最新一行在当前文件末尾，旧文件里是更早的行
        assertTrue(read(cur).endsWith("99 " + msg + "\n"));
        assertFalse(read(old).contains("99 " + msg));
    }

    @Test
    public void dropsWhenQueueFullAndReportsCount() throws IOException {
        File dir = tmp.newFolder("logs");
        LogFile lf = new LogFile(dir, "mirror.log", 1 << 20, 2, 3, ZONE);
        int accepted = 0;
        for (int i = 0; i < 10; i++) if (lf.offer(T, 'W', "镜投.节拍", "t", "行" + i, null)) accepted++;
        assertEquals(3, accepted);
        assertEquals(7, lf.dropped());
        lf.writePending();
        lf.offer(T, 'I', "镜投.节拍", "t", "之后", null);
        lf.writePending();
        lf.close();
        String s = read(new File(dir, "mirror.log"));
        assertTrue(s, s.contains("行0") && s.contains("行2") && !s.contains("行3"));
        // 丢弃的行数写进文件，方便排查时知道有缺口
        assertTrue(s, s.contains("日志队列满，丢弃 7 行"));
        assertTrue(s.indexOf("丢弃 7 行") < s.indexOf("之后"));
    }

    @Test
    public void writerThreadDoesNotBlockCallers() throws Exception {
        File dir = tmp.newFolder("logs");
        LogFile lf = new LogFile(dir, "mirror.log", 1 << 20, 2, 10_000, ZONE);
        lf.start();
        long t0 = System.nanoTime();
        for (int i = 0; i < 5000; i++) lf.offer(System.currentTimeMillis(), 'I', "镜投.测试", "t", "行 " + i, null);
        long ms = (System.nanoTime() - t0) / 1_000_000;
        assertTrue("5000 行入队耗时 " + ms + "ms", ms < 1000);
        lf.close();
        String s = read(new File(dir, "mirror.log"));
        assertTrue(s.contains("行 4999"));
    }
}
