package com.jinyule.mirror.sender.vd;

import com.jinyule.mirror.sender.a11y.A11yList;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 镜投助手替镜投做的几件「为了能自己恢复」的小事（IMPL-SPEC §12.10.13 #25；BEHAVIOR 增补稿 §5、§6）。在助手进程
 * （shell 身份）里跑系统自带的命令行，<b>参数逐个传、不经过 sh</b>，包名只能是镜投自己，设置键只有一个，值只收数字。
 * 命令和解析是纯函数，可单测；执行器可替换。
 */
public final class ShellOps {
    public static final String PERMISSION = "android.permission.WRITE_SECURE_SETTINGS";
    public static final String TIMEOUT_KEY = "adb_allowed_connection_time";
    public static final String WIFI_KEY = "adb_wifi_enabled";
    static final long RUN_TIMEOUT_MS = 10_000;

    /** 跑一条命令。 */
    public interface Runner {
        Result run(List<String> argv) throws IOException, InterruptedException;
    }

    public static final class Result {
        /** 超时被杀时的退出码。 */
        public static final int TIMED_OUT = -2;
        public final int exit;
        public final String out;

        public Result(int exit, String out) {
            this.exit = exit;
            this.out = out == null ? "" : out;
        }

        public boolean timedOut() {
            return exit == TIMED_OUT;
        }
    }

    private final Runner runner;
    private final String packageName;

    public ShellOps(Runner runner, String packageName) {
        if (!validPackage(packageName)) throw new IllegalArgumentException("包名不合法");
        this.runner = runner;
        this.packageName = packageName;
    }

    // ---- 命令 ----

    static List<String> grantArgv(String pkg, boolean grant) {
        return Arrays.asList("pm", grant ? "grant" : "revoke", pkg, PERMISSION);
    }

    static List<String> idleArgv(String pkg, boolean add) {
        return Arrays.asList("cmd", "deviceidle", "whitelist", (add ? "+" : "-") + pkg);
    }

    static List<String> getTimeoutArgv() {
        return Arrays.asList("settings", "get", "global", TIMEOUT_KEY);
    }

    /** value 为 null 时删键（恢复「系统默认」）。 */
    static List<String> putTimeoutArgv(String value) {
        if (value == null) return Arrays.asList("settings", "delete", "global", TIMEOUT_KEY);
        return Arrays.asList("settings", "put", "global", TIMEOUT_KEY, value);
    }

    static List<String> putWifiArgv(boolean on) {
        return Arrays.asList("settings", "put", "global", WIFI_KEY, on ? "1" : "0");
    }

    static List<String> getWifiArgv() {
        return Arrays.asList("settings", "get", "global", WIFI_KEY);
    }

    static List<String> getA11yArgv() {
        return Arrays.asList("settings", "get", "secure", A11yList.KEY);
    }

    /** list 为空时删键（照 Mika：不留空字符串）。 */
    static List<String> putA11yArgv(String list) {
        if (list == null || list.isEmpty()) return Arrays.asList("settings", "delete", "secure", A11yList.KEY);
        return Arrays.asList("settings", "put", "secure", A11yList.KEY, list);
    }

    static List<String> putA11yOnArgv(boolean on) {
        return Arrays.asList("settings", "put", "secure", A11yList.ENABLED_KEY, on ? "1" : "0");
    }

    static boolean validPackage(String pkg) {
        return pkg != null && pkg.matches("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+");
    }

    /** 只收非负整数（毫秒），不收空串、符号、空白以外的东西。 */
    static boolean validTimeout(String v) {
        return v != null && v.matches("[0-9]{1,18}");
    }

    // ---- 解析 ----

    /**
     * pm / cmd 的成败：退出码 0，并且输出里没有异常字样（有的 ROM 上 pm 出错也返回 0，只打印 Exception / Error）。
     */
    static boolean succeeded(Result r) {
        if (r == null || r.exit != 0 || r.timedOut()) return false;
        String o = r.out;
        return !(o.contains("Exception") || o.contains("Error:") || o.contains("Failure") || o.contains("Unknown"));
    }

    // 授予结果（复检 F11）
    public static final int GRANT_OK = 0;
    public static final int GRANT_REFUSED = 1;
    public static final int GRANT_FAILED = 2;
    public static final int GRANT_TIMED_OUT = 3;

    /**
     * pm grant / revoke 的结果：超时 → 超时；输出里有系统拒绝的字样（SecurityException、Permission Denial、
     * not allowed，有的 ROM 不让给这项权限，退出码是 0 也算）→ 被拒；成功 → 成功；其余（命令出错、权限名不认识等）→ 失败。只有「被拒」才该关开关。
     */
    static int grantOutcome(Result r) {
        if (r == null) return GRANT_FAILED;
        if (r.timedOut()) return GRANT_TIMED_OUT;
        String o = r.out;
        if (o.contains("SecurityException") || o.contains("Permission Denial") || o.contains("not allowed")) {
            return GRANT_REFUSED;
        }
        return succeeded(r) ? GRANT_OK : GRANT_FAILED;
    }

    /** {@code settings get} 的输出：键不存在打印 "null" → 返回 null；数字 → 原样；其他 → 抛异常（读不准）。 */
    static String parseTimeout(Result r) throws IOException {
        if (r == null || r.exit != 0) throw new IOException("settings get 失败（退出码 " + (r == null ? "?" : r.exit) + "）");
        String v = r.out.trim();
        if (v.equals("null")) return null;
        if (validTimeout(v)) return v;
        throw new IOException("settings get 输出看不懂");
    }

    // ---- 动作 ----

    public boolean setSecureSettingsGrant(boolean grant) throws IOException, InterruptedException {
        return grantSecureSettings(grant) == GRANT_OK;
    }

    /** 复检 F11：给 / 收回的结果分成成功、被系统拒绝、失败、超时，见 {@link #grantOutcome}。 */
    public int grantSecureSettings(boolean grant) throws IOException, InterruptedException {
        return grantOutcome(runner.run(grantArgv(packageName, grant)));
    }

    public boolean setIdleWhitelist(boolean add) throws IOException, InterruptedException {
        Result r = runner.run(idleArgv(packageName, add));
        // 已在 / 不在名单里时有的版本打印「Package … not in whitelist」并返回非 0，结果上和成功一样
        if (!add && r != null && !r.timedOut() && r.out.contains("not in")) return true;
        return succeeded(r);
    }

    /** 键不存在返回 null。读失败抛 IOException。 */
    public String getConnectionTimeout() throws IOException, InterruptedException {
        return parseTimeout(runner.run(getTimeoutArgv()));
    }

    /** 写（或 value 为 null 时删键），再读回核对。 */
    public boolean putConnectionTimeout(String value) throws IOException, InterruptedException {
        return String.valueOf(value).equals(putConnectionTimeoutReadback(value));
    }

    /** 保留 settings get 读到的数字原串或 "null"。命令失败时没有可信读数。 */
    public String putConnectionTimeoutReadback(String value) throws IOException, InterruptedException {
        if (value != null && !validTimeout(value)) throw new IllegalArgumentException("值只收数字");
        Result r = runner.run(putTimeoutArgv(value));
        if (r == null || r.exit != 0) return null;
        return String.valueOf(getConnectionTimeout());
    }

    /** #24：写 adb_wifi_enabled 再读回核对（被系统拨回、写入被拒都算失败；要不要「看 3 秒」由调用方决定）。 */
    public boolean setWirelessDebugging(boolean on) throws IOException, InterruptedException {
        Result r = runner.run(putWifiArgv(on));
        if (r == null || r.exit != 0) return false;
        Result back = runner.run(getWifiArgv());
        return back != null && back.exit == 0 && back.out.trim().equals(on ? "1" : "0");
    }

    // 无障碍（DAY-a11y-pairing，用户 12-20 选定「用时才打开」）
    public static final int A11Y_OK = 0;
    /** 写了读回不对（系统不让改这一项）。 */
    public static final int A11Y_REFUSED = 1;
    public static final int A11Y_FAILED = 2;

    /**
     * 把镜投<b>自己的</b>无障碍服务加进（true）/ 移出（false）系统的已开列表，别的服务原样保留，再读回核对。
     * 组件名按包名拼（{@link A11yList#component}），不收外面传进来的组件。加进时同时把总开关写成 1；移出后列表空了写 0。
     */
    public int setOwnAccessibility(boolean on) throws IOException, InterruptedException {
        String me = A11yList.component(packageName);
        Result cur = runner.run(getA11yArgv());
        if (cur == null || cur.exit != 0) return A11Y_FAILED;
        String now = cur.out.trim();
        if (A11yList.contains(now, me) == on) {
            if (on) runner.run(putA11yOnArgv(true));
            return A11Y_OK;
        }
        String next = on ? A11yList.with(now, me) : A11yList.without(now, me);
        Result put = runner.run(putA11yArgv(next));
        if (put == null || put.exit != 0 || put.timedOut()) return A11Y_FAILED;
        if (on || next.isEmpty()) runner.run(putA11yOnArgv(on));
        Result back = runner.run(getA11yArgv());
        if (back == null || back.exit != 0) return A11Y_FAILED;
        return A11yList.contains(back.out.trim(), me) == on ? A11Y_OK : A11Y_REFUSED;
    }

    /**
     * 真的去跑：ProcessBuilder，不经过 sh。集成检视 A10：同一个截止时间同时管「进程退出」和「读输出」——输出由另一个线程
     * 一直排空（只留前 8 KB），主线程只等进程；到点还没退出就强杀、关管道，返回 {@link Result#TIMED_OUT}。进程退出了但输出
     * 管道被它留下的子进程占着时，最多再等 {@link #DRAIN_GRACE_MS} 就带着已读到的输出返回。
     */
    public static final Runner PROCESS = argv -> run(argv, RUN_TIMEOUT_MS);

    /** 进程退出后等输出读完的上限。 */
    static final long DRAIN_GRACE_MS = 300;
    static final int OUTPUT_CAP = 8192;

    static Result run(List<String> argv, long timeoutMs) throws IOException, InterruptedException {
        Process p = new ProcessBuilder(Collections.unmodifiableList(argv)).redirectErrorStream(true).start();
        Drain drain = new Drain(p.getInputStream());
        Thread t = new Thread(drain, "镜投-助手命令输出");
        t.setDaemon(true);
        try {
            p.getOutputStream().close();
            t.start();
            if (!p.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
                p.destroyForcibly();
                closeQuietly(p.getInputStream());
                t.join(DRAIN_GRACE_MS);
                return new Result(Result.TIMED_OUT, drain.text());
            }
            t.join(DRAIN_GRACE_MS);
            if (t.isAlive()) closeQuietly(p.getInputStream());
            return new Result(p.exitValue(), drain.text());
        } finally {
            p.destroy();
        }
    }

    private static void closeQuietly(InputStream in) {
        try {
            in.close();
        } catch (IOException ignored) {
        }
    }

    /** 一直读到 EOF 或管道被关；只留前 {@link #OUTPUT_CAP} 字节。 */
    private static final class Drain implements Runnable {
        private final InputStream in;
        private final ByteArrayOutputStream bo = new ByteArrayOutputStream();

        Drain(InputStream in) {
            this.in = in;
        }

        @Override
        public void run() {
            byte[] buf = new byte[1024];
            try {
                int n;
                while ((n = in.read(buf)) > 0) {
                    synchronized (bo) {
                        if (bo.size() < OUTPUT_CAP) bo.write(buf, 0, Math.min(n, OUTPUT_CAP - bo.size()));
                    }
                }
            } catch (IOException ignored) {
                // 管道被关（超时）：已读到的照样返回
            }
        }

        String text() {
            synchronized (bo) {
                return new String(bo.toByteArray(), StandardCharsets.UTF_8);
            }
        }
    }
}
