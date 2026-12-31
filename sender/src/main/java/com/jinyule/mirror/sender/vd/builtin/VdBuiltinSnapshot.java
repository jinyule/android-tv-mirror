package com.jinyule.mirror.sender.vd.builtin;

/**
 * 内置配对和助手的不可变快照（IMPL-SPEC §12.10.13）。主线程只读，initial() 以身份判定，不能据此断定已解除配对。
 * qrDeadline、roundStartedAt 用 elapsedRealtime，其他时间用墙钟，缺省为 0。快照和日志不携带配对秘密。
 */
public final class VdBuiltinSnapshot {
    // REVOKED 粘住到重新配对。KEY_BAD 表示本机钥匙读不出。
    public enum Pairing { UNPAIRED, PAIRED, REVOKED, KEY_BAD }
    public enum NotifUsable { UNKNOWN, OK, NO_PERMISSION, PERMISSION_DENIED_FOREVER, CHANNEL_OFF, CHANNEL_LOW }
    public enum Tri { UNKNOWN, ON, OFF }
    public enum PairMode { CODE, QR }
    public enum PairSession { NONE, TV_PENDING, WAITING, FOUND, WORKING, ERROR, PAIRED }
    public enum PairError {
        NONE, BAD_FORMAT, BAD_CODE, NO_WINDOW, TIMEOUT, NOTIF_PERMISSION, NOTIF_OFF, NO_WIFI,
        SCREEN_LOCKED, QR_TV_UNREACHABLE, QR_TV_UNSUPPORTED, QR_TV_BUSY, QR_TV_CLOSED, QR_TV_LOST,
        QR_FAILED, QR_HIJACK, UNKNOWN
    }
    public enum Helper { IDLE, PREPARING, READY, FAILED }
    public enum FailCause {
        NONE, STOPPED_AGAIN, CONNECT_FAILED, NO_HANDOFF, WIRELESS_OFF, NO_WIFI, REVOKED, KEY_BAD,
        UNPAIRED, UNSUPPORTED, OTHER
    }
    public enum Grant { UNKNOWN, GRANTED, NOT_GRANTED, REFUSED }
    // 开关反映实际读数，ON_UNVERIFIED 不证明由镜投写入。
    public enum NoExpiry {
        UNKNOWN, OFF, ON_BY_MIRROR, ON_BY_SYSTEM, ON_UNVERIFIED;
        public boolean on() {
            return this == ON_BY_MIRROR || this == ON_BY_SYSTEM || this == ON_UNVERIFIED;
        }
    }
    public enum BootTrigger { NONE, BOOT, PACKAGE_REPLACED, APP_OPENED }
    public enum BootOutcome { NONE, SKIPPED, READY, FAILED }
    public enum RenewOutcome { NONE, OK, FAILED, DEFERRED }

    public final Pairing pairing;
    public final boolean noWd, romBlocked, notAllowed;
    public final NotifUsable notifUsable;
    public final Tri hotspot;

    // 会话结束保留模式。QR 倒计时从电视确认显示起算，不滑动，锁屏只置标志。
    public final PairSession pairSession;
    public final PairError pairError;
    public final PairMode pairMode;
    public final String qrTvName;
    public final long qrDeadline;
    public final int qrKicks;
    public final boolean qrPip, qrForeign, qrLocked;

    // 只有 PREPARING 有尝试次数、确认和等待标志。READY 需稳定交接并通过 ping。
    public final Helper helper;
    public final int attempt, maxAttempts;
    public final boolean confirming, retryWaiting;
    public final FailCause failCause;
    public final long readySince, roundStartedAt;
    /** 累计推迟次数。填码广播看到增长即停止等待。 */
    public final int deferrals;
    public final boolean stoppedByUser;
    /** 当前进程本代的手动停止。核对中 result 为空，停止意图不证明已退出。 */
    public record ManualStop(long generation, VdBuiltinActions.Result result) {}
    public final ManualStop manualStop;
    public final boolean inCast, castViaHelper;

    // 用户意愿、授权和实际状态分别记录。读取失败保留上次可靠读数。
    public final boolean autoPrepare;
    public final Grant secureSettings;
    public final boolean idleWhitelisted;
    public final NoExpiry noExpiry;
    public final long noExpiryReadAt;
    public final boolean noExpiryReadFailed;
    public final boolean silentRenew;
    public final long lastConnectAt, lastRenewAt;
    public final RenewOutcome lastRenew;
    public final BootTrigger bootTrigger;
    public final BootOutcome bootOutcome;
    public final long bootAt;
    public final String bootSkipReason;
    public final String detail;

    private VdBuiltinSnapshot(Builder b) {
        pairing = b.pairing;
        noWd = b.noWd;
        romBlocked = b.romBlocked;
        notAllowed = b.notAllowed;
        notifUsable = b.notifUsable;
        hotspot = b.hotspot;
        pairSession = b.pairSession;
        pairError = b.pairError;
        pairMode = b.pairMode;
        qrTvName = b.qrTvName;
        qrDeadline = b.qrDeadline;
        qrKicks = b.qrKicks;
        qrPip = b.qrPip;
        qrForeign = b.qrForeign;
        qrLocked = b.qrLocked;
        helper = b.helper;
        attempt = b.attempt;
        maxAttempts = b.maxAttempts;
        confirming = b.confirming;
        retryWaiting = b.retryWaiting;
        failCause = b.failCause;
        readySince = b.readySince;
        roundStartedAt = b.roundStartedAt;
        deferrals = b.deferrals;
        stoppedByUser = b.stoppedByUser;
        manualStop = b.manualStop;
        inCast = b.inCast;
        castViaHelper = b.castViaHelper;
        autoPrepare = b.autoPrepare;
        secureSettings = b.secureSettings;
        idleWhitelisted = b.idleWhitelisted;
        noExpiry = b.noExpiry;
        noExpiryReadAt = b.noExpiryReadAt;
        noExpiryReadFailed = b.noExpiryReadFailed;
        silentRenew = b.silentRenew;
        lastConnectAt = b.lastConnectAt;
        lastRenewAt = b.lastRenewAt;
        lastRenew = b.lastRenew;
        bootTrigger = b.bootTrigger;
        bootOutcome = b.bootOutcome;
        bootAt = b.bootAt;
        bootSkipReason = b.bootSkipReason;
        detail = b.detail;
    }

    public boolean paired() { return pairing != Pairing.UNPAIRED; }
    public boolean keyBad() { return pairing == Pairing.KEY_BAD; }
    public boolean revoked() { return pairing == Pairing.REVOKED; }
    public boolean ready() { return helper == Helper.READY; }
    public boolean launching() { return helper == Helper.PREPARING; }
    public boolean launchFailed() { return helper == Helper.FAILED; }
    public boolean failedMostlyStopped() { return launchFailed() && failCause == FailCause.STOPPED_AGAIN; }

    public boolean qrSessionOpen() {
        return pairMode == PairMode.QR && (pairSession == PairSession.TV_PENDING
                || pairSession == PairSession.WAITING || pairSession == PairSession.WORKING);
    }
    public boolean noExpiryOn() { return noExpiry.on(); }
    public boolean canAutoEnableWireless() { return autoPrepare && secureSettings == Grant.GRANTED; }

    public Builder toBuilder() { return new Builder(this); }
    private static final VdBuiltinSnapshot INITIAL = new Builder().build();
    public static VdBuiltinSnapshot initial() { return INITIAL; }
    public boolean isInitial() { return this == INITIAL; }

    @Override
    public String toString() {
        return "VdBuiltinSnapshot{" + pairing + ", session " + pairSession + "/" + pairError
                + (pairMode == PairMode.QR ? " qr(deadline " + qrDeadline + ", kicks " + qrKicks
                + (qrPip ? ", pip" : "") + (qrForeign ? ", foreign" : "") + (qrLocked ? ", locked" : "") + ")" : "")
                + ", helper " + helper + (helper == Helper.PREPARING ? " #" + attempt + "/" + maxAttempts
                + (confirming ? " confirming" : "") + (retryWaiting ? " waiting" : "") : "")
                + (failCause != FailCause.NONE ? ", cause " + failCause : "")
                + (inCast ? ", inCast" : "") + (stoppedByUser ? ", stoppedByUser" : "")
                + ", auto " + autoPrepare + "/" + secureSettings + (idleWhitelisted ? "/idleWl" : "")
                + ", noExpiry " + noExpiry + ", renew " + silentRenew + "/" + lastRenew
                + ", boot " + bootTrigger + "/" + bootOutcome + "}";
    }

    public static final class Builder {
        private Pairing pairing = Pairing.UNPAIRED;
        private boolean noWd, romBlocked, notAllowed;
        private NotifUsable notifUsable = NotifUsable.UNKNOWN;
        private Tri hotspot = Tri.UNKNOWN;
        private PairSession pairSession = PairSession.NONE;
        private PairError pairError = PairError.NONE;
        private PairMode pairMode = PairMode.CODE;
        private String qrTvName = "";
        private long qrDeadline;
        private int qrKicks;
        private boolean qrPip, qrForeign, qrLocked;
        private Helper helper = Helper.IDLE;
        private int attempt;
        private int maxAttempts = 5;
        private boolean confirming, retryWaiting;
        private FailCause failCause = FailCause.NONE;
        private long readySince, roundStartedAt;
        private int deferrals;
        private boolean stoppedByUser;
        private ManualStop manualStop;
        private boolean inCast, castViaHelper;
        private boolean autoPrepare = true;
        private Grant secureSettings = Grant.UNKNOWN;
        private boolean idleWhitelisted;
        private NoExpiry noExpiry = NoExpiry.UNKNOWN;
        private long noExpiryReadAt;
        private boolean noExpiryReadFailed;
        private boolean silentRenew = true;
        private long lastConnectAt, lastRenewAt;
        private RenewOutcome lastRenew = RenewOutcome.NONE;
        private BootTrigger bootTrigger = BootTrigger.NONE;
        private BootOutcome bootOutcome = BootOutcome.NONE;
        private long bootAt;
        private String bootSkipReason = "";
        private String detail = "";

        public Builder() {}

        Builder(VdBuiltinSnapshot s) {
            pairing = s.pairing;
            noWd = s.noWd;
            romBlocked = s.romBlocked;
            notAllowed = s.notAllowed;
            notifUsable = s.notifUsable;
            hotspot = s.hotspot;
            pairSession = s.pairSession;
            pairError = s.pairError;
            pairMode = s.pairMode;
            qrTvName = s.qrTvName;
            qrDeadline = s.qrDeadline;
            qrKicks = s.qrKicks;
            qrPip = s.qrPip;
            qrForeign = s.qrForeign;
            qrLocked = s.qrLocked;
            helper = s.helper;
            attempt = s.attempt;
            maxAttempts = s.maxAttempts;
            confirming = s.confirming;
            retryWaiting = s.retryWaiting;
            failCause = s.failCause;
            readySince = s.readySince;
            roundStartedAt = s.roundStartedAt;
            deferrals = s.deferrals;
            stoppedByUser = s.stoppedByUser;
            manualStop = s.manualStop;
            inCast = s.inCast;
            castViaHelper = s.castViaHelper;
            autoPrepare = s.autoPrepare;
            secureSettings = s.secureSettings;
            idleWhitelisted = s.idleWhitelisted;
            noExpiry = s.noExpiry;
            noExpiryReadAt = s.noExpiryReadAt;
            noExpiryReadFailed = s.noExpiryReadFailed;
            silentRenew = s.silentRenew;
            lastConnectAt = s.lastConnectAt;
            lastRenewAt = s.lastRenewAt;
            lastRenew = s.lastRenew;
            bootTrigger = s.bootTrigger;
            bootOutcome = s.bootOutcome;
            bootAt = s.bootAt;
            bootSkipReason = s.bootSkipReason;
            detail = s.detail;
        }

        public Builder pairing(Pairing v) { pairing = nn(v); return this; }
        public Builder noWd(boolean v) { noWd = v; return this; }
        public Builder romBlocked(boolean v) { romBlocked = v; return this; }
        public Builder notAllowed(boolean v) { notAllowed = v; return this; }
        public Builder notifUsable(NotifUsable v) { notifUsable = nn(v); return this; }
        public Builder hotspot(Tri v) { hotspot = nn(v); return this; }
        public Builder pairSession(PairSession v, PairError e) { pairSession = nn(v); pairError = nn(e); return this; }
        public Builder pairMode(PairMode v) { pairMode = nn(v); return this; }
        public Builder qr(String tvName, long deadline, int kicks, boolean pip, boolean foreign, boolean locked) {
            qrTvName = tvName == null ? "" : tvName;
            qrDeadline = deadline;
            qrKicks = kicks;
            qrPip = pip;
            qrForeign = foreign;
            qrLocked = locked;
            return this;
        }
        public Builder qrPip(boolean v) { qrPip = v; return this; }
        public Builder clearQr() { return qr("", 0, 0, false, false, false); }
        public Builder helper(Helper v, int attemptNo, boolean confirmingNow, boolean waiting, FailCause cause) {
            helper = nn(v);
            attempt = v == Helper.PREPARING ? attemptNo : 0;
            confirming = v == Helper.PREPARING && confirmingNow;
            retryWaiting = v == Helper.PREPARING && waiting;
            failCause = nn(cause);
            return this;
        }
        public Builder maxAttempts(int v) { maxAttempts = v; return this; }
        public Builder readySince(long v) { readySince = v; return this; }
        public Builder roundStartedAt(long v) { roundStartedAt = v; return this; }
        public Builder deferrals(int v) { deferrals = v; return this; }
        public Builder manualStop(ManualStop v) { manualStop = v; return this; }
        public Builder stoppedByUser(boolean v) { stoppedByUser = v; return this; }
        public Builder inCast(boolean v) { inCast = v; return this; }
        public Builder castViaHelper(boolean v) { castViaHelper = v; return this; }
        public Builder autoPrepare(boolean v) { autoPrepare = v; return this; }
        public Builder secureSettings(Grant v) { secureSettings = nn(v); return this; }
        public Builder idleWhitelisted(boolean v) { idleWhitelisted = v; return this; }
        public Builder noExpiryReadFailed(boolean v) { noExpiryReadFailed = v; return this; }
        public Builder noExpiry(NoExpiry v, long readAt) { noExpiry = nn(v); noExpiryReadAt = readAt; return this; }
        public Builder silentRenew(boolean v) { silentRenew = v; return this; }
        public Builder lastConnectAt(long v) { lastConnectAt = v; return this; }
        public Builder lastRenew(RenewOutcome v, long at) { lastRenew = nn(v); lastRenewAt = at; return this; }
        public Builder boot(BootTrigger t, BootOutcome o, long at, String skipReason) {
            bootTrigger = nn(t);
            bootOutcome = nn(o);
            bootAt = at;
            bootSkipReason = skipReason == null ? "" : skipReason;
            return this;
        }
        public Builder detail(String v) { detail = v == null ? "" : v; return this; }

        public VdBuiltinSnapshot build() { return new VdBuiltinSnapshot(this); }

        private static <T> T nn(T v) {
            if (v == null) throw new NullPointerException();
            return v;
        }
    }
}
