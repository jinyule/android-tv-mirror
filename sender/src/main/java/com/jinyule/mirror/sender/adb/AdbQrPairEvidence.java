package com.jinyule.mirror.sender.adb;

/**
 * 一次二维码配对里每一下握手和对端走到了哪一步，结束时据此判「可能被抢先」还是普通的「没配上」
 * （复检 REVIEW-tonight-engine M6；DESIGN-qr-pairing §5.2 PAIRING 行、§8.2「我们怎么发现」）。
 *
 * <p>一个配对服务只接受一次成功配对。镜投找到了<b>自己的</b>服务（名字对得上、本机地址），却：
 * <ul>
 *   <li>连不上它的端口（{@link AdbPairingException.Peer#UNREACHABLE}），</li>
 *   <li>或者连上了、密钥交换完成前对方就关了（{@link AdbPairingException.Peer#CLOSED_EARLY}），</li>
 *   <li>或者密码对不上（理论上不会，只可能是码被换了），</li>
 *   <li>或者一下都没连成、服务就没了（再找也找不到），</li>
 * </ul>
 * 都按「可能被抢先」报（N12 hijack，叫用户去删不认识的设备）。本地根本没开始的（握手退避、截止时间不够、
 * 已撤掉：{@link AdbPairingException.Peer#NONE}）不是对端的迹象，超时、读不懂的包也不是，按普通的「没配上」报。
 *
 * <p>线程：配对线程记，协调者锁里读；方法都同步。
 */
final class AdbQrPairEvidence {
    private int attempts;
    private int local;
    private boolean suspicious;

    /** 记一下握手的结局（失败的那几下；成功的不用记）。 */
    synchronized void record(AdbPairingException.Peer peer) {
        attempts++;
        if (peer == AdbPairingException.Peer.NONE) local++;
        if (peer == AdbPairingException.Peer.UNREACHABLE || peer == AdbPairingException.Peer.CLOSED_EARLY) suspicious = true;
    }

    /** 记过的握手里有没有对端的迹象（连不上 / 密钥交换前断开）。 */
    synchronized boolean suspicious() {
        return suspicious;
    }

    /**
     * 按这次配对的结果和记下的迹象给出二维码会话的失败原因；配好了返回 null。
     * {@code kind} 是 {@link AdbPairingCoordinator.Fallback} 的结论。
     */
    synchronized AdbPairingFailure failure(AdbPairingCoordinator.Fallback.Kind kind) {
        if (kind == AdbPairingCoordinator.Fallback.Kind.SUCCESS) return null;
        if (kind == AdbPairingCoordinator.Fallback.Kind.WRONG_CODE) return AdbPairingFailure.QR_HIJACK;
        if (suspicious) return AdbPairingFailure.QR_HIJACK;
        // 一下都没真正试成：全是本地没开始的 → 普通失败；一下都没试（候选和再找都空）→ 服务在连上前没了
        if (kind == AdbPairingCoordinator.Fallback.Kind.NOT_FOUND && attempts == 0) return AdbPairingFailure.QR_HIJACK;
        return AdbPairingFailure.QR_FAILED;
    }

    @Override
    public synchronized String toString() {
        return "试了 " + attempts + " 下（本地没开始 " + local + "）" + (suspicious ? "，有被抢先的迹象" : "");
    }
}
