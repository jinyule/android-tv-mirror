package com.local.mirror.receiver;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.Surface;

import java.util.ArrayList;

/**
 * 进程内的共享状态：当前连接、播放页的 Surface、界面监听者。
 * 同一时刻只服务一个手机：新连接握手成功后替换旧连接（旧连接发 BYE reason=replaced）。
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
    }

    private static final Handler main = new Handler(Looper.getMainLooper());
    private static final ArrayList<Listener> listeners = new ArrayList<Listener>();
    private static Session current;
    private static Surface surface;
    private static volatile String lastEndReason = "";

    private MirrorHub() {}

    static synchronized Session current() {
        return current;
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

    /** 握手成功的新连接成为当前连接，旧连接被替换。 */
    static void activate(final Session s) {
        Session old;
        synchronized (MirrorHub.class) {
            old = current;
            current = s;
            s.start(surface);
        }
        if (old != null) {
            Log.i(TAG, "新连接 #" + s.id + " 替换旧连接 #" + old.id);
            old.close("replaced", true);
        }
        main.post(new Runnable() {
            @Override
            public void run() {
                for (Listener l : new ArrayList<Listener>(listeners)) l.onSessionStarted(s);
            }
        });
    }

    static void onSessionEnded(final Session s, final String reason) {
        synchronized (MirrorHub.class) {
            if (current != s) return; // 已被替换，不通知界面
            current = null;
        }
        lastEndReason = reason == null ? "" : reason;
        main.post(new Runnable() {
            @Override
            public void run() {
                for (Listener l : new ArrayList<Listener>(listeners)) l.onSessionEnded(s, reason);
            }
        });
    }

    /** 用户按返回：断开当前连接。 */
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

    static void recreateSurface(final Session s) {
        main.post(new Runnable() {
            @Override
            public void run() {
                if (current() != s) return;
                for (Listener l : new ArrayList<Listener>(listeners)) l.onRecreateSurface();
            }
        });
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
