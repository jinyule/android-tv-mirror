package com.jinyule.mirror.sender.adb;

/**
 * 让一台电视显示 / 撤掉配对二维码（DESIGN-qr-pairing §7.2、§7.3）。正式实现是 {@link AdbQrTvLink}（单独一条 TCP 连接，
 * 首条消息 {@code PAIR_QR}）；单测换成假电视。一个实例只对应一次 {@code show}。
 *
 * <p>回调在实现自己的线程上，可能晚到；终结事件（{@link Events#onRefused}、{@link Events#onHidden}、{@link Events#onFailed}）
 * 至多一个，{@link #close} 以后一个都不再来。
 */
public interface QrDisplay {
    /** 连接层面的失败。 */
    enum Failure {
        /** 连不上电视（3 秒），或连上了 5 秒没回包（V66 tvoff）。 */
        UNREACHABLE,
        /** 连上了，电视没回任何东西就断开（老电视按「第一条不是 HELLO」断开；V66 tvold）。 */
        UNSUPPORTED,
        /** 已显示以后连接断了（EOF、读出错、醒着时连续 2 次 PING 没回）：协调者先重连（{@link #reattach}），没接上才 V66 tvlost。 */
        LOST,
    }

    interface Events {
        /** 电视真的显示出来了；{@code ttlMs} 是电视钳过的显示期。 */
        void onShown(long ttlMs);

        /** 电视不显示（why：busy / prompt / rate / bad / version / error）。 */
        void onRefused(String why);

        /** 电视撤掉了（why：phone / user / left / busy / ttl / replaced / gone / error）。 */
        void onHidden(String why);

        void onFailed(Failure failure);
    }

    interface Factory {
        QrDisplay open(String host, int port);

        /**
         * 连接已经没了还要撤码（进程重启后补发，§7.2 末）：新开一条连接，首条 {@code hide}，等回包或 2 秒就关。
         * 阻塞，别在主线程；失败只记日志。
         */
        void hideOnce(String host, int port, String sid, String phoneId, String why);
    }

    /**
     * 连电视、发 {@code show}（后台线程，立即返回）。{@code qr} 含密码（O39：{@code char[]}，不转 String）：
     * 实现在返回前就把它拼进消息负载，不记日志、不留这个数组；数组归调用方，返回后由调用方清零。
     * 负载由实现写完清零。参数不合法（{@code PairQr.show} 拒绝）抛 IllegalArgumentException，不连电视。
     */
    void show(String sid, String phoneId, String phoneName, char[] qr, long ttlMs, Events events);

    /**
     * 同 {@link #show}，但这是到电视的连接断了以后、用<b>同一个 sid</b> 重连接着管（第 29 轮 N1）：电视认出是同一个会话就
     * 不重新显示、不重新计时，回 {@code shown}（剩下的显示期）；码已经结束了回 {@code hidden <当时的原因>}。
     * {@code ttlMs} 给剩下的显示期（电视忘了这个码时——比如重启过——按它显示）。实现要记住「电视可能留着这个码」：
     * 这条连接还没连上、或 hide 写不出去时，新开一条连接补发 hide（电视不再因为连接断开撤码）。
     */
    default void reattach(String sid, String phoneId, String phoneName, char[] qr, long ttlMs, Events events) {
        show(sid, phoneId, phoneName, qr, ttlMs, events);
    }

    /** 发 {@code hide}（不等回包，立即返回）：收到 hidden 或 2 秒后关连接；之后不再回调。没连上时什么都不做。 */
    void hide(String why);

    /** 关掉连接，不再回调。 */
    void close();
}
