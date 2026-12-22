package com.jinyule.mirror.sender.vd.builtin;

/**
 * 一次助手投屏的发布 / 停止状态（集成检视 A5）：发布（拿到会话号）和停止、掉线收成原子转换。停止发生在登记会话之后、
 * 发布之前时，发布返回 false，由发布方自己收尾刚开的会话；停止之后只有一方拿到要收尾的会话。
 *
 * @param <S> 已发布的会话（服务、死亡监听、会话号）
 */
final class CastLease<S> {
    private boolean finished;
    private S published;

    /** 还没停：发布成功返回 true；已经停了返回 false（调用方收掉刚开的会话）。 */
    synchronized boolean publish(S session) {
        if (finished) return false;
        published = session;
        return true;
    }

    /** 停止 / 掉线：第一次调用返回已发布的会话（可能为 null）并标记结束；之后的调用返回 null。 */
    synchronized S finish() {
        if (finished) return null;
        finished = true;
        S s = published;
        published = null;
        return s;
    }

    /** 停没停。 */
    synchronized boolean finished() {
        return finished;
    }
}
