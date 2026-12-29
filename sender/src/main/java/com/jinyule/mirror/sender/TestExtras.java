package com.jinyule.mirror.sender;

import android.content.pm.ApplicationInfo;
import android.content.Intent;
import android.content.res.Configuration;

import android.content.Context;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.ProtocolFields;
import com.jinyule.mirror.sender.vd.ShizukuStatus;
import com.jinyule.mirror.sender.vd.TouchMapper;
import com.jinyule.mirror.sender.vd.ShizukuStartWatch;
import com.jinyule.mirror.sender.vd.VdAppState.Location;
import com.jinyule.mirror.sender.vd.VdAppState.Playback;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.net.Socket;

/**
 * MainActivity 是导出的启动页，任何应用都能给它发 Intent。adb 联调用的 extra（stop/autostart/host/mode/res/
 * fit/autocrop/switch/theme）只在可调试（debug）构建里处理，release 构建一律忽略。
 */
final class TestExtras {
    /** 启动覆盖主题的 extra 键：{@code --es theme day|night|system}（仅 debug 生效，不改系统设置）。 */
    static final String EXTRA_THEME = "theme";

    private TestExtras() {
    }

    /** @param appInfoFlags {@code getApplicationInfo().flags} */
    static boolean enabled(int appInfoFlags) {
        return (appInfoFlags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
    }

    /**
     * 解析 {@link #EXTRA_THEME}：debug 构建里 {@code "night"} 返回 {@link Configuration#UI_MODE_NIGHT_YES}，
     * {@code "day"} 返回 {@link Configuration#UI_MODE_NIGHT_NO}，{@code "system"} / {@code "default"} 返回 {@code 0}
     * （恢复跟随系统）；其余取值或 release 构建一律返回 {@code -1}（忽略）。
     *
     * <p>补检视 m1：release 构建先判 debug 再读 extra，不碰外部 Intent 里的任何内容（外部应用塞的
     * Parcelable 在 getStringExtra 时就会被反序列化）。
     */
    static int parseThemeOverride(int appInfoFlags, Intent intent) {
        if (!enabled(appInfoFlags) || intent == null) return -1;
        return parseThemeValue(intent.getStringExtra(EXTRA_THEME));
    }

    /** {@link #parseThemeOverride} 的取值解析部分，只在 debug 构建里调用。 */
    static int parseThemeValue(String value) {
        if (value == null) return -1;
        switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "night":
                return Configuration.UI_MODE_NIGHT_YES;
            case "day":
                return Configuration.UI_MODE_NIGHT_NO;
            case "system":
            case "default":
                return 0;
            default:
                return -1;
        }
    }

    /** 仅替换 {@link Configuration#uiMode} 中的夜间位，保留其他位（例如 {@code UI_MODE_TYPE_*}）。 */
    static int applyNightMode(int baseUiMode, int nightMode) {
        return (baseUiMode & ~Configuration.UI_MODE_NIGHT_MASK)
                | (nightMode & Configuration.UI_MODE_NIGHT_MASK);
    }

    /** 构造只覆盖 uiMode 夜间位的 delta {@link Configuration}，不冻住字号缩放、屏幕尺寸等其他系统配置。 */
    static Configuration themeOverrideConfig(int nightMode) {
        Configuration override = new Configuration();
        override.fontScale = 0f;
        override.uiMode = applyNightMode(0, nightMode);
        return override;
    }

    static final String EXTRA_VD_STATE = "vd_state";
    /** {@code --ez debug_repair true}：直接打开「重新配对」页（同 V49 的「重新配对」，不改配对状态；仅 debug）。 */
    static final String EXTRA_REPAIR = "debug_repair";
    /** 夹具变体：{@code --es vd_reason wifi} 等（IMPL-SPEC §12.10.11）。 */
    static final String EXTRA_VD_REASON = "vd_reason";
    static final Target TV = Target.of("示例电视", "192.0.2.40", 27183);
    static final Target TV2 = Target.of("备用电视", "192.0.2.41", 27183);
    /** 二维码版夹具：能显示二维码的电视（DESIGN-qr-pairing §3.9：「示例电视」，第二台「备用电视」）和本机名字。 */
    static final VdBuiltinUi.QrTv QR_TV = new VdBuiltinUi.QrTv("示例电视", "192.0.2.40", 27183, "tv-livingroom");
    static final VdBuiltinUi.QrTv QR_TV2 = new VdBuiltinUi.QrTv("备用电视", "192.0.2.41", 27183, "tv-bedroom");
    static final String PHONE_NAME = "iQOO 12";
    static final VdUi.App APP = new VdUi.App("tv.danmaku.bili", "哔哩哔哩");
    private static final VdUi.App IQIYI = new VdUi.App("com.qiyi.video", "爱奇艺");
    private static final VdUi.App TENCENT = new VdUi.App("com.tencent.qqlive", "腾讯视频");

    static VdCase vdCase(int flags, String key) {
        if (!enabled(flags) || key == null) return null;
        try {
            return VdCase.valueOf(key.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    /** 和原型 V12 / V13 同一组 App（dev-verify-4 D4：搜「视频」命中腾讯视频、优酷视频、西瓜视频 3 个）。 */
    static List<VdUi.App> apps() {
        return Arrays.asList(APP, TENCENT, IQIYI, new VdUi.App("com.youku.phone", "优酷视频"),
                new VdUi.App("com.hunantv.imgo.activity", "芒果TV"),
                new VdUi.App("com.ss.android.article.video", "西瓜视频"),
                new VdUi.App("com.ss.android.ugc.aweme", "抖音"), new VdUi.App("com.smile.gifmaker", "快手"),
                new VdUi.App("com.example.files", "文件"), new VdUi.App("com.example.maps", "地图"));
    }

    /** 常用：哔哩哔哩（昨天）、腾讯视频（9 天前），同原型 V12。 */
    static long lastUsed(VdUi.App app) {
        long now = System.currentTimeMillis();
        if (APP.pkg.equals(app.pkg)) return now - 86_400_000;
        if (TENCENT.pkg.equals(app.pkg)) return now - 9 * 86_400_000L;
        return 0;
    }

    enum VdCase {
        V01, V02, V03, V04, V05, V06, V07, V08, V09, V10, V11, V12, V13, V14, V15, V16, V17,
        V18, V19, V20, V21, V22, V23, V24, V25, V26, V27, V28, V29, V30, V31,
        // dev-verify-5-user B7：重新激活 · 没启动起来 / 刚启动又停了 / 配对页 / 正在确认；第一次设置 · 没启动起来
        V32, V33, V34, V35, V36, T50, T51,
        // IMPL-SPEC §12.10.11（P1-UI-A）：Android 12+ 内置路径的首页、首次设置、恢复各页；内置状态见 VdSetupFixtures
        V37, V38, V39, V40, V41, V42, V43, V44, V45, V46, V47, V48, V49, V50, V51, V52, V53,
        // DESIGN-qr-pairing §3.9（Q3）：第 3 步二维码版、画中画小窗、选电视面板
        V62, V63, V64, V65, V66, V67, V68;

        int sdk() { return this == V02 ? 29 : this == V29 ? 33 : this == V30 ? 31 : 34; }

        ShizukuStatus shizuku() {
            switch (this) {
                case V01: case V05: return ShizukuStatus.NOT_INSTALLED;
                case V02: return ShizukuStatus.UNSUPPORTED_ANDROID;
                // T50 和 V24 是同一张结果卡（dev-verify-4 D2）
                case V04: case V06: case V11: case V24: case T50:
                case V32: case V33: case V34: case V36: return ShizukuStatus.NOT_RUNNING;
                case V07: case V08: return ShizukuStatus.NEED_PERMISSION;
                case V09: return ShizukuStatus.PERMISSION_DENIED;
                case V31: return ShizukuStatus.SERVER_TOO_OLD;
                // 内置路径的夹具：Shizuku 没在运行（否则选路会静默用 Shizuku）
                case V37: case V38: case V39: case V40: case V41: case V42: case V43: case V44: case V45:
                case V46: case V47: case V48: case V49: case V50: case V51: case V52: case V53:
                case V62: case V63: case V64: case V65: case V66: case V67: case V68:
                    return ShizukuStatus.NOT_RUNNING;
                default: return ShizukuStatus.READY;
            }
        }

        /** Shizuku 曾经就绪过（V24 / T50 是用到一半停掉的，坞说明应是「要先重新激活」，dev-verify-4 D2）。 */
        boolean wasReady() {
            return this == V04 || this == V11 || this == V24 || this == T50
                    || this == V32 || this == V33 || this == V34 || this == V35;
        }

        /** 从镜投去点过几次启动（V32 / V36 是试过两次仍没起来，「重新配对」卡强调，检视 M6）。 */
        int startTries() {
            return this == V32 || this == V36 ? 2 : this == V33 ? 1 : 0;
        }

        /** 启动判定的阶段（B7；只有启动那一步用得到）。 */
        ShizukuStartWatch.Phase startPhase() {
            switch (this) {
                case V32: case V36: return ShizukuStartWatch.Phase.NOT_STARTED;
                case V33: return ShizukuStartWatch.Phase.STOPPED_AGAIN;
                case V35: return ShizukuStartWatch.Phase.CONFIRMING;
                default: return ShizukuStartWatch.Phase.NONE;
            }
        }

        boolean single() {
            return this == V37 || this == V38 || this == V03 || this == V04 || this == V12 || this == V13 || this == V14
                    || status() != null || this == V23 || this == V24 || this == T50;
        }

        int setupStep() {
            switch (this) {
                case V05: case V11: return 1;
                case V06: return 3;
                case V36: return 4;
                case V32: case V33: case V34: case V35: return 2;
                case V07: case V08: case V09: return 5;
                case V10: return 6;
                default: return 0;
            }
        }

        VdUi.Live live() {
            if (status() == null || this == T51) return null;
            TouchMapper mapper = this == V19 ? new TouchMapper(1920, 1080, 1080, 1920)
                    : new TouchMapper(1920, 1080, 1920, 1080);
            Location location = this == V26 ? Location.EXITED : this == V27 ? Location.PHONE : Location.DISPLAY;
            return new VdUi.Live(APP, mapper, location, this == V16 ? Playback.UNKNOWN : Playback.PLAYING,
                    this == V25, this == V28, this == V16 || this == V19, false, sdk());
        }

        SessionStatus status() {
            boolean connected = ordinal() >= V16.ordinal() && ordinal() <= V22.ordinal()
                    || ordinal() >= V25.ordinal() && ordinal() <= V30.ordinal() || this == T51;
            if (this != V15 && !connected) return null;
            SessionStatus.Switching switching = this == V21
                    ? new SessionStatus.Switching(TV2, SessionStatus.Phase.CONNECTING, 3000,
                            RetryPolicy.FIRST_BUDGET_MS, null, SessionStatus.Old.CASTING) : null;
            return new SessionStatus(connected ? SessionStatus.Phase.CONNECTED : SessionStatus.Phase.CONNECTING,
                    TV, 3000, RetryPolicy.FIRST_BUDGET_MS, null, switching, Protocol.MODE_QUALITY,
                    Protocol.FIT_CONTAIN, 1080, this == V28 ? SessionStatus.Audio.UNAVAILABLE : SessionStatus.Audio.ON,
                    connected ? System.currentTimeMillis() - 743_000 : 0, false, null);
        }
    }

    /** 用正常握手和结束报文复现 T50，可在接收端确认发起方。 */
    static void sendVdLost(Context context, Target target) {
        KeyValues base = MirrorSessionAndroid.helloBase(context).put("mode", Protocol.MODE_QUALITY)
                .put("fit", Protocol.FIT_CONTAIN);
        Thread once = new Thread(() -> {
            long start = android.os.SystemClock.elapsedRealtime();
            long until = start + 30_000;
            do {
                try {
                    long waited = android.os.SystemClock.elapsedRealtime() - start;
                    KeyValues hello = ProtocolFields.putWait(base, waited, 30_000 - waited);
                    TestLink link = new TestLink(context);
                    TvTrust.sign(context, hello, target.host, target.port);
                    Connection c = Connection.open(new Socket(), target.host, target.port, hello,
                            Protocol.MODE_QUALITY, 1080, false, link, link);
                    c.close(Protocol.BYE_VD_LOST, 800);
                    return;
                } catch (Connection.RejectedException e) {
                    if (!Protocol.REASON_NEED_CONFIRM.equals(e.reason) && !Protocol.REASON_BUSY.equals(e.reason)) break;
                    android.os.SystemClock.sleep(800);
                } catch (java.io.IOException e) {
                    android.util.Log.w("镜投.截图", "T50 连接失败", e);
                    return;
                }
            } while (android.os.SystemClock.elapsedRealtime() < until);
            android.util.Log.w("镜投.截图", "T50 电视没有接受连接");
        }, "镜投-T50");
        once.start();
    }

    private static final class TestLink implements Connection.Listener, CongestionController.Actions {
        private final Context context;
        private final int since = TvDelete.seq();

        TestLink(Context context) { this.context = context; }

        @Override public Connection.Acceptance onAccepted(Connection c) {
            return TvTrust.accepted(context, c.host, c.port, c.helloAck, since);
        }
        @Override public void onKeyFrameRequest(Connection c) {}
        @Override public void onModeRequest(Connection c, String mode) {}
        @Override public void onViewRequest(Connection c, String fit) {}
        @Override public void onCaps(Connection c, KeyValues caps) {}
        @Override public void onRemoteBye(Connection c, String reason) {}
        @Override public void onLost(Connection c, Exception e) {}
        @Override public void setVideoBitrate(int bps) {}
        @Override public void requestKeyFrame() {}
        @Override public void onEvent(String msg) {}
    }
}
