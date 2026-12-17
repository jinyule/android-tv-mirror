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
 * - 提示显示期间只认第一个请求者，别的设备再来回 busy，不换提示；设备名去掉控制字符、截到 30 字。
 *   同一来源 IP 30 秒内只能为一个设备弹提示（防止局域网里的设备不停换 id 刷屏），被限频的请求也回 busy。
 *   need_confirm 只回给电视上正显示着它的提示的那台设备（Fable 第三次复检 R2），手机据此决定是"请在电视上确认"
 *   还是"电视正在处理另一台手机的请求"；busy 的手机继续重试，提示结束后它的下一次请求弹自己的提示。
 * - id 不是认证（DESIGN 第 4 节）：明文传输，知道它的设备可以冒用。
 */
final class TakeoverPolicy {
    static final long APPROVE_US = 60000000L;
    static final long DENY_US = 60000000L;
    static final long PROMPT_HIDE_US = 5000000L;
    /** 同一来源 IP 为不同设备弹提示的最小间隔。 */
    static final long IP_PROMPT_INTERVAL_US = 30000000L;
    /** 提示里设备名的最大字数（超出加"…"）。 */
    static final int MAX_NAME_CHARS = 30;

    private final Map<String, Long> approvedUntil = new HashMap<String, Long>();
    private final Map<String, Long> deniedUntil = new HashMap<String, Long>();
    /** 已被 decide 消费、但会话还没真正接管的批准（HELLO_ACK 没发出去时 {@link #refund} 退还）。 */
    private final Map<String, Long> consumedUntil = new HashMap<String, Long>();
    /** 每个来源 IP 最近一次弹提示：设备 key 和时刻。 */
    private final Map<String, String> ipPromptKey = new HashMap<String, String>();
    private final Map<String, Long> ipPromptAt = new HashMap<String, Long>();
    private String promptKey;
    private String promptName = "";
    private long promptLastRequestUs;

    /**
     * 判定一个新连接。
     *
     * @param id        新连接 HELLO 里的 id（可为空串）
     * @param remoteIp  来源 IP（缺 id 时用来区分设备）
     * @param currentId 当前会话的 id；null 表示电视空闲
     * @return null = 接受；否则是 HELLO_ACK 的 reason（{@link Protocol#REASON_NEED_CONFIRM} /
     *         {@link Protocol#REASON_BUSY} / {@link Protocol#REASON_DENIED}）
     */
    synchronized String decide(String id, String name, String remoteIp, String currentId, long nowUs) {
        expire(nowUs);
        if (currentId == null) return null;
        boolean hasId = id != null && !id.isEmpty();
        if (hasId && id.equals(currentId)) return null;
        String key = key(id, remoteIp);
        if (deniedUntil.containsKey(key)) return Protocol.REASON_DENIED;
        Long approved = approvedUntil.remove(key);
        if (approved != null) {
            consumedUntil.put(key, approved);
            if (key.equals(promptKey)) promptKey = null;
            return null;
        }
        if (promptVisible(nowUs)) {
            // 提示显示期间只认第一个请求者：它的重试刷新时间；别的设备不换提示，回 busy
            if (!key.equals(promptKey)) return Protocol.REASON_BUSY;
            promptLastRequestUs = nowUs;
            return Protocol.REASON_NEED_CONFIRM;
        }
        String lastKey = ipPromptKey.get(remoteIp);
        Long lastAt = ipPromptAt.get(remoteIp);
        if (lastKey != null && !lastKey.equals(key) && lastAt != null && nowUs - lastAt < IP_PROMPT_INTERVAL_US) {
            // 同一 IP 30 秒内换了设备来请求：不弹新提示，回 busy
            return Protocol.REASON_BUSY;
        }
        if (!key.equals(lastKey)) {
            ipPromptKey.put(remoteIp, key);
            ipPromptAt.put(remoteIp, nowUs);
        }
        promptKey = key;
        promptName = sanitizeName(name);
        promptLastRequestUs = nowUs;
        return Protocol.REASON_NEED_CONFIRM;
    }

    /** 去掉控制字符（换行等，连续空白并成一个空格），截到 {@link #MAX_NAME_CHARS} 字。 */
    static String sanitizeName(String name) {
        if (name == null) return "另一台手机";
        StringBuilder sb = new StringBuilder();
        boolean space = false;
        int count = 0;
        boolean cut = false;
        for (int i = 0; i < name.length(); ) {
            int cp = name.codePointAt(i);
            i += Character.charCount(cp);
            boolean blank = Character.isISOControl(cp) || Character.isWhitespace(cp) || Character.isSpaceChar(cp)
                    || Character.getType(cp) == Character.FORMAT;
            if (blank) {
                space = sb.length() > 0;
                continue;
            }
            if (count >= MAX_NAME_CHARS) {
                cut = true;
                break;
            }
            if (space) {
                sb.append(' ');
                space = false;
                if (++count >= MAX_NAME_CHARS) {
                    cut = true;
                    break;
                }
            }
            sb.appendCodePoint(cp);
            count++;
        }
        String s = sb.toString().trim();
        if (s.isEmpty()) return "另一台手机";
        return cut ? s + "…" : s;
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

    /** 被接受后 HELLO_ACK 没发出去（会话没接管成）：把这次消费的批准退还（仍按原来的 60 秒有效期）。 */
    synchronized void refund(String id, String remoteIp, long nowUs) {
        String key = key(id, remoteIp);
        Long until = consumedUntil.remove(key);
        if (until != null && until > nowUs) approvedUntil.put(key, until);
    }

    /** 清空全部状态（单元测试用：MirrorHub 里的实例是进程级的）。 */
    synchronized void reset() {
        approvedUntil.clear();
        deniedUntil.clear();
        consumedUntil.clear();
        ipPromptKey.clear();
        ipPromptAt.clear();
        promptKey = null;
        promptName = "";
        promptLastRequestUs = 0;
    }

    /** 会话已接管成功：消费的批准不再退还。 */
    synchronized void settle(String id, String remoteIp) {
        consumedUntil.remove(key(id, remoteIp));
    }

    private static String key(String id, String remoteIp) {
        return id != null && !id.isEmpty() ? "id:" + id : "ip:" + remoteIp;
    }

    private void expire(long nowUs) {
        expire(approvedUntil, nowUs);
        expire(deniedUntil, nowUs);
        expire(consumedUntil, nowUs);
        for (Iterator<Map.Entry<String, Long>> it = ipPromptAt.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Long> e = it.next();
            if (nowUs - e.getValue() >= IP_PROMPT_INTERVAL_US) {
                ipPromptKey.remove(e.getKey());
                it.remove();
            }
        }
    }

    private static void expire(Map<String, Long> m, long nowUs) {
        for (Iterator<Map.Entry<String, Long>> it = m.entrySet().iterator(); it.hasNext(); ) {
            if (it.next().getValue() <= nowUs) it.remove();
        }
    }
}
