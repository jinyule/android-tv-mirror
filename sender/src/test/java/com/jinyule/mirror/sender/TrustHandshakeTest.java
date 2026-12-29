package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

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

import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Random;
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
        Failure failure = Failure.NONE;
        int commits;
        Runnable duringCommit;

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
                                if (duringCommit != null) duringCommit.run();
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

    private void exchange(KeyValues ack, boolean expectStart, boolean cancel) throws Exception {
        MirrorSessionAndroid env = ReflectionHelpers.callConstructor(MirrorSessionAndroid.class,
                ReflectionHelpers.ClassParameter.from(Context.class, store),
                ReflectionHelpers.ClassParameter.from(CaptureSources.class, null));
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
        assertFalse(TvTrust.accepted(store, HOST, 1234, reply, TvDelete.seq()));
        assertTrue(store.disk.isEmpty());
        assertTrue(store.memory.isEmpty());
        int calls = store.commits;
        store.failure = Failure.NONE;
        assertTrue(TvTrust.accepted(store, HOST, 1234, reply, TvDelete.seq()));
        assertTrue(store.commits > calls);
        assertTrue(store.disk.contains(KEY));
    }

    @Test public void noKeyOrLegacyTvDoesNotDependOnMetadataWrites() throws Exception {
        assertTrue(TvTrust.accepted(store, HOST, 1234, ack(TV, OLD), TvDelete.seq()));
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
        assertFalse(TvTrust.accepted(store, HOST, 1234, reply, TvDelete.seq()));
        assertTrue(store.disk.isEmpty());
        store.failure = Failure.NONE;
        assertTrue(TvTrust.accepted(store, HOST, 1234, reply, TvDelete.seq()));
        assertTrue(store.disk.contains(KEY));
    }
}
