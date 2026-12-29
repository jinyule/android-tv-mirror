package com.jinyule.mirror.sender;

import java.util.Arrays;
import java.util.Locale;
import java.util.Random;

/**
 * 独立 JVM 对照。可单独换回 76d8dff7 的 ScanRangeSim.java 或 QrFrameDecoder.java 编译。
 * 保持基线 API，不依赖 Android；冷为首次调用，热为预热后均值。计当前线程分配字节。
 */
public final class ScanBench {
    // Android 编译桩不包含 JDK 的管理接口。反射仅用于 JVM 基准的计数器。
    static long allocatedBytes() {
        try {
            Object bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean")
                    .invoke(null);
            return (long) Class.forName("com.sun.management.ThreadMXBean")
                    .getMethod("getThreadAllocatedBytes", long.class).invoke(bean, Thread.currentThread().getId());
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
    private static volatile Object result;

    private static void measure(String name, int n, Runnable task) {
        long bytes = allocatedBytes();
        long start = System.nanoTime();
        for (int i = 0; i < n; ++i) task.run();
        long ns = System.nanoTime() - start;
        bytes = allocatedBytes() - bytes;
        System.out.printf(Locale.ROOT, "%s %.3fms %dB%n", name, ns / (n * 1e6), bytes / n);
    }

    public static void main(String[] args) throws Exception {
        ScanRangeSim sim = new ScanRangeSim();
        ScanRangeSim.Setup s = new ScanRangeSim.Setup();
        Random r = new Random(42);
        ScanRangeSim.Hold h = ScanRangeSim.Hold.random(r);
        double scale = ScanRangeSim.pxPerTv(s, 4);
        Runnable render = () -> result = sim.frame(s, h, scale, 1, h.ox, h.oy, r);
        measure("render cold", 1, render);
        byte[] y = (byte[]) result;
        QrFrameDecoder decoder = new QrFrameDecoder();
        Runnable decode = () -> result = decoder.decode(y, ScanRangeSim.W, ScanRangeSim.W, ScanRangeSim.H);
        measure("whole cold", 1, decode);
        measure("center cold", 1, decode);
        for (int i = 0; i < 24; i++) decode.run();
        measure("decode hot alternating", 100, decode);
        for (int i = 0; i < 3; i++) render.run();
        measure("render hot", 12, render);

        // 旋转、梯形、半像素偏移、四边裁切，连同背景噪声在内校验全部字节。
        for (int i = 0; i < 6; i++) {
            Random noise = new Random(i + 11);
            ScanRangeSim.Hold hold = ScanRangeSim.Hold.random(noise);
            s.ss = 2 + i % 2;
            double offset = i < 2 ? 0 : 720.5;
            byte[] frame = sim.frame(s, hold, scale, 1 + i % 2, i % 2 == 0 ? offset : -offset,
                    i < 4 ? offset : -offset, noise);
            if (args.length != 0) java.nio.file.Files.write(
                    new java.io.File(args[0], "frame-" + i).toPath(), frame);
            System.out.println("pixel " + i + " " + Arrays.hashCode(frame) + " next " + noise.nextLong());
        }
        for (int m = 3; m <= 6; m++) {
            for (int seed = 1; seed <= 6; seed++) {
                s.seed = seed;
                ScanRangeSim.Stat st = sim.run(s, m, ScanRangeSim.Mode.ZOOM, 1);
                System.out.printf("%dm seed %d hitFrame %d zoom %d%n", m, seed, st.frameSum, st.zoomed);
            }
        }
    }
}
