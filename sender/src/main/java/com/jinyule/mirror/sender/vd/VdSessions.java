package com.jinyule.mirror.sender.vd;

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
    /** 已登记过的最大绑定序号（复检 F8）。 */
    private long lastOrder = Long.MIN_VALUE;

    /** 开一个新会话（之前的会话视为结束）。返回新会话号（从 1 起）。 */
    int open(Object clientBinder) {
        current++;
        client = clientBinder;
        open = true;
        return current;
    }

    /**
     * 复检 F8：按登记顺序判断。order 是客户端每次绑定时领的序号（同一次开机内递增，跨主进程重启也不回退）；比已登记过的
     * 还旧（迟到的旧绑定）就不收，也不动当前会话。收下时调用方再 {@link #open(Object, long)}。
     */
    boolean admits(long order) {
        return order > lastOrder;
    }

    /** 按序号开新会话（先用 {@link #admits} 判断）。 */
    int open(Object clientBinder, long order) {
        lastOrder = order;
        return open(clientBinder);
    }

    /**
     * 复检 F8：采音异步停了（管道断、策略失败）时要不要按这次停止处理：只认起采音时的那个实例，并且仍是起采音时的会话
     * （startedSession 为 0 = 起的时候没有会话，只认实例）。旧采音迟到的错误不会记到新会话名下。
     */
    boolean audioStopApplies(Object audioNow, Object startedAudio, int startedSession) {
        if (audioNow == null || audioNow != startedAudio) return false;
        return startedSession == 0 || isCurrent(startedSession);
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
