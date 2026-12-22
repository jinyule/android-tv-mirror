package com.jinyule.mirror.sender.adb;

import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 内置配对和 shell 助手（WP-POC-inapp-adb）在 App 进程里的日志：照常写 logcat，同时留最近几百行给 debug 页看。
 * 配对码、口令这类秘密不要写进来。
 */
public final class AdbLog {
    public interface Listener {
        void onLine(String line);
    }

    private static final int MAX_LINES = 400;
    private static final ArrayDeque<String> LINES = new ArrayDeque<>();
    private static final CopyOnWriteArrayList<Listener> LISTENERS = new CopyOnWriteArrayList<>();

    private AdbLog() {
    }

    public static void i(String tag, String msg) {
        add('I', tag, msg, null);
        android.util.Log.i(tag, msg);
    }

    public static void d(String tag, String msg) {
        add('D', tag, msg, null);
        android.util.Log.d(tag, msg);
    }

    public static void w(String tag, String msg) {
        add('W', tag, msg, null);
        android.util.Log.w(tag, msg);
    }

    public static void w(String tag, String msg, Throwable t) {
        add('W', tag, msg, t);
        android.util.Log.w(tag, msg, t);
    }

    /** 最近的日志行（旧的在前）。 */
    public static List<String> lines() {
        synchronized (LINES) {
            return new ArrayList<>(LINES);
        }
    }

    public static void addListener(Listener l) {
        LISTENERS.add(l);
    }

    public static void removeListener(Listener l) {
        LISTENERS.remove(l);
    }

    private static void add(char level, String tag, String msg, Throwable t) {
        String time = new SimpleDateFormat("HH:mm:ss.SSS", Locale.ROOT).format(new Date());
        String line = time + " " + level + " " + tag + ": " + msg + (t == null ? "" : "（" + t + "）");
        synchronized (LINES) {
            LINES.addLast(line);
            while (LINES.size() > MAX_LINES) LINES.removeFirst();
        }
        for (Listener l : LISTENERS) l.onLine(line);
    }
}
