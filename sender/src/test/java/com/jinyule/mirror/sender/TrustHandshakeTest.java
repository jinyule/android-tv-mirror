package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertNotNull;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.MessageReader;
import com.jinyule.mirror.proto.MessageWriter;
import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.ProtocolFields;
import com.jinyule.mirror.proto.TrustProof;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

import java.io.IOException;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.util.Random;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** 用真实握手、会话回调和 Android 存储入口，假电视在 HELLO 后读到任意一条消息就会确认授权。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
public class TrustHandshakeTest {
    private static final String TV = "test-tv";
    private static final String HOST = "127.0.0.1";
    private static final String KEY = TrustProof.newKey(new Random(42));
    private static final String OLD = TrustProof.newKey(new Random(43));
    private enum Failure { NONE, FALSE, FALSE_AFTER_MEMORY, THROW_AFTER_MEMORY }

    /** commit 可先改内存再失败。即使退回同一份数据，再次 commit 仍可能失败。 */
    private static final class Store extends ContextWrapper {
        volatile String memory = "", disk = "";
        volatile Failure failure = Failure.NONE;
        int commits;
        volatile Runnable duringCommit;

        Store() { super(null); }

        @Override public Context getApplicationContext() { return this; }

        final SharedPreferences prefs = (SharedPreferences) Proxy.newProxyInstance(
                SharedPreferences.class.getClassLoader(), new Class<?>[]{SharedPreferences.class},
                (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getString": return memory;
                        case "edit": return edit();
                        default: throw new AssertionError(method.getName());
                    }
                });

        @Override public SharedPreferences getSharedPreferences(String name, int mode) {
            assertEquals("tv_trust", name);
            return prefs;
        }

        SharedPreferences.Editor edit() {
            String[] next = {memory};
            return (SharedPreferences.Editor) Proxy.newProxyInstance(
                    SharedPreferences.Editor.class.getClassLoader(), new Class<?>[]{SharedPreferences.Editor.class},
                    (proxy, method, args) -> {
                        switch (method.getName()) {
                            case "putString": next[0] = (String) args[1]; return proxy;
                            case "apply":
                                if (failure == Failure.THROW_AFTER_MEMORY) throw new IllegalStateException("模拟存储失败");
                                disk = memory = next[0];
                                return null;
                            case "commit":
                                commits++;
                                Runnable hook = duringCommit;
                                duringCommit = null;
                                if (hook != null) hook.run();
                                if (failure == Failure.FALSE) return false;
                                memory = next[0];
                                if (failure == Failure.FALSE_AFTER_MEMORY) return false;
                                if (failure == Failure.THROW_AFTER_MEMORY) throw new IllegalStateException("模拟存储失败");
                                disk = memory;
                                return true;
                            default: throw new AssertionError(method.getName());
                        }
                    });
        }
    }

    private final Store store = new Store();

    private static KeyValues ack(String id, String key) {
        return TrustProof.putKey(ProtocolFields.putTvId(new KeyValues().put("accepted", 1), id), key);
    }

    private static final CongestionController.Actions ACTIONS = new CongestionController.Actions() {
        @Override public void setVideoBitrate(int bps) {}
        @Override public void requestKeyFrame() {}
        @Override public void onEvent(String msg) {}
    };

    private MirrorSessionAndroid androidEnv() {
        return ReflectionHelpers.callConstructor(MirrorSessionAndroid.class,
                ReflectionHelpers.ClassParameter.from(Context.class, store),
                ReflectionHelpers.ClassParameter.from(CaptureSources.class, null));
    }

    private void exchange(KeyValues ack, boolean expectStart, boolean cancel) throws Exception {
        MirrorSessionAndroid env = androidEnv();
        try (ServerSocket tv = new ServerSocket(0, 1, InetAddress.getByName(HOST)); Socket phone = new Socket()) {
            tv.setSoTimeout(4000);
            int port = tv.getLocalPort();
            Target target = Target.of("测试", HOST, port);
            MirrorSession listener = new MirrorSession(env, target, Protocol.MODE_QUALITY,
                    Protocol.FIT_CONTAIN, 1080, false, new SwitchLoopbackTest.Recorder());
            if (cancel) store.duringCommit = () -> {
                try { phone.close(); } catch (java.io.IOException e) { throw new AssertionError(e); }
            };
            FutureTask<Connection> opening = new FutureTask<>(() -> {
                try {
                    Connection c = Connection.open(phone, HOST, port, new KeyValues().put("proto", Protocol.VERSION),
                            Protocol.MODE_QUALITY, 1080, false, ACTIONS, listener);
                    c.sendMode(Protocol.MODE_QUALITY);
                    return c;
                } catch (Connection.HandshakeException expected) {
                    return null;
                }
            });
            new Thread(opening, "测试握手").start();
            try (Socket peer = tv.accept()) {
                peer.setSoTimeout(4000);
                MessageReader reader = new MessageReader(peer.getInputStream());
                MessageWriter writer = new MessageWriter(peer.getOutputStream());
                reader.readPreamble();
                assertEquals(Protocol.HELLO, reader.read().type);
                writer.writePreamble();
                writer.write(Message.kv(Protocol.HELLO_ACK, ack));
                Message next = reader.read();
                Connection opened = opening.get(4, TimeUnit.SECONDS);
                try {
                    assertEquals("电视收到握手后的消息", expectStart, next != null);
                    assertEquals("握手成功返回", expectStart, opened != null);
                    if (!expectStart) assertTrue(phone.isClosed());
                    if (expectStart && TrustProof.key(ack) != null) assertTrue(store.disk.contains(KEY));
                } finally {
                    if (opened != null) opened.close(null, 0);
                }
            }
        }
    }

    @Test public void failedCommitDoesNotConfirmOnTheWire() throws Exception {
        store.failure = Failure.FALSE;
        exchange(ack(TV, KEY), false, false);
    }

    @Test public void failedReplacementKeepsPreviousAuthorizationEvenInMemory() throws Exception {
        for (Failure failure : new Failure[]{Failure.FALSE_AFTER_MEMORY, Failure.THROW_AFTER_MEMORY}) {
            store.failure = Failure.NONE;
            TvTrust.accepted(store, HOST, 1234, ack(TV, OLD), TvDelete.seq());
            store.failure = failure;
            try {
                exchange(ack(TV, KEY), false, false);
            } finally {
                assertTrue(store.disk.contains(OLD));
                assertTrue(store.memory.equals(store.disk));
            }
        }
    }

    @Test public void failedSameValueIsRetriedUntilDurable() throws Exception {
        store.failure = Failure.FALSE_AFTER_MEMORY;
        KeyValues reply = ack(TV, KEY);
        assertEquals(Connection.Acceptance.SAVE_FAILED, TvTrust.accepted(store, HOST, 1234, reply, TvDelete.seq()));
        assertTrue(store.disk.isEmpty());
        assertTrue(store.memory.isEmpty());
        int calls = store.commits;
        store.failure = Failure.NONE;
        assertEquals(Connection.Acceptance.ACCEPTED, TvTrust.accepted(store, HOST, 1234, reply, TvDelete.seq()));
        assertTrue(store.commits > calls);
        assertTrue(store.disk.contains(KEY));
    }

    @Test public void noKeyOrLegacyTvDoesNotDependOnMetadataWrites() throws Exception {
        assertEquals(Connection.Acceptance.ACCEPTED, TvTrust.accepted(store, HOST, 1234, ack(TV, OLD), TvDelete.seq()));
        store.failure = Failure.THROW_AFTER_MEMORY;
        exchange(ack(TV, null), true, false);
        assertTrue(store.disk.contains(OLD));
        exchange(new KeyValues().put("accepted", 1), true, false);
    }

    @Test public void newKeyNeedsValidIdentity() throws Exception {
        exchange(ack(null, KEY), false, false);
        assertFalse(store.memory.contains(KEY));
    }

    @Test public void cancelDuringPersistenceCannotStartTransport() throws Exception {
        exchange(ack(TV, KEY), false, true);
    }

    @Test public void successfulCommitAllowsFirstMessage() throws Exception {
        exchange(ack(TV, KEY), true, false);
    }

    @Test public void memoryEqualityAloneDoesNotConfirmPersistence() {
        KeyValues reply = ack(TV, KEY);
        TvTrust previous = new TvTrust("");
        previous.accepted(HOST, 1234, reply);
        store.memory = previous.save();
        store.failure = Failure.FALSE;
        assertEquals(Connection.Acceptance.SAVE_FAILED, TvTrust.accepted(store, HOST, 1234, reply, TvDelete.seq()));
        assertTrue(store.disk.isEmpty());
        store.failure = Failure.NONE;
        assertEquals(Connection.Acceptance.ACCEPTED, TvTrust.accepted(store, HOST, 1234, reply, TvDelete.seq()));
        assertTrue(store.disk.contains(KEY));
    }

    // 假采集，授权回调走真正的 MirrorSessionAndroid。由测试线程按次发送 ACK，检查会话实际发来的消息。
    private final class Casting implements AutoCloseable {
        final MirrorSessionAndroid android = androidEnv();
        final SwitchLoopbackTest.FakeEnv env = new SwitchLoopbackTest.FakeEnv() {
            @Override public void signHello(KeyValues hello, Target t) {
                android.signHello(hello, t.withId(TV));
            }

            @Override public Connection.Acceptance tvAccepted(String host, int port, KeyValues ack) {
                return android.tvAccepted(host, port, ack);
            }
        };
        final SwitchLoopbackTest.Recorder cb = new SwitchLoopbackTest.Recorder();
        final MirrorSession session;

        Casting(Target target) {
            session = new MirrorSession(env, target, Protocol.MODE_LOW_LATENCY, Protocol.FIT_CONTAIN, 1080, true, cb);
            session.start();
        }

        @Override public void close() {
            session.stopByUser("测试结束");
            env.video.stop();
        }
    }

    private static final class Tv extends ServerSocket {
        final Target target;
        int hellos;
        String waitId;

        Tv(String name) throws IOException {
            super(0, 4, InetAddress.getByName(HOST));
            setSoTimeout(4500);
            target = Target.of(name, HOST, getLocalPort());
        }

        MessageReader reply(Socket peer, KeyValues ack) throws IOException {
            peer.setSoTimeout(4000);
            MessageReader r = new MessageReader(peer.getInputStream());
            r.readPreamble();
            Message hello = r.read();
            assertEquals(Protocol.HELLO, hello.type);
            waitId = ProtocolFields.waitId(hello.kv());
            assertNotNull(waitId);
            hellos++;
            MessageWriter w = new MessageWriter(peer.getOutputStream());
            w.writePreamble();
            w.write(Message.kv(Protocol.HELLO_ACK, ack));
            return r;
        }

        void failSave() throws IOException {
            try (Socket peer = accept()) {
                assertNull("保存失败后电视只能读到 EOF", reply(peer, ack(TV, KEY)).read());
            }
        }

        void assertNoRetry(int expected) throws IOException {
            setSoTimeout(150);
            Socket extra;
            try {
                extra = accept();
            } catch (SocketTimeoutException noMoreConnections) {
                assertEquals("HELLO 次数", expected, hellos);
                return;
            }
            try (extra) {
                MessageReader r = new MessageReader(extra.getInputStream());
                extra.setSoTimeout(1000);
                r.readPreamble();
                assertEquals(Protocol.HELLO, r.read().type);
                hellos++;
            }
            assertEquals("HELLO 次数", expected, hellos);
        }
    }

    private static void awaitVideo(MessageReader r) throws IOException {
        Message m;
        do {
            m = r.read();
            assertNotNull(m);
        } while (m.type != Protocol.VIDEO_DATA);
    }

    private void checkFailure(boolean reconnect) throws Exception {
        store.failure = reconnect ? Failure.THROW_AFTER_MEMORY : Failure.FALSE_AFTER_MEMORY;
        try (Tv tv = new Tv("客厅"); Casting cast = new Casting(tv.target)) {
            if (reconnect) {
                try (Socket playing = tv.accept()) {
                    awaitVideo(tv.reply(playing, ack(TV, null)));
                }
            }
            String oldWaitId = tv.waitId;
            tv.failSave();
            if (reconnect) assertFalse(oldWaitId.equals(tv.waitId));
            boolean ended = cast.cb.endLatch.await(2600, TimeUnit.MILLISECONDS);
            ConnectFailure failure = cast.session.status().failure;
            String hint = failure == null ? "" : failure + " " + failure.hint();
            tv.assertNoRetry(reconnect ? 2 : 1);
            assertTrue("本地保存失败后仍在等电视 " + hint, ended);
            assertEquals(reconnect ? 1 : 0, cast.env.createVideoCalls.get());
            EndReason reason = cast.cb.ended;
            assertEquals(EndReason.Kind.TRUST_SAVE_FAILED, reason.kind);
            assertEquals(reason, cast.session.status().endReason);
            SessionUi.Card card = SessionUi.resultCard(reason, 1080, 0);
            assertTrue(card.title.contains("手机") && card.title.contains("保存"));
            assertTrue(card.body.contains("存储空间") && card.body.contains("再试"));
            assertTrue(card.retry);
            String text = SessionUi.resultNotification(reason)[1];
            assertTrue(text.contains("手机") && text.contains("存储空间"));
        }
    }

    @Test public void firstSaveFailureEndsImmediatelyWithLocalAdvice() throws Exception {
        checkFailure(false);
    }

    @Test public void reconnectSaveFailureEndsImmediatelyWithLocalAdvice() throws Exception {
        checkFailure(true);
    }

    @Test public void switchSaveFailureKeepsPlayingAndShowsLocalAdvice() throws Exception {
        checkSwitch(false);
    }

    @Test public void cancelledSwitchDoesNotReportStorageFailure() throws Exception {
        checkSwitch(true);
    }

    private void checkSwitch(boolean cancel) throws Exception {
        try (Tv x = new Tv("客厅"); Tv y = new Tv("卧室"); Casting cast = new Casting(x.target);
             Socket playing = x.accept()) {
            MessageReader stream = x.reply(playing, ack("old-tv", null));
            awaitVideo(stream);
            store.failure = Failure.FALSE;
            if (cancel) store.duringCommit = cast.session::cancelSwitch;
            CountDownLatch notice = new CountDownLatch(1);
            cast.cb.onChange = () -> {
                if (cast.session.notice() != null) notice.countDown();
            };
            cast.session.switchTo(y.target);
            y.failSave();
            boolean shown = notice.await(2600, TimeUnit.MILLISECONDS);
            y.assertNoRetry(1);
            assertTrue("没有切换失败提示", shown);
            MirrorSession.Notice n = cast.session.notice();
            if (cancel) {
                assertEquals(MirrorSession.Notice.Kind.INFO, n.kind);
                assertTrue(n.text.contains("取消"));
            } else {
                assertEquals(MirrorSession.Notice.Kind.FAIL, n.kind);
                assertTrue(n.text.contains("手机") && n.text.contains("存储空间") && n.text.contains("客厅"));
            }
            assertNull(cast.session.status().switching);
            assertEquals(SessionStatus.Phase.CONNECTED, cast.session.phase());
            assertTrue(x.target.sameAddress(cast.session.target()));
            assertNull(cast.cb.ended);
            awaitVideo(stream);
            assertEquals(1, cast.env.createVideoCalls.get());
        }
    }

    @Test public void localStopDuringFailedSaveWins() throws Exception {
        store.failure = Failure.FALSE_AFTER_MEMORY;
        try (Tv tv = new Tv("客厅"); Casting cast = new Casting(tv.target)) {
            store.duringCommit = () -> cast.session.stopByUser("取消");
            tv.failSave();
            assertTrue(cast.cb.endLatch.await(3, TimeUnit.SECONDS));
            assertTrue(cast.cb.ended.byLocalUser());
            assertNull(SessionUi.resultNotification(cast.cb.ended));
            tv.assertNoRetry(1);
        }
    }

    @Test public void invalidIdentityStillRetriesAsHandshakeFailure() throws Exception {
        try (Tv tv = new Tv("客厅"); Casting cast = new Casting(tv.target)) {
            try (Socket first = tv.accept()) {
                assertNull(tv.reply(first, ack(null, KEY)).read());
            }
            String waitId = tv.waitId;
            try (Socket retry = tv.accept()) {
                assertEquals(ConnectFailure.HANDSHAKE, cast.session.status().failure);
                awaitVideo(tv.reply(retry, ack(TV, KEY)));
                assertEquals(waitId, tv.waitId);
                assertEquals(2, tv.hellos);
                assertEquals(1, cast.env.createVideoCalls.get());
                assertNull(cast.cb.ended);
            }
        }
    }

    @Test public void deletedRecordEndsWithoutRetryOrStorageWarning() throws Exception {
        Context app = org.robolectric.RuntimeEnvironment.getApplication();
        try (Tv tv = new Tv("客厅"); Casting cast = new Casting(tv.target); Socket peer = tv.accept()) {
            // 已经发出 HELLO，收到 ACK 之前用户删除了记录。
            DeviceHistory.remember(app, "客厅", HOST, tv.getLocalPort(), TV);
            TvList.Item item = new TvList.Item(tv.target, TV, true, false);
            assertNotNull(TvDelete.delete(app, java.util.Collections.singletonList(item)));
            assertNull(tv.reply(peer, ack(TV, KEY)).read());
            assertTrue(cast.cb.endLatch.await(3, TimeUnit.SECONDS));
            assertEquals(EndReason.Kind.TARGET_DELETED, cast.cb.ended.kind);
            SessionUi.Card card = SessionUi.resultCard(cast.cb.ended, 1080, 0);
            assertTrue(card.title.contains("删除"));
            assertFalse(card.body.contains("存储空间"));
            assertFalse(card.retry);
            assertEquals(0, store.commits);
            assertEquals(0, cast.env.createVideoCalls.get());
            tv.assertNoRetry(1);
        } finally {
            TvDelete.clear();
        }
    }
}
