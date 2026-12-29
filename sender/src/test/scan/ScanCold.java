package com.jinyule.mirror.sender;

import com.sun.management.ThreadMXBean;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Random;

/** Standalone JDK probe. Each measurement of the first frame runs in a new JVM. */
public final class ScanCold {
    static volatile QrFrameDecoder.Outcome sink;

    public static void main(String[] args) throws Exception {
        if ("frame".equals(args[0])) {
            ScanRangeSim sim = new ScanRangeSim();
            ScanRangeSim.Setup s = new ScanRangeSim.Setup();
            Random r = new Random(42);
            ScanRangeSim.Hold h = ScanRangeSim.Hold.random(r);
            Files.write(Path.of(args[1]), sim.frame(s, h, ScanRangeSim.pxPerTv(s, 4), 1, h.ox, h.oy, r));
            return;
        }
        System.out.println("main");
        ThreadMXBean bean = (ThreadMXBean) ManagementFactory.getThreadMXBean();
        byte[] y = Files.readAllBytes(Path.of(args[1]));
        int w = "square".equals(args[0]) ? ScanRangeSim.H : ScanRangeSim.W;
        int h = ScanRangeSim.H;
        if (y.length != w * h) throw new AssertionError();
        long b0 = bean.getCurrentThreadAllocatedBytes();
        long start = System.nanoTime();
        Class.forName("com.jinyule.mirror.sender.QrFrameDecoder");
        long loaded = System.nanoTime();
        QrFrameDecoder decoder = new QrFrameDecoder();
        long constructed = System.nanoTime();
        long b1 = bean.getCurrentThreadAllocatedBytes();
        long first = System.nanoTime();
        sink = decoder.decode(y, w, w, h);
        long end = System.nanoTime();
        long b2 = bean.getCurrentThreadAllocatedBytes();
        if (!"whole".equals(sink.pass)) throw new AssertionError(sink.pass);
        System.out.println((loaded-start)+" "+(constructed-loaded)+" "+(end-first)+" "+(end-start)
                +" "+(b1-b0)+" "+(b2-b1));
        if ("hot".equals(args[0])) {
            for (int i = 0; i < 25; ++i) sink = decoder.decode(y, w, w, h);
            long[] ns = new long[2], bytes = new long[2];
            for (int i = 0; i < 100; ++i) {
                long b = bean.getCurrentThreadAllocatedBytes();
                long t = System.nanoTime();
                sink = decoder.decode(y, w, w, h);
                ns[i % 2] += System.nanoTime() - t;
                bytes[i % 2] += bean.getCurrentThreadAllocatedBytes() - b;
            }
            System.out.println(ns[0]/50+" "+ns[1]/50+" "+bytes[0]/50+" "+bytes[1]/50);
        }
    }
}
