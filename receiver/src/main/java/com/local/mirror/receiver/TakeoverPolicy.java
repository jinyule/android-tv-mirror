package com.local.mirror.receiver;

import com.local.mirror.proto.Protocol;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * 换手机要在电视上确认（DESIGN 第 4 节，用户决定 2026-12-17）。纯逻辑，时间由调用方传入（微秒）。
 * - 电视空闲，或新连接的 id 和当前会话相同：直接接受；
 * - 电视正在投另一台手机（id 不同或缺失）：60 秒内被批准过的接受；60 秒内被拒绝过的回 denied；
 *   否则回 need_confirm，并在电视上提示（最后一次请求 5 秒后自动消失）；
 * - 缺 id 的设备（如 testsender）一律按"不同设备"处理；它的批准/拒绝按来源 IP 记。
 */
final class TakeoverPolicy {
    static final long APPROVE_US = 60000000L;
    static final long DENY_US = 60000000L;
    static final long PROMPT_HIDE_US = 5000000L;

    private final Map<String, Long> approvedUntil = new HashMap<String, Long>();
    private final Map<String, Long> deniedUntil = new HashMap<String, Long>();
    private String promptKey;
    private String promptName = "";
    private long promptLastRequestUs;

    /**
     * 判定一个新连接。
     *
     * @param id        新连接 HELLO 里的 id（可为空串）
     * @param remoteIp  来源 IP（缺 id 时用来区分设备）
     * @param currentId 当前会话的 id；null 表示电视空闲
     * @return null = 接受；否则是 HELLO_ACK 的 reason（{@link Protocol#REASON_NEED_CONFIRM} / {@link Protocol#REASON_DENIED}）
     */
    synchronized String decide(String id, String name, String remoteIp, String currentId, long nowUs) {
        expire(nowUs);
        if (currentId == null) return null;
        boolean hasId = id != null && !id.isEmpty();
        if (hasId && id.equals(currentId)) return null;
        String key = key(id, remoteIp);
        if (deniedUntil.containsKey(key)) return Protocol.REASON_DENIED;
        if (approvedUntil.remove(key) != null) {
            if (key.equals(promptKey)) promptKey = null;
            return null;
        }
        promptKey = key;
        promptName = name == null || name.isEmpty() ? "另一台手机" : name;
        promptLastRequestUs = nowUs;
        return Protocol.REASON_NEED_CONFIRM;
    }

    /** 提示是否还应显示（最后一次请求后 5 秒内）。 */
    synchronized boolean promptVisible(long nowUs) {
        return promptKey != null && nowUs - promptLastRequestUs <= PROMPT_HIDE_US;
    }

    synchronized String promptName() {
        return promptName;
    }

    /** 确认键：批准提示里的设备 60 秒。没有提示时返回 false（按键不归提示处理）。 */
    synchronized boolean approve(long nowUs) {
        if (!promptVisible(nowUs)) return false;
        approvedUntil.put(promptKey, nowUs + APPROVE_US);
        promptKey = null;
        return true;
    }

    /** 返回键：拒绝提示里的设备 60 秒。没有提示时返回 false。 */
    synchronized boolean deny(long nowUs) {
        if (!promptVisible(nowUs)) return false;
        deniedUntil.put(promptKey, nowUs + DENY_US);
        promptKey = null;
        return true;
    }

    private static String key(String id, String remoteIp) {
        return id != null && !id.isEmpty() ? "id:" + id : "ip:" + remoteIp;
    }

    private void expire(long nowUs) {
        expire(approvedUntil, nowUs);
        expire(deniedUntil, nowUs);
    }

    private static void expire(Map<String, Long> m, long nowUs) {
        for (Iterator<Map.Entry<String, Long>> it = m.entrySet().iterator(); it.hasNext(); ) {
            if (it.next().getValue() <= nowUs) it.remove();
        }
    }
}
