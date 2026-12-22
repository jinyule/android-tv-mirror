package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.CRC32;
import java.util.zip.DeflaterOutputStream;
import org.junit.Test;

/**
 * DESIGN-qr-pairing §9：电视端编码器（Nayuki v1.8.0，原样照搬）。固定内容的版本、尺寸、功能图形抽查、整张矩阵的金样；
 * 版本上限；在 Mac 上再把矩阵画成 PNG 用 macOS Vision 解码（tools/testsender/qr-decode.swift），和原文逐字比对。
 *
 * <p>Mac 的 {@code qrencode -l M} 对同一内容选的掩码不同（Nayuki 选 7），逐模块比对不成立，所以按设计改用解码比对。
 */
public class QrEncoderTest {
    /** 测试用的假密码，不是真的配对信息。第 30 轮起镜投的格式：服务名 studio- + 5 位，共 42 字节。 */
    static final String QR = "WIFI:T:ADB;S:studio-k3j9x;P:Xy7Qp2Lm9Rt4;;";
    /** 第 30 轮之前的手机发来的格式（服务名随机 10 位，47 字节）。 */
    static final String OLD_QR = "WIFI:T:ADB;S:studio-k3j9x2m7qa;P:Xy7Qp2Lm9Rt4;;";

    /**
     * 金样文件：Nayuki v1.8.0 对 {@link #QR} 的输出（从 LOW 起、自动升到 MEDIUM，掩码 6），# = 深色。
     * 编码器有任何变化都会在这里暴露。
     */
    static final String GOLDEN = "src/test/resources/qr/golden-v3-m.txt";

    @Test
    public void fixedContentMatchesGolden() throws Exception {
        QrMatrix m = QrMatrix.encode(QR, QrPairPolicy.MAX_QR_VERSION);
        assertNotNull(m);
        assertEquals("42 字节 → 版本 3", 3, m.version);
        assertEquals(29, m.size);
        assertEquals("同版本里自动升到 M", io.nayuki.qrcodegen.QrCode.Ecc.MEDIUM, m.ecc);
        List<String> golden = Files.readAllLines(new File(GOLDEN).toPath(), StandardCharsets.UTF_8);
        assertEquals(m.size, golden.size());
        for (int y = 0; y < m.size; y++) {
            StringBuilder row = new StringBuilder();
            for (int x = 0; x < m.size; x++) row.append(m.isDark(x, y) ? '#' : '.');
            assertEquals("第 " + y + " 行", golden.get(y), row.toString());
        }
    }

    /** 第 30 轮：纠错从 L 起，老手机的 47 字节内容从 4-M（33 模块）变成 3-L（29 模块）。 */
    @Test
    public void oldPhoneContentDropsToVersion3() {
        QrMatrix m = QrMatrix.encode(OLD_QR, QrPairPolicy.MAX_QR_VERSION);
        assertEquals(3, m.version);
        assertEquals(29, m.size);
        assertEquals(io.nayuki.qrcodegen.QrCode.Ecc.LOW, m.ecc);
        // 改前（从 MEDIUM 起）是版本 4
        assertEquals(4, io.nayuki.qrcodegen.QrCode.encodeText(OLD_QR, io.nayuki.qrcodegen.QrCode.Ecc.MEDIUM).version);
    }

    @Test
    public void functionPatternsSpotCheck() {
        QrMatrix m = QrMatrix.encode(QR, QrPairPolicy.MAX_QR_VERSION);
        int n = m.size;
        // 三个定位图形：外圈深、第二圈浅、中心 3×3 深
        int[][] corners = {{0, 0}, {n - 7, 0}, {0, n - 7}};
        for (int[] c : corners) {
            for (int i = 0; i < 7; i++) {
                assertTrue(m.isDark(c[0] + i, c[1]));
                assertTrue(m.isDark(c[0] + i, c[1] + 6));
                assertTrue(m.isDark(c[0], c[1] + i));
                assertTrue(m.isDark(c[0] + 6, c[1] + i));
            }
            for (int i = 1; i < 6; i++) assertFalse(m.isDark(c[0] + i, c[1] + 1));
            for (int i = 2; i < 5; i++) for (int j = 2; j < 5; j++) assertTrue(m.isDark(c[0] + i, c[1] + j));
        }
        // 定时图形：第 6 行 / 列深浅交替
        for (int i = 8; i < n - 8; i++) {
            assertEquals(i % 2 == 0, m.isDark(i, 6));
            assertEquals(i % 2 == 0, m.isDark(6, i));
        }
        // 固定的深色模块
        assertTrue(m.isDark(8, n - 8));
        // 静区（矩阵外）一律浅色
        assertFalse(m.isDark(-1, 0));
        assertFalse(m.isDark(0, n));
        assertFalse(m.isDark(n, n));
    }

    @Test
    public void versionCapAndNulls() {
        assertNull(QrMatrix.encode(null, 10));
        StringBuilder sb = new StringBuilder("WIFI:T:ADB;S:a;P:");
        while (sb.length() < 280) sb.append('x'); // 纠错 L 版本 10 最多 271 字节
        sb.append(";;");
        assertNull("超过版本 10 视为不合法", QrMatrix.encode(sb.toString(), QrPairPolicy.MAX_QR_VERSION));
        QrMatrix big = QrMatrix.encode(sb.toString(), 40);
        assertNotNull(big);
        assertTrue(big.version > 10);
        // 太长放不下：null，不抛异常
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 4000; i++) huge.append('x');
        assertNull(QrMatrix.encode(huge.toString(), 40));
    }

    @Test
    public void toStringHasNoContent() {
        String s = QrMatrix.encode(QR, 10).toString();
        assertFalse(s.contains("Xy7Qp2Lm9Rt4"));
        assertTrue(s, s.contains("29") && s.contains("v3-M"));
    }

    /** 只在 Mac 上跑：渲染成 PNG（静区 4 模块、每模块 8 px），Vision 解码结果和原文逐字一致。 */
    @Test(timeout = 120000)
    public void decodesWithMacVision() throws Exception {
        File script = new File("../tools/testsender/qr-decode.swift");
        assumeTrue("只在 Mac 上跑", System.getProperty("os.name", "").toLowerCase().contains("mac"));
        assumeTrue(new File("/usr/bin/swift").exists() && script.exists());
        QrMatrix m = QrMatrix.encode(QR, QrPairPolicy.MAX_QR_VERSION);
        int px = 8;
        int q = TvTokens.Space.QR_QUIET;
        int side = (m.size + 2 * q) * px;
        boolean[][] img = new boolean[side][side];
        for (int y = 0; y < side; y++) {
            for (int x = 0; x < side; x++) img[y][x] = m.isDark(x / px - q, y / px - q);
        }
        File png = File.createTempFile("qr-encoder-test", ".png");
        try {
            Files.write(png.toPath(), grayPng(img));
            Process p = new ProcessBuilder("/usr/bin/swift", script.getPath(), png.getPath()).redirectErrorStream(true).start();
            String out = readAll(p.getInputStream()).trim();
            boolean done = p.waitFor(100, TimeUnit.SECONDS);
            assumeTrue("swift 没能跑起来（沙盒等）：" + out, done && p.exitValue() == 0);
            assertEquals(QR, out);
        } finally {
            png.delete();
        }
    }

    /** 8 位灰度 PNG（单测的类路径里没有 AWT / ImageIO）。 */
    static byte[] grayPng(boolean[][] dark) throws Exception {
        int h = dark.length;
        int w = dark[0].length;
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        DeflaterOutputStream z = new DeflaterOutputStream(raw);
        for (boolean[] row : dark) {
            z.write(0);
            for (boolean d : row) z.write(d ? 0 : 255);
        }
        z.close();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        DataOutputStream o = new DataOutputStream(out);
        o.write(new byte[] {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1A, '\n'});
        ByteArrayOutputStream ihdr = new ByteArrayOutputStream();
        DataOutputStream ih = new DataOutputStream(ihdr);
        ih.writeInt(w);
        ih.writeInt(h);
        ih.write(new byte[] {8, 0, 0, 0, 0});
        chunk(o, "IHDR", ihdr.toByteArray());
        chunk(o, "IDAT", raw.toByteArray());
        chunk(o, "IEND", new byte[0]);
        return out.toByteArray();
    }

    private static void chunk(DataOutputStream o, String type, byte[] data) throws Exception {
        byte[] t = type.getBytes(StandardCharsets.US_ASCII);
        o.writeInt(data.length);
        o.write(t);
        o.write(data);
        CRC32 crc = new CRC32();
        crc.update(t);
        crc.update(data);
        o.writeInt((int) crc.getValue());
    }

    private static String readAll(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] b = new byte[4096];
        int n;
        while ((n = in.read(b)) > 0) bos.write(b, 0, n);
        return new String(bos.toByteArray(), StandardCharsets.UTF_8);
    }
}
