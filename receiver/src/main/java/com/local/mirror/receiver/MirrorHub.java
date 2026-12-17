package com.local.mirror.receiver;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;

import com.local.mirror.proto.Protocol;

import java.io.IOException;
import java.util.ArrayList;

/**
 * 进程内的共享状态：当前连接、播放页的 Surface、界面监听者。
 * 同一时刻只服务一个手机：换手机要在电视上确认（{@link TakeoverPolicy}），被接受的新连接替换旧连接
 * （旧连接发 BYE reason=replaced，等它的管线停完再把 current 换成新连接并启动，避免两条管线同时绑同一个 Surface）。
 * 监听回调一律在主线程执行。
 */
final class MirrorHub {
    private static final String TAG = "MirrorHub";

    interface Listener {
        /** 有新连接（或替换了旧连接）。 */
        void onSessionStarted(Session s);

        /** 当前连接结束且没有新连接接替。 */
        void onSessionEnded(Session s, String reason);

        void onVideoSize(int width, int height);

        /** 模式等状态变化，界面刷新即可。 */
        void onChanged();

        /** 播放页需要换一个新的 Surface（视频管线切换时）。 */
        void onRecreateSurface();

        /** 手机确认了画面填充方式（遥控器左右键请求的结果，或手机端主动修改）。 */
        void onViewConfirmed(String fit);

        /** 另一台手机请求投屏，需要在电视上确认（name 为对方设备名）。 */
        void onTakeoverPrompt(String name);
    }

    /** 替换旧会话时最多等它的管线停多久。 */
    static final long REPLACE_WAIT_MS = 2000;
    /** 换手机时旧连接已断开、新手机却没能连上：显示在等待页的"上次断开"里。 */
    static final String END_SWITCH_FAILED = "切换到另一台手机时连接中断，请在手机上重新投屏";
    /** 新连接等待"待接管"槽位最多多久（略长于 {@link #REPLACE_WAIT_MS}）。 */
    static final long ADMIT_WAIT_MS = 3000;

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final ArrayList<Listener> listeners = new ArrayList<Listener>();
    private static Session current;
    /** 已被 admit 接受、正在接管（还没 activate 完）的新会话；同一时刻最多一个。 */
    private static Session pending;
    private static Surface surface;
    private static final TakeoverPolicy takeover = new TakeoverPolicy();
    /** 需要换 SurfaceView 的会话（播放页不在前台时先记下，回到前台再做）。 */
    private static Session recreatePending;
    private static volatile String lastEndReason = "";
    private static volatile java.io.File filesDir;

    private MirrorHub() {}

    static synchronized Session current() {
        return current;
    }

    /** 应用的 files/ 目录（服务创建时设置），调试录制等用。 */
    static void setFilesDir(java.io.File dir) {
        filesDir = dir;
    }

    static java.io.File filesDir() {
        return filesDir;
    }

    static String lastEndReason() {
        return lastEndReason;
    }

    /** 主线程调用。 */
    static void addListener(Listener l) {
        if (!listeners.contains(l)) listeners.add(l);
    }

    static void removeListener(Listener l) {
        listeners.remove(l);
    }

    /**
     * 读完 HELLO 后判定是否接受（握手线程调用）。接受时只占住"待接管"槽位（同一时刻只有一个新连接在接管），
     * {@link #current} 仍是旧会话，等 {@link #activate} 把旧会话停完再换（Fable 复检 N1：以前这里就把 current
     * 换成还没启动的新会话，接管期间遥控器的返回/离开、Surface 回调都落在新会话上，旧会话的结束通知也被吞掉）。
     * 返回 null 表示接受，之后同一线程必须调 {@link #activate} 或 {@link #cancelAdmit}；
     * 不接受时返回 HELLO_ACK 的 reason。槽位被占超过 {@link #ADMIT_WAIT_MS} 抛 IOException（只关这条连接，手机会重试）。
     */
    static String admit(Session s) throws IOException {
        String refuse;
        synchronized (MirrorHub.class) {
            long deadline = System.currentTimeMillis() + ADMIT_WAIT_MS;
            while (pending != null) {
                long left = deadline - System.currentTimeMillis();
                if (left <= 0) throw new IOException("另一个连接正在接管，稍后重试");
                try {
                    MirrorHub.class.wait(left);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("等待接管被中断");
                }
            }
            Session cur = current;
            String curId = cur == null || cur.isClosed() ? null : cur.deviceId;
            refuse = takeover.decide(s.deviceId, s.senderName, s.remoteIp(), curId, Protocol.nowUs());
            if (refuse == null) {
                s.replacing = cur;
                pending = s;
            }
        }
        if (Protocol.REASON_NEED_CONFIRM.equals(refuse) && takeover.promptVisible(Protocol.nowUs())) {
            final String name = takeover.promptName();
            main.post(new Runnable() {
                @Override
                public void run() {
                    for (Listener l : new ArrayList<Listener>(listeners)) l.onTakeoverPrompt(name);
                }
            });
        }
        return refuse;
    }

    /** admit 之后 HELLO_ACK 没发出去：让出待接管槽位，退还这次用掉的电视端批准（Fable 复检 N5）。 */
    static void cancelAdmit(Session s) {
        Session old;
        boolean oldEndedSilently;
        synchronized (MirrorHub.class) {
            if (pending != s) return;
            old = s.replacing;
            s.replacing = null;
            pending = null;
            MirrorHub.class.notifyAll();
            oldEndedSilently = old != null && current == null;
        }
        takeover.refund(s.deviceId, s.remoteIp(), Protocol.nowUs());
        if (oldEndedSilently) {
            // 旧会话在这期间自己结束了，它的结束通知因为正在被接管而没发给界面，这里补上
            notifyEnded(old, old.closeReason());
        }
    }

    /**
     * admit 接受并发出 HELLO_ACK 之后（握手线程调用）：关掉被替换的旧会话并等它的管线停完（最多
     * {@link #REPLACE_WAIT_MS}），再把 current 换成新会话并用当前 Surface 启动。无论成败都让出待接管槽位。
     */
    static void activate(final Session s) {
        final Session old = s.replacing;
        boolean started = false;
        try {
            if (old != null) {
                Log.i(TAG, "新连接 #" + s.id + " 替换旧连接 #" + old.id);
                old.close(Protocol.BYE_REPLACED, true);
                if (!old.awaitStopped(REPLACE_WAIT_MS)) {
                    Log.w(TAG, "旧连接 #" + old.id + " 的管线 " + REPLACE_WAIT_MS + "ms 内没停完，继续启动新连接");
                }
            }
            synchronized (MirrorHub.class) {
                if (s.isClosed()) {
                    Log.i(TAG, "新连接 #" + s.id + " 在启动前已断开");
                } else {
                    current = s;
                    started = s.start(surface);
                    if (!started && current == s) current = null;
                }
            }
            if (started) takeover.settle(s.deviceId, s.remoteIp());
        } finally {
            boolean oldEndedSilently;
            synchronized (MirrorHub.class) {
                s.replacing = null;
                if (pending == s) {
                    pending = null;
                    MirrorHub.class.notifyAll();
                }
                oldEndedSilently = !started && old != null && current == null;
            }
            if (oldEndedSilently) notifyEnded(old, END_SWITCH_FAILED);
        }
        if (!started) return;
        main.post(new Runnable() {
            @Override
            public void run() {
                for (Listener l : new ArrayList<Listener>(listeners)) l.onSessionStarted(s);
            }
        });
    }

    /** 单元测试用：清掉换手机的提示/批准/拒绝/限频状态（测试都从 127.0.0.1 连，会互相触发同 IP 限频）。 */
    static void resetTakeoverForTest() {
        takeover.reset();
    }

    /** 换手机的确认提示是否在显示。 */
    static boolean takeoverPromptVisible() {
        return takeover.promptVisible(Protocol.nowUs());
    }

    static String takeoverPromptName() {
        return takeover.promptName();
    }

    /** 确认键：批准提示里的手机 60 秒。没有提示时返回 false。 */
    static boolean approveTakeover() {
        boolean ok = takeover.approve(Protocol.nowUs());
        if (ok) Log.i(TAG, "电视上批准了换手机");
        return ok;
    }

    /** 返回键：拒绝提示里的手机 60 秒。没有提示时返回 false。 */
    static boolean denyTakeover() {
        boolean ok = takeover.deny(Protocol.nowUs());
        if (ok) Log.i(TAG, "电视上拒绝了换手机");
        return ok;
    }

    static void onSessionEnded(final Session s, final String reason) {
        synchronized (MirrorHub.class) {
            if (current != s) return; // 已被替换，不通知界面
            current = null;
            // 正在被新连接接管：不通知界面（避免播放页闪回等待页再回来），由 activate/cancelAdmit 收尾
            if (pending != null && pending.replacing == s) return;
        }
        notifyEnded(s, reason);
    }

    private static void notifyEnded(final Session s, final String reason) {
        lastEndReason = reason == null ? "" : reason;
        main.post(new Runnable() {
            @Override
            public void run() {
                for (Listener l : new ArrayList<Listener>(listeners)) l.onSessionEnded(s, reason);
            }
        });
    }

    /** 用户按返回（BYE reason=user）或离开播放页（reason=tv_exit）：断开当前连接。 */
    static void disconnectCurrent(String reason) {
        Session s = current();
        if (s != null) s.close(reason, true);
    }

    /**
     * 播放页 Surface 销毁：只有销毁的正是当前 Surface 时才清掉。
     * 背靠背的两个会话会有新旧两个播放页：旧页的 surfaceDestroyed 可能晚于新页的 surfaceCreated，
     * 以前无条件置 null，会让新会话整场拿不到 Surface（第四轮偶发的"整场全部丢帧"）。
     */
    static void clearSurface(Surface sf) {
        synchronized (MirrorHub.class) {
            if (surface != sf) {
                Log.i(TAG, "旧播放页的 Surface 销毁，当前 Surface 不变");
                return;
            }
        }
        setSurface(null);
    }

    /** 播放页 Surface 创建/销毁时在主线程调用；销毁时会等解码器释放。 */
    static void setSurface(Surface sf) {
        Session s;
        synchronized (MirrorHub.class) {
            surface = sf;
            s = current;
        }
        if (s != null) s.video.setSurface(sf);
    }

    static void onVideoSize(final Session s, final int w, final int h) {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (current() != s) return;
                for (Listener l : new ArrayList<Listener>(listeners)) l.onVideoSize(w, h);
            }
        });
    }

    static void onViewConfirmed(final Session s, final String fit) {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (current() != s) return;
                for (Listener l : new ArrayList<Listener>(listeners)) l.onViewConfirmed(fit);
            }
        });
    }

    /**
     * 视频管线换了（视频层退回 MediaCodec），播放页需要换一个新的 SurfaceView。
     * 先记成待办：播放页不在前台（已 pause、没在监听）时，回到前台再做（{@link #takeRecreatePending}）。
     */
    static void recreateSurface(final Session s) {
        synchronized (MirrorHub.class) {
            if (current != s) return;
            recreatePending = s;
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                if (current() != s) return;
                for (Listener l : new ArrayList<Listener>(listeners)) l.onRecreateSurface();
            }
        });
    }

    /** 播放页取走"换 SurfaceView"的待办：当前会话有待办时返回 true 并清掉。 */
    static synchronized boolean takeRecreatePending() {
        boolean pending = recreatePending != null && recreatePending == current;
        recreatePending = null;
        return pending;
    }

    static void notifyChanged() {
        main.post(new Runnable() {
            @Override
            public void run() {
                for (Listener l : new ArrayList<Listener>(listeners)) l.onChanged();
            }
        });
    }
}
