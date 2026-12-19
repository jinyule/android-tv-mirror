package com.local.mirror.receiver;

import android.util.Log;

import java.util.ArrayDeque;
import java.util.Iterator;

/**
 * 发现二维码的令牌登记和「刚被某某手机扫码添加」提示（扫码添加电视，协调者规则 3）。
 * 令牌这一版只用来区分新旧码，<b>不做校验</b>：没带令牌、带了旧令牌的手机照样能投屏，这里只记日志。
 * 等待页（主线程）登记新令牌，接入线程报 HELLO 里的令牌，所以方法都加锁。时间用 elapsedRealtime。
 */
final class DiscoveryScans {
    private static final String TAG = "DiscoveryScans";
    /** 提示显示多久。 */
    static final long NOTICE_MS = 5000L;
    /** 记住最近几个令牌（3 分钟换一个，留 4 个约等于最近 12 分钟内显示过的码）。 */
    static final int KEEP = 4;

    private final ArrayDeque<String> tokens = new ArrayDeque<String>();
    private String noticeName;
    private long noticeAt;

    private static final DiscoveryScans INSTANCE = new DiscoveryScans();

    static DiscoveryScans get() {
        return INSTANCE;
    }

    /** 等待页生成了新码。 */
    synchronized void issued(String token) {
        if (token == null) return;
        tokens.remove(token);
        tokens.addFirst(token);
        while (tokens.size() > KEEP) tokens.removeLast();
    }

    /**
     * 手机的 HELLO 到了（接入线程）。token 为 null（老手机、没扫码）时什么都不做。
     * 认得的令牌：记日志并登记提示；不认得（更早的码、电视重启过、别的电视的码）：只记日志。
     *
     * @return 是否认得这个令牌
     */
    synchronized boolean onHello(String token, String phoneName, long nowMs) {
        if (token == null) return false;
        int age = 0;
        boolean known = false;
        for (Iterator<String> it = tokens.iterator(); it.hasNext(); age++) {
            if (it.next().equals(token)) {
                known = true;
                break;
            }
        }
        if (known) {
            noticeName = phoneName == null ? "" : phoneName;
            noticeAt = nowMs;
            Log.i(TAG, "手机扫码添加：" + noticeName + "，令牌 " + token + (age == 0 ? "（当前的码）" : "（前第 " + age + " 个码）"));
        } else {
            Log.i(TAG, "手机带了不认得的令牌 " + token + "（旧码或电视重启过），照常处理");
        }
        return known;
    }

    /** 这一刻要显示的提示里的手机名；没有提示（没扫过、超过 5 秒）时为 null。名字为空串时由调用方用通用说法。 */
    synchronized String notice(long nowMs) {
        if (noticeName == null || nowMs < noticeAt || nowMs - noticeAt >= NOTICE_MS) return null;
        return noticeName;
    }

    /** 测试用。 */
    synchronized void reset() {
        tokens.clear();
        noticeName = null;
        noticeAt = 0;
    }
}
