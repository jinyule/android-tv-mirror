package com.jinyule.mirror.receiver;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.ProtocolFields;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 换手机要在电视上确认（DESIGN 第 4 节，用户决定 2026-12-17；BEHAVIOR-SPEC A5 / A6 / A7 / A15 / A26）。
 * 纯逻辑，时间由调用方传入（微秒）。
 * - 电视空闲且手机是认识的，或新连接的 id 和当前会话相同：直接接受（A15 的「空闲时也拒绝」标记例外，见下）；
 * - 第一次来访（BEHAVIOR-SPEC 第 51 节）：电视空闲、手机不认识（{@link Request#trusted}）时也要在电视上同意，用同一套
 *   提示 / 批准 / 拒绝 / 预算，{@link Prompt#firstVisit} 为 true，由 {@link FirstVisitActivity} 显示。和换手机不同的地方：
 *   拒绝以后同一来源 IP 的其他陌生设备也等 60 秒；整台电视 {@link #FIRST_PROMPT_WINDOW_US} 内最多弹 {@link #FIRST_PROMPT_MAX} 次
 *   没被同意的；一次最多显示 {@link #FIRST_PROMPT_MAX_SHOW_US}。认识的手机和扫过码的不受这些限制；
 * - 抄了别人 id、证明对不上的（{@link Request#disputed}）当成没有 id 的另一台设备，按来源 IP 记；
 * - 电视正在投另一台手机（id 不同或缺失）：60 秒内被批准过的接受；60 秒内被拒绝过的回 denied；
 *   否则回 need_confirm，并在电视上提示（最后一次请求 5 秒后自动消失）；
 * - 缺 id 的设备（如 testsender）一律按"不同设备"处理；它的批准/拒绝按来源 IP 记。
 * - 提示显示期间只认第一个请求者，别的设备再来回 busy，不换提示；设备名去掉控制字符、截到 30 字。
 *   同一来源 IP 30 秒内只能为一个设备弹提示（防止局域网里的设备不停换 id 刷屏），被限频的请求也回 busy。
 *   need_confirm 只回给电视上正显示着它的提示的那台设备（Fable 第三次复检 R2）。
 * - A6：提示上显示「已请求 m:ss」。起点优先用手机 HELLO 带的 waitMs（每次请求重算，差 ≥1 秒才修正），
 *   没带就用本请求周期里第一次看到这个 key 的时刻（busy 的请求也算）；有 waitLeftMs 时到截止 + 1.5 秒立即收起；
 *   waitLeftMs ≤ 1 秒（手机预算将尽）：照常回 need_confirm，但不弹提示，已显示的立即收起并结束请求周期。
 * - A15：主页键离开（{@link #onTvExit}）时，正在提示的、最近 5 秒收到 busy 的、已批准还没连上的手机都记为拒绝：
 *   照常记 60 秒拒绝，另记「空闲时也拒绝」标记，给这个 key 送达一次 denied（{@link #onDenyDelivered}）后清除，
 *   送达不了时的上限为它最近一次的 waitLeftMs + 2 秒（老手机 120 秒）。
 * - A26：每一个 denied 都带 denyScope（idle / busy）和 retryAfterMs（本次拒绝所依据窗口的剩余，[0, 60000]）。
 *   用户在提示上按过确认或返回时清掉该来源 IP 的限频（§1.3：NAT 后面多台手机共用一个来源 IP，不能误伤）。
 * - id 不是认证（DESIGN 第 4 节）：明文传输。认不认识由 {@link TrustStore} 按密钥证明判定，老手机才只看 id。
 */
final class TakeoverPolicy {
    static final long APPROVE_US = 60000000L;
    static final long DENY_US = 60000000L;
    static final long PROMPT_HIDE_US = 5000000L;
    /** 同一来源 IP 为不同设备弹提示的最小间隔。 */
    static final long IP_PROMPT_INTERVAL_US = 30000000L;
    /** 提示里设备名的最大字数（超出加"…"）。 */
    static final int MAX_NAME_CHARS = 30;
    /** A6：到了手机给的截止时刻后再留多久才收起提示。 */
    static final long DEADLINE_GRACE_US = 1500000L;
    /** A6：手机算的起点和已显示的差这么多才修正（避免数字来回跳）。 */
    static final long START_CORRECT_US = 1000000L;
    /** A15：「空闲时也拒绝」标记送达不了时，在最近一次 waitLeftMs 之外再留多久。 */
    static final long EXIT_DENY_EXTRA_MS = 2000L;
    /** A15：老手机（没带 waitLeftMs）的标记上限。 */
    static final long EXIT_DENY_OLD_PHONE_US = 120000000L;
    /**
     * 观察 1（协调者采纳）：主页键离开时当前手机的「空闲时也拒绝」上限（新手机）：
     * 手机重连预算 30 秒（sender RetryPolicy.RECONNECT_BUDGET_MS，从手机发现断线时起算）
     * + 手机发现断线最多晚约 10 秒（读超时）+ 2 秒。老手机仍按 {@link #EXIT_DENY_OLD_PHONE_US}。
     */
    static final long EXIT_DENY_CURRENT_US = (30000L + 10000L + EXIT_DENY_EXTRA_MS) * 1000L;

    /** 第一次来访：这段时间里最多弹几次没被同意的提示（防止不停换 id、换 IP 刷屏；扫码不受限）。 */
    static final int FIRST_PROMPT_MAX = 6;
    static final long FIRST_PROMPT_WINDOW_US = 30L * 60 * 1000000L;
    /** 第一次来访的提示一次最多显示多久（手机的预算是 120 秒；一直自称还有时间的在这里截住）。 */
    static final long FIRST_PROMPT_MAX_SHOW_US = 125000000L;

    /** 一次连接请求（HELLO 里和判定有关的字段）。waitMs / waitLeftMs 为 -1 表示没带。默认是不认识的手机。 */
    static final class Request {
        final String id;
        final String name;
        final String remoteIp;
        final long waitMs;
        final long waitLeftMs;
        /** 认识的手机：记住过、带着有效的扫码令牌，或刚断线重连。 */
        private boolean trusted;
        /** 用了某台记住的手机的 id，证明却对不上。 */
        private boolean disputed;
        /** 现在不方便问（正在显示配对码）：先排队。 */
        private boolean hold;

        /** 只辨别等待轮次，不参与 key、信任或权限判定。 */
        final String waitId;
        final long readOrder;

        Request(String id, String name, String remoteIp, long waitMs, long waitLeftMs) {
            this(id, name, remoteIp, waitMs, waitLeftMs, null);
        }

        Request(String id, String name, String remoteIp, long waitMs, long waitLeftMs, String waitId) {
            this(id, name, remoteIp, waitMs, waitLeftMs, waitId, 0);
        }

        Request(String id, String name, String remoteIp, long waitMs, long waitLeftMs, String waitId, long readOrder) {
            this.readOrder = readOrder;
            this.waitId = waitId;
            this.id = id == null ? "" : id;
            this.name = name;
            this.remoteIp = remoteIp == null ? "" : remoteIp;
            this.waitMs = waitMs < 0 ? -1 : Math.min(waitMs, Protocol.MAX_WAIT_MS);
            this.waitLeftMs = waitLeftMs < 0 ? -1 : Math.min(waitLeftMs, Protocol.MAX_WAIT_LEFT_MS);
        }

        Request trusted(boolean v) {
            trusted = v;
            return this;
        }

        Request disputed(boolean v) {
            disputed = v;
            return this;
        }

        Request hold(boolean v) {
            hold = v;
            return this;
        }

        /** 冒用 id 的不能和真手机共用批准 / 拒绝。 */
        String key() {
            return TakeoverPolicy.key(disputed ? "" : id, remoteIp);
        }
    }

    /** 判定结果。{@link #reason} 为 null 表示接受；denied 时带 {@link #denyScope} 和 {@link #retryAfterMs}。 */
    static final class Decision {
        final String reason;
        /** 设备 key（拒绝送达后用它回调 {@link #onDenyDelivered}）。 */
        final String key;
        final String denyScope;
        final long retryAfterMs;
        /** 没接受时：这台手机是第一次来访（不是要换掉正在投的手机）。 */
        boolean firstVisit;
        /** 没接受时：手机等到放弃也轮不到电视来问，只能扫码（第一次来访才有）。 */
        boolean scanOnly;
        /** 接受时用掉的电视端批准；null = 没用到。 */
        Approval approval;
        private String waitId;
        private long exitGeneration;

        private Decision(String reason, String key, String denyScope, long retryAfterMs) {
            this.reason = reason;
            this.key = key;
            this.denyScope = denyScope;
            this.retryAfterMs = retryAfterMs;
        }

        boolean accepted() {
            return reason == null;
        }

        boolean denied() {
            return Protocol.REASON_DENIED.equals(reason);
        }

        @Override
        public String toString() {
            if (reason == null) return "接受";
            if (denyScope == null) return reason + (firstVisit ? "（第一次来访）" : "");
            return reason + "（" + (firstVisit ? "第一次来访，" : "") + denyScope + "，" + retryAfterMs + "ms 后可再请求）";
        }
    }

    /** 提示的界面快照（A6 / A7）。 */
    static final class Prompt {
        static final Prompt NONE = new Prompt(false, "", 0, -1, 0, 0, false);
        final boolean visible;
        final String name;
        /** 「已请求」的起点（本地单调时钟，微秒）。 */
        final long startUs;
        /** 手机预算的截止时刻；-1 表示不知道（老手机）。 */
        final long deadlineUs;
        /** 电视上开始显示这个提示的时刻（A7 的 8 秒从这里算）。 */
        final long shownAtUs;
        /** 第几个提示（每个新的请求周期加一，界面据此从居中重新开始）。 */
        final int cycle;
        /** 第一次来访（{@link FirstVisitActivity} 显示）；false = 换手机（播放页显示）。 */
        final boolean firstVisit;
        /** 来的是没记住过的手机，同意以后会记住（换手机长条据此改副文）。 */
        boolean willRemember;

        /** 换手机的提示。 */
        Prompt(boolean visible, String name, long startUs, long deadlineUs, long shownAtUs, int cycle) {
            this(visible, name, startUs, deadlineUs, shownAtUs, cycle, false);
        }

        Prompt(boolean visible, String name, long startUs, long deadlineUs, long shownAtUs, int cycle, boolean firstVisit) {
            this.visible = visible;
            this.name = name;
            this.startUs = startUs;
            this.deadlineUs = deadlineUs;
            this.shownAtUs = shownAtUs;
            this.cycle = cycle;
            this.firstVisit = firstVisit;
        }
    }

    /**
     * 主页键离开时的当前会话（观察 1）。
     *
     * @param key        当前会话的设备 key（{@link #key}）
     * @param waitFields 它的 HELLO 带了 waitMs / waitLeftMs（新手机）
     * @param mark       要不要把它记为「空闲时也拒绝」（链路看起来断着时才记，见 MirrorHub.onTvExit）
     */
    static final class Current {
        final String key;
        final boolean waitFields;
        final boolean mark;

        Current(String key, boolean waitFields, boolean mark) {
            this.key = key;
            this.waitFields = waitFields;
            this.mark = mark;
        }
    }

    /** 电视上的一次同意。按来源 IP 记的（没有 id 的、冒名的）还要对上当时的 id，同一 IP 上别的设备不能拿去用。 */
    static final class Approval {
        final String key;
        final String id;
        final long untilUs;
        final String waitId;

        // 只有在等首包时才可能交给同机重连。记准入对象，避免把资格交给已撤回或被替换的握手。
        private Decision successor;

        Approval(String key, String id, long untilUs, String waitId) {
            this.key = key;
            this.id = id;
            this.waitId = waitId;
            this.untilUs = untilUs;
        }

        // 每次消费或交接都用独立对象，仍沿用最初的期限。轮次只决定哪次撤回能取消本次退还。
        Approval forAttempt(String tag) {
            return new Approval(key, id, untilUs, tag);
        }

        boolean matchesWithdrawal(String source, String phone, String tag) {
            return key.equals(source) && id.equals(phone) && Objects.equals(waitId, tag);
        }
    }

    /** 一台手机在当前请求周期里的请求记录（A6 本地计时、A15 busy 对象）。 */
    private static final class Seen {
        String id;
        String waitId;
        long firstUs;
        long lastUs;
        long lastBusyUs = -1;
        long waitLeftMs = -1;
    }

    // P8：全电视共享上限，记到最长等待预算。只在合法刷新、换轮或首次撤回时续期。
    static final int ROUND_LIMIT = 256;
    static final long ROUND_TTL_US = Protocol.MAX_WAIT_LEFT_MS * 1000L;
    private final ArrayDeque<Round> rounds = new ArrayDeque<>();

    private static final class Round {
        final String key;
        final String id;
        final String ip;
        final String tag;
        final long firstRead;
        boolean retired;
        long untilUs;

        Round(String key, String id, String ip, String tag, long firstRead) {
            this.ip = ip;
            this.key = key;
            this.id = id;
            this.tag = tag;
            this.firstRead = firstRead;
        }
    }

    private void remember(Round round, boolean retired, long nowUs) {
        rounds.remove(round);
        if (rounds.size() == ROUND_LIMIT) rounds.removeFirst();
        round.retired = retired;
        round.untilUs = nowUs + ROUND_TTL_US;
        rounds.addLast(round);
    }

    /** 同源旧轮不能凭另一个握手线程更晚进入 decide 就重新成为当前轮。 */
    private boolean recordIfCurrent(Request r, String key, long nowUs) {
        Round current = null;
        boolean earlier = false;
        for (Round round : rounds) {
            if (!round.id.equals(r.id)) continue;
            // 等槽位期间另一连接可能已推进证明计数。即使旧包现在按 IP 判，也不能让它重新排队。
            boolean sameKey = round.key.equals(key);
            if (!sameKey && !(r.disputed && r.remoteIp.equals(round.ip))) continue;
            if (round.retired && round.tag.equals(r.waitId)) return false;
            if (sameKey && !round.retired) current = round;
            if (r.readOrder > 0 && r.readOrder < round.firstRead) earlier = true;
        }
        if (current != null && current.tag.equals(r.waitId)) {
            remember(current, false, nowUs);
            return true;
        }
        // 无标签仍按旧端处理。新的有效标签没有可排序的手机端序号，只能按电视首次观察的顺序。
        if (r.waitId != null && earlier) {
            remember(new Round(key, r.id, r.remoteIp, r.waitId, r.readOrder), true, nowUs);
            return false;
        }
        if (current != null) remember(current, true, nowUs);
        if (r.waitId != null) remember(new Round(key, r.id, r.remoteIp, r.waitId, r.readOrder), false, nowUs);
        return true;
    }

    private void retire(String key, String id, String ip, String tag, long nowUs) {
        if (tag == null) return;
        for (Round round : rounds) {
            if (round.key.equals(key) && round.id.equals(id) && round.tag.equals(tag)) {
                if (!round.retired) remember(round, true, nowUs);
                return;
            }
        }
        // BYE 也可能先于首个 HELLO 处理。只结束精确匹配的轮次，不能顶掉同源的当前轮。
        remember(new Round(key, id, ip, tag, 0), true, nowUs);
    }

    private final Map<String, Approval> approved = new HashMap<String, Approval>();
    private final Map<String, Long> deniedUntil = new HashMap<String, Long>();
    /** 已被 decide 消费、但会话还没真正接管的批准（HELLO_ACK 没发出去时 {@link #refund} 退还）。 */
    private final Map<String, Approval> consumed = new HashMap<String, Approval>();
    /** 唯一已启动但尚未听到首包的会话。仍可撤回退还资格，已不属于 A15 等待队列。 */
    private Approval awaitingFirstMessage;
    /** A15：「空闲时也拒绝」标记及其上限。 */
    private final Map<String, Long> exitDenied = new HashMap<String, Long>();
    private final Map<String, Seen> seen = new HashMap<String, Seen>();
    /** 每个 key 最近一次 HELLO 带的 waitLeftMs（m2：批准 / 消费时 seen 已删，A15 上限仍要用它）。 */
    private final Map<String, Long> lastWaitLeftMs = new HashMap<String, Long>();
    /** 每个来源 IP 最近一次弹提示：设备 key 和时刻。 */
    private final Map<String, String> ipPromptKey = new HashMap<String, String>();
    private final Map<String, Long> ipPromptAt = new HashMap<String, Long>();
    /** 第一次来访：被拒以后，这个来源 IP 的陌生设备到什么时候才能再弹。 */
    private final Map<String, Long> firstIpHoldUntil = new HashMap<String, Long>();
    /** 第一次来访：最近几次弹提示的时刻（同意一次就清空）。 */
    private final ArrayDeque<Long> firstPrompts = new ArrayDeque<Long>();
    private String promptKey;
    private String promptWaitId;
    /** 提示所属设备自报的 id（冒名的 key 不是 id，撤回请求时靠它对上）。 */
    private String promptId = "";
    private boolean promptFirst;
    private boolean promptNew;
    private String promptName = "";
    /** 提示所属设备的来源 IP（用户处理过提示时清掉它的限频，§1.3）。 */
    private String promptIp;
    private long promptLastRequestUs;
    private long promptStartUs;
    private long promptDeadlineUs = -1;
    private long promptShownAtUs;
    private int promptCycle;
    /** 退出之前接受的会话，异步清理时不能恢复批准。 */
    private long exitGeneration;

    /**
     * 判定一个新连接。
     *
     * @param currentId 当前会话的 id；null 表示电视空闲
     */
    synchronized Decision decide(Request r, String currentId, long nowUs) {
        expire(nowUs);
        String key = r.key();
        // 不调用 busy(sn, ...)，它会刷新 A15 的排队记录。也不能替新轮送达 denied 或消费批准。
        if (!recordIfCurrent(r, key, nowUs)) return new Decision(Protocol.REASON_BUSY, key, null, 0);
        boolean sameAsCurrent = !r.disputed && !r.id.isEmpty() && r.id.equals(currentId);
        // A15：主页键离开时记下的拒绝，电视空闲时也生效（判空闲之前先查）
        if (exitDenied.containsKey(key) && !sameAsCurrent) {
            if (currentId == null) return deny(key, Protocol.DENY_SCOPE_IDLE, 0);
            return deny(key, Protocol.DENY_SCOPE_BUSY, remainingMs(deniedUntil, key, nowUs));
        }
        if (sameAsCurrent || currentId == null && r.trusted) {
            // M1：直接接受的手机，它自己的请求周期到此结束——提示收起、busy 记录和没用上的批准都清掉，
            // 否则提示会盖在它自己的会话上劫持按键，主页键时它还会被当成「等待中的手机」记为拒绝
            if (key.equals(promptKey)) {
                // 等同意的时候去扫了码：这次不算没人理
                if (promptFirst) firstPrompts.clear();
                endPrompt();
            }
            seen.remove(key);
            approved.remove(key);
            Decision d = accept(key, r.waitId);
            if (awaitingFirstMessage != null && awaitingFirstMessage.key.equals(key)
                    && awaitingFirstMessage.id.equals(r.id)) awaitingFirstMessage.successor = d;
            return d;
        }
        Decision d = ask(r, key, currentId == null, nowUs);
        d.firstVisit = currentId == null && !d.accepted();
        d.scanOnly = d.firstVisit && Protocol.REASON_BUSY.equals(d.reason) && scanOnly(r, key, nowUs);
        return d;
    }

    /**
     * 排队的手机等到它放弃时，电视也不会来问它：没人在问、而限频到那时还没过去。还有别的提示亮着的说不准（同意一次就不限了），
     * 算排队；老手机没报还等多久，按 2 分钟算。
     */
    private boolean scanOnly(Request r, String key, long nowUs) {
        if (promptVisible(nowUs)) return false;
        long askableAt = nowUs;
        Long hold = firstIpHoldUntil.get(r.remoteIp);
        if (hold != null) askableAt = Math.max(askableAt, hold);
        if (firstPrompts.size() >= FIRST_PROMPT_MAX) {
            askableAt = Math.max(askableAt, firstPrompts.peekFirst() + FIRST_PROMPT_WINDOW_US);
        }
        Long ipAt = ipPromptAt.get(r.remoteIp);
        if (ipAt != null && !key.equals(ipPromptKey.get(r.remoteIp))) {
            askableAt = Math.max(askableAt, ipAt + IP_PROMPT_INTERVAL_US);
        }
        long waitMs = r.waitLeftMs >= 0 ? r.waitLeftMs : Protocol.MAX_WAIT_LEFT_MS;
        return askableAt > nowUs && askableAt - nowUs >= waitMs * 1000L;
    }

    /** 要在电视上同意的两种情况：换手机（first=false）、第一次来访（first=true）。 */
    private Decision ask(Request r, String key, boolean first, long nowUs) {
        Seen sn = touch(key, r.waitLeftMs, nowUs);
        sn.id = r.id;
        sn.waitId = r.waitId;
        if (deniedUntil.containsKey(key)) return deny(key, Protocol.DENY_SCOPE_BUSY, remainingMs(deniedUntil, key, nowUs));
        Approval ok = approved.get(key);
        if (ok != null && ok.id.equals(r.id)) {
            approved.remove(key);
            Approval attempt = ok.forAttempt(r.waitId);
            consumed.put(key, attempt);
            if (key.equals(promptKey)) endPrompt();
            seen.remove(key);
            Decision d = accept(key, r.waitId);
            d.approval = attempt;
            return d;
        }
        boolean lastChance = ProtocolFields.isWaitAlmostOver(r.waitLeftMs);
        if (promptVisible(nowUs)) {
            // 提示显示期间只认第一个请求者：它的重试刷新时间；别的设备不换提示，回 busy
            if (!key.equals(promptKey) || !r.id.equals(promptId)) return busy(sn, key, nowUs);
            if (lastChance) {
                // 手机预算将尽：立即收起，结束这个请求周期（否则排队的手机在随后 5 秒内仍会收到 busy）
                endPrompt();
                seen.remove(key);
                return needConfirm(key);
            }
            if (first && promptFirst && nowUs - promptShownAtUs >= FIRST_PROMPT_MAX_SHOW_US) {
                endPrompt();
                seen.remove(key);
                deniedUntil.put(key, nowUs + DENY_US);
                return deny(key, Protocol.DENY_SCOPE_BUSY, DENY_US / 1000L);
            }
            if (first != promptFirst) {
                // 问到一半电视空闲了（或有认识的手机开始投了）：换一种问法，算新的一轮，免得按键落到没画出来的提示上
                promptFirst = first;
                promptShownAtUs = nowUs;
                promptCycle++;
            }
            promptLastRequestUs = nowUs;
            updatePromptTimes(r, sn, nowUs, false);
            return needConfirm(key);
        }
        // 预算将尽的请求不弹提示（再按确认基本来不及）
        if (lastChance) return needConfirm(key);
        String lastKey = ipPromptKey.get(r.remoteIp);
        Long lastAt = ipPromptAt.get(r.remoteIp);
        if (lastKey != null && !lastKey.equals(key) && lastAt != null && nowUs - lastAt < IP_PROMPT_INTERVAL_US) {
            // 同一 IP 30 秒内换了设备来请求：不弹新提示，回 busy
            return busy(sn, key, nowUs);
        }
        if (first) {
            if (r.hold || firstIpHoldUntil.containsKey(r.remoteIp) || firstPrompts.size() >= FIRST_PROMPT_MAX) {
                return busy(sn, key, nowUs);
            }
            firstPrompts.addLast(nowUs);
        }
        if (!key.equals(lastKey)) {
            ipPromptKey.put(r.remoteIp, key);
            ipPromptAt.put(r.remoteIp, nowUs);
        }
        promptKey = key;
        promptId = r.id;
        promptNew = !r.trusted && TrustStore.usableId(r.id);
        promptFirst = first;
        promptIp = r.remoteIp;
        promptName = sanitizeName(r.name);
        promptLastRequestUs = nowUs;
        promptShownAtUs = nowUs;
        promptCycle++;
        updatePromptTimes(r, sn, nowUs, true);
        return needConfirm(key);
    }

    private void updatePromptTimes(Request r, Seen sn, long nowUs, boolean fresh) {
        // 同一提示可能跨过息屏和唤醒。批准属于最后一次刷新此提示的请求，不能沿用旧撤回的轮次。
        promptWaitId = r.waitId;
        if (r.waitMs >= 0) {
            long start = nowUs - r.waitMs * 1000L;
            if (fresh || Math.abs(start - promptStartUs) >= START_CORRECT_US) promptStartUs = start;
        } else if (fresh) {
            promptStartUs = sn.firstUs;
        }
        if (r.waitLeftMs >= 0) {
            promptDeadlineUs = nowUs + r.waitLeftMs * 1000L;
        } else if (fresh) {
            promptDeadlineUs = -1;
        }
    }

    private Seen touch(String key, long waitLeftMs, long nowUs) {
        Seen sn = seen.get(key);
        if (sn == null) {
            sn = new Seen();
            sn.firstUs = nowUs;
            seen.put(key, sn);
        }
        sn.lastUs = nowUs;
        if (waitLeftMs >= 0) {
            sn.waitLeftMs = waitLeftMs;
            lastWaitLeftMs.put(key, waitLeftMs);
        }
        return sn;
    }

    private Decision accept(String key, String waitId) {
        Decision d = new Decision(null, key, null, 0);
        d.waitId = waitId;
        d.exitGeneration = exitGeneration;
        return d;
    }

    /** 电视离开之前接受的连接，即使异步清理还没跑完也不能再接管或取得重连宽限。 */
    synchronized boolean exited(Decision d) {
        return d != null && d.exitGeneration != exitGeneration;
    }

    private static Decision needConfirm(String key) {
        return new Decision(Protocol.REASON_NEED_CONFIRM, key, null, 0);
    }

    private static Decision busy(Seen sn, String key, long nowUs) {
        sn.lastBusyUs = nowUs;
        return new Decision(Protocol.REASON_BUSY, key, null, 0);
    }

    private static Decision deny(String key, String scope, long retryAfterMs) {
        return new Decision(Protocol.REASON_DENIED, key, scope, clampRetryAfter(retryAfterMs));
    }

    static long clampRetryAfter(long ms) {
        return Math.max(0, Math.min(Protocol.MAX_RETRY_AFTER_MS, ms));
    }

    private static long remainingMs(Map<String, Long> m, String key, long nowUs) {
        Long until = m.get(key);
        if (until == null) return 0;
        return (until - nowUs + 999L) / 1000L;
    }

    /** 去掉控制字符（换行等，连续空白并成一个空格），截到 {@link #MAX_NAME_CHARS} 字。 */
    static String sanitizeName(String name) {
        return sanitizeName(name, "另一台手机");
    }

    /** 同上，名字为空（或全是空白）时返回 fallback（m6：过渡页、结束卡、「上次」不该写「另一台手机」）。 */
    static String sanitizeName(String name, String fallback) {
        return cleanName(name, fallback, MAX_NAME_CHARS, "…");
    }

    /** 去掉换行、控制字符和半个表情，连着的空白并成一个空格，最多 max 个字；截掉过就在后面加 cutMark。 */
    static String cleanName(String name, String fallback, int max, String cutMark) {
        if (name == null) return fallback;
        StringBuilder sb = new StringBuilder();
        boolean space = false;
        int count = 0;
        boolean cut = false;
        for (int i = 0; i < name.length(); ) {
            int cp = name.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.getType(cp) == Character.SURROGATE) continue;
            boolean blank = Character.isISOControl(cp) || Character.isWhitespace(cp) || Character.isSpaceChar(cp)
                    || Character.getType(cp) == Character.FORMAT;
            if (blank) {
                space = sb.length() > 0;
                continue;
            }
            if (count >= max) {
                cut = true;
                break;
            }
            if (space) {
                sb.append(' ');
                space = false;
                if (++count >= max) {
                    cut = true;
                    break;
                }
            }
            sb.appendCodePoint(cp);
            count++;
        }
        String s = sb.toString().trim();
        if (s.isEmpty()) return fallback;
        return cut ? s + cutMark : s;
    }

    /** 提示是否还应显示：最后一次请求后 5 秒内，且没过手机预算截止 + 1.5 秒（A6）。 */
    synchronized boolean promptVisible(long nowUs) {
        if (promptKey == null || nowUs - promptLastRequestUs > PROMPT_HIDE_US) return false;
        return promptDeadlineUs < 0 || nowUs <= promptDeadlineUs + DEADLINE_GRACE_US;
    }

    synchronized String promptName() {
        return promptName;
    }

    /** 界面快照（A6 已等时长、A7 缩到角落的计时）。 */
    synchronized Prompt prompt(long nowUs) {
        if (!promptVisible(nowUs)) return Prompt.NONE;
        Prompt p = new Prompt(true, promptName, promptStartUs, promptDeadlineUs, promptShownAtUs, promptCycle, promptFirst);
        p.willRemember = promptNew;
        return p;
    }

    /** 确认键：批准提示里的设备 60 秒。没有提示时返回 false（按键不归提示处理）。 */
    synchronized boolean approve(long nowUs) {
        if (!promptVisible(nowUs)) return false;
        if (awaitingFirstMessage != null && promptKey.equals(awaitingFirstMessage.key)) awaitingFirstMessage = null;
        approved.put(promptKey, new Approval(promptKey, promptId, nowUs + APPROVE_US, promptWaitId));
        seen.remove(promptKey);
        firstPrompts.clear();
        clearIpLimit();
        endPrompt();
        return true;
    }

    /** 同上，但只对第 cycle 个提示生效：画面上画的是哪一台，按键就只能批准哪一台。 */
    synchronized boolean approve(int cycle, long nowUs) {
        return cycle == promptCycle && approve(nowUs);
    }

    /** 同 {@link #deny(long)}，只对第 cycle 个提示生效。 */
    synchronized boolean deny(int cycle, long nowUs) {
        return cycle == promptCycle && deny(nowUs);
    }

    /** 返回键：拒绝提示里的设备 60 秒。没有提示时返回 false。第一次来访时同一来源 IP 的其他陌生设备也等 60 秒。 */
    synchronized boolean deny(long nowUs) {
        if (!promptVisible(nowUs)) return false;
        deniedUntil.put(promptKey, nowUs + DENY_US);
        seen.remove(promptKey);
        if (promptFirst) firstIpHoldUntil.put(promptIp, nowUs + DENY_US);
        clearIpLimit();
        endPrompt();
        return true;
    }

    /**
     * §1.3（第 3 轮，NAT 下多台手机共用一个来源 IP）：来源 IP 限频只挡「没人处理就消失」的提示；
     * 用户在提示上按了确认或返回，就清掉这个来源 IP 的限频，同一 IP 后面的另一台手机可以立即弹自己的提示。
     */
    private void clearIpLimit() {
        if (promptIp == null) return;
        ipPromptKey.remove(promptIp);
        ipPromptAt.remove(promptIp);
    }

    /**
     * P8「取消请求」：手机取消 / 停止了这次换手机请求（发来 BYE）。它是正在提示的手机就立即收起提示，
     * 并结束它的请求周期（清掉 busy 记录、没用上的批准和本次退还资格），不记拒绝。
     *
     * @return 是否有状态变了（提示收起、或清掉了它的请求记录）
     */
    boolean cancel(String id, String remoteIp, long nowUs) {
        return cancel(id, remoteIp, null, nowUs);
    }

    synchronized boolean cancel(String id, String remoteIp, String waitId, long nowUs) {
        expire(nowUs);
        String key = key(id, remoteIp);
        if (id == null) id = "";
        String ipKey = key("", remoteIp);
        // 证明对不上的请求按 IP 记。提示消失后仍可按批准找回来源，同 IP 也须对上自报 id。
        Seen queued = seen.get(ipKey);
        Approval ok = approved.get(ipKey);
        Approval inFlight = consumed.get(ipKey);
        if ((ipKey.equals(promptKey) && id.equals(promptId) && Objects.equals(waitId, promptWaitId))
                || (queued != null && id.equals(queued.id) && Objects.equals(waitId, queued.waitId))
                || (ok != null && ok.matchesWithdrawal(ipKey, id, waitId))
                || (inFlight != null && inFlight.matchesWithdrawal(ipKey, id, waitId))
                || (awaitingFirstMessage != null && awaitingFirstMessage.matchesWithdrawal(ipKey, id, waitId))) {
            key = ipKey;
        }
        retire(key, id, remoteIp, waitId, nowUs);
        // 分别核对提示、排队和未用的批准。两端都没带轮次时才兼容旧式撤回。
        boolean changed = false;
        if (key.equals(promptKey) && matches(waitId, id, promptWaitId, promptId)) {
            // 请求方自己撤了：这个来源 IP 的限频也一并清掉，同一 IP 后面的另一台手机可以立即弹自己的提示（同 §1.3）
            clearIpLimit();
            endPrompt();
            changed = true;
        }
        Seen sn = seen.get(key);
        if (sn != null && matches(waitId, id, sn.waitId, sn.id)) {
            seen.remove(key);
            changed = true;
        }
        Approval a = approved.get(key);
        if (a != null && a.matchesWithdrawal(key, id, waitId)) {
            approved.remove(key);
            changed = true;
        }
        // P8 只撤回本次结算，不断开连接。先撤回再退还与先退还再撤回必须等价。
        Approval pending = consumed.get(key);
        if (pending != null && pending.matchesWithdrawal(key, id, waitId)) {
            consumed.remove(key);
            changed = true;
        }
        Approval live = awaitingFirstMessage;
        if (live != null && live.matchesWithdrawal(key, id, waitId)) {
            awaitingFirstMessage = null;
            changed = true;
        } else if (live != null && live.successor != null && live.key.equals(key)
                && live.id.equals(id) && Objects.equals(live.successor.waitId, waitId)) {
            live.successor = null;
            changed = true;
        }
        if (changed && !seen.containsKey(key) && !approved.containsKey(key) && !consumed.containsKey(key)) {
            lastWaitLeftMs.remove(key);
        }
        return changed;
    }

    private static boolean matches(String tag, String id, String storedTag, String storedId) {
        return Objects.equals(tag, storedTag) && (tag == null || id.equals(storedId));
    }

    /** 没有当前会话时的 {@link #onTvExit(long, Current)}。 */
    synchronized Set<String> onTvExit(long nowUs) {
        return onTvExit(nowUs, null);
    }

    /**
     * A15：播放页因离开而结束（tv_exit）。必须在断开当前会话之前调用（先记拒绝，再断开）。
     * 三类对象：正在显示提示的手机；最近 5 秒内请求过、收到 busy 的手机；已批准还没连上的手机（批准作废）。
     * 当前会话不属于这三类（m1：它由随后的 BYE tv_exit 处理），但 {@code current.mark} 时按观察 1 另记一次
     * 「空闲时也拒绝」（不记 60 秒拒绝）：链路断着时 BYE 送不到，手机会在重连预算内连回来把播放页拉回桌面。
     *
     * @param current 当前会话；null 表示没有（结束卡期间离开，m3）
     * @return 记为拒绝的 key（日志用）
     */
    synchronized Set<String> onTvExit(long nowUs, Current current) {
        expire(nowUs);
        exitGeneration++;
        awaitingFirstMessage = null;
        String curKey = current == null ? null : current.key;
        Set<String> keys = new LinkedHashSet<String>();
        if (promptVisible(nowUs)) keys.add(promptKey);
        for (Map.Entry<String, Seen> e : seen.entrySet()) {
            Seen sn = e.getValue();
            if (sn.lastBusyUs >= 0 && nowUs - sn.lastBusyUs <= PROMPT_HIDE_US) keys.add(e.getKey());
        }
        keys.addAll(approved.keySet());
        keys.addAll(consumed.keySet());
        if (curKey != null) {
            keys.remove(curKey);
            approved.remove(curKey);
            consumed.remove(curKey);
        }
        for (String k : keys) {
            deniedUntil.put(k, nowUs + DENY_US);
            approved.remove(k);
            consumed.remove(k);
            // m2：批准 / 消费时 seen 已删，上限用单独记下的最近一次 waitLeftMs
            Long left = lastWaitLeftMs.get(k);
            long capUs = left != null ? (left + EXIT_DENY_EXTRA_MS) * 1000L : EXIT_DENY_OLD_PHONE_US;
            exitDenied.put(k, nowUs + capUs);
            seen.remove(k);
        }
        if (current != null && current.mark) {
            exitDenied.put(current.key, nowUs + (current.waitFields ? EXIT_DENY_CURRENT_US : EXIT_DENY_OLD_PHONE_US));
            keys.add(current.key);
        }
        endPrompt();
        return keys;
    }

    /** A15：给这个 key 成功送达了一次 denied（写出没有异常）：清掉「空闲时也拒绝」标记。 */
    synchronized void onDenyDelivered(String key) {
        if (key != null) exitDenied.remove(key);
    }

    /** 测试 / 日志用：这个 key 是否还有「空闲时也拒绝」标记。 */
    synchronized boolean hasExitDenied(String id, String remoteIp) {
        return exitDenied.containsKey(key(id, remoteIp));
    }

    /** 被接受后 HELLO_ACK 没发出去（会话没接管成）：把这次消费的批准退还（仍按原来的 60 秒有效期）。 */
    synchronized void refund(String id, String remoteIp, long nowUs) {
        refund(key(id, remoteIp), nowUs);
    }

    synchronized void refund(String key, long nowUs) {
        Approval a = consumed.remove(key);
        if (awaitingFirstMessage != null && awaitingFirstMessage.key.equals(key)) awaitingFirstMessage.successor = null;
        if (a != null && a.untilUs > nowUs && !approved.containsKey(key)) approved.put(key, a);
    }

    /**
     * 会话建起来了，但手机一条消息都没来就断了（多半没收到 HELLO_ACK）：把这次用掉的批准还回去，仍按原来的有效期，
     * 免得刚按过确认又问一遍。
     */
    synchronized void restoreApproval(Decision d, long nowUs) {
        if (d == null || d.approval == null) return;
        Approval a = d.approval;
        d.approval = null; // 清理和重连谁先看到断线都只能退一次
        if (awaitingFirstMessage != a) return;
        awaitingFirstMessage = null;
        if (!exited(d) && a.untilUs > nowUs && !approved.containsKey(d.key)) approved.put(d.key, a);
    }

    /** 旧连接还没听到第一句话，同一台已经在接管：批准随这次握手结算，不能另外留一份。 */
    synchronized void transferApproval(Decision old, Decision next, long nowUs) {
        if (old == null || old.approval == null || exited(old) || exited(next)
                || old.approval.untilUs <= nowUs || !old.key.equals(next.key) || next.approval != null) return;
        if (awaitingFirstMessage != old.approval) return;
        awaitingFirstMessage = null;
        Approval a = old.approval;
        old.approval = null;
        if (a.successor != next) return;
        next.approval = a.forAttempt(next.waitId);
        consumed.put(next.key, next.approval);
    }

    /** 已经证明手机收到了 ACK。迟到的旧读线程不能结算新连接。 */
    synchronized void heard(Decision d) {
        if (d.approval == awaitingFirstMessage) awaitingFirstMessage = null;
        d.approval = null;
    }

    /** 「忘掉记住的手机」：没用上的批准一起作废。 */
    synchronized void forgetApprovals() {
        approved.clear();
        consumed.clear();
        awaitingFirstMessage = null;
    }

    /** 只忘掉一台：它没用上的批准作废（按来源 IP 记的也看里面的 id），别的手机的不动。 */
    synchronized void forgetApprovals(String id) {
        dropApprovals(approved, id);
        dropApprovals(consumed, id);
        if (awaitingFirstMessage != null && awaitingFirstMessage.id.equals(id)) awaitingFirstMessage = null;
    }

    private static void dropApprovals(Map<String, Approval> m, String id) {
        for (Iterator<Approval> it = m.values().iterator(); it.hasNext(); ) {
            if (it.next().id.equals(id)) it.remove();
        }
    }

    /** 清空全部状态（单元测试用：MirrorHub 里的实例是进程级的）。 */
    synchronized void reset() {
        rounds.clear();
        approved.clear();
        deniedUntil.clear();
        consumed.clear();
        awaitingFirstMessage = null;
        exitDenied.clear();
        seen.clear();
        lastWaitLeftMs.clear();
        ipPromptKey.clear();
        ipPromptAt.clear();
        firstIpHoldUntil.clear();
        firstPrompts.clear();
        endPrompt();
        promptName = "";
        promptLastRequestUs = 0;
        promptCycle = 0;
    }

    /** 接管成功，退出不再算作等待。若尚未听到首包就断线，仍可能恢复本次批准。 */
    synchronized void settle(String id, String remoteIp) {
        settle(key(id, remoteIp));
    }

    synchronized void settle(String key) {
        awaitingFirstMessage = consumed.remove(key);
    }

    static String key(String id, String remoteIp) {
        return id != null && !id.isEmpty() ? "id:" + id : "ip:" + remoteIp;
    }

    /** 结束当前请求周期（提示消失 / 允许 / 拒绝 / 预算将尽）。promptName 保留，界面拿来拼字符串时不会是 null。 */
    private void endPrompt() {
        promptKey = null;
        promptWaitId = null;
        promptDeadlineUs = -1;
    }

    private void expire(long nowUs) {
        for (Iterator<Round> it = rounds.iterator(); it.hasNext(); ) {
            if (it.next().untilUs <= nowUs) it.remove();
        }
        expireApprovals(approved, nowUs);
        expire(deniedUntil, nowUs);
        expireApprovals(consumed, nowUs);
        if (awaitingFirstMessage != null && awaitingFirstMessage.untilUs <= nowUs) awaitingFirstMessage = null;
        expire(exitDenied, nowUs);
        expire(firstIpHoldUntil, nowUs);
        while (!firstPrompts.isEmpty() && nowUs - firstPrompts.peekFirst() >= FIRST_PROMPT_WINDOW_US) firstPrompts.removeFirst();
        if (promptKey != null && !promptVisible(nowUs)) {
            seen.remove(promptKey);
            endPrompt();
        }
        for (Iterator<Seen> it = seen.values().iterator(); it.hasNext(); ) {
            if (nowUs - it.next().lastUs > PROMPT_HIDE_US) it.remove();
        }
        // 只留还可能用得上的（正在请求、已批准、正在接管）
        for (Iterator<String> it = lastWaitLeftMs.keySet().iterator(); it.hasNext(); ) {
            String k = it.next();
            if (!seen.containsKey(k) && !approved.containsKey(k) && !consumed.containsKey(k)) it.remove();
        }
        for (Iterator<Map.Entry<String, Long>> it = ipPromptAt.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<String, Long> e = it.next();
            if (nowUs - e.getValue() >= IP_PROMPT_INTERVAL_US) {
                ipPromptKey.remove(e.getKey());
                it.remove();
            }
        }
    }

    private static void expireApprovals(Map<String, Approval> m, long nowUs) {
        for (Iterator<Approval> it = m.values().iterator(); it.hasNext(); ) {
            if (it.next().untilUs <= nowUs) it.remove();
        }
    }

    private static void expire(Map<String, Long> m, long nowUs) {
        for (Iterator<Map.Entry<String, Long>> it = m.entrySet().iterator(); it.hasNext(); ) {
            if (it.next().getValue() <= nowUs) it.remove();
        }
    }
}
