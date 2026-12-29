package com.jinyule.mirror.proto;

/**
 * UI 重设计新增协议字段（BEHAVIOR-SPEC §5 P1、P3、P4、P6）的写入、解析和钳范围。
 *
 * <p>约定：对端给的数不可信。数值超范围一律钳住；缺字段或解析失败当作没带（返回 {@link #ABSENT} 或 null），
 * 由调用方退回老版本行为。proto 仍为 1，老版本忽略这些 key。
 */
public final class ProtocolFields {
    private ProtocolFields() {}

    /** 数值字段没带或解析失败。 */
    public static final long ABSENT = -1L;

    public static long clamp(long v, long min, long max) {
        return v < min ? min : (v > max ? max : v);
    }

    /** 读一个非负毫秒字段：没带 / 不是整数 → {@link #ABSENT}；否则钳到 [0, max]。 */
    static long readMs(KeyValues kv, String key, long max) {
        if (kv == null || !kv.has(key)) return ABSENT;
        String v = kv.get(key, "").trim();
        long n;
        try {
            n = Long.parseLong(v);
        } catch (NumberFormatException e) {
            return ABSENT;
        }
        return clamp(n, 0, max);
    }

    // ---------------- P1：HELLO 的 waitMs / waitLeftMs（S→R） ----------------

    /** 手机写 HELLO 时调用：两个值各自钳到范围后写入。 */
    public static KeyValues putWait(KeyValues hello, long waitMs, long waitLeftMs) {
        hello.put(Protocol.KEY_WAIT_MS, clamp(waitMs, 0, Protocol.MAX_WAIT_MS));
        hello.put(Protocol.KEY_WAIT_LEFT_MS, clamp(waitLeftMs, 0, Protocol.MAX_WAIT_LEFT_MS));
        return hello;
    }

    /** P8：只接受 32 个小写十六进制字符。无效的撤回不能降级成旧式按 id 取消。 */
    public static String waitId(KeyValues kv) {
        String id = kv.get(Protocol.KEY_WAIT_ID, "");
        if (id.length() != 32) return null;
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            if (!(c >= '0' && c <= '9' || c >= 'a' && c <= 'f')) return null;
        }
        return id;
    }

    /** 本轮已等毫秒数，钳到 [0, 600000]；没带（老手机）或解析失败返回 {@link #ABSENT}。 */
    public static long waitMs(KeyValues hello) {
        return readMs(hello, Protocol.KEY_WAIT_MS, Protocol.MAX_WAIT_MS);
    }

    /** 本轮预算剩余毫秒数，钳到 [0, 120000]；没带或解析失败返回 {@link #ABSENT}。 */
    public static long waitLeftMs(KeyValues hello) {
        return readMs(hello, Protocol.KEY_WAIT_LEFT_MS, Protocol.MAX_WAIT_LEFT_MS);
    }

    /** 手机这一轮的等待预算即将用完（waitLeftMs 有值且 ≤ 1000）：R 不弹 / 立即收起换手机提示（A6）。没带时 false。 */
    public static boolean isWaitAlmostOver(long waitLeftMs) {
        return waitLeftMs != ABSENT && waitLeftMs <= Protocol.WAIT_ALMOST_OVER_MS;
    }

    // ---------------- P3：HELLO_ACK / CAPS 的 pipeline（R→S） ----------------

    /** 电视写 HELLO_ACK / CAPS 时调用；只接受 vo / codec。 */
    public static KeyValues putPipeline(KeyValues kv, String pipeline) {
        if (!Protocol.PIPELINE_VO.equals(pipeline) && !Protocol.PIPELINE_CODEC.equals(pipeline)) {
            throw new IllegalArgumentException("未知 pipeline: " + pipeline);
        }
        return kv.put(Protocol.KEY_PIPELINE, pipeline);
    }

    /**
     * 读 pipeline：返回 {@link Protocol#PIPELINE_VO} / {@link Protocol#PIPELINE_CODEC}（可以用 == 比较）；
     * 没带（老电视）或未知取值返回 null，手机退回按 maxFps 推断（A13）。
     */
    public static String pipeline(KeyValues kv) {
        if (kv == null) return null;
        String v = kv.get(Protocol.KEY_PIPELINE, "").trim();
        if (Protocol.PIPELINE_VO.equals(v)) return Protocol.PIPELINE_VO;
        if (Protocol.PIPELINE_CODEC.equals(v)) return Protocol.PIPELINE_CODEC;
        return null;
    }

    // ---------------- P4：denied 的 retryAfterMs / denyScope（R→S） ----------------

    /**
     * 电视写 denied 的 HELLO_ACK 时调用（调用方另写 accepted=0、reason=denied）。
     * denyScope 只能是 busy / idle（其他值按 busy 写）；retryAfterMs 钳到 [0, 60000]。A15 的 idle 约定传 0。
     */
    public static KeyValues putDeny(KeyValues ack, String denyScope, long retryAfterMs) {
        String scope = Protocol.DENY_SCOPE_IDLE.equals(denyScope) ? Protocol.DENY_SCOPE_IDLE : Protocol.DENY_SCOPE_BUSY;
        ack.put(Protocol.KEY_DENY_SCOPE, scope);
        ack.put(Protocol.KEY_RETRY_AFTER_MS, clamp(retryAfterMs, 0, Protocol.MAX_RETRY_AFTER_MS));
        return ack;
    }

    /** 手机解析出的拒绝信息（A26）。 */
    public static final class Denial {
        /** {@link Protocol#DENY_SCOPE_BUSY} 或 {@link Protocol#DENY_SCOPE_IDLE}（可以用 == 比较）。 */
        public final String scope;
        /** 已钳到 [0, 60000]。 */
        public final long retryAfterMs;
        /** 两个字段都没带（老电视）：按 busy + 60 秒处理。 */
        public final boolean legacy;

        Denial(String scope, long retryAfterMs, boolean legacy) {
            this.scope = scope;
            this.retryAfterMs = retryAfterMs;
            this.legacy = legacy;
        }

        public boolean isIdle() {
            return scope == Protocol.DENY_SCOPE_IDLE;
        }

        /** 倒数秒数 N = ceil(retryAfterMs / 1000)；idle 不倒数，返回 0。 */
        public int retryAfterSeconds() {
            return isIdle() ? 0 : (int) ((retryAfterMs + 999) / 1000);
        }

        @Override
        public String toString() {
            return "Denial{" + scope + ", " + retryAfterMs + "ms" + (legacy ? ", legacy" : "") + "}";
        }
    }

    /**
     * 解析 denied 的 HELLO_ACK（调用方已判定 reason=denied）。规则（A26 / §5 P4）：
     * <ul>
     *   <li>denyScope：idle → idle；busy、未知取值、没带 → busy；</li>
     *   <li>retryAfterMs：钳到 [0, 60000]；没带或解析失败时 busy 按 60000（老电视的 60 秒窗口）、idle 按 0。</li>
     * </ul>
     */
    public static Denial denial(KeyValues ack) {
        boolean hasScope = ack != null && ack.has(Protocol.KEY_DENY_SCOPE);
        boolean hasRetry = ack != null && ack.has(Protocol.KEY_RETRY_AFTER_MS);
        String raw = hasScope ? ack.get(Protocol.KEY_DENY_SCOPE, "").trim() : "";
        String scope = Protocol.DENY_SCOPE_IDLE.equals(raw) ? Protocol.DENY_SCOPE_IDLE : Protocol.DENY_SCOPE_BUSY;
        long retry = readMs(ack, Protocol.KEY_RETRY_AFTER_MS, Protocol.MAX_RETRY_AFTER_MS);
        if (retry == ABSENT) {
            retry = scope == Protocol.DENY_SCOPE_IDLE ? 0 : Protocol.LEGACY_DENY_RETRY_AFTER_MS;
        }
        return new Denial(scope, retry, !hasScope && !hasRetry);
    }

    // ---------------- P6：MIRROR_HERE / HELLO_ACK 的 tvId（R→S） ----------------

    /** tvId 是否可用：1–64 个字符，只含字母、数字、'-'、'_'、'.'（UUID 满足；手机会把它存进以 Tab / 换行分隔的历史）。 */
    public static boolean isValidTvId(String id) {
        if (id == null || id.isEmpty() || id.length() > Protocol.MAX_TV_ID_LENGTH) return false;
        for (int i = 0; i < id.length(); i++) {
            char c = id.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '-' || c == '_' || c == '.';
            if (!ok) return false;
        }
        return true;
    }

    /** 写 tvId；null / 非法时不写（字段可选）。 */
    public static KeyValues putTvId(KeyValues kv, String tvId) {
        if (isValidTvId(tvId)) kv.put(Protocol.KEY_TV_ID, tvId);
        return kv;
    }

    /** 读 tvId（去首尾空白）；没带（老电视）或非法返回 null，手机按 host:port 识别。 */
    public static String tvId(KeyValues kv) {
        if (kv == null || !kv.has(Protocol.KEY_TV_ID)) return null;
        String v = kv.get(Protocol.KEY_TV_ID, "").trim();
        return isValidTvId(v) ? v : null;
    }

    // ---------------- P10：MIRROR_HERE / HELLO_ACK 的 pairQr（R→S） ----------------

    /**
     * 电视能显示配对二维码的协议版本：没带（老电视）、不是整数、≤ 0 → 0（不能显示）。
     * 手机只对返回值 ≥ 1 的电视发 PAIR_QR，按 min(自己, 电视) 说话。
     */
    public static int pairQrVersion(KeyValues kv) {
        if (kv == null || !kv.has(Protocol.KEY_PAIR_QR)) return 0;
        String v = kv.get(Protocol.KEY_PAIR_QR, "").trim();
        long n;
        try {
            n = Long.parseLong(v);
        } catch (NumberFormatException e) {
            return 0;
        }
        if (n <= 0) return 0;
        return n > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) n;
    }

    /** 电视写 MIRROR_HERE / HELLO_ACK 时调用：写 pairQr={@link Protocol#PAIR_QR_VERSION}。 */
    public static void putPairQr(KeyValues kv) {
        kv.put(Protocol.KEY_PAIR_QR, Protocol.PAIR_QR_VERSION);
    }

    // ---------------- P12：HELLO_ACK 的 rejectCode（R→S） ----------------

    /** 电视的播放功能卡住了，不接。text 是给人看的一整句话，老手机原样显示。 */
    public static KeyValues putMediaStuck(KeyValues ack, String text) {
        return ack.put("accepted", 0).put("reason", text).put(Protocol.KEY_REJECT_CODE, Protocol.REJECT_MEDIA_STUCK);
    }

    /** 电视不接是因为它的播放功能卡住了。没带（老电视）、未知取值都是 false。 */
    public static boolean isMediaStuck(KeyValues ack) {
        return ack != null && Protocol.REJECT_MEDIA_STUCK.equals(ack.get(Protocol.KEY_REJECT_CODE, "").trim());
    }
}
