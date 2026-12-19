package com.local.mirror.sender.vd.builtin;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 内置配对 + 镜投助手的入口：界面用 {@link #get} 拿 {@link VdBuiltinActions}；ENG-B 的配对会话用
 * {@link #setPairingSessions} 接进来、用 {@link #reportPairing} / {@link #reportPaired} 回报。
 */
public final class VdBuiltin {
    private VdBuiltin() {
    }

    /** 配对会话（ENG-B 实现，#21、#22）。所有方法主线程调，立即返回。 */
    public interface PairingSessions {
        void begin();

        void end();

        void submit(String code, Integer port);
    }

    private static volatile VdBuiltinActions instance;
    private static volatile PairingSessions sessions;

    /** 每个进程一份。 */
    public static VdBuiltinActions get(Context context) {
        VdBuiltinActions a = instance;
        if (a != null) return a;
        synchronized (VdBuiltin.class) {
            if (instance == null) instance = new Placeholder();
            return instance;
        }
    }

    public static void setPairingSessions(PairingSessions s) {
        sessions = s;
    }

    static PairingSessions pairingSessions() {
        return sessions;
    }

    /** ENG-B：配对会话子状态变了（任何线程）。 */
    public static void reportPairing(Context context, VdBuiltinSnapshot.PairSession state, VdBuiltinSnapshot.PairError error) {
        VdBuiltinActions a = get(context);
        if (a instanceof Placeholder) ((Placeholder) a).pairing(state, error);
    }

    /** ENG-B：配对成功、钥匙已存好（任何线程）。引擎清掉 revoked / keyBad，并开始准备助手。 */
    public static void reportPaired(Context context) {
        reportPairing(context, VdBuiltinSnapshot.PairSession.PAIRED, VdBuiltinSnapshot.PairError.NONE);
    }

    /** 第一个提交里的空实现：快照固定为初始值，动作一律 NOT_READY。正式引擎落地后替换。 */
    static final class Placeholder implements VdBuiltinActions {
        private final Handler main = new Handler(Looper.getMainLooper());
        private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
        private volatile VdBuiltinSnapshot snapshot = VdBuiltinSnapshot.initial();

        void pairing(VdBuiltinSnapshot.PairSession state, VdBuiltinSnapshot.PairError error) {
            snapshot = snapshot.toBuilder().pairSession(state, error).build();
            VdBuiltinSnapshot s = snapshot;
            main.post(() -> {
                for (Listener l : listeners) l.onSnapshot(s);
            });
        }

        @Override public VdBuiltinSnapshot snapshot() { return snapshot; }

        @Override public void addListener(Listener l) {
            listeners.add(l);
            VdBuiltinSnapshot s = snapshot;
            main.post(() -> l.onSnapshot(s));
        }

        @Override public void removeListener(Listener l) { listeners.remove(l); }
        @Override public void prepare(Trigger why) {}
        @Override public void stopHelper(Done done) { reply(done, Result.OK); }
        @Override public void setAutoPrepare(boolean on, Done done) { reply(done, Result.NOT_READY); }
        @Override public void setNoExpiry(boolean on, Done done) { reply(done, Result.NOT_READY); }
        @Override public void refreshNoExpiry() {}
        @Override public void setSilentRenew(boolean on) {}
        @Override public void unpair(Done done) { reply(done, Result.PARTIAL); }

        @Override public void beginPairing() {
            PairingSessions s = sessions;
            if (s != null) s.begin();
        }

        @Override public void endPairing() {
            PairingSessions s = sessions;
            if (s != null) s.end();
        }

        @Override public void submitPairingCode(String code, Integer port) {
            PairingSessions s = sessions;
            if (s != null) s.submit(code, port);
        }

        private void reply(Done done, Result r) {
            if (done != null) main.post(() -> done.onDone(r));
        }
    }
}
