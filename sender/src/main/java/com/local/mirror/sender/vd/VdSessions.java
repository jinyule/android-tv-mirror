package com.local.mirror.sender.vd;

/**
 * 助手服务端的投屏会话记账（集成检视 A5）：每次登记客户端开一个新会话号；收尾、客户端死亡、采音兜底都带着自己的会话号，
 * 只有仍是当前会话（并且死的是当前客户端的 Binder）才动手。旧会话迟到的收尾因此清不掉下一次投屏。
 *
 * <p>不加锁：调用方（VdShellService）在自己的 lock 里调。
 */
final class VdSessions {
    private int current;
    private Object client;
    private boolean open;

    /** 开一个新会话（之前的会话视为结束）。返回新会话号（从 1 起）。 */
    int open(Object clientBinder) {
        current++;
        client = clientBinder;
        open = true;
        return current;
    }

    /** 这个会话号还是不是当前开着的会话。 */
    boolean isCurrent(int session) {
        return open && session == current;
    }

    /** 当前会话号；没有开着的会话返回 0。 */
    int current() {
        return open ? current : 0;
    }

    /** 某个客户端 Binder 死了：只有它仍是当前会话的客户端才算数。 */
    boolean isCurrentClient(int session, Object clientBinder) {
        return isCurrent(session) && client == clientBinder;
    }

    /** 收尾：只关当前会话；返回是否关了。 */
    boolean close(int session) {
        if (!isCurrent(session)) return false;
        open = false;
        client = null;
        return true;
    }
}
