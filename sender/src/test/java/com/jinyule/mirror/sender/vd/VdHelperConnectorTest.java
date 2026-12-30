package com.jinyule.mirror.sender.vd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.sender.adb.AdbConnectPort;
import com.jinyule.mirror.sender.adb.AdbConnectionException;
import com.jinyule.mirror.sender.adb.AdbKeyUnreadableException;
import com.jinyule.mirror.sender.vd.builtin.AdbdGate;
import com.jinyule.mirror.sender.vd.builtin.HelperRound;
import com.jinyule.mirror.sender.vd.builtin.HelperRound.Phase;
import com.jinyule.mirror.sender.vd.builtin.VdBuiltinSnapshot.FailCause;

import org.junit.After;
import org.junit.Test;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;

/**
 * 连接器状态机（#23、看门狗、常驻重新交接、闸门）：假 adbd / 假 Binder，真时钟、短时长（确认 60 毫秒、关流后 30 毫秒）。
 */
public class VdHelperConnectorTest {
    private static final long CONFIRM = 60;
    private static final long POST = 30;
    private static final long HANDOFF_WAIT = 300;

    // ---- 假的 ----

    private final class Env implements VdHelperConnector.Env {
        volatile boolean paired = true;
        volatile boolean foreground = true;
        volatile boolean mayResume;
        volatile long processAge = 60_000;
        final AtomicInteger forgets = new AtomicInteger();
        boolean forgetThrows;
        final AtomicLong elapsedOffset = new AtomicLong();

        @Override public boolean supported() { return true; }
        @Override public boolean paired() { return paired; }
        @Override public boolean foreground() { return foreground; }
        @Override public long elapsed() { return System.nanoTime() / 1_000_000 + elapsedOffset.get(); }
        @Override public long wall() { return System.currentTimeMillis(); }
        @Override public long processAge() { return processAge; }
        @Override public String launchCommand() { return "launch"; }
        final AtomicInteger nonces = new AtomicInteger();

        @Override
        public String issueNonce() {
            // 复检 M2：每次签发不同的口令（连接器只收这一代签发的那枚）
            return "nonce" + nonces.incrementAndGet();
        }
        @Override public boolean mayResume() { return mayResume; }
        @Override public void forgetNonces() {
            forgets.incrementAndGet();
            if (forgetThrows) throw new IllegalStateException();
        }
        @Override public boolean debuggable() { return true; }

        /** 默认已固定 peer-A（大多数用例不关心确认）；测确认的用例自己清掉。 */
        volatile String pinned = "peer-A";
        final java.util.List<String> cancelled = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Override public void cancelChallenge(String token) { cancelled.add(token); }
        /** 假 provider：这枚确认口令有没有被 shell 答上。 */
        volatile boolean answers = true;
        final AtomicInteger challenges = new AtomicInteger();
        volatile String lastToken;

        @Override public String pinnedPeer() { return pinned; }
        @Override public void pinPeer(String sha256) { pinned = sha256; }

        @Override
        public String issueChallenge() {
            challenges.incrementAndGet();
            lastToken = "tok" + challenges.get();
            return lastToken;
        }

        @Override public String challengeCommand(String token) { return "verify " + token; }

        @Override
        public boolean challengeAnswered(String token) {
            return answers && token.equals(lastToken) && verified.contains(token);
        }
    }

    /** 假 adbd 执行过的确认命令里带的口令。 */
    private final java.util.Set<String> verified = java.util.concurrent.ConcurrentHashMap.newKeySet();

    static final class Peer implements VdHelperConnector.Peer {
        volatile boolean alive = true;
        volatile Runnable death;
        volatile boolean destroyed;
        /** 连接器收下了它（盯死亡）。 */
        volatile boolean linked;
        Runnable beforeLink;
        Runnable afterLink;
        Runnable beforeDestroy;
        boolean ignoresDestroy;
        final AtomicInteger unlinks = new AtomicInteger();
        final AtomicInteger destroys = new AtomicInteger();

        @Override public boolean ping() { return alive; }

        @Override
        public boolean linkToDeath(Runnable onDeath) {
            if (beforeLink != null) beforeLink.run();
            synchronized (this) {
                if (!alive) return false;
                death = onDeath;
                linked = true;
            }
            if (afterLink != null) afterLink.run();
            return true;
        }

        @Override public synchronized void unlink() {
            death = null;
            unlinks.incrementAndGet();
        }

        @Override
        public void destroy() {
            destroys.incrementAndGet();
            if (beforeDestroy != null) beforeDestroy.run();
            if (ignoresDestroy) return;
            destroyed = true;
            kill();
        }

        @Override public IVdService service() { return null; }

        // 真 Binder 的死亡和通知可以分开。登记和死亡互斥，回调在锁外投递。
        synchronized Runnable die() {
            if (!alive) return null;
            alive = false;
            return death;
        }

        void kill() {
            Runnable d = die();
            if (d != null) d.run();
        }
    }

    /** 每次 launch 后怎么交接。 */
    interface OnLaunch {
        void launched(int n);
    }

    private final class Link implements VdHelperConnector.Link {
        volatile long closedAt = -1;
        String idOut = "2000";

        @Override
        public String run(String command, long timeoutMs) {
            runs.incrementAndGet();
            commands.add(command);
            // 冒充的对端（证书以 fake 开头）没法以 shell 身份回调 provider
            if (command.startsWith("verify ") && (key == null || !key.startsWith("fake"))) verified.add(command.substring(7));
            return "id -u".equals(command) ? idOut : "";
        }

        @Override
        public void launch(String command, byte[] stdinLine, long timeoutMs) throws java.io.IOException {
            launchTimeouts.add(timeoutMs);
            int n = launches.incrementAndGet();
            if (onLaunch != null) onLaunch.launched(n);
            if (launchBlocksUntilClosed) {
                // 模拟写口令卡住：等到连接被关（最多 timeoutMs）
                long end = System.nanoTime() / 1_000_000 + timeoutMs;
                synchronized (this) {
                    while (closedAt < 0) {
                        long left = end - System.nanoTime() / 1_000_000;
                        if (left <= 0) break;
                        try {
                            wait(left);
                        } catch (InterruptedException e) {
                            throw new java.io.InterruptedIOException();
                        }
                    }
                }
                throw new java.io.IOException(closedAt > 0 ? "连接已关" : "起助手超时");
            }
            if (launchThrows) throw new java.io.IOException("启动流出错");
        }

        @Override
        public void close() {
            synchronized (this) {
                if (closedAt < 0) closedAt = env.elapsed();
                notifyAll();
            }
        }

        @Override
        public AdbConnectPort.Source source() {
            return linkSource;
        }

        /** 这条连接的对端证书指纹（建连接时取 linkPeer，或候选脚本里给的）。 */
        String key = linkPeer;

        @Override
        public String peerKey() {
            return key;
        }
    }

    /** 一次 connect 里先后试的几个候选：前面的都失败（各自是一个异常），最后一个成功。 */
    static final class Candidates {
        final AdbConnectionException[] failures;

        Candidates(AdbConnectionException... failures) {
            this.failures = failures;
        }
    }

    private static AdbConnectionException ex(AdbConnectionException.Reason r) {
        return new AdbConnectionException(r, r.name());
    }

    /** 按真实连接的规矩调 guard：TCP 连上（非 CONNECT_FAILED）才问握手前复核，失败马上回报。 */
    private static void candidate(VdHelperConnector.Guard guard, int port, AdbConnectionException e)
            throws AdbConnectionException {
        if (e != null && e.reason == AdbConnectionException.Reason.CONNECT_FAILED) {
            guard.onFailure(port, AdbConnectPort.Source.MDNS, e);
            throw e;
        }
        guard.beforeHandshake(port, AdbConnectPort.Source.MDNS);
        if (e != null) {
            guard.onFailure(port, AdbConnectPort.Source.MDNS, e);
            throw e;
        }
    }

    private final Env env = new Env();
    private final AtomicInteger connects = new AtomicInteger();
    private final AtomicInteger launches = new AtomicInteger();
    private final AtomicInteger runs = new AtomicInteger();
    private final java.util.List<String> commands = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final Deque<Peer> nextPeers = new ArrayDeque<>();
    private final Deque<Object> connectScript = new ArrayDeque<>();
    private volatile OnLaunch onLaunch;
    /** 起助手时写口令卡住，直到连接被关（夜间复检 Major 1）。 */
    private volatile boolean launchBlocksUntilClosed;
    /** 起助手时启动流出错（夜间复检 Major 2）。 */
    private volatile boolean launchThrows;
    /** 每次实际开始握手之后（第几次）。 */
    private volatile java.util.function.IntConsumer onHandshake;
    private volatile Link lastLink;
    private volatile String rootOut = "2000";
    private volatile CountDownLatch connectGate;
    private volatile AdbConnectPort.Source linkSource = AdbConnectPort.Source.PROPERTY;
    private volatile String linkPeer = "peer-A";
    /** 一次 connect 里连得上的几个候选各自的对端证书（null = 只有一个，证书是 linkPeer）。 */
    private volatile java.util.List<String> identityScript;
    private final java.util.List<Integer> acceptedPorts = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** 实际开始了的握手次数（过了握手前复核的）。 */
    private final AtomicInteger handshakes = new AtomicInteger();
    /** 握手本身用多久（模拟慢握手）。 */
    private volatile long handshakeMs;
    /** 每次起助手拿到的启动流时限（复检 M1）。 */
    private final java.util.List<Long> launchTimeouts = new java.util.concurrent.CopyOnWriteArrayList<>();
    private final AtomicLong handoffAt = new AtomicLong(-1);
    private final AdbdGate gate = new AdbdGate();
    private final ReentrantLock lock = new ReentrantLock(true);
    private final HelperRound round = new HelperRound(CONFIRM, POST, new long[] {20, 20, 20, 20});
    private VdHelperConnector c;

    private VdHelperConnector connector() {
        if (c == null) {
            VdHelperConnector.Adbd adbd = guard -> {
                connects.incrementAndGet();
                CountDownLatch g = connectGate;
                if (g != null) g.await(5, TimeUnit.SECONDS);
                Object o;
                synchronized (connectScript) {
                    o = connectScript.poll();
                }
                // 脚本里的 Runnable：连接期间要发生的事（复检 F7），做完再取下一项
                if (o instanceof Runnable) {
                    ((Runnable) o).run();
                    synchronized (connectScript) {
                        o = connectScript.poll();
                    }
                }
                VdHelperConnector.Guard counting = new VdHelperConnector.Guard() {
                    @Override public long deadline() { return guard.deadline(); }
                    @Override public boolean later(int port) { return guard.later(port); }

                    @Override
                    public void beforeHandshake(int port, AdbConnectPort.Source source) throws AdbConnectionException {
                        guard.beforeHandshake(port, source);
                        int n = handshakes.incrementAndGet();
                        java.util.function.IntConsumer h = onHandshake;
                        if (h != null) h.accept(n);
                    }

                    @Override
                    public void onFailure(int port, AdbConnectPort.Source source, AdbConnectionException e) {
                        guard.onFailure(port, source, e);
                    }

                    @Override
                    public boolean accept(VdHelperConnector.Link link) throws AdbConnectionException, InterruptedException {
                        return guard.accept(link);
                    }
                };
                if (o instanceof AdbKeyUnreadableException) throw (AdbKeyUnreadableException) o;
                if (o instanceof AdbConnectionException) candidate(counting, 1, (AdbConnectionException) o);
                int port = 2;
                if (o instanceof Candidates) {
                    for (AdbConnectionException e : ((Candidates) o).failures) {
                        try {
                            candidate(counting, port++, e);
                        } catch (AdbConnectionException x) {
                            if (x.reason == AdbConnectionException.Reason.ABORTED) throw x;
                        }
                    }
                }
                // 连得上的候选：按 identityScript 依次给出对端证书，确认通过的那个就是结果（复检 F2）
                java.util.List<String> keys = identityScript != null ? identityScript : java.util.List.of(linkPeer);
                for (String key : keys) {
                    candidate(counting, port++, null);
                    long hs = handshakeMs;
                    if (hs > 0) Thread.sleep(hs);
                    Link l = new Link();
                    l.key = key;
                    l.idOut = rootOut;
                    lastLink = l;
                    if (counting.accept(l)) {
                        acceptedPorts.add(port - 1);
                        return l;
                    }
                }
                throw new AdbConnectionException(AdbConnectionException.Reason.PROTOCOL, "peer identity not confirmed");
            };
            VdHelperConnector.Peers peers = service -> {
                synchronized (nextPeers) {
                    Peer p = nextPeers.poll();
                    return p != null ? p : new Peer();
                }
            };
            c = new VdHelperConnector(env, adbd, peers, round, gate, lock, HANDOFF_WAIT, null);
        }
        return c;
    }

    @After
    public void tearDown() {
        if (c != null) c.stop();
    }

    private Peer queuePeer() {
        Peer p = new Peer();
        synchronized (nextPeers) {
            nextPeers.add(p);
        }
        return p;
    }

    /** 每次 launch 后在另一个线程交接一个新 Peer。 */
    private void handoffOnLaunch() {
        onLaunch = n -> {
            Peer p = queuePeer();
            new Thread(() -> {
                handoffAt.set(env.elapsed());
                connector().onHandoff(null, 1000 + n, 2000, false);
            }).start();
            assertTrue(p.alive);
        };
    }

    private static boolean waitFor(BooleanSupplier cond, long ms) throws InterruptedException {
        long end = System.nanoTime() + ms * 1_000_000;
        while (System.nanoTime() < end) {
            if (cond.getAsBoolean()) return true;
            Thread.sleep(5);
        }
        return cond.getAsBoolean();
    }

    private boolean phaseIs(Phase p, long ms) throws InterruptedException {
        return waitFor(() -> round.phase() == p, ms);
    }

    // ---- 测试 ----

    @Test
    public void successPathKeepsStreamOpenThroughConfirmWindow() throws Exception {
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertEquals(1, connects.get());
        assertEquals(1, launches.get());
        assertEquals(VdHelperConnector.State.READY, connector().state());
        assertEquals(1001, connector().helperPid());
        // M5：交接后流开着至少 CONFIRM，关流后再确认 POST 才就绪
        long closed = lastLink.closedAt;
        assertTrue(closed > 0);
        assertTrue("关流太早：" + (closed - handoffAt.get()), closed - handoffAt.get() >= CONFIRM - 5);
        assertTrue(round.readyAt() - closed >= POST - 5);
        assertTrue(gate.lastOkAt() > 0);
        // 就绪时再要求不重复起
        connector().request(true, true);
        Thread.sleep(50);
        assertEquals(1, connects.get());
    }

    @Test
    public void deathBeforeConfirmationIsStoppedAgainThenRetries() throws Exception {
        AtomicInteger n = new AtomicInteger();
        onLaunch = k -> {
            Peer p = queuePeer();
            new Thread(() -> {
                connector().onHandoff(null, 1000 + k, 2000, false);
                // 第一次：交接后 20 毫秒就死（流还开着）
                if (n.incrementAndGet() == 1) {
                    try {
                        Thread.sleep(20);
                    } catch (InterruptedException ignored) {
                    }
                    p.kill();
                }
            }).start();
        };
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertEquals(2, launches.get());
        assertEquals(2, round.attempt());
        assertEquals(FailCause.STOPPED_AGAIN, round.cause());
    }

    @Test
    public void deathRightAfterStreamCloseIsStoppedAgain() throws Exception {
        AtomicInteger n = new AtomicInteger();
        onLaunch = k -> {
            Peer p = queuePeer();
            new Thread(() -> {
                connector().onHandoff(null, 1000 + k, 2000, false);
                if (n.incrementAndGet() == 1) {
                    // 关流时被一起清掉（R1 的形态）
                    try {
                        waitFor(() -> lastLink.closedAt > 0, 2_000);
                    } catch (InterruptedException ignored) {
                    }
                    p.kill();
                }
            }).start();
        };
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertEquals(2, launches.get());
        assertEquals(FailCause.STOPPED_AGAIN, round.cause());
    }

    @Test
    public void noHandoffRetriesFiveTimesThenFails() throws Exception {
        connector().request(false, true);
        assertTrue(phaseIs(Phase.FAILED, 5 * HANDOFF_WAIT + 3_000));
        assertEquals(5, connects.get());
        assertEquals(5, launches.get());
        assertEquals(FailCause.NO_HANDOFF, round.cause());
        // 失败后非清除的请求不重来
        connector().request(false, false);
        Thread.sleep(50);
        assertEquals(5, connects.get());
    }

    @Test
    public void unpairedNeverHandshakes() throws Exception {
        env.paired = false;
        connector().request(true, true);
        assertTrue(phaseIs(Phase.FAILED, 1_000));
        assertEquals(FailCause.UNPAIRED, round.cause());
        assertEquals(0, connects.get());
        assertEquals(VdHelperConnector.Touch.SKIPPED, connector().touchAdbd());
        assertEquals(0, connects.get());
    }

    @Test
    public void backgroundWithoutWindowDefersInsteadOfConnecting() throws Exception {
        env.foreground = false;
        connector().request(false, false);
        assertTrue(waitFor(() -> connector().deferred(), 1_000));
        assertEquals(Phase.IDLE, round.phase());
        assertEquals(0, connects.get());
        assertEquals(VdHelperConnector.Touch.SKIPPED, connector().touchAdbd());
        // 有确定的窗口（开机广播）就能起
        handoffOnLaunch();
        connector().openWindow("开机恢复", env.elapsed() + 20_000);
        connector().request(false, false);
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertFalse(connector().deferred());
        assertEquals(1, connects.get());
    }

    /** 复检 F4：已确认过的 adbd（证书等于固定的指纹）用证书类告警明确拒绝，才算配对失效。 */
    @Test
    public void trustedExplicitRejectionIsRevokedWithoutRetry() throws Exception {
        connectScript.add(new AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED, "x", null, true, "peer-A"));
        connector().request(false, true);
        assertTrue(phaseIs(Phase.FAILED, 1_000));
        assertEquals(FailCause.REVOKED, round.cause());
        assertEquals(1, connects.get());
        assertEquals(1, gate.handshakeFailures());
    }

    /** 复检 F4：含糊的拒绝、证书没确认过的对端的拒绝，都不推出配对失效（不逼小白重新配对），按连不上重试。 */
    @Test
    public void untrustedOrVagueRejectionIsNotRevoked() throws Exception {
        connectScript.add(new AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED, "含糊", null, false, "peer-A"));
        connectScript.add(new AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED, "冒充", null, true, "fake-X"));
        connectScript.add(new AdbConnectionException(AdbConnectionException.Reason.UNAUTHORIZED, "无证书", null, true, null));
        handoffOnLaunch();
        connector().request(false, true);
        // 三次都按连不上结算（每次握手失败有退避：1 + 2 + 4 秒）
        assertTrue(phaseIs(Phase.READY, 12_000));
        assertEquals(4, connects.get());
        assertFalse(round.cause() == FailCause.REVOKED);
    }

    @Test
    public void handshakeFailureBacksOffBeforeNextHandshake() throws Exception {
        connectScript.add(new AdbConnectionException(AdbConnectionException.Reason.TLS_FAILED, "x"));
        handoffOnLaunch();
        long t0 = env.elapsed();
        connector().request(false, true);
        assertTrue(waitFor(() -> gate.handshakeFailures() == 1, 1_000));
        // 轮内退避只有 20 毫秒，但闸门要求至少隔 1 秒才再握手（R1b）
        Thread.sleep(400);
        assertEquals(1, connects.get());
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertEquals(2, connects.get());
        assertTrue(round.readyAt() - t0 >= 1_000);
        assertEquals(0, gate.handshakeFailures());
    }

    @Test
    public void portNotFoundDoesNotBackOffHandshake() throws Exception {
        connectScript.add(new AdbConnectionException(AdbConnectionException.Reason.CONNECT_FAILED, "x"));
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 1_000));
        assertEquals(2, connects.get());
        assertEquals(FailCause.CONNECT_FAILED, round.cause());
    }

    @Test
    public void keyTemporarilyUnreadableRetriesPermanentFails() throws Exception {
        connectScript.add(new AdbKeyUnreadableException("x", new RuntimeException(), true));
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 1_000));
        connector().stop();
        connectScript.add(new AdbKeyUnreadableException("x", new RuntimeException(), false));
        connector().request(true, true);
        assertTrue(phaseIs(Phase.FAILED, 1_000));
        assertEquals(FailCause.KEY_BAD, round.cause());
    }

    /** 接缝（WP-P1-int 检视修复合并；检视 A8）：ENG-B 的 forConnect 缺钥匙时抛的那种异常，连接器按 KEY_BAD 结算、不重试。 */
    @Test
    public void missingKeyFromIdentitySourceIsKeyBad() throws Exception {
        com.jinyule.mirror.sender.adb.AdbIdentitySource empty = new com.jinyule.mirror.sender.adb.AdbIdentitySource(
                new com.jinyule.mirror.sender.adb.AdbKeyStore() {
                    @Override public byte[] read() { return null; }
                    @Override public void write(byte[] pkcs8) { }
                    @Override public ClearResult clear() { return ClearResult.ABSENT; }
                }, "jingtou@test");
        AdbKeyUnreadableException missing = null;
        try {
            empty.forConnect();
        } catch (AdbKeyUnreadableException e) {
            missing = e;
        }
        assertNotNull(missing);
        assertTrue(missing.missing());
        connectScript.add(missing);
        connector().request(true, true);
        assertTrue(phaseIs(Phase.FAILED, 1_000));
        assertEquals(FailCause.KEY_BAD, round.cause());
        assertEquals(1, connects.get());
    }

    @Test
    public void rootAdbdIsUnsupported() throws Exception {
        rootOut = "0\n";
        connector().request(false, true);
        assertTrue(phaseIs(Phase.FAILED, 1_000));
        assertEquals(FailCause.UNSUPPORTED, round.cause());
        assertEquals(0, launches.get());
    }

    @Test
    public void residentHelperReHandoffIsAdoptedWithoutConnecting() throws Exception {
        Peer p = queuePeer();
        connector().onHandoff(null, 777, 2000, true);
        assertTrue(round.confirming());
        assertTrue(phaseIs(Phase.READY, 1_000));
        assertEquals(0, connects.get());
        assertEquals(777, connector().helperPid());
        assertTrue(p.alive);
    }

    @Test
    public void graceWindowWaitsForResumeHandoff() throws Exception {
        env.mayResume = true;
        env.processAge = 0;
        connector().request(false, false);
        Thread.sleep(50);
        assertEquals(0, connects.get());
        queuePeer();
        connector().onHandoff(null, 555, 2000, true);
        assertTrue(phaseIs(Phase.READY, 1_000));
        assertEquals(0, connects.get());
        assertEquals(555, connector().helperPid());
    }

    @Test
    public void handoffDuringConnectingIsClaimedWithoutLaunching() throws Exception {
        connectGate = new CountDownLatch(1);
        connector().request(false, true);
        assertTrue(waitFor(() -> connects.get() == 1, 1_000));
        assertEquals(Phase.CONNECTING, round.phase());
        queuePeer();
        connector().onHandoff(null, 888, 2000, true);
        // 还在 CONNECTING：留给正在跑的尝试认领
        assertEquals(Phase.CONNECTING, round.phase());
        connectGate.countDown();
        assertTrue(phaseIs(Phase.READY, 1_000));
        assertEquals(0, launches.get());
        assertEquals(888, connector().helperPid());
        assertTrue(lastLink.closedAt > 0);
    }

    @Test
    public void adoptedHelperThatDiesInForegroundStartsOwnRound() throws Exception {
        Peer p = queuePeer();
        p.alive = true;
        handoffOnLaunch();
        connector().onHandoff(null, 777, 2000, true);
        p.kill();
        // a1：前台时延时重启真的延时
        assertTrue(phaseIs(Phase.READY, HelperRound.WATCHDOG_DELAY_MS + 2_000));
        assertEquals(1, connects.get());
    }

    @Test
    public void lostDuringCastRestartsAtOnce() throws Exception {
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        connector().setInCast(true);
        env.foreground = false;
        Peer p = (Peer) peerOf(connector());
        p.kill();
        assertTrue(waitFor(() -> connects.get() == 2, 1_000));
        assertTrue(phaseIs(Phase.READY, 3_000));
    }

    /** DAY2 问题 D：投屏中就绪后丢了，新助手一交接就先给投屏暂用，确认窗口照常走完才 READY。 */
    @Test
    public void lostDuringCastHandsOverProvisionallyBeforeConfirmation() throws Exception {
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertFalse(connector().castHelper().provisional);
        connector().setInCast(true);
        ((Peer) peerOf(connector())).kill();
        assertTrue(waitFor(() -> connector().castHelper() != null && connector().castHelper().provisional, 1_000));
        VdHelperConnector.CastHelper h = connector().castHelper();
        assertTrue(round.confirming());
        assertFalse(connector().confirmed(h.generation));
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertFalse(connector().castHelper().provisional);
        assertEquals(h.generation, connector().castHelper().generation);
        assertTrue(connector().confirmed(h.generation));
        assertEquals(2, launches.get());
    }

    /** DAY2 问题 D：暂用的助手在确认窗口里又死了 → 撤掉暂用、照旧退避重试，重试的那次不再暂用，确认完才给。 */
    @Test
    public void provisionalHelperDyingInWindowRollsBackToConfirmedOnly() throws Exception {
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        connector().setInCast(true);
        ((Peer) peerOf(connector())).kill();
        assertTrue(waitFor(() -> connector().castHelper() != null && connector().castHelper().provisional, 1_000));
        int g = connector().castHelper().generation;
        ((Peer) peerOf(connector())).kill();
        assertNull("死了就撤掉暂用", connector().castHelper());
        assertFalse(connector().confirmed(g));
        assertEquals(FailCause.STOPPED_AGAIN, round.cause());
        // 重试的那次：交接后不暂用
        assertTrue(waitFor(() -> launches.get() == 3, 1_000));
        assertTrue(waitFor(round::confirming, 1_000));
        assertNull("回滚后回到原来的确认语义", connector().castHelper());
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertFalse(connector().castHelper().provisional);
        assertTrue(connector().confirmed(g));
    }

    /** 由测试线程明确放行，超时只用来报错，不能靠超时推进受测流程。 */
    private final class Barrier implements Runnable, AutoCloseable {
        final CountDownLatch entered = new CountDownLatch(1);
        final CountDownLatch resume = new CountDownLatch(1);

        @Override public void run() {
            assertFalse("连接器持锁时不能等登记或通知返回", Thread.holdsLock(c));
            entered.countDown();
            try {
                resume.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }

        void awaitEntry() throws InterruptedException {
            assertTrue(entered.await(1, TimeUnit.SECONDS));
        }

        @Override public void close() { resume.countDown(); }
    }

    /** 让投屏中的就绪助手死亡，下一次 launch 交接 queuePeer 预先放好的助手。 */
    private void loseReadyHelper() throws Exception {
        connector().setInCast(true);
        onLaunch = n -> connector().onHandoff(null, 1000 + n, 2000, false);
        ((Peer) peerOf(connector())).kill();
    }

    /** 独立验收交错：发布暂用的通知还没返回时，另一线程已取用它并收到死亡通知。 */
    @Test
    public void deathWhileHandoffListenerIsBlockedRollsBackBeforeListenerReturns() throws Exception {
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        Peer p = queuePeer();
        try (Barrier published = new Barrier(); Barrier retry = new Barrier()) {
            connector().addListener((state, detail) -> {
                if (state == VdHelperConnector.State.VERIFYING && round.phase() == Phase.HOLDING) {
                    (launches.get() == 2 ? published : retry).run();
                }
            });
            loseReadyHelper();
            published.awaitEntry();
            VdHelperConnector.CastHelper h = connector().castHelper();
            assertTrue(h.provisional);
            Runnable notification = p.die();
            assertNotNull("投屏拿到暂用助手之前必须已经登记死亡通知", notification);
            notification.run();
            assertNull("死亡回调返回就撤掉暂用", connector().castHelper());
            assertFalse(connector().confirmed(h.generation));
            assertEquals(FailCause.STOPPED_AGAIN, round.cause());
            assertEquals(Phase.RETRY_WAIT, round.phase());
            // 重试和交接通知共用单线程，必须先让通知返回。
            published.close();
            retry.awaitEntry();
            assertEquals(3, launches.get());
            assertNull("重试确认前不再暂用", connector().castHelper());
            notification.run(); // 同一代重试，旧助手的迟到回调不能结算新助手
            assertEquals(Phase.HOLDING, round.phase());
            retry.close();
            assertTrue(phaseIs(Phase.READY, 3_000));
            assertTrue(connector().confirmed(h.generation));
            assertFalse(connector().castHelper().provisional);
            assertEquals(1, p.unlinks.get());
        }
    }

    @Test
    public void pollingDuringRegistrationCannotSeeHelperAndFailedLinkRollsBack() throws Exception {
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        Peer p = queuePeer();
        try (Barrier registering = new Barrier()) {
            p.beforeLink = registering;
            loseReadyHelper();
            registering.awaitEntry();
            assertNull("不经过监听器直接轮询也不能提前拿到助手", connector().castHelper());
            assertEquals(Phase.HOLDING, round.phase());
            assertNull(p.die()); // 已死，登记返回 false，不会另发回调
        }
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertEquals(FailCause.STOPPED_AGAIN, round.cause());
        assertEquals(3, launches.get());
        assertFalse(p.linked);
        assertEquals(0, p.unlinks.get());
    }

    @Test
    public void deathInsideRegistrationNeverPublishesAndSettlesOnce() throws Exception {
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        Peer p = queuePeer();
        p.afterLink = p::kill;
        AtomicBoolean published = new AtomicBoolean();
        connector().addListener((state, detail) -> {
            VdHelperConnector.CastHelper h = connector().castHelper();
            if (h != null && h.provisional) published.set(true);
        });
        loseReadyHelper();
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertFalse(published.get());
        assertEquals(1, p.unlinks.get());
        assertNull(p.death);
        assertEquals(3, launches.get());
        assertEquals(2, round.attempt());
        assertEquals(FailCause.STOPPED_AGAIN, round.cause());
    }

    @Test
    public void repeatedStopSharesBlockedDestroyAndLateDeathCannotStopReplacement() throws Exception {
        try (Barrier destroying = new Barrier()) {
            Peer old = queuePeer();
            old.beforeDestroy = destroying;
            assertTrue(connector().onHandoff(null, 777, 2000, true));
            assertTrue(phaseIs(Phase.READY, 1_000));
            Runnable late = old.death;
            assertNotNull(late);
            VdHelperConnector.StopResult first = connector().stopAsync();
            destroying.awaitEntry();
            assertTrue(old.alive);
            assertEquals(VdHelperConnector.State.STOPPED, connector().state());
            assertEquals(first, connector().stopAsync());
            handoffOnLaunch();
            connector().request(false, true);
            assertTrue(phaseIs(Phase.READY, 3_000));
            Peer replacement = (Peer) peerOf(connector());
            destroying.close();
            assertTrue(first.awaitConfirmed());
            late.run();
            assertEquals(1, old.destroys.get());
            assertEquals(0, replacement.destroys.get());
            assertEquals(1001, connector().helperPid());
            assertEquals(0, round.shortLives());
            assertTrue(connector().stopAsync().awaitConfirmed());
            assertEquals(1, replacement.destroys.get());
        }
    }

    @Test
    public void failedNonceCleanupDoesNotSkipDestroyOrDisappearOnRepeatedStop() throws Exception {
        Peer p = queuePeer();
        assertTrue(connector().onHandoff(null, 777, 2000, true));
        assertTrue(phaseIs(Phase.READY, 1_000));
        env.forgetThrows = true;
        assertFalse(connector().stopAsync().awaitConfirmed());
        env.forgetThrows = false;
        assertFalse(connector().stopAsync().awaitConfirmed());
        assertEquals(1, p.destroys.get());
        assertFalse(p.alive);
    }

    @Test
    public void notificationFailureStillDispatchesDestroyOutsideLock() throws Exception {
        Peer p = queuePeer();
        assertTrue(connector().onHandoff(null, 777, 2000, true));
        assertTrue(phaseIs(Phase.READY, 1_000));
        VdHelperConnector.Listener broken = (state, detail) -> {
            if (state == VdHelperConnector.State.STOPPED) throw new IllegalStateException();
        };
        connector().addListener(broken);
        try {
            org.junit.Assert.assertThrows(IllegalStateException.class, connector()::stop);
        } finally {
            connector().removeListener(broken);
        }
        assertTrue(connector().stopAsync().awaitConfirmed());
        assertEquals(1, p.destroys.get());
        assertFalse(p.alive);
    }

    @Test
    public void acceptedButUnclaimedHelperAlsoNeedsExitConfirmation() throws Exception {
        try (Barrier launch = new Barrier()) {
            Peer p = queuePeer();
            p.ignoresDestroy = true; // 正常返回，但还活着
            onLaunch = n -> {
                assertTrue(connector().onHandoff(null, 777, 2000, false));
                launch.run();
            };
            connector().request(false, true);
            launch.awaitEntry();
            assertFalse(p.linked);
            assertFalse(connector().stopAsync().awaitConfirmed());
            assertFalse(connector().stopAsync().awaitConfirmed());
            assertEquals(2, p.destroys.get()); // 上一次已经回了未确认，再点要重试
        }
    }

    private Peer stopButStillAlive() throws Exception {
        Peer old = queuePeer();
        old.ignoresDestroy = true;
        assertTrue(connector().onHandoff(null, 777, 2000, true));
        assertTrue(phaseIs(Phase.READY, 1_000));
        assertFalse(connector().stopAsync().awaitConfirmed());
        assertTrue(old.alive);
        return old;
    }

    @Test public void auditRetryAfterLiveReply() throws Exception {
        Peer old = stopButStillAlive();
        old.kill();
        assertTrue(connector().stopAsync().awaitConfirmed());
        assertEquals(1, old.destroys.get());
    }

    @Test public void retryCanDestroyAndDuplicateWhileRetryingSharesCheck() throws Exception {
        Peer old = stopButStillAlive();
        try (Barrier retry = new Barrier()) {
            old.ignoresDestroy = false;
            old.beforeDestroy = retry;
            VdHelperConnector.StopResult batch = connector().stopAsync();
            retry.awaitEntry();
            assertEquals(batch, connector().stopAsync());
            retry.close();
            assertTrue(batch.awaitConfirmed());
            assertEquals(2, old.destroys.get());
        }
    }

    @Test public void auditEmptyPreparation() throws Exception {
        Peer old = stopButStillAlive();
        connectScript.add(new AdbKeyUnreadableException("test"));
        connector().request(true, true);
        assertTrue(phaseIs(Phase.FAILED, 5_000));
        assertFalse(connector().userStopped());
        assertFalse(connector().stopAsync().awaitConfirmed());
        assertTrue(old.alive);
    }

    @Test public void unpairChecksBothOldAndNewAndDropsOnlyConfirmedTargets() throws Exception {
        Peer old = stopButStillAlive();
        handoffOnLaunch();
        connector().request(true, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        Peer replacement = (Peer) peerOf(connector());
        assertFalse(connector().stopForUnpair().awaitConfirmed());
        assertTrue(old.alive);
        assertFalse(replacement.alive);
        old.kill();
        assertTrue(connector().stopForUnpair().awaitConfirmed());
        assertEquals(1, old.destroys.get());
        assertEquals(1, replacement.destroys.get());
    }

    @Test
    public void stopDuringRegistrationRetiresOnlyTheOldPeer() throws Exception {
        Peer old = queuePeer();
        try (Barrier registering = new Barrier()) {
            old.afterLink = registering;
            assertTrue(connector().onHandoff(null, 777, 2000, true));
            registering.awaitEntry();
            Runnable late = old.death;
            assertNotNull(late);
            connector().stop();
            connector().stop();
            assertEquals("登记还没返回，不能抢着注销", 0, old.unlinks.get());
            assertTrue(waitFor(() -> old.destroyed, 1_000));
            assertEquals(1, old.destroys.get());
            handoffOnLaunch();
            connector().request(false, true);
            assertTrue(phaseIs(Phase.READY, 3_000));
            registering.close();
            assertTrue(waitFor(() -> old.unlinks.get() == 1, 1_000));
            late.run();
            assertNull(old.death);
            assertEquals(1001, connector().helperPid());
            assertEquals(1, launches.get());
            assertEquals(0, round.shortLives());
        }
    }

    @Test
    public void adoptedRegistrationFailureUsesWatchdogWithoutOptimisticRestart() throws Exception {
        Peer p = queuePeer();
        p.alive = false;
        connector().setInCast(true);
        handoffOnLaunch();
        AtomicBoolean provisional = new AtomicBoolean();
        connector().addListener((state, detail) -> {
            VdHelperConnector.CastHelper h = connector().castHelper();
            if (h != null && h.provisional) provisional.set(true);
        });
        assertTrue(connector().onHandoff(null, 777, 2000, true));
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertFalse(provisional.get());
        assertEquals(1, launches.get());
        assertEquals(0, p.unlinks.get());
        assertEquals(0, round.shortLives());
    }

    @Test
    public void adoptedRegistrationExceptionDoesNotStrandConfirmation() throws Exception {
        env.foreground = false;
        Peer p = queuePeer();
        p.beforeLink = () -> { throw new IllegalStateException("登记失败"); };
        assertTrue(connector().onHandoff(null, 777, 2000, true));
        assertTrue(phaseIs(Phase.IDLE, 1_000));
        assertNull(connector().castHelper());
        assertEquals(FailCause.STOPPED_AGAIN, round.cause());
        assertEquals(0, connects.get());
        assertEquals(0, p.unlinks.get());
        assertTrue(waitFor(() -> p.destroyed, 1_000));
        assertEquals(1, p.destroys.get());
    }

    /**
     * DAY2 检视 Major 2：助手死亡时（锁外）onLost 还看到投屏中、算出立刻重启，执行前投屏停了（停止和死亡交错）→ 看门狗在锁里
     * 复核租约，不开乐观的一轮，按不在投屏的规则（这里镜投在前台：延时重启，起来后也不暂用）。修前这里会立刻重启、交接后暂用。
     */
    @Test
    public void castStoppedWhileDeathIsDecidedDoesNotRestartOptimistically() throws Exception {
        AtomicInteger lost = new AtomicInteger();
        connector().setEvents(new VdHelperConnector.Events() {
            @Override public void onChanged() { }
            @Override public void onAdbdConnected(long wallNow) { }

            @Override
            public HelperRound.AfterLost onLost(long upMs, int shortLives) {
                // 引擎读到的租约还 > 0；返回前投屏那边收尾、撤了租约
                connector().castLeaseReleased();
                lost.incrementAndGet();
                return HelperRound.AfterLost.RESTART_NOW;
            }
        });
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        connector().castLeaseAcquired();
        AtomicBoolean everProvisional = new AtomicBoolean();
        connector().addListener((state, detail) -> {
            VdHelperConnector.CastHelper h = connector().castHelper();
            if (h != null && h.provisional) everProvisional.set(true);
        });
        ((Peer) peerOf(connector())).kill();
        assertTrue(waitFor(() -> lost.get() == 1, 500));
        Thread.sleep(500);
        assertEquals("不立刻重启", 1, connects.get());
        assertEquals(Phase.IDLE, round.phase());
        assertNull(connector().castHelper());
        assertTrue(connector().describe().contains("投屏中：false"));
        // 前台：按不在投屏的看门狗规则延时重启，这一轮不乐观
        assertTrue(phaseIs(Phase.READY, HelperRound.WATCHDOG_DELAY_MS + 2_000));
        assertEquals(2, connects.get());
        assertFalse(connector().castHelper().provisional);
        assertFalse(everProvisional.get());
    }

    /** 同上，但死亡确实在停止之前（复核时租约还在）：照旧立刻重启并暂用。 */
    @Test
    public void deathBeforeCastStopStillRestartsOptimistically() throws Exception {
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        connector().castLeaseAcquired();
        connector().castLeaseAcquired();
        connector().castLeaseReleased();
        env.foreground = false;
        ((Peer) peerOf(connector())).kill();
        assertTrue(waitFor(() -> connector().castHelper() != null && connector().castHelper().provisional, 1_000));
        assertEquals(2, connects.get());
    }

    @Test
    public void firstPreparationIsNeverProvisional() throws Exception {
        handoffOnLaunch();
        connector().setInCast(true);
        connector().request(false, true);
        assertTrue(waitFor(round::confirming, 2_000));
        assertNull("首次准备照旧确认完才给", connector().castHelper());
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertNotNull(connector().castHelper());
    }

    @Test
    public void lostInBackgroundWaits() throws Exception {
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        env.foreground = false;
        ((Peer) peerOf(connector())).kill();
        assertTrue(phaseIs(Phase.IDLE, 500));
        Thread.sleep(HelperRound.WATCHDOG_DELAY_MS / 4);
        assertEquals(1, connects.get());
        assertNull(connector().service());
        assertEquals(-1, connector().helperPid());
        assertEquals(1, round.shortLives());
    }

    @Test
    public void lostInForegroundRestartsAfterDelayUntilTooManyShortLives() throws Exception {
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        ((Peer) peerOf(connector())).kill();
        assertTrue(phaseIs(Phase.IDLE, 500));
        Thread.sleep(HelperRound.WATCHDOG_DELAY_MS / 2);
        assertEquals(1, connects.get());
        assertTrue(phaseIs(Phase.READY, HelperRound.WATCHDOG_DELAY_MS + 2_000));
        assertEquals(2, connects.get());
    }

    @Test
    public void eventsDecideWatchdog() throws Exception {
        AtomicInteger lost = new AtomicInteger();
        connector().setEvents(new VdHelperConnector.Events() {
            @Override public void onChanged() { }
            @Override public void onAdbdConnected(long wallNow) { }

            @Override
            public HelperRound.AfterLost onLost(long upMs, int shortLives) {
                lost.incrementAndGet();
                return HelperRound.AfterLost.WAIT;
            }
        });
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        ((Peer) peerOf(connector())).kill();
        assertTrue(waitFor(() -> lost.get() == 1, 500));
        assertEquals(Phase.IDLE, round.phase());
    }

    @Test
    public void staleDeathFromOldGenerationIsIgnored() throws Exception {
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        Peer old = (Peer) peerOf(connector());
        Runnable oldDeath = old.death;
        // 旧助手在后台死了，看门狗等着；之后有助手来重新交接
        env.foreground = false;
        old.kill();
        assertTrue(phaseIs(Phase.IDLE, 500));
        queuePeer();
        assertTrue(connector().onHandoff(null, 999, 2000, true));
        assertTrue(phaseIs(Phase.READY, 1_000));
        // 旧的死亡通知晚到：不触发看门狗
        if (oldDeath != null) oldDeath.run();
        Thread.sleep(30);
        assertEquals(Phase.READY, round.phase());
        assertEquals(999, connector().helperPid());
    }

    @Test
    public void stopForgetsNoncesDestroysHelperAndBlocksAutomaticStarts() throws Exception {
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        Peer p = (Peer) peerOf(connector());
        connector().stop();
        assertEquals(1, env.forgets.get());
        assertTrue(waitFor(() -> p.destroyed, 1_000));
        assertEquals(VdHelperConnector.State.STOPPED, connector().state());
        connector().request(true, false);
        Thread.sleep(50);
        assertEquals(1, connects.get());
        // 停了以后来交接的助手被叫退出
        assertFalse(connector().onHandoff(null, 1234, 2000, true));
        assertFalse(connector().onHandoff(null, 1235, 2000, false));
        assertEquals(Phase.IDLE, round.phase());
        // 用户再要就起
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertFalse(connector().userStopped());
    }

    @Test
    public void debugReadOnlyAcceptsWhitelist() throws Exception {
        try {
            connector().debugRead("rm -rf /", 1_000);
            throw new AssertionError("不该放行");
        } catch (IOException expected) {
        }
        assertEquals(0, connects.get());
        connector().debugRead("id", 1_000);
        assertEquals(1, connects.get());
        assertTrue(lastLink.closedAt > 0);
    }

    @Test
    public void touchAdbdConnectsOnceAndCloses() throws Exception {
        assertEquals(VdHelperConnector.Touch.CONNECTED, connector().touchAdbd());
        assertEquals(1, connects.get());
        assertTrue(lastLink.closedAt > 0);
        assertEquals(0, launches.get());
    }

    // ---- 集成检视 A2：共用入口 ----

    /** 排队等握手锁期间别人握手失败了：拿到锁后复核，不立刻握手，等退避过了才握。 */
    @Test
    public void queuedAttemptRechecksBackoffAfterGettingLock() throws Exception {
        handoffOnLaunch();
        lock.lock();
        try {
            connector().request(false, true);
            assertTrue(waitFor(() -> lock.hasQueuedThreads(), 1_000));
            // 锁的持有者（比如一次配对）握手失败，设下退避
            gate.onHandshakeFailed(env.elapsed());
        } finally {
            lock.unlock();
        }
        Thread.sleep(300);
        assertEquals(0, handshakes.get());
        assertTrue(phaseIs(Phase.READY, 4_000));
        assertEquals(1, handshakes.get());
    }

    /**
     * 复检 F4：一次遍历里前面的候选握手失败，退避不拦后面的候选（每个端口最多握一次，只有一个是真的 adbd）；失败的端口
     * 记进闸门，连上之后清掉。
     */
    @Test
    public void handshakeFailureDoesNotBlockLaterCandidatesInSameTraversal() throws Exception {
        connectScript.add(new Candidates(ex(AdbConnectionException.Reason.TLS_FAILED),
                ex(AdbConnectionException.Reason.TLS_FAILED)));
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 2_000));
        assertEquals(1, connects.get());
        assertEquals(3, handshakes.get());
        assertEquals(java.util.List.of(4), acceptedPorts);
        // 连上了：计数和失败端口一起清
        assertEquals(0, gate.handshakeFailures());
        assertFalse(gate.recentlyFailed(2));
    }

    /** 复检 F4：下一次遍历开始时仍在退避里就等，不会在同一个坏端口上连着握。 */
    @Test
    public void failedTraversalStillBacksOffBeforeTheNextOne() throws Exception {
        connectScript.add(new AdbConnectionException(AdbConnectionException.Reason.TLS_FAILED, "x"));
        handoffOnLaunch();
        long t0 = env.elapsed();
        connector().request(false, true);
        assertTrue(waitFor(() -> gate.recentlyFailed(1), 1_000));
        assertTrue(phaseIs(Phase.READY, 4_000));
        assertTrue(env.elapsed() - t0 >= 1_000);
        assertEquals(2, connects.get());
    }

    /** 端口连不上不是握手：不记退避，后面的候选照常握手。 */
    @Test
    public void refusedCandidateDoesNotBackOff() throws Exception {
        connectScript.add(new Candidates(ex(AdbConnectionException.Reason.CONNECT_FAILED)));
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 2_000));
        assertEquals(1, connects.get());
        assertEquals(1, handshakes.get());
    }

    // ---- 集成检视 A3：独立、可撤销的绝对截止时间 ----

    @Test
    public void expiredTicketDefersWithoutHandshake() throws Exception {
        env.foreground = false;
        connector().openWindow("填码广播", env.elapsed() + AdbdGate.LAUNCH_NEED_MS - 1);
        connector().request(false, false);
        assertTrue(waitFor(() -> connector().deferred(), 1_000));
        assertEquals(0, connects.get());
    }

    @Test
    public void closingOneTicketKeepsTheOther() throws Exception {
        env.foreground = false;
        handoffOnLaunch();
        AdbdGate.Ticket a = connector().openWindow("续期任务", env.elapsed() + 30_000);
        connector().openWindow("开机恢复", env.elapsed() + 30_000);
        connector().closeWindow(a);
        connector().request(false, false);
        assertTrue(phaseIs(Phase.READY, 2_000));
    }

    @Test
    public void handoffAfterTwentyTwoSecondScanSurvivesBudgetCutoff() throws Exception {
        // 今晚热修 M1：二维码刚配好的那一轮按前台算——窗口快到期、启动后剩下的不够盯完确认，晚到的同代交接照样接住
        env.foreground = false;
        VdHelperConnector connector = connector();
        connector.openWindow("配对广播", env.elapsed() + 30_000);
        env.elapsedOffset.addAndGet(22_000);
        onLaunch = n -> env.elapsedOffset.addAndGet(3_750);
        connector.requestAfterQrPairing();

        assertTrue(waitFor(() -> round.phase() == Phase.WAITING_HANDOFF || connector.deferred(), 1_000));
        assertTrue(connector.budget() < AdbdGate.CONFIRM_NEED_MS);
        env.elapsedOffset.addAndGet(90);
        assertTrue("已经启动的助手仍可交接", connector.onHandoff(null, 1001, 2000, false));
        assertFalse("同一代只能交接一次", connector.onHandoff(null, 1002, 2000, false));
        assertTrue(phaseIs(Phase.READY, 1_000));
    }

    @Test
    public void sameCutoffOutsideQrPairingKeepsTheDeadline() throws Exception {
        // 复检 M1：不是二维码刚配好的那一轮（填码广播、续期等），同样的处境仍受截止时间约束：不收、推迟
        env.foreground = false;
        VdHelperConnector connector = connector();
        connector.openWindow("配对广播", env.elapsed() + 30_000);
        env.elapsedOffset.addAndGet(22_000);
        onLaunch = n -> env.elapsedOffset.addAndGet(3_750);
        connector.request(true, true);

        assertTrue(waitFor(connector::deferred, 2_000));
        env.elapsedOffset.addAndGet(90);
        assertFalse("推迟之后旧一代的交接不收", connector.onHandoff(null, 1001, 2000, false));
        assertEquals(Phase.IDLE, round.phase());
    }

    @Test
    public void qrPairingAfterTwentyTwoSecondsStartsWithoutBackgroundTicket() throws Exception {
        env.foreground = false;
        env.pinned = null;
        VdHelperConnector connector = connector();
        connector.openWindow("扫码前的窗口", env.elapsed() + 20_000);
        env.elapsedOffset.addAndGet(22_000);
        handoffOnLaunch();
        connector.requestAfterQrPairing();

        assertTrue(phaseIs(Phase.READY, 1_000));
        assertEquals(1, launches.get());
        assertEquals(1, env.challenges.get());
        assertEquals(0, connector.budget());
        assertEquals(VdHelperConnector.Touch.SKIPPED, connector.touchAdbd());
    }

    /** 已起的助手等到正常交接时限；凭据被撤销且到点没收到，记成推迟。 */
    @Test
    public void revokedTicketWhileWaitingForHandoffDefers() throws Exception {
        env.foreground = false;
        AdbdGate.Ticket t = connector().openWindow("开机恢复", env.elapsed() + 30_000);
        onLaunch = n -> new Thread(() -> {
            try {
                Thread.sleep(50);
            } catch (InterruptedException ignored) {
            }
            connector().closeWindow(t);
        }).start();
        connector().request(false, false);
        assertTrue(waitFor(() -> connector().deferred(), 1_000));
        assertEquals(1, launches.get());
        assertEquals(Phase.IDLE, round.phase());
        assertFalse(round.cause() == FailCause.NO_HANDOFF);
    }

    /** 等锁 / 找端口拖到剩余时间不够：握手前复核拦下，不握手，推迟。 */
    @Test
    public void budgetRunsOutBeforeHandshake() throws Exception {
        env.foreground = false;
        connectGate = new CountDownLatch(1);
        connector().openWindow("填码广播", env.elapsed() + AdbdGate.LAUNCH_NEED_MS + 400);
        connector().request(false, false);
        assertTrue(waitFor(() -> connects.get() == 1, 1_000));
        Thread.sleep(800);
        connectGate.countDown();
        assertTrue(waitFor(() -> connector().deferred(), 1_000));
        assertEquals(0, handshakes.get());
        assertEquals(0, launches.get());
    }

    /** 握手很慢，连上后剩余时间已不够盯完确认：不起助手，推迟。 */
    @Test
    public void notEnoughBudgetAfterConnectDoesNotLaunch() throws Exception {
        env.foreground = false;
        handshakeMs = AdbdGate.LAUNCH_NEED_MS - AdbdGate.CONFIRM_NEED_MS + 600;
        connector().openWindow("填码广播", env.elapsed() + AdbdGate.LAUNCH_NEED_MS + 400);
        connector().request(false, false);
        assertTrue(waitFor(() -> connector().deferred(), 4_000));
        assertEquals(1, handshakes.get());
        assertEquals(0, launches.get());
        // 推迟先发布、关流在外层 finally 里（复检报告里的偶发失败）：等它关上
        assertTrue(waitFor(() -> lastLink.closedAt > 0, 1_000));
    }

    @Test
    public void touchSkipsWhileRoundIsPreparing() throws Exception {
        connectGate = new CountDownLatch(1);
        connector().request(false, true);
        assertTrue(waitFor(() -> connects.get() == 1, 1_000));
        // 复检 m3：因为正在起助手才没连的，单独一种结果
        assertEquals(VdHelperConnector.Touch.PREPARING, connector().touchAdbd());
        connectGate.countDown();
    }

    @Test
    public void eachNewRoundTakesAFreshStartTime() throws Exception {
        // 复检 M7：每开一轮都记下新的开始时刻（快照的 roundStartedAt）
        connectGate = new CountDownLatch(1);
        long t0 = env.elapsed();
        connector().request(false, true);
        long t1 = env.elapsed();
        assertTrue(waitFor(() -> connects.get() == 1, 1_000));
        long first = connector().round().startedAt();
        assertTrue(first >= t0 && first <= t1);
        connector().stop();
        assertEquals(0, connector().round().startedAt());
        connectGate.countDown();
        Thread.sleep(5);
        connectGate = new CountDownLatch(1);
        long t2 = env.elapsed();
        connector().request(false, true);
        assertTrue(connector().round().startedAt() >= t2);
        assertTrue(connector().round().startedAt() > first);
        connectGate.countDown();
    }

    @Test
    public void touchFailureIsReportedAsFailed() throws Exception {
        connectScript.add(ex(AdbConnectionException.Reason.TLS_FAILED));
        assertEquals(VdHelperConnector.Touch.FAILED, connector().touchAdbd());
        assertEquals(1, gate.handshakeFailures());
        // 退避中：不去连
        assertEquals(VdHelperConnector.Touch.SKIPPED, connector().touchAdbd());
        assertEquals(1, connects.get());
    }


    // ---- 集成检视 A1：确认对端是本机 adbd ----

    private final AtomicInteger adbdConnected = new AtomicInteger();

    private void countConnected() {
        connector().setEvents(new VdHelperConnector.Events() {
            @Override public void onChanged() { }
            @Override public void onAdbdConnected(long wallNow) { adbdConnected.incrementAndGet(); }

            @Override
            public HelperRound.AfterLost onLost(long upMs, int shortLives) {
                return HelperRound.afterLost(false, env.foreground, shortLives);
            }
        });
    }

    /** 复检 F1：端口来自系统属性也只用来找端口；第一次仍要确认对端，答上了才固定证书。 */
    @Test
    public void propertyPortIsStillConfirmedTheFirstTime() throws Exception {
        env.pinned = null;
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertEquals(1, env.challenges.get());
        assertEquals("verify tok1", commands.get(0));
        assertEquals("peer-A", env.pinned);
    }

    /** 复检 F1：系统属性来的端口证书变了，不能直接覆盖固定的指纹；没确认就不交口令。 */
    @Test
    public void propertyPortWithChangedCertificateDoesNotOverwritePin() throws Exception {
        env.pinned = "peer-old";
        env.answers = false;
        assertEquals(VdHelperConnector.Touch.FAILED, connector().touchAdbd());
        assertEquals("peer-old", env.pinned);
        assertEquals(1, env.challenges.get());
    }

    /**
     * 复检 F2：第一个连得上的候选通不过身份确认，接着试后面的候选；确认通过之后才算连上（清零握手计数、记最近连上）。
     * 复检 F3：两枚确认口令都在用完后作废。
     */
    @Test
    public void failedIdentityMovesOnToTheNextCandidate() throws Exception {
        env.pinned = null;
        identityScript = java.util.List.of("fake-1", "peer-A");
        gate.onHandshakeFailed(env.elapsed() - 60_000);
        countConnected();
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertEquals(1, connects.get());
        assertEquals(java.util.List.of(3), acceptedPorts);
        assertEquals(2, env.challenges.get());
        assertEquals(java.util.List.of("tok1", "tok2"), env.cancelled);
        assertEquals("peer-A", env.pinned);
        assertEquals(1, adbdConnected.get());
        assertEquals(0, gate.handshakeFailures());
    }

    /** 复检 F2：所有候选都通不过身份确认时，握手计数不清零、不记最近连上。 */
    @Test
    public void noConfirmedCandidateKeepsFailureCount() throws Exception {
        env.pinned = null;
        identityScript = java.util.List.of("fake-1", "fake-2");
        gate.onHandshakeFailed(env.elapsed() - 60_000);
        countConnected();
        assertEquals(VdHelperConnector.Touch.FAILED, connector().touchAdbd());
        assertEquals(1, gate.handshakeFailures());
        assertEquals(0, adbdConnected.get());
        assertNull(env.pinned);
    }

    @Test
    public void untrustedPortIsChallengedBeforeLaunchThenPinned() throws Exception {
        env.pinned = null;
        linkSource = AdbConnectPort.Source.MDNS;
        countConnected();
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertEquals(1, env.challenges.get());
        assertEquals("peer-A", env.pinned);
        // 确认命令在交口令、起助手之前
        assertEquals("verify tok1", commands.get(0));
        assertEquals(1, adbdConnected.get());
        // 下一次：证书认得，不再确认
        connector().stop();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertEquals(1, env.challenges.get());
    }

    @Test
    public void unansweredChallengeNeverGetsTheNonce() throws Exception {
        env.pinned = null;
        linkSource = AdbConnectPort.Source.CACHE;
        env.answers = false;
        countConnected();
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.FAILED, 15_000));
        assertEquals(FailCause.CONNECT_FAILED, round.cause());
        assertEquals(0, launches.get());
        assertEquals(0, env.nonces.get());
        assertNull(env.pinned);
        assertEquals(0, adbdConnected.get());
        assertTrue(env.challenges.get() >= 1);
    }

    @Test
    public void changedCertificateOnUntrustedPortIsChallengedAgain() throws Exception {
        linkSource = AdbConnectPort.Source.MANUAL;
        env.pinned = "peer-old";
        env.answers = false;
        countConnected();
        assertEquals(VdHelperConnector.Touch.FAILED, connector().touchAdbd());
        assertEquals(1, env.challenges.get());
        assertEquals("peer-old", env.pinned);
        assertEquals(0, adbdConnected.get());
        assertTrue(lastLink.closedAt > 0);
        // 答上了就换成新证书、算续上
        env.answers = true;
        assertEquals(VdHelperConnector.Touch.CONNECTED, connector().touchAdbd());
        assertEquals("peer-A", env.pinned);
        assertEquals(1, adbdConnected.get());
    }

    @Test
    public void debugReadRefusesUnconfirmedPeer() throws Exception {
        env.pinned = null;
        linkSource = AdbConnectPort.Source.MDNS;
        env.answers = false;
        try {
            connector().debugRead("id", 1_000);
            throw new AssertionError("不该放行");
        } catch (IOException expected) {
        }
        assertFalse(commands.contains("id"));
    }

    // ---- 集成检视 A4：重新交接与尝试的竞态 ----

    /** 连 adbd 时助手来重新交接，接着这次连接失败：认领交接，不记失败。 */
    @Test
    public void resumeDuringConnectThenConnectFailureIsClaimedNotFailed() throws Exception {
        connectGate = new CountDownLatch(1);
        connectScript.add(ex(AdbConnectionException.Reason.TLS_FAILED));
        connector().request(false, true);
        assertTrue(waitFor(() -> connects.get() == 1, 1_000));
        queuePeer();
        assertTrue(connector().onHandoff(null, 888, 2000, true));
        connectGate.countDown();
        assertTrue(phaseIs(Phase.READY, 1_000));
        assertEquals(888, connector().helperPid());
        assertEquals(1, connects.get());
        assertEquals(0, launches.get());
    }

    /** 等交接时助手来重新交接：认领它；之后这次启动的助手拿启动口令来交接，不收（两个助手只留一个）。 */
    @Test
    public void resumeWhileWaitingIsClaimedAndLateLaunchHandoffIsRefused() throws Exception {
        AtomicInteger lateResult = new AtomicInteger(-1);
        onLaunch = n -> {
            queuePeer();
            new Thread(() -> {
                connector().onHandoff(null, 901, 2000, true);
                try {
                    waitFor(() -> round.phase() == Phase.READY, 2_000);
                } catch (InterruptedException ignored) {
                }
                lateResult.set(connector().onHandoff(null, 902, 2000, false) ? 1 : 0);
            }).start();
        };
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertTrue(waitFor(() -> lateResult.get() >= 0, 2_000));
        assertEquals(0, lateResult.get());
        assertEquals(901, connector().helperPid());
        assertEquals(1, launches.get());
    }

    /** 当前助手自己又来一次（它以为镜投重启了）：回成功，什么都不换。 */
    @Test
    public void sameHelperResumingAgainIsAcceptedWithoutChange() throws Exception {
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        Object p = peerOf(connector());
        assertTrue(connector().onHandoff(null, 1001, 2000, true));
        assertFalse(connector().onHandoff(null, 1002, 2000, true));
        assertEquals(Phase.READY, round.phase());
        assertTrue(p == peerOf(connector()));
    }

    /** 旧一代的重试等待不能在停止、重新开始后取消新一轮。 */
    @Test
    public void staleRetryCannotCancelNewRound() throws Exception {
        connectScript.add(ex(AdbConnectionException.Reason.CONNECT_FAILED));
        connectGate = new CountDownLatch(1);
        connector().request(false, true);
        assertTrue(waitFor(() -> connects.get() == 1, 1_000));
        connector().stop();
        connectGate.countDown();
        connectGate = null;
        Thread.sleep(50);
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        Thread.sleep(100);
        assertEquals(Phase.READY, round.phase());
        assertEquals(1, launches.get());
    }

    // ---- 集成检视 A6：停止之后不发口令、不收交接 ----

    @Test
    public void stopDuringConnectIssuesNoNonceAndLaunchesNothing() throws Exception {
        connectGate = new CountDownLatch(1);
        connector().request(false, true);
        assertTrue(waitFor(() -> connects.get() == 1, 1_000));
        connector().stop();
        connectGate.countDown();
        Thread.sleep(200);
        assertEquals(0, env.nonces.get());
        assertEquals(0, launches.get());
        assertTrue(lastLink == null || lastLink.closedAt > 0);
        assertEquals(VdHelperConnector.State.STOPPED, connector().state());
    }

    // ---- 集成检视 a1：看门狗到点复核 ----

    @Test
    public void delayedRestartIsSkippedIfBackgroundAtFireTime() throws Exception {
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        ((Peer) peerOf(connector())).kill();
        assertTrue(phaseIs(Phase.IDLE, 500));
        env.foreground = false;
        Thread.sleep(HelperRound.WATCHDOG_DELAY_MS + 500);
        assertEquals(1, connects.get());
        assertEquals(Phase.IDLE, round.phase());
    }

    @Test
    public void delayedRestartIsSkippedIfGenerationChanged() throws Exception {
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        ((Peer) peerOf(connector())).kill();
        assertTrue(phaseIs(Phase.IDLE, 500));
        // 到点前助手自己回来了（换代）
        queuePeer();
        assertTrue(connector().onHandoff(null, 4242, 2000, true));
        assertTrue(phaseIs(Phase.READY, 1_000));
        Thread.sleep(HelperRound.WATCHDOG_DELAY_MS + 500);
        assertEquals(1, connects.get());
        assertEquals(4242, connector().helperPid());
    }

    /** 读当前 peer（只给测试用的反射，免得为测试加公开方法）。 */
    private static Object peerOf(VdHelperConnector c) throws Exception {
        java.lang.reflect.Field f = VdHelperConnector.class.getDeclaredField("peer");
        f.setAccessible(true);
        synchronized (c) {
            return f.get(c);
        }
    }

    // ---- 复检 F7 ----

    /** 旧死亡事件在锁外算 onLost 时，正常调用已经开了新一轮：旧事件的「稍后重启」不能取消新一轮。 */
    @Test
    public void oldDeathEventDoesNotCancelTheNewRound() throws Exception {
        AtomicInteger lost = new AtomicInteger();
        CountDownLatch busy = new CountDownLatch(1);
        connector().setEvents(new VdHelperConnector.Events() {
            @Override public void onChanged() { }
            @Override public void onAdbdConnected(long wallNow) { }

            @Override
            public HelperRound.AfterLost onLost(long upMs, int shortLives) {
                // 让连接线程先忙着，新一轮的任务排在后面还没开始跑（这时被取消就永远不跑了）
                busyWorker(busy);
                // 锁外：这时用户点了投屏，开了新一轮
                connector().request(false, true);
                lost.incrementAndGet();
                return HelperRound.AfterLost.RESTART_LATER;
            }
        });
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        ((Peer) peerOf(connector())).kill();
        assertTrue(waitFor(() -> lost.get() == 1, 1_000));
        Thread.sleep(50);
        busy.countDown();
        // 新一轮照常走到就绪，不会卡在 CONNECTING
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertEquals(2, launches.get());
    }

    /** 往连接器的单线程连接执行器里塞一个等 latch 的任务（测试用反射，制造「新任务已排队还没开始」）。 */
    private void busyWorker(CountDownLatch latch) {
        try {
            java.lang.reflect.Field f = VdHelperConnector.class.getDeclaredField("worker");
            f.setAccessible(true);
            ((java.util.concurrent.ExecutorService) f.get(connector())).submit(() -> {
                try {
                    latch.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException ignored) {
                }
            });
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }

    /** 最后一个检查点之后、推迟之前到的 resume 交接：推迟时认领它，不留无主的待认领。 */
    @Test
    public void resumeJustBeforeDeferIsClaimed() throws Exception {
        connectScript.add((Runnable) () -> {
            queuePeer();
            assertTrue(connector().onHandoff(null, 931, 2000, true));
            // 同时镜投到了后台、没有窗口：这一轮要推迟
            env.foreground = false;
        });
        connectScript.add(ex(AdbConnectionException.Reason.ABORTED));
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertEquals(931, connector().helperPid());
        assertFalse(connector().deferred());
        assertEquals(0, launches.get());
    }

    /** 同一代先收了 resume 交接：之后新起的助手的启动口令交接不收（两次交接只成一个）。 */
    @Test
    public void launchHandoffIsRefusedOnceTheGenerationHasAResume() throws Exception {
        AtomicInteger launchAccepted = new AtomicInteger(-1);
        onLaunch = n -> {
            queuePeer();
            new Thread(() -> {
                connector().onHandoff(null, 941, 2000, true);
                launchAccepted.set(connector().onHandoff(null, 942, 2000, false) ? 1 : 0);
            }).start();
        };
        connector().request(false, true);
        assertTrue(waitFor(() -> launchAccepted.get() >= 0, 3_000));
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertEquals(0, launchAccepted.get());
        assertEquals(941, connector().helperPid());
    }

    /** 反过来：这一代新起的助手已经交接成功，旧助手的 resume 不收。 */
    @Test
    public void resumeIsRefusedOnceTheGenerationHasALaunchHandoff() throws Exception {
        AtomicInteger resumeAccepted = new AtomicInteger(-1);
        onLaunch = n -> {
            queuePeer();
            new Thread(() -> {
                connector().onHandoff(null, 952, 2000, false);
                resumeAccepted.set(connector().onHandoff(null, 951, 2000, true) ? 1 : 0);
            }).start();
        };
        connector().request(false, true);
        assertTrue(waitFor(() -> resumeAccepted.get() >= 0, 3_000));
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertEquals(0, resumeAccepted.get());
        assertEquals(952, connector().helperPid());
    }

    /** 走查追加 F1：以前存的整证书指纹对不上新的公钥指纹：照常确认一次，改存公钥指纹，下一次直接认。 */
    @Test
    public void oldWholeCertificatePinMigratesAfterOneConfirmation() throws Exception {
        env.pinned = "old-whole-cert-sha256";
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertEquals(1, env.challenges.get());
        assertEquals("peer-A", env.pinned);
        connector().stop();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        // 第二次不再确认
        assertEquals(1, env.challenges.get());
    }

    // ---- 复检 M2 ----

    /** 旧一代的启动口令交接迟到（那一代已经停了），新一代正在等交接：不收。新一代自己的口令照收。 */
    @Test
    public void lateLaunchHandoffWithAnOldGenerationsNonceIsRefused() throws Exception {
        AtomicInteger staleResult = new AtomicInteger(-1);
        java.util.concurrent.atomic.AtomicReference<String> first = new java.util.concurrent.atomic.AtomicReference<>();
        onLaunch = n -> {
            if (n == 1) {
                // 第一代：记下它的口令，然后这一轮被停掉
                first.set("nonce" + env.nonces.get());
                new Thread(() -> connector().stop()).start();
                return;
            }
            queuePeer();
            new Thread(() -> {
                // 第一代的助手这才到：带的是旧口令
                staleResult.set(connector().onHandoff(null, 961, 2000, false, first.get(), () -> "r") ? 1 : 0);
                connector().onHandoff(null, 962, 2000, false, "nonce" + env.nonces.get(), () -> "r");
            }).start();
        };
        connector().request(false, true);
        assertTrue(waitFor(() -> connector().userStopped(), 2_000));
        assertTrue(waitFor(() -> round.phase() == Phase.IDLE, 2_000));
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        assertEquals(0, staleResult.get());
        assertEquals(962, connector().helperPid());
    }

    /** 口令在连接器决定收下时才用掉；用不掉（已失效）就不收，状态也不改。 */
    @Test
    public void handoffIsNotTakenWhenItsNonceCannotBeConsumed() throws Exception {
        AtomicInteger result = new AtomicInteger(-1);
        AtomicInteger consumed = new AtomicInteger();
        onLaunch = n -> {
            queuePeer();
            new Thread(() -> {
                String mine = "nonce" + env.nonces.get();
                result.set(connector().onHandoff(null, 971, 2000, false, mine, () -> {
                    consumed.incrementAndGet();
                    return null;
                }) ? 1 : 0);
            }).start();
        };
        connector().request(false, true);
        assertTrue(waitFor(() -> result.get() >= 0, 3_000));
        assertEquals(0, result.get());
        assertEquals(1, consumed.get());
        // 这一代没收到交接：到时按没交接结算，不会把 971 当成助手
        assertTrue(waitFor(() -> round.phase() != Phase.WAITING_HANDOFF && round.phase() != Phase.LAUNCHING, 3_000));
        assertTrue(connector().helperPid() != 971);
    }

    /** 不收的交接不调 consume（不轮换口令，已在跑的助手的 resume 口令保留）。 */
    @Test
    public void refusedHandoffNeverConsumesTheNonce() throws Exception {
        handoffOnLaunch();
        connector().request(false, true);
        assertTrue(phaseIs(Phase.READY, 3_000));
        AtomicInteger consumed = new AtomicInteger();
        // 已有助手就绪时别的助手来重新交接：不收，也不动口令
        assertFalse(connector().onHandoff(null, 981, 2000, true, "r-old", () -> {
            consumed.incrementAndGet();
            return "r-new";
        }));
        assertEquals(0, consumed.get());
    }

    // ---- 复检 M1：截止时间贯穿启动流和确认 ----

    /** 启动流的时限按剩余时间收紧，不是固定 5 秒。 */
    @Test
    public void launchStreamTimeoutFollowsTheDeadline() throws Exception {
        env.foreground = false;
        handshakeMs = 1_300;
        handoffOnLaunch();
        long until = env.elapsed() + AdbdGate.LAUNCH_NEED_MS + 100;
        connector().openWindow("开机恢复", until);
        connector().request(false, false);
        assertTrue(waitFor(() -> launches.get() == 1, 4_000));
        long t = launchTimeouts.get(0);
        assertTrue("启动流时限 " + t, t < VdHelperConnector.LAUNCH_IO_MS);
        assertTrue(t > 0 && t <= until - (env.elapsed() - 1_000));
    }

    /**
     * 交接到的时候凭据已被撤销（夜间复检 Major 2）：在收下的判定那里就不收——不回成功、不用掉口令（不换发 resume），
     * 助手收到拒绝自己退出；这一轮推迟，不进入确认。
     */
    @Test
    public void handoffAfterWindowRevokedIsNotConfirmed() throws Exception {
        env.foreground = false;
        AdbdGate.Ticket[] t = new AdbdGate.Ticket[1];
        AtomicInteger result = new AtomicInteger(-1);
        AtomicInteger consumed = new AtomicInteger();
        Peer[] launched = new Peer[1];
        // 停在 LAUNCHING（起助手的线程还在 launch 里）：撤掉最后一张票，本来就在启动的助手随即交接
        onLaunch = n -> {
            launched[0] = queuePeer();
            connector().closeWindow(t[0]);
            String mine = "nonce" + env.nonces.get();
            result.set(connector().onHandoff(null, 1100 + n, 2000, false, mine, () -> {
                consumed.incrementAndGet();
                return "next";
            }) ? 1 : 0);
        };
        t[0] = connector().openWindow("续期任务", env.elapsed() + 20_000);
        connector().request(false, false);
        assertTrue(waitFor(() -> result.get() >= 0, 3_000));
        assertEquals("撤票之后到的交接不回成功", 0, result.get());
        assertEquals("不用掉口令、不换发 resume", 0, consumed.get());
        assertTrue(waitFor(() -> connector().deferred(), 3_000));
        assertTrue(round.phase() != Phase.READY);
        assertFalse(launched[0].linked);
    }

    /** 同样撤了票，二维码刚配好的那一轮按前台算：晚到的同代交接照样接住（今晚热修 M1）。 */
    @Test
    public void qrRoundStillTakesTheHandoffAfterTheWindowIsRevoked() throws Exception {
        env.foreground = false;
        AdbdGate.Ticket[] t = new AdbdGate.Ticket[1];
        AtomicInteger result = new AtomicInteger(-1);
        onLaunch = n -> {
            queuePeer();
            connector().closeWindow(t[0]);
            result.set(connector().onHandoff(null, 1150 + n, 2000, false) ? 1 : 0);
        };
        t[0] = connector().openWindow("配对广播", env.elapsed() + 20_000);
        connector().requestAfterQrPairing();
        assertTrue(waitFor(() -> result.get() >= 0, 3_000));
        assertEquals(1, result.get());
        assertTrue(phaseIs(Phase.READY, 2_000));
    }

    /** 已回成功、还没认领的新助手，这一次随后失败（启动流出错）：叫它退出，不只是丢掉引用（夜间复检 Major 2）。 */
    @Test
    public void failedLaunchDestroysTheUnclaimedHandoff() throws Exception {
        Peer[] launched = new Peer[1];
        launchThrows = true;
        onLaunch = n -> {
            launched[0] = queuePeer();
            assertTrue(connector().onHandoff(null, 1180 + n, 2000, false));
        };
        connector().request(false, true);
        assertTrue(waitFor(() -> launched[0] != null && launched[0].destroyed, 3_000));
        assertTrue(connector().helperPid() != 1181);
    }

    /** 正在开启动流时撤票、剩下的不够：当场关流，不等启动时定的计时器；这一轮推迟（夜间复检 Major 1）。 */
    @Test
    public void revokeDuringLaunchClosesTheStreamAtOnce() throws Exception {
        env.foreground = false;
        AdbdGate.Ticket[] t = new AdbdGate.Ticket[1];
        launchBlocksUntilClosed = true;
        onLaunch = n -> new Thread(() -> {
            try {
                Thread.sleep(50);
            } catch (InterruptedException ignored) {
            }
            connector().closeWindow(t[0]);
        }).start();
        t[0] = connector().openWindow("续期任务", env.elapsed() + 20_000);
        connector().request(false, false);
        assertTrue(waitFor(() -> connector().deferred(), 1_500));
        assertTrue(lastLink.closedAt > 0);
        assertFalse(round.cause() == FailCause.OTHER);
    }

    /** 排握手锁时撤票：排锁的线程自己按剩余时间复核，不用等持锁方放锁（夜间复检 Major 1）。 */
    @Test
    public void queuedForTheHandshakeLockRechecksTheBudget() throws Exception {
        env.foreground = false;
        AdbdGate.Ticket tk = connector().openWindow("续期任务", env.elapsed() + 20_000);
        // 另一个线程拿着握手锁不放（这一份锁每个测试新建，测完不用放）
        Thread holder = new Thread(lock::lock);
        holder.start();
        holder.join();
        connector().request(false, false);
        Thread.sleep(150);
        connector().closeWindow(tk);
        assertTrue("撤票后不用等放锁就推迟", waitFor(() -> connector().deferred(), 1_000));
        assertEquals(0, connects.get());
    }

    /** 清钥匙没等到握手锁（超时或被打断）照样清了：这次遍历不再拿旧身份去握后面的候选（夜间复检 minor 2）。 */
    @Test
    public void forgottenPairingStopsTheRemainingCandidates() throws Exception {
        onHandshake = n -> {
            if (n == 1) env.paired = false;
        };
        connectScript.add(new Candidates(ex(AdbConnectionException.Reason.TLS_FAILED)));
        connector().request(false, true);
        assertTrue(waitFor(() -> round.phase() == Phase.FAILED || round.phase() == Phase.RETRY_WAIT, 3_000));
        assertEquals(1, handshakes.get());
    }

    /** 盯确认期间凭据被撤销：放弃这一轮，叫助手退出，推迟；不会在截止之后继续盯完、变成就绪。 */
    @Test
    public void windowRevokedDuringConfirmAbandonsTheRound() throws Exception {
        env.foreground = false;
        AdbdGate.Ticket[] t = new AdbdGate.Ticket[1];
        Peer[] launched = new Peer[1];
        onLaunch = n -> {
            launched[0] = queuePeer();
            new Thread(() -> {
                connector().onHandoff(null, 1200 + n, 2000, false);
                try {
                    waitFor(() -> round.phase() == Phase.HOLDING, 1_000);
                } catch (InterruptedException ignored) {
                }
                connector().closeWindow(t[0]);
            }).start();
        };
        t[0] = connector().openWindow("续期任务", env.elapsed() + 20_000);
        connector().request(false, false);
        assertTrue(waitFor(() -> connector().deferred(), 3_000));
        Thread.sleep(200);
        assertTrue(round.phase() != Phase.READY);
        assertTrue(waitFor(() -> launched[0] != null && launched[0].destroyed, 1_000));
    }

    /** mDNS 的时长在调用那一刻按剩余时间算。 */
    @Test
    public void mdnsTimeoutIsTakenWhenItIsActuallyCalled() throws Exception {
        java.util.List<Long> asked = new java.util.ArrayList<>();
        com.jinyule.mirror.sender.adb.AdbServiceFinder real = (type, ms) -> {
            asked.add(ms);
            return java.util.Collections.singletonList(5555);
        };
        AtomicLong left = new AtomicLong(10_000);
        com.jinyule.mirror.sender.adb.AdbServiceFinder f = VdHelperConnector.clampedFinder(real, left::get);
        // 属性、缓存花掉了时间：轮到 mDNS 时只剩 800 ms
        left.set(800);
        f.findPorts(com.jinyule.mirror.sender.adb.AdbServiceFinder.CONNECT, VdHelperConnector.MDNS_MAX_MS);
        assertEquals(Long.valueOf(800), asked.get(0));
        // 不到 200 ms 就不找
        left.set(150);
        assertTrue(f.findPorts(com.jinyule.mirror.sender.adb.AdbServiceFinder.CONNECT, 3_000).isEmpty());
        assertEquals(1, asked.size());
    }
}
