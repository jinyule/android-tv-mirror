package com.jinyule.mirror.proto.testing;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 零依赖、确定性 Property-Based Testing 与状态机模型测试引擎（Java 8 兼容，供 common/sender/receiver 共用）。
 * 支持固定种子复现（-Dprop.seed=...）、调整试次（-Dprop.trials=...）以及状态机失败序列自动缩减（delta-shrinking）。
 */
public final class Prop {
    private Prop() {}

    public static final class Rng {
        private long state;

        public Rng(long seed) {
            this.state = seed;
        }

        /** SplitMix64：统计质量高、速度快、完全跨平台确定。 */
        public long nextLong() {
            long z = (state += 0x9E3779B97F4A7C15L);
            z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
            z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
            return z ^ (z >>> 31);
        }

        public int nextInt() {
            return (int) (nextLong() >>> 32);
        }

        public int nextInt(int bound) {
            if (bound <= 0) throw new IllegalArgumentException("bound=" + bound);
            return (int) Long.remainderUnsigned(nextLong(), bound);
        }

        public int nextInt(int minInclusive, int maxInclusive) {
            if (minInclusive > maxInclusive) throw new IllegalArgumentException();
            long span = (long) maxInclusive - (long) minInclusive + 1L;
            return (int) (minInclusive + Long.remainderUnsigned(nextLong(), span));
        }

        public long nextLong(long minInclusive, long maxInclusive) {
            if (minInclusive > maxInclusive) throw new IllegalArgumentException();
            long span = maxInclusive - minInclusive + 1L;
            // 负值表示无符号宽度 >= 2^63；只有 0 覆盖全部 2^64 个值。
            if (span == 0) return nextLong();
            return minInclusive + Long.remainderUnsigned(nextLong(), span);
        }

        public boolean nextBoolean() {
            return (nextLong() & 1L) != 0;
        }

        public boolean chance(double p) {
            return nextDouble() < p;
        }

        public double nextDouble() {
            return (nextLong() >>> 11) * 0x1.0p-53;
        }

        public <T> T pick(T[] items) {
            return items[nextInt(items.length)];
        }

        public <T> T pick(List<T> items) {
            return items.get(nextInt(items.size()));
        }

        public byte[] bytes(int len) {
            byte[] out = new byte[len];
            int i = 0;
            while (i < len) {
                long v = nextLong();
                for (int b = 0; b < 8 && i < len; b++) {
                    out[i++] = (byte) (v >>> (b * 8));
                }
            }
            return out;
        }

        public String ascii(int len) {
            StringBuilder sb = new StringBuilder(len);
            for (int i = 0; i < len; i++) {
                sb.append((char) nextInt(32, 126));
            }
            return sb.toString();
        }

        public String alphaNum(int len) {
            final String alpha = "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz";
            StringBuilder sb = new StringBuilder(len);
            for (int i = 0; i < len; i++) {
                sb.append(alpha.charAt(nextInt(alpha.length())));
            }
            return sb.toString();
        }

        public String noisyString(int len) {
            final String pool = "abcXYZ0123456789=-_.:/\\ \t\r\n\0客厅电视主卧\u200B\u2060😀";
            StringBuilder sb = new StringBuilder(len);
            for (int i = 0; i < len; i++) {
                sb.append(pool.charAt(nextInt(pool.length())));
            }
            return sb.toString();
        }
    }

    public static int resolveTrials(int defaultTrials) {
        String prop = System.getProperty("prop.trials");
        if (prop != null && !prop.trim().isEmpty()) {
            return Math.max(1, Integer.parseInt(prop.trim()));
        }
        return defaultTrials;
    }

    public static void forAll(String name, int defaultTrials, Consumer<Rng> body) {
        String fixedSeed = System.getProperty("prop.seed");
        if (fixedSeed != null && !fixedSeed.trim().isEmpty()) {
            long seed = Long.parseLong(fixedSeed.trim());
            runSingle(name, seed, body);
            return;
        }
        int trials = resolveTrials(defaultTrials);
        for (int i = 0; i < trials; i++) {
            long seed = 0x517CC1B727220A95L ^ (i * 0x9E3779B97F4A7C15L);
            runSingle(name, seed, body);
        }
    }

    private static void runSingle(String name, long seed, Consumer<Rng> body) {
        try {
            body.accept(new Rng(seed));
        } catch (Throwable t) {
            AssertionError err = new AssertionError(
                    "Property [" + name + "] failed on seed=" + seed
                            + " (replay with -Dprop.seed=" + seed + "): " + t.getMessage(), t);
            throw err;
        }
    }

    /**
     * 有状态命令序列属性测试：前缀二分 + 单步删除，保留同一异常类型和抛出位置。
     * 命令应不可变且 toString 稳定，factory 每次返回新状态；不保证全局最短。
     */
    public static <S, C> void stateMachine(
            String name,
            int defaultRuns,
            int maxSteps,
            Supplier<S> factory,
            Function<Rng, C> commandGen,
            BiConsumer<S, C> applyAndAssert) {
        forAll(name, defaultRuns, rng -> {
            int steps = rng.nextInt(1, maxSteps);
            List<C> commands = new ArrayList<>(steps);
            for (int i = 0; i < steps; i++) {
                commands.add(commandGen.apply(rng));
            }
            Throwable failure = runSequence(factory, commands, applyAndAssert);
            if (failure != null) {
                List<C> shrunk = shrinkSequence(factory, commands, applyAndAssert, failure);
                Throwable shrunkErr = runSequence(factory, shrunk, applyAndAssert);
                if (!sameFailure(failure, shrunkErr)) {
                    throw new AssertionError("StateMachine [" + name + "] failure did not replay", failure);
                }
                StringBuilder sb = new StringBuilder();
                sb.append("StateMachine [").append(name).append("] failed; shrunk trace (")
                        .append(shrunk.size()).append("/").append(commands.size()).append(" steps):\n");
                for (int i = 0; i < shrunk.size(); i++) {
                    sb.append("  ").append(i + 1).append(". ").append(shrunk.get(i)).append('\n');
                }
                throw new AssertionError(sb.toString(), shrunkErr);
            }
        });
    }

    private static <S, C> Throwable runSequence(
            Supplier<S> factory, List<C> commands, BiConsumer<S, C> applyAndAssert) {
        S state = factory.get();
        for (C cmd : commands) {
            try {
                applyAndAssert.accept(state, cmd);
            } catch (Throwable t) {
                return t;
            }
        }
        return null;
    }

    private static StackTraceElement failureSite(Throwable t) {
        for (StackTraceElement frame : t.getStackTrace()) {
            if (!frame.getClassName().startsWith("org.junit.")) return frame;
        }
        return null;
    }

    private static boolean sameFailure(Throwable original, Throwable candidate) {
        if (candidate == null || original.getClass() != candidate.getClass()) return false;
        StackTraceElement site = failureSite(original);
        return site != null ? site.equals(failureSite(candidate))
                : java.util.Objects.equals(original.getMessage(), candidate.getMessage());
    }

    private static <S, C> List<C> shrinkSequence(
            Supplier<S> factory, List<C> original, BiConsumer<S, C> applyAndAssert, Throwable failure) {
        // 1. 前缀二分缩减到最早失败步
        int lo = 1, hi = original.size();
        while (lo < hi) {
            int mid = (lo + hi) >>> 1;
            if (sameFailure(failure, runSequence(factory, original.subList(0, mid), applyAndAssert))) {
                hi = mid;
            } else {
                lo = mid + 1;
            }
        }
        List<C> best = new ArrayList<>(original.subList(0, lo));
        // 2. 每轮至少删一步，否则终止。
        while (true) {
            boolean removed = false;
            for (int i = 0; i < best.size(); ) {
                List<C> candidate = new ArrayList<>(best.size() - 1);
                candidate.addAll(best.subList(0, i));
                candidate.addAll(best.subList(i + 1, best.size()));
                if (sameFailure(failure, runSequence(factory, candidate, applyAndAssert))) {
                    best = candidate;
                    removed = true;
                } else {
                    i++;
                }
            }
            if (!removed) break;
        }
        return best;
    }
}
