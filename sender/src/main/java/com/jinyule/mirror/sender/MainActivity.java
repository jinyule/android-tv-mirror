package com.jinyule.mirror.sender;

import android.Manifest;
import android.app.Activity;
import android.app.Dialog;
import android.app.NotificationManager;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextPaint;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.sender.vd.VdRoute;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * 主界面（方案 2 影院暗场）。所有状态文字来自 {@link SessionUi}。
 * <ul>
 *   <li>A19：点电视只选中，主按钮「开始投屏 · 电视名」；没手动选时默认选中上次用过的。</li>
 *   <li>A21：回前台自动搜（10 秒节流），「重新搜索」不节流；广播 + 单播历史地址。</li>
 *   <li>A22 / A23：「输入电视地址」面板，就地报错。</li>
 *   <li>A20：投屏中列表收起成「换一台电视」，点另一台确认后切换；切换中有「取消切换」。</li>
 *   <li>A25–A27：自己停止只弹轻提示；其他结束留结果卡（被拒倒数、编码出错用 720p 重试）。</li>
 *   <li>A28：没有声音时常驻「去开启」，授权后回到这里本次中途接上声音。</li>
 * </ul>
 *
 * <p>便于 adb 自动化（<b>只在 debug 构建里生效</b>，release 构建忽略这些 extra，见 {@link TestExtras}）：{@code am start -n com.jinyule.mirror.sender/.MainActivity --es host 192.0.2.1
 * --es mode low_latency --ez autostart true}；投屏中再次带 {@code --es mode quality} 启动即切换模式，
 * 带 {@code --ez stop true} 即停止，带 {@code --es res 720|1080} 选清晰度，带 {@code --es fit contain|cover|stretch} 选画面填充，带 {@code --ez autocrop false|true}
 * 切换"自动裁掉黑边"（都和界面选项同步、持久保存）；投屏中带 {@code --es switch 地址} 切换到另一台电视（A20，不弹确认）；
 * 带 {@code --es theme day|night|system} 在不修改系统深色模式的前提下覆盖本 Activity 及其面板/对话框的日夜主题。
 */
public class MainActivity extends Activity {
    private static final int REQ_PERMISSIONS = 1;
    private static final int REQ_CAPTURE = 2;
    private static final int REQ_AUDIO = 3;
    /** A21：回前台自动搜索的节流。 */
    private static final long AUTO_DISCOVER_THROTTLE_MS = 10_000;
    private static final int DISCOVER_WINDOW_MS = 1500;

    /** 搜一轮电视：在后台搜，每听到一台先告诉 {@code heard}，搜完把结果交给 {@code done}（都在任意线程）。 */
    interface Discoverer {
        void discover(android.content.Context app, int timeoutMs, List<String> unicastHosts,
                      java.util.function.Consumer<DeviceDiscovery.Found> heard,
                      java.util.function.Consumer<List<DeviceDiscovery.Found>> done);
    }

    /**
     * 测试接缝（test-hermetic）：产品里一直是「起一个镜投-发现线程跑 {@link DeviceDiscovery#discover}（局域网广播 + 单播）」；
     * 单测换成假的发现源，不碰真网络。每次搜索开始时读一次。
     */
    static Discoverer discoverer = (app, timeoutMs, hosts, heard, done) ->
            new Thread(() -> done.accept(DeviceDiscovery.discover(app, timeoutMs, hosts, f -> {
                heard.accept(f);
                return false;
            })), "镜投-发现").start();

    /** 第 69 节的自动更新：每隔这么久单独问一次用过的那几台，等这么久。 */
    static final long LOOK_GAP_MS = 5_000;
    private static final int LOOK_WINDOW_MS = 1200;

    /** 单独问这几个地址，问完（任意线程）把应答交给 {@code done}；一个包都没发出去时交 null。 */
    interface Asker {
        void ask(android.content.Context app, int timeoutMs, List<String> hosts,
                 java.util.function.Consumer<List<DeviceDiscovery.Found>> done);
    }

    /** 测试接缝，同 {@link #discoverer}。 */
    static Asker asker = (app, timeoutMs, hosts, done) ->
            new Thread(() -> done.accept(DeviceDiscovery.ask(app, timeoutMs, hosts)), "镜投-看电视").start();

    /** 在后台连端口。测试接缝，同 {@link #discoverer}。 */
    static java.util.concurrent.Executor knocks = r -> new Thread(r, "镜投-再看端口").start();

    // ---- 进程内保持的状态（Activity 重建不丢） ----
    /**
     * A19：用户手动选中的电视，保持到进程结束或下一次投屏开始。存整项而不只是 key（检视 m8）：
     * 它这次没应答也留在列表里（标「没找到」），不会悄悄换回历史第一条。
     */
    private static TvList.Item manualItem;
    /** adb 的 host extra 选中的、不在列表里的地址。 */
    private static Target extraTarget;
    private static List<DeviceDiscovery.Found> lastFound = new ArrayList<>();
    /** 上一次搜索结束的时刻（elapsedRealtime）：二维码版只认 30 秒内的应答（DESIGN-qr-pairing §2.1「新鲜的」）。 */
    private static long lastFoundAtMs = Long.MIN_VALUE / 2;
    static final long QR_FRESH_MS = 30_000;
    /** 搜索结束后要通知的（「找电视」）。 */
    private static final List<Runnable> afterDiscover = new ArrayList<>();
    /** 本进程里至少完成过一次搜索（之前显示「正在找…」而不是「没找到」）。 */
    private static boolean searchedOnce;
    private static boolean discovering;
    private static int discoveryGen;
    private static long lastDiscoverStartMs = -AUTO_DISCOVER_THROTTLE_MS;
    /** 最近搜完的那一轮是什么时候开始的：这之后才扫到、才投着的，那一轮说了不算（{@link TvPresence}）。 */
    private static long searchedSinceMs = Long.MIN_VALUE / 2;
    /** 最近看到正投着的那台；断线重连时为 null。 */
    private static ScanAdded.Entry castSeen;
    /** 这次连上以后，已经把哪个地址、哪个名字记进 {@link #lastFound}；没连着时为 null。 */
    private static String castNamed;
    private static boolean looking;
    private static long lastLookMs = Long.MIN_VALUE / 2;
    /** 最近一次单独问（不管问几台）是什么时候。 */
    private static long lastAskMs = Long.MIN_VALUE / 2;
    /** 上次问的时候手机连的是哪张网。 */
    private static android.net.Network lookNet;
    /** 首页开着时没了 Wi-Fi，等它回来要搜一轮。 */
    private static boolean wifiLost;
    private static final TvAbsence absence = new TvAbsence();
    /** 最近一次自动更新把「没找到」改成「在线」的时刻。 */
    private static long lookFoundAtMs = Long.MIN_VALUE / 2;
    /** 投着的停了要马上搜一轮。 */
    private static boolean checkAfterCast;
    private static boolean noNetwork;
    /** 轻提示看到哪了：放在进程级，Activity 重建不重放（检视 m6）。 */
    private static MirrorSession seenNoticeSession;
    private static int seenNoticeSeq;
    /** 轻提示只显示产生后这么久以内的（检视 m6）。 */
    private static final long NOTICE_MAX_AGE_MS = 5_000;
    private static final String TAG = "镜投.页面";
    /** debug 构建用：{@code --es theme day|night} 覆盖 uiMode 夜间位（0 = 跟随系统，不持久化）。 */
    private static int debugThemeOverride;
    /**
     * 因主题覆盖触发 {@code recreate()} 时，重建后补跑这条 Intent 的其余 debug extra。过渡实例（还没建界面）期间
     * 又收到联调 Intent 时，换成最新那条（REVIEW-textbreak m4：过渡实例不执行依赖界面的指令）。
     */
    private static Intent pendingReplay;
    /**
     * 补检视 m2：换主题的过渡实例（{@code ui == null}）收到的授权 / 权限结果，留给重建后的新实例在 onResume 里处理。
     * 只有 debug 构建会出现过渡实例。
     */
    private static final List<java.util.function.Consumer<MainActivity>> deferredResults = new ArrayList<>();
    /** 过渡实例收到的 savedInstanceState，recreate 时原样存回去，新实例才恢复得出来（补检视 m2）。 */
    private Bundle transitionalState;
    /** A28 b：上一次在 App 内申请录音权限的时刻（检视 m10）。 */
    private long audioRequestAtMs;
    private int appliedThemeOverride;
    private boolean recreatingForTheme;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private PhoneUi ui;
    private FrameLayout root;
    private LinearLayout homePage;
    private View vdOverlay;
    private LinearLayout vdChoice;
    private LinearLayout vdApp;
    private CardSlot vdCard;
    private VdPages vdPages;
    /** WP-P1-UI-B：镜投助手设置页、同意面板、隐私说明（画在 {@link #vdTop}）。 */
    private VdHelperPages vdHelper;
    /** WP-P1-UI-B：盖在 {@link #vdOverlay} 上面的一层（镜投助手设置页），在轻提示下面。 */
    private View vdTop;
    private VdCastView vdCast;
    private VdUi.Live vdLive;
    private List<Object> vdChoiceKey;
    private List<Object> vdAppKey;
    private String vdTipText;
    private VdUi.App pendingVdApp;
    private TestExtras.VdCase vdTest;
    private String vdReason;
    private EndReason vdTestEnd;
    private Insets vdInsets = Insets.NONE;
    private Runnable removeVdBack;
    private LinearLayout body;
    private ScreenCardView screen;
    private LinearLayout cards;
    /** day4-shortcut：快捷图标的提示卡和「放到桌面」那一行。 */
    private HomeShortcut shortcut;
    /** §61：列表里删电视的界面。 */
    private TvManage manage;
    /** 现在的轻提示是撤销条。 */
    private boolean undoShown;
    private CardSlot resultSlot;
    private CardSlot processSlot;
    private CardSlot tipSlot;
    private CardSlot notificationSlot;
    private LinearLayout switchSlot;
    private final TextView[] switchMeta = new TextView[1];
    private List<String> switchKey = Collections.emptyList();
    private LinearLayout infoSlot;
    private List<String> infoKey = Collections.emptyList();
    private LinearLayout tvSection;
    private LinearLayout modes;
    private LinearLayout settingsSlot;
    private String settingsSummary;
    private LinearLayout detailsSlot;
    private TextView detailSummary;
    private FrameLayout detailIndicator;
    private View detailTable;
    private TextView[] detailValues;
    private LinearLayout pageTip;
    private TextView dockPre;
    private TextView primary;
    private SessionUi.DockVariant renderedDock;
    private List<Object> dockKey;
    private String primaryIcon;
    private FrameLayout snackSlot;
    private final Runnable hideSnack = this::hideSnack;
    private String renderedMode;
    private boolean renderedCasting;
    private boolean wasRunning;
    private boolean inFront;
    private boolean expanded;
    private boolean detailsExpanded;
    private List<Object> renderedListKey;
    private EndReason seenEnd;

    private Panel openPanel;
    private Dialog sheet;
    private PhonePanels.Address address;
    private PhonePanels.Picture picture;
    private Dialog confirmation;
    private Target switchTarget;
    private ScrollView scroll;
    private HomePanels.Rename rename;
    /** 正在给哪台电视起名。 */
    private TvList.Item renaming;
    /** 提醒面板开着时，点「继续」后要投的电视。 */
    private Target remindTarget;
    /** 联调用的自动开始不弹提醒（不然脚本停在面板上）。 */
    private boolean skipReminder;
    private TextPaint dialogNamePaint;
    private TextPaint switchNamePaint;

    /** 等待授权的目标。授权对话框期间本 Activity 可能被系统回收重建，所以要存进 onSaveInstanceState。 */
    private static final String STATE_PENDING_HOST = "pendingHost";
    private static final String STATE_PENDING_PORT = "pendingPort";
    private static final String STATE_PENDING_NAME = "pendingName";
    private static final String STATE_PENDING_TV_ID = "pendingTvId";
    private String pendingHost;
    private int pendingPort;
    private String pendingName;
    private String pendingTvId;

    private Target pendingTarget() {
        return Target.of(pendingName, pendingHost, pendingPort).withId(pendingTvId);
    }

    private final Runnable refresher = new Runnable() {
        @Override
        public void run() {
            // 快捷面板切换网络不一定触发 onResume；恢复时立即搜索。
            boolean online = vdTest != null || DeviceDiscovery.hasNetwork(MainActivity.this);
            // 只回来了蜂窝数据、已经搜过的不再搜：多半什么也搜不到，反而把列表清了。等 Wi-Fi 回来（look）
            if (vdTest == null && noNetwork && online && !discovering
                    && (!searchedOnce || DeviceDiscovery.current(MainActivity.this) != null)) discover();
            else noNetwork = !online;
            // DESIGN-qr-pairing §2.1「提前找」：设置页第 1 / 2 步、第 3 步还没开始时每 10 秒一轮，走到第 3 步时结论已经有了
            if (vdTest == null && online && !discovering && vdPages.wantsQrDiscovery()
                    && SystemClock.elapsedRealtime() - lastDiscoverStartMs > AUTO_DISCOVER_THROTTLE_MS) discover();
            refreshStatus();
            look();
            handler.postDelayed(this, 500);
        }
    };

    @Override
    protected void attachBaseContext(Context newBase) {
        super.attachBaseContext(newBase);
        if (BuildConfig.DEBUG && debugThemeOverride != 0 && TestExtras.enabled(newBase.getApplicationInfo().flags)) {
            applyOverrideConfiguration(TestExtras.themeOverrideConfig(debugThemeOverride));
            appliedThemeOverride = debugThemeOverride;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        // 补检视 m1：release 构建先判 debug 再读 extra，不解包外部 Intent
        int parsedTheme = debugTheme(getIntent());
        if (parsedTheme >= 0) {
            debugThemeOverride = parsedTheme;
        } else if (savedInstanceState == null && pendingReplay == null) {
            debugThemeOverride = 0;
        }
        // 主题覆盖只能在 attachBaseContext 里生效：Activity 启动时框架已经 setTheme 建好了 Resources，
        // 到这里再 applyOverrideConfiguration 必然抛 IllegalStateException（补检视 n2），所以不一致就 recreate()
        if (debugThemeOverride != appliedThemeOverride) recreatingForTheme = true;
        super.onCreate(savedInstanceState);
        com.jinyule.mirror.sender.a11y.A11yAssist.get(this).recoverPendingCleanup();
        if (recreatingForTheme) {
            if (savedInstanceState == null) pendingReplay = getIntent();
            transitionalState = savedInstanceState;
            recreate();
            return;
        }
        FileLog.init(this);
        TvNames.load(this);
        seenEnd = MirrorService.lastEnd();
        ui = new PhoneUi(this, PhoneColors.of(this));
        dialogNamePaint = ui.text("", PhoneType.DIALOG_TITLE, ui.c.text1).getPaint();
        switchNamePaint = ui.text("", PhoneType.SW_SUB, ui.c.text1).getPaint();
        vdPages = new VdPages(this, ui);
        vdHelper = new VdHelperPages(vdPages, this, ui);
        manage = new TvManage(this, ui);
        if (savedInstanceState != null) manage.restore(savedInstanceState);
        else showDeletedAgain(TvDelete.showAgain()); // 重新打开镜投：刚删掉的又可以搜到
        buildUi();
        Intent replay = pendingReplay;
        pendingReplay = null;
        boolean replayIntent = replay != null;
        if (replayIntent) setIntent(replay);
        if (savedInstanceState != null) {
            pendingHost = savedInstanceState.getString(STATE_PENDING_HOST);
            pendingPort = savedInstanceState.getInt(STATE_PENDING_PORT);
            pendingName = savedInstanceState.getString(STATE_PENDING_NAME);
            pendingTvId = savedInstanceState.getString(STATE_PENDING_TV_ID);
            String pkg = savedInstanceState.getString("vdPendingApp");
            if (pkg != null) pendingVdApp = new VdUi.App(pkg, savedInstanceState.getString("vdPendingLabel"));
            if (!replayIntent && (!BuildConfig.DEBUG || !restoreFixture(savedInstanceState))) {
                vdPages.restore(savedInstanceState);
                vdHelper.restore(savedInstanceState);
            }
            expanded = savedInstanceState.getBoolean("tvExpanded");
            detailsExpanded = savedInstanceState.getBoolean("detailsExpanded");
            applyDock();
            updateBack();
            refreshStatus();
            String panel = savedInstanceState.getString("panel", "");
            if (Panel.ADDRESS.name().equals(panel)) {
                showAddressPanel(savedInstanceState.getString("address"), savedInstanceState.getInt("addressStart", -1),
                        savedInstanceState.getInt("addressEnd", -1), savedInstanceState.getBoolean("addressError"));
            } else if (Panel.PICTURE.name().equals(panel)) {
                showPictureSettings();
            } else if (Panel.HELP.name().equals(panel)) {
                showHelp();
            } else if (Panel.FIND.name().equals(panel)) {
                showFindTv();
            } else if (Panel.RENAME.name().equals(panel)) {
                TvList.Item item = new TvList.Item(Target.of(savedInstanceState.getString("renameTv"),
                        savedInstanceState.getString("renameHost"), savedInstanceState.getInt("renamePort")),
                        savedInstanceState.getString("renameTvId"), false, false);
                showRename(item, savedInstanceState.getString("renameText"));
            } else if (Panel.REMIND.name().equals(panel)) {
                remind(Target.of(savedInstanceState.getString("remindTv"), savedInstanceState.getString("remindHost"),
                        savedInstanceState.getInt("remindPort")).withId(savedInstanceState.getString("remindTvId")));
            } else if (vdTest == null && Panel.VD_OPTIONS.name().equals(panel)) {
                showVdOptions();
            }
            manage.restoreAsk(savedInstanceState);
            String host = savedInstanceState.getString("switchHost");
            if (host != null && isRunning()) {
                confirmSwitch(Target.of(savedInstanceState.getString("switchName"), host, savedInstanceState.getInt("switchPort"))
                        .withId(savedInstanceState.getString("switchTvId")));
            }
        }
        if (savedInstanceState == null || replayIntent) {
            handleIntent(getIntent());
        }
        vdHelper.restoreFeedback(savedInstanceState, getLastNonConfigurationInstance());
        refreshStatus();
    }

    @Override public Object onRetainNonConfigurationInstance() {
        // 过渡实例没有建界面，继续传递正在等待的回调。
        return vdHelper == null ? getLastNonConfigurationInstance() : vdHelper.pendingFeedback();
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (ui == null) {
            // 换主题的过渡实例：没恢复过任何字段，把收到的状态原样交给新实例（补检视 m2）
            if (transitionalState != null) out.putAll(transitionalState);
            return;
        }
        out.putString(STATE_PENDING_HOST, pendingHost);
        out.putInt(STATE_PENDING_PORT, pendingPort);
        out.putString(STATE_PENDING_NAME, pendingName);
        out.putString(STATE_PENDING_TV_ID, pendingTvId);
        out.putBoolean("tvExpanded", expanded);
        manage.save(out);
        if (vdPages != null) vdPages.save(out);
        if (vdHelper != null) vdHelper.save(out);
        if (vdTest != null) out.putString("vdFixture", vdTest.name());
        if (vdTest != null && vdReason != null) out.putString("vdReason", vdReason);
        if (pendingVdApp != null) {
            out.putString("vdPendingApp", pendingVdApp.pkg);
            out.putString("vdPendingLabel", pendingVdApp.label);
        }
        out.putBoolean("detailsExpanded", detailsExpanded);
        if (sheet != null && sheet.isShowing() && !Overlays.isDismissing(sheet)) {
            out.putString("panel", openPanel.name());
            if (address != null) {
                out.putString("address", address.field.getText().toString());
                out.putInt("addressStart", address.field.getSelectionStart());
                out.putInt("addressEnd", address.field.getSelectionEnd());
                out.putBoolean("addressError", address.hasError());
            }
            if (rename != null) {
                out.putString("renameTv", renaming.target.name);
                out.putString("renameHost", renaming.target.host);
                out.putInt("renamePort", renaming.target.port);
                out.putString("renameTvId", renaming.tvId);
                out.putString("renameText", rename.field.getText().toString());
            }
            if (remindTarget != null) {
                out.putString("remindTv", remindTarget.name);
                out.putString("remindHost", remindTarget.host);
                out.putInt("remindPort", remindTarget.port);
                out.putString("remindTvId", remindTarget.tvId);
            }
        }
        if (confirmation != null && confirmation.isShowing() && switchTarget != null) {
            out.putString("switchHost", switchTarget.host);
            out.putInt("switchPort", switchTarget.port);
            out.putString("switchName", switchTarget.name);
            out.putString("switchTvId", switchTarget.tvId);
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(hideSnack);
        // R3-1：带着全屏层销毁时恢复系统栏（窗口可能被重建后的实例沿用）
        if (vdCast != null && vdCast.full()) Overlays.immersive(getWindow(), getWindow().getDecorView(), false);
        if (removeVdBack != null) removeVdBack.run();
        Overlays.dismissNow(sheet);
        Overlays.dismissNow(confirmation);
        if (vdHelper != null) vdHelper.destroy();
        if (isFinishing()) {
            // 补检视 n1：过渡实例在重建前就被 finish（例如冷启动瞬间按返回）时也要清掉，不留到下一次冷启动
            debugThemeOverride = 0;
            pendingReplay = null;
            deferredResults.clear();
            // 补检视 n6：页面没了，图标位图不必常驻
            VdPages.clearIconCache();
        }
        super.onDestroy();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        int parsedTheme = debugTheme(intent);
        if (ui == null) {
            // 换主题的过渡实例：重建已经排上了，界面还没建，联调指令留给新实例（只在 debug 构建出现）
            if (parsedTheme >= 0) debugThemeOverride = parsedTheme;
            if (BuildConfig.DEBUG && TestExtras.enabled(getApplicationInfo().flags)) pendingReplay = intent;
            return;
        }
        if (parsedTheme >= 0 && parsedTheme != debugThemeOverride) {
            debugThemeOverride = parsedTheme;
            pendingReplay = intent;
            recreatingForTheme = true;
            recreate();
            return;
        }
        handleIntent(intent);
    }

    @Override
    protected void onStart() {
        super.onStart();
        showDeletedAgain(TvDelete.returned(SystemClock.elapsedRealtime()));
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (!isChangingConfigurations()) TvDelete.left(SystemClock.elapsedRealtime());
    }

    /** 有刚删掉的电视又可以显示了：马上搜一轮，不等 10 秒节流。 */
    private static void showDeletedAgain(boolean any) {
        if (any) lastDiscoverStartMs = -AUTO_DISCOVER_THROTTLE_MS;
    }

    @Override
    protected void onResume() {
        super.onResume();
        inFront = true;
        com.jinyule.mirror.sender.a11y.A11yAssist.setAppVisible(true);
        if (ui == null) return;
        if (!deferredResults.isEmpty()) {
            List<java.util.function.Consumer<MainActivity>> results = new ArrayList<>(deferredResults);
            deferredResults.clear();
            for (java.util.function.Consumer<MainActivity> r : results) r.accept(this);
        }
        if (vdTest == null) manualItem = shortcut.resume(manualItem);
        // A21：距离上一次开始搜索超过 10 秒就自动搜一次（授权 / 权限对话框、通知栏回来都会触发 onResume）
        if (vdTest == null && SystemClock.elapsedRealtime() - lastDiscoverStartMs > AUTO_DISCOVER_THROTTLE_MS) discover();
        if (vdTest == null) takeScanned();
        vdPages.resume();
        vdHelper.resume();
        if (vdTest == null) castSingleFromShortcut();
        // A28 c：从设置 / 权限对话框回来，已授权录音 → 本次中途接上声音（只试一次，由会话判定）
        maybeEnableAudio();
        renderedListKey = null;
        if (!undoShown && TvDelete.undo(SystemClock.elapsedRealtime()) != null) showUndo();
        handler.post(refresher);
    }

    @Override
    protected void onPause() {
        super.onPause();
        inFront = false;
        com.jinyule.mirror.sender.a11y.A11yAssist.setAppVisible(false);
        handler.removeCallbacks(refresher);
        absence.reset();
        if (manage != null) manage.closeOpen();
        if (vdPages != null) vdPages.pause();
        if (vdHelper != null) vdHelper.pause();
    }

    // ---------------- 首页 ----------------

    private void buildUi() {
        root = new FrameLayout(this);
        root.setBackgroundColor(ui.c.bg);
        // 检视 m3：轻提示的 6 dp 阴影画到 snackSlot 外面，根布局不裁
        root.setClipChildren(false);
        LinearLayout page = ui.vbox();
        homePage = page;
        root.addView(page, new FrameLayout.LayoutParams(-1, -1));

        LinearLayout top = ui.hbox();
        top.setMinimumHeight(ui.dp(56));
        ImageView mark = new ImageView(this);
        mark.setImageResource(ui.c.night ? R.drawable.ic_mark : R.drawable.ic_mark_light);
        mark.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        top.addView(mark, PhoneUi.lp(ui.dp(24), ui.dp(24)));
        TextView brand = ui.text(Copy.P_APP_NAME, PhoneType.BRAND, ui.c.text1);
        LinearLayout.LayoutParams brandBounds = PhoneUi.weight1();
        brandBounds.leftMargin = ui.dp(10);
        top.addView(brand, brandBounds);
        FrameLayout help = new FrameLayout(this);
        help.setContentDescription(Copy.P_HELP);
        help.addView(ui.icon("help", 22, ui.c.text2),
                new FrameLayout.LayoutParams(ui.dp(22), ui.dp(22), Gravity.CENTER));
        ui.clickable(help, ui.rect(0, 24), 24, v -> showHelp());
        top.addView(help, PhoneUi.lp(ui.dp(48), ui.dp(48)));
        top.setPadding(ui.dp(20), 0, ui.dp(20), 0);
        page.addView(top, PhoneUi.fillW());

        // 检视 m3：左右 20 dp 边距放在滚动区自己的内边距里（不裁内边距），日间银幕卡 4 dp 阴影不被硬切
        scroll = new ScrollView(this);
        scroll.setEdgeEffectColor(ui.c.amber);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        scroll.setPadding(ui.dp(20), 0, ui.dp(20), 0);
        body = ui.vbox();
        body.setClipChildren(false);
        scroll.addView(body);
        page.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        scroll.setOnScrollChangeListener((v, x, y, ox, oy) -> {
            if (y != oy) manage.closeOpen();
        });

        screen = new ScreenCardView(this, ui);
        body.addView(screen, ui.topMargin(PhoneUi.fillW(), 8));
        vdCast = new VdCastView(this, ui);
        body.addView(vdCast.inline, ui.topMargin(PhoneUi.fillW(), 8));
        cards = ui.vbox();
        body.addView(cards);
        resultSlot = new CardSlot();
        processSlot = new CardSlot();
        tipSlot = new CardSlot();
        vdCard = new CardSlot();
        switchSlot = ui.vbox();
        infoSlot = ui.vbox();
        notificationSlot = new CardSlot();
        cards.addView((shortcut = new HomeShortcut(this, ui)).card);
        cards.addView(resultSlot.view);
        cards.addView(processSlot.view);
        cards.addView(tipSlot.view);
        cards.addView(vdCard.view);
        cards.addView(switchSlot);
        cards.addView(infoSlot);
        vdApp = ui.group();
        cards.addView(vdApp, ui.topMargin(PhoneUi.fillW(), 10));
        cards.addView(notificationSlot.view);

        tvSection = ui.vbox();
        body.addView(tvSection, PhoneUi.fillW());

        vdChoice = ui.vbox();
        body.addView(vdChoice, PhoneUi.fillW());

        modes = ui.vbox();
        body.addView(modes, ui.topMargin(PhoneUi.fillW(), 14));
        settingsSlot = ui.group();
        body.addView(settingsSlot, ui.topMargin(PhoneUi.fillW(), 12));
        body.addView(shortcut.pinRow, ui.topMargin(PhoneUi.fillW(), 12));

        detailsSlot = ui.group();
        body.addView(detailsSlot, ui.topMargin(PhoneUi.fillW(), 12));
        pageTip = ui.vbox();
        body.addView(pageTip, ui.topMargin(PhoneUi.fillW(), 14));

        LinearLayout dock = ui.vbox();
        dock.setClipChildren(false);
        dockPre = ui.text("", PhoneType.DOCK_PRE, ui.c.text3);
        dockPre.setGravity(Gravity.CENTER);
        dockPre.setMinHeight(ui.dp(18));
        dock.addView(dockPre, PhoneUi.fillW());
        primary = ui.text("", PhoneType.CTA, ui.c.ink);
        primary.setGravity(Gravity.CENTER);
        PhoneType.singleLine(primary);
        primary.setMinHeight(ui.dp(56));
        primary.setPadding(ui.dp(16), ui.dp(6), ui.dp(16), ui.dp(6));
        primary.setCompoundDrawablePadding(ui.dp(10));
        PhoneUi.pressScale(primary);
        dock.addView(primary, ui.topMargin(PhoneUi.fillW(), 8));
        dock.addView(manage.button, ui.topMargin(PhoneUi.fillW(), 8));
        root.addView(dock, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));
        snackSlot = new FrameLayout(this);
        snackSlot.setClipChildren(false);
        snackSlot.setClipToPadding(false);
        root.addView(snackSlot, new FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM));

        root.setOnApplyWindowInsetsListener((v, in) -> {
            Insets b = Overlays.bars(in, false);
            page.setPadding(b.left, b.top, b.right, 0);
            vdInsets = Overlays.bars(in, true);
            applyVdInsets();
            dock.setPadding(b.left + ui.dp(20), ui.dp(26), b.right + ui.dp(20), ui.dp(26) + b.bottom);
            snackSlot.setPadding(b.left + ui.dp(20), 0, b.right + ui.dp(20), 0);
            return Overlays.consumed(in);
        });
        int[] gradientFor = {0};
        dock.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            // 检视 m5：布局回调里不直接改背景、兄弟 View 的内边距和布局参数（会在布局过程中 requestLayout），推到下一帧
            v.post(() -> {
                int measured = dock.getHeight();
                if (measured <= 0) return;
                if (measured != gradientFor[0]) {
                    gradientFor[0] = measured;
                    GradientDrawable gradient = new GradientDrawable();
                    gradient.setOrientation(GradientDrawable.Orientation.TOP_BOTTOM);
                    gradient.setColors(new int[] {PhoneColors.withAlpha(ui.c.bg, 0), ui.c.bg, ui.c.bg},
                            new float[] {0f, Math.min(1f, ui.dp(26) / (float) measured), 1f});
                    dock.setBackground(gradient);
                }
                int space = measured + ui.dp(16);
                if (scroll.getPaddingBottom() != space) scroll.setPadding(ui.dp(20), 0, ui.dp(20), space);
                FrameLayout.LayoutParams bounds = (FrameLayout.LayoutParams) snackSlot.getLayoutParams();
                int above = currentSnackBottomMargin();
                if (bounds.bottomMargin != above) {
                    bounds.bottomMargin = above;
                    snackSlot.setLayoutParams(bounds);
                }
            });
        });
        setContentView(root);
        Overlays.edgeToEdge(getWindow(), getWindow().getDecorView(), ui.c);
        // dev-verify-4 R3-1：Activity 重建（换主题 / 系统切深色）时系统会保留原来的窗口，全屏操作页
        // 隐藏系统栏的请求也跟着留下来。新实例一开始都不在全屏层，先把系统栏显示出来；要恢复全屏层的
        // 情况（V18 夹具）会在之后 openFull() 时再隐藏
        Overlays.immersive(getWindow(), getWindow().getDecorView(), false);
    }

    private int currentSnackBottomMargin() {
        View dock = (View) dockPre.getParent();
        return snackBottomMargin(dock.getPaddingBottom(), (manage.on() ? manage.button : primary).getHeight(),
                dockPre.getVisibility() == View.VISIBLE ? dockPre.getHeight() : -1,
                ui.dp(8), ui.dp(4), ui.dp(30));
    }

    /**
     * 轻提示底边距：主按钮上方至少 30 dp（原型 .snack bottom 112px），dockPre 折成多行时让到它上方
     * （检视 m5）。{@code preHeight} 为 -1 表示 dockPre 不显示。
     */
    static int snackBottomMargin(int dockPadBottom, int primaryHeight, int preHeight, int preGap, int clearance,
            int minAbove) {
        int above = preHeight < 0 ? minAbove : Math.max(minAbove, preGap + preHeight + clearance);
        return dockPadBottom + primaryHeight + above;
    }

    private String selectedMode() {
        return DeviceHistory.loadMode(this, Protocol.MODE_LOW_LATENCY);
    }

    private void chooseMode(String mode) {
        DeviceHistory.saveMode(this, mode);
        MirrorService.setMode(mode);
        refreshStatus();
    }

    private void chooseFit(String fit) {
        DeviceHistory.saveFit(this, fit);
        MirrorService.setFit(fit);
        refreshStatus();
    }

    private void chooseResolution(int resolution) {
        DeviceHistory.saveResolution(this, resolution);
        MirrorService.setResolution(resolution);
        refreshStatus();
    }

    private void chooseCrop(boolean on) {
        DeviceHistory.saveAutoCrop(this, on);
        MirrorService.setAutoCrop(on);
        refreshStatus();
    }

    private static SessionStatus runningStatus() {
        MirrorSession session = MirrorService.session();
        if (session == null) return null;
        SessionStatus status = session.status();
        return status.running() ? status : null;
    }

    private static boolean isRunning() {
        return runningStatus() != null;
    }

    // ---------------- 电视列表（A19 / A20 / A21） ----------------

    private List<TvList.Item> items() {
        if (vdTest != null) {
            return new ArrayList<>(Arrays.asList(new TvList.Item(TestExtras.TV, null, true, true),
                    new TvList.Item(TestExtras.TV2, null, false, true)));
        }
        List<ScanAdded.Entry> confirmed = ScanAdded.since(searchedSinceMs);
        if (castSeen != null && castSeen.atMs > searchedSinceMs) confirmed.add(castSeen);
        List<TvList.Item> list = TvList.merge(DeviceHistory.load(this), TvPresence.with(lastFound, confirmed),
                DeviceHistory.manualKey(this));
        if (extraTarget != null && !TvList.contains(list, extraTarget.key())) {
            list.add(new TvList.Item(extraTarget, null, false, false));
        }
        // WP-SCAN：扫码添加、搜索没听到的电视
        ScanAdded.addTo(list);
        TvList.Item m = TvList.keepManual(list, manualItem);
        if (m != null) manualItem = m;
        // 只拿到 Target 的地方（银幕卡、主按钮、通知）靠这份登记认出是哪台，和列表写一样的名字
        List<DeviceHistory.Entry> shown = new ArrayList<>();
        for (TvList.Item it : list) shown.add(new DeviceHistory.Entry(it.target.name, it.target.host, it.target.port, it.tvId));
        TvNames.learn(this, shown);
        return list;
    }

    private TvList.Item selected(List<TvList.Item> list) {
        return TvList.select(list, vdTest != null || manualItem == null ? null : manualItem.key());
    }

    /** A20.5：地址相同，或双方都有 tvId 且相同，都算「就是当前电视」。 */
    private static boolean isCurrentTv(Target t, String tvId, SessionStatus st) {
        if (t.sameAddress(st.target)) return true;
        MirrorSession s = MirrorService.session();
        String cur = s == null ? null : s.targetTvId();
        return tvId != null && tvId.equals(cur);
    }

    /** 正在投、正在切换过去、点了开始还没投上的，不能删。 */
    boolean tvBusy(TvList.Item it) {
        SessionStatus st = runningStatus();
        if (st != null && (isCurrentTv(it.target, it.tvId, st) || st.switching != null && isTv(it, st.switching.to))) {
            return true;
        }
        return isTv(it, MirrorService.starting()) || isTv(it, vdPages.preparingTarget())
                || pendingHost != null && isTv(it, pendingTarget());
    }

    private static boolean isTv(TvList.Item it, Target t) {
        return t != null && (it.target.sameAddress(t) || it.tvId != null
                && it.tvId.equals(t.tvId != null ? t.tvId : TvNames.idAt(t.key())));
    }

    /** 能放进一句话里的电视名。 */
    String shortName(TvList.Item it) {
        return TvManage.clip(ui, TvNames.show(it), dialogNamePaint);
    }

    /** 删掉这几台的记录（正在投的跳过），出撤销条。当场生效，不等动画。 */
    void deleteTvs(List<TvList.Item> want) {
        List<TvList.Item> go = new ArrayList<>();
        for (TvList.Item it : want) if (!tvBusy(it)) go.add(it);
        if (go.isEmpty() || vdTest != null) return;
        List<String> names = new ArrayList<>(); // 删了就查不到起的名字了
        for (TvList.Item it : go) names.add(shortName(it));
        TvDelete.Undo u = TvDelete.delete(this, go);
        if (u == null) return;
        if (manualItem != null && TvDelete.anySame(u.tvs, manualItem)) {
            u.picked = manualItem;
            manualItem = null;
        }
        if (extraTarget != null && TvDelete.anySame(u.tvs, extraTarget, extraTarget.tvId)) {
            u.extra = extraTarget;
            extraTarget = null;
        }
        List<DeviceDiscovery.Found> left = TvDelete.visible(this, lastFound);
        u.found = new ArrayList<>(lastFound);
        u.found.removeAll(left);
        lastFound = left;
        if (castSeen != null && TvDelete.anySame(u.tvs, castSeen.target, castSeen.tvId)) castSeen = null;
        // 说的是它的卡片也收掉，不然点「重新投屏」又回来了
        HomeShortcut.forget(u.tvs);
        EndReason end = MirrorService.lastEnd();
        if (end != null && end.target != null && TvDelete.anySame(u.tvs, end.target, end.target.tvId)) MirrorService.dismissLastEnd();
        String one = null;
        for (int i = 0; i < go.size(); i++) if (one == null && TvDelete.anySame(u.tvs, go.get(i))) one = names.get(i);
        u.text = u.tvs.size() == 1 ? Copy.f(CopyTvDelete.TD_DONE, one) : Copy.f(CopyTvDelete.TD_DONE_N, u.tvs.size());
        int stay = getSystemService(android.view.accessibility.AccessibilityManager.class).getRecommendedTimeoutMillis(
                TvDelete.UNDO_MS, android.view.accessibility.AccessibilityManager.FLAG_CONTENT_TEXT
                        | android.view.accessibility.AccessibilityManager.FLAG_CONTENT_CONTROLS);
        TvDelete.offerUndo(u, SystemClock.elapsedRealtime() + stay);
        showUndo();
        refreshStatus();
    }

    private void showUndo() {
        long now = SystemClock.elapsedRealtime();
        TvDelete.Undo u = TvDelete.undo(now);
        if (u == null) return;
        showSnack(u.text, "check", u.untilMs - now, CopyTvDelete.TD_UNDO, v -> undoDelete());
        undoShown = true;
    }

    private void undoDelete() {
        TvDelete.Undo u = TvDelete.undoNow(this, SystemClock.elapsedRealtime());
        if (u == null) {
            hideSnack();
            return;
        }
        if (manualItem == null) manualItem = u.picked; // 这几秒里另选了一台的，照用户选的
        if (extraTarget == null) extraTarget = u.extra;
        List<DeviceDiscovery.Found> found = new ArrayList<>(lastFound);
        for (DeviceDiscovery.Found f : u.found) {
            if (found.stream().noneMatch(n -> f.tvId != null ? f.tvId.equals(n.tvId)
                    : Target.key(f.host, f.port).equals(Target.key(n.host, n.port)))) found.add(f);
        }
        lastFound = found;
        DeviceHistory.Entry first = u.tvs.get(0);
        showSnack(u.tvs.size() == 1 ? Copy.f(CopyTvDelete.TD_RESTORED, TvManage.clip(ui,
                TvNames.show(first.target(), first.tvId), dialogNamePaint))
                : Copy.f(CopyTvDelete.TD_RESTORED_N, u.tvs.size()), "check", 3000);
        redrawList();
    }

    void redrawList() {
        renderedListKey = null;
        refreshStatus();
    }

    /** 进出多选：列表、底部按钮和返回键跟着变。 */
    void manageChanged() {
        dockKey = null;
        applyDock();
        updateBack();
        redrawList();
    }

    private void applyDock() {
        boolean covered = vdOverlay != null || vdTop != null;
        primary.setVisibility(manage.on() ? View.GONE : covered ? View.INVISIBLE : View.VISIBLE);
        manage.button.setVisibility(manage.on() ? View.VISIBLE : View.GONE);
        if (manage.on()) dockPre.setVisibility(View.GONE);
    }

    /** 批量删之前问一次。 */
    void confirmDelete(String title, String body, Runnable onOk, Runnable onClosed) {
        if (confirmation != null) confirmation.dismiss();
        confirmation = Overlays.confirm(this, ui, title, body, CopyTvDelete.TD_DELETE, CopyTvDelete.TD_ASK_CANCEL, true, onOk);
        confirmation.setOnDismissListener(d -> {
            onClosed.run();
            if (d == confirmation) confirmation = null;
        });
    }

    /** 用户自己点的搜索：刚删掉、先没显示的也可以再出现。 */
    private void searchAgain() {
        TvDelete.showAgain();
        discover();
    }

    private void renderList(List<TvList.Item> list, TvList.Item selected, SessionStatus status) {
        if (manage.busy()) return; // 手指正划着，或正在划走：等它停下来再画
        if (status != null) {
            boolean hasCurrent = list.stream().anyMatch(item -> isCurrentTv(item.target, item.tvId, status));
            if (!hasCurrent) list.add(0, new TvList.Item(status.target, null, false, false));
            if (status.switching != null && list.stream().noneMatch(item -> status.switching.to.sameAddress(item.target))) {
                list.add(new TvList.Item(status.switching.to, null, false, false));
            }
        }
        List<Object> key = new ArrayList<>();
        key.addAll(Arrays.asList(status != null, expanded, discovering, searchedOnce, noNetwork, manage.on(),
                selected == null ? null : selected.key()));
        for (TvList.Item item : list) {
            key.addAll(Arrays.asList(item.key(), item.target.key(), TvNames.show(item), item.target.name, item.found, item.inHistory,
                    tvBusy(item), status == null ? null : rowRole(item, status)));
        }
        if (status != null) key.add(SessionUi.currentTag(status));
        if (key.equals(renderedListKey)) return;
        renderedListKey = key;
        manage.beginList();
        tvSection.setLayoutParams(ui.topMargin(PhoneUi.fillW(), 0));
        tvSection.removeAllViews();
        LinearLayout group = ui.group();
        group.setForeground(ui.rect(0, 14, ui.c.line, 1)); // 划开的行盖住了底下的边线，上面再描一遍
        if (status != null) {
            // 检视 m9：收起态也保留「电视」区块标题（不带搜索）；计数不含正在投的那台（原型 others.length）
            int others = (int) list.stream().filter(item -> !isCurrentTv(item.target, item.tvId, status)).count();
            String sub = expanded ? Copy.P_SWITCH_ROW_OPEN : Copy.f(Copy.P_SWITCH_ROW_SUB, others);
            View toggle = ui.row(ui.iconBox("cast", false, false), Copy.P_SWITCH_ROW, sub,
                    ui.chevron(expanded), false, v -> {
                        expanded = !expanded;
                        refreshStatus();
                    });
            group.addView(toggle);
            if (!expanded) {
                tvSection.addView(ui.sectionHeader(Copy.P_SECTION_TV, null));
                tvSection.addView(group);
                return;
            }
        }
        // WP-SCAN：「搜索 / 扫码」切换（代替原来的「重新搜索」链接）；搜不到时空态把扫码放在第一条并给按钮
        View search = ScanToggle.header(ui, discovering, !noNetwork, v -> searchAgain(), v -> openScan());
        tvSection.addView(manage.on() ? manage.pickHeader()
                : manage.header(search, status == null && vdTest == null && TvManage.anyRecord(list)));
        // 第一次还没搜完只写「正在搜索」；上一轮就没搜到的，再搜时说明留着，只在上面加一行（不然每次搜都缩回去再弹出来）
        boolean none = list.isEmpty() && !noNetwork && (!discovering || searchedOnce);
        if (none) {
            if (discovering) tvSection.addView(ui.empty(Copy.P_LIST_SEARCHING));
            tvSection.addView(HomePanels.findTv(ui, v -> openScan(), v -> openWifiSettings()));
        } else if (list.isEmpty() || noNetwork) {
            tvSection.addView(ui.empty(noNetwork ? Copy.P_LIST_NONET : Copy.P_LIST_SEARCHING));
        }
        addTvRows(group, list, selected, status);
        manage.endList();
        if (manage.on()) {
            tvSection.addView(group);
            return;
        }
        // 一台都没有时说明已经直接摆在上面了
        if (!none) {
            group.addView(ui.row(ui.iconBox("help", false, true), CopyHome.HM_FIND_ROW, CopyHome.HM_FIND_ROW_SUB,
                    ui.chevron(false), true, ui.tight(), v -> showFindTv()));
        } else {
            group.setLayoutParams(ui.topMargin(PhoneUi.fillW(), 12));
        }
        group.addView(ui.row(ui.iconBox("plus", false, true), Copy.P_MANUAL_ROW, Copy.P_MANUAL_ROW_SUB,
                ui.chevron(false), true, ui.tight(), v -> showAddressPanel(null, -1, -1, false)));
        tvSection.addView(group);
    }

    private SessionUi.RowRole rowRole(TvList.Item item, SessionStatus status) {
        return SessionUi.rowRole(isCurrentTv(item.target, item.tvId, status),
                status.switching != null && status.switching.to.sameAddress(item.target), status);
    }

    private void addTvRows(LinearLayout group, List<TvList.Item> list, TvList.Item selected, SessionStatus status) {
        for (TvList.Item item : list) {
            boolean checked = !manage.on() && selected != null && selected.key().equals(item.key());
            String blocked = manage.on() ? manage.blocked(item) : null;
            View right;
            View.OnClickListener onClick;
            if (manage.on()) {
                right = null;
                onClick = blocked != null ? null : v -> manage.toggle(item);
            } else if (status == null) {
                right = ui.radio(checked);
                onClick = v -> {
                    manualItem = item;
                    refreshStatus();
                };
            } else {
                switch (rowRole(item, status)) {
                    case CURRENT:
                        right = ui.tag(SessionUi.currentTag(status));
                        onClick = null;
                        break;
                    case CANDIDATE:
                        right = ui.tag(Copy.P_TAG_SWITCHING);
                        onClick = null;
                        break;
                    case CURRENT_GONE:
                        right = ui.tag(Copy.P_TAG_GONE);
                        onClick = v -> confirmSwitch(item.target);
                        break;
                    default:
                        right = ui.chevron(false);
                        onClick = v -> confirmSwitch(item.target);
                        break;
                }
            }
            boolean lost = status != null && rowRole(item, status) == SessionUi.RowRole.CURRENT_GONE;
            SessionUi.RowMeta meta = SessionUi.rowMeta(item, discovering, searchedOnce, lost);
            boolean tight = ui.tight();
            // 一行放不下时整个换到下一行，不拆开
            String suffix = blocked != null ? "\n" + blocked
                    : meta.text == null ? null : " · " + String.join("\u2060", meta.text.split(""));
            String shown = TvNames.show(item);
            // 起过名：小字先写电视原来的名字（带短号），好和电视上写的对照
            String was = TvNames.given(item.target, item.tvId) == null || item.target.nameIsAddress() ? null
                    : Copy.f(CopyHome.HM_NAME_WAS, TvNames.original(item.target, item.tvId)) + "\n";
            CharSequence sub = PhoneUi.numSpan(was, item.target.address(), suffix,
                    blocked == null && meta.online ? ui.c.amberText : ui.c.text2, PhoneType.ROW_SUB, PhoneType.ROW_ADDR);
            // 窄屏：「正在投」这类标签放到文字下面，不和笔一起挤掉名字
            boolean tagBelow = right instanceof TextView && ui.textWidthDp() < 400;
            LinearLayout row = ui.row(manage.on() ? manage.box(item) : ui.iconBox("tv", checked, false),
                    Copy.verbatim(shown), sub, tagBelow ? null : right, false, true, onClick);
            LinearLayout texts = (LinearLayout) row.getChildAt(1);
            TextView title = (TextView) texts.getChildAt(0);
            texts.removeViewAt(0);
            texts.addView(new PhoneUi.NameBox(title, shown, tight ? 2 : 1), 0, PhoneUi.fillW());
            // 读屏读完整的字：上面为了不断行插了看不见的字符，会被一个字一个字地读
            texts.getChildAt(1).setContentDescription((was == null ? "" : was) + item.target.address()
                    + (blocked != null ? "\n" + blocked : meta.text == null ? "" : " · " + meta.text));
            if (manage.on()) {
                manage.pickable(row, item);
                group.addView(row);
                continue;
            }
            if (ui.textWidthDp() < 345) { // 电视图标是装饰，让出来给名字
                row.getChildAt(0).setVisibility(View.GONE);
                ((LinearLayout.LayoutParams) texts.getLayoutParams()).leftMargin = 0;
            }
            if (tagBelow) {
                LinearLayout.LayoutParams p = PhoneUi.wrap();
                p.topMargin = ui.dp(4);
                texts.addView(right, p);
            }
            row.addView(HomePanels.pen(ui, shown, v -> showRename(item, null)), 2);
            row.setSelected(checked);
            group.addView(vdTest != null ? row : manage.deletable(row, item, shown, status != null));
        }
    }

    /**
     * 能显示配对二维码、30 秒内应答过的电视（DESIGN-qr-pairing §2.1），按「正在投屏的 → 首页选中的 → 最近连过的」排。
     * 正在投屏的那台也靠发现应答判断（投屏中电视照常应答发现）。
     */
    List<VdBuiltinUi.QrTv> qrTvs() {
        if (vdTest != null || SystemClock.elapsedRealtime() - lastFoundAtMs > QR_FRESH_MS) {
            return java.util.Collections.emptyList();
        }
        SessionStatus st = MirrorService.session() == null ? null : MirrorService.session().status();
        Target casting = st != null && st.running() ? st.target : null;
        TvList.Item sel = casting != null ? null : selected(items());
        return TvList.qrCandidates(lastFound, casting, TvList.qrSelectKey(sel), DeviceHistory.load(this));
    }

    /** 立即搜一轮（「找电视」，不受 10 秒节流）；结束（或没网直接放弃）后在主线程调 {@code done}。 */
    void discoverNow(Runnable done) {
        if (!DeviceDiscovery.hasNetwork(this)) {
            discover();
            handler.post(done);
            return;
        }
        afterDiscover.add(done);
        discover();
    }

    /** WP-SCAN：打开扫码页。 */
    void openScan() {
        try {
            startActivity(new Intent(this, ScanActivity.class));
        } catch (ActivityNotFoundException e) {
            Log.w(TAG, "打不开扫码页: " + e);
        }
    }

    /** WP-SCAN：扫码页（或深链）刚加了一台电视 → 选中它，提示一下。 */
    private void takeScanned() {
        TvList.Item scanned = ScanAdded.takeSelection(items());
        if (scanned == null) return;
        manualItem = scanned;
        renderedListKey = null;
        askScanned();
        String added = ScanAdded.takeAddedName();
        // 新电视的码不带名字：列表里那一行（历史或已搜到）有真名字就用它，否则用通用说法
        Target t = scanned.target.nameIsAddress() && added != null ? scanned.target.withName(added) : scanned.target;
        String name = TvNames.show(t, scanned.tvId);
        if (t.nameIsAddress() && TvNames.given(t, scanned.tvId) == null) name = null;
        showSnack(name != null ? Copy.f(CopyScan.SC_ADDED, name) : CopyScan.SC_ADDED_NONAME, "check", 4000);
        refreshStatus();
    }

    /** 刚扫的码不带编号，那个地址上记着的可能已经换了人：单独问那里一声。没答的什么都不改，照地址投（第 70 节）。 */
    private void askScanned() {
        String host = ScanAdded.unsure(DeviceHistory.load(this));
        if (host == null) return;
        final android.content.Context app = getApplicationContext();
        asker.ask(app, LOOK_WINDOW_MS, java.util.Collections.singletonList(host), found -> {
            if (found == null) return;
            DeviceHistory.onFound(app, found);
            handler.post(() -> {
                manualItem = ScanAdded.settle(app, found, manualItem);
                List<DeviceDiscovery.Found> all = new ArrayList<>(found);
                for (DeviceDiscovery.Found f : lastFound) {
                    boolean stale = false; // 那个地址上原来那台、它自己原来的地址，都过时了
                    for (DeviceDiscovery.Found now : found) {
                        stale |= now.tvId != null && now.tvId.equals(f.tvId)
                                || Target.key(now.host, now.port).equals(Target.key(f.host, f.port));
                    }
                    if (!stale) all.add(f);
                }
                lastFound = TvDelete.visible(app, all);
                refreshStatus();
            });
        });
    }

    /** A21：同一时刻最多一个搜索；代次号丢弃过期结果；开始时不清空上一次的结果。 */
    private void discover() {
        if (discovering) return;
        if (!DeviceDiscovery.hasNetwork(this)) {
            // 检视 m11：没网时不占 10 秒节流；网络回来时由 refresher 自动再搜
            noNetwork = true;
            refreshStatus();
            return;
        }
        lastDiscoverStartMs = SystemClock.elapsedRealtime();
        noNetwork = false;
        discovering = true;
        absence.reset();
        if (DeviceDiscovery.current(this) != null) wifiLost = false;
        final int gen = ++discoveryGen;
        List<String> hosts = new ArrayList<>();
        List<DeviceHistory.Entry> history = DeviceHistory.load(this);
        for (DeviceHistory.Entry e : history) {
            if (!hosts.contains(e.host)) hosts.add(e.host);
        }
        for (String h : TvTrust.vacated(this, history)) if (!hosts.contains(h)) hosts.add(h);
        // WP-SCAN：扫码添加的电视也单播一次（跨网段时广播听不到）
        for (String h : ScanAdded.hosts()) if (!hosts.contains(h)) hosts.add(h);
        // 删掉以后用户又自己搜的：原来的地址也问一声，跨网段的才找得回来
        for (String h : TvDelete.hosts()) if (!hosts.contains(h)) hosts.add(h);
        final android.content.Context app = getApplicationContext();
        // 用过的、扫过的没应答：端口还连得上也算在（第 65 节）。边搜边连，不拖长这一轮
        List<DeviceHistory.Entry> known = DeviceHistory.load(app);
        known.addAll(ScanAdded.known());
        final TvPresence.Round round = new TvPresence.Round(app, known, null);
        discoverer.discover(app, DISCOVER_WINDOW_MS, hosts, round::heard, found -> {
            // A19 tvId 规则：带 tvId 的应答更新历史（换了 IP 的电视地址跟着走）
            DeviceHistory.onFound(app, found);
            List<DeviceDiscovery.Found> all = new ArrayList<>(found);
            all.addAll(round.finish(found));
            handler.post(() -> {
                if (gen != discoveryGen) return;
                manualItem = ScanAdded.settle(app, found, manualItem);
                finishDiscovery(all);
            });
        });
        refreshStatus();
    }

    void finishDiscovery(List<DeviceDiscovery.Found> found) {
        discovering = false;
        searchedOnce = true;
        searchedSinceMs = lastDiscoverStartMs;
        ScanAdded.searched(lastFound, found);
        lastFound = TvDelete.visible(this, found); // 刚删掉的多半还开着，先不显示
        lastFoundAtMs = SystemClock.elapsedRealtime();
        renderedListKey = null;
        if (!isFinishing() && !isDestroyed()) {
            refreshStatus();
            vdPages.qrDiscoveryFinished();
        }
        List<Runnable> done = new ArrayList<>(afterDiscover);
        afterDiscover.clear();
        for (Runnable r : done) r.run();
    }

    // ---------------- 自动更新：电视后来才开、改了名（第 69 节）、关了（第 71 节） ----------------

    /** 首页就在眼前、没在投也没在准备投。 */
    private boolean atHome() {
        return inFront && vdTest == null && !noNetwork && !vdPages.open() && !isRunning() && pendingHost == null
                && MirrorService.starting() == null && vdPages.preparingTarget() == null;
    }

    /**
     * 每 5 秒单独问一次：用过的、知道编号的，和列表里搜到但没投过的。有没答的，2 秒后只再问它们（第 71 节）。不转圈。
     */
    private void look() {
        if (discovering || !searchedOnce || !atHome()) {
            absence.reset();
            return;
        }
        android.net.Network net = DeviceDiscovery.current(this);
        if (!java.util.Objects.equals(net, lookNet)) absence.newNetwork();
        lookNet = net;
        // 只剩蜂窝数据：可能是手机开着热点给电视用，照旧问；没答的不数
        if (net == null) wifiLost = true;
        else if (wifiLost && SystemClock.elapsedRealtime() - lastDiscoverStartMs > AUTO_DISCOVER_THROTTLE_MS) {
            discover();
            return;
        }
        if (looking) return;
        dropGone();
        long now = SystemClock.elapsedRealtime();
        boolean all = now - Math.max(lastDiscoverStartMs, lastLookMs) >= LOOK_GAP_MS;
        if (!all && now - lastAskMs < TvAbsence.AGAIN_MS) return;
        List<DeviceHistory.Entry> asked = new ArrayList<>();
        List<String> hosts = new ArrayList<>();
        for (DeviceHistory.Entry e : watched()) {
            if (!all && !absence.askAgain(keyOf(e), now)) continue;
            asked.add(e);
            if (!hosts.contains(e.host)) hosts.add(e.host);
        }
        if (all) lastLookMs = now;
        if (hosts.isEmpty()) return;
        lastAskMs = now;
        looking = true;
        java.util.function.BooleanSupplier stale = staleCheck();
        asker.ask(getApplicationContext(), LOOK_WINDOW_MS, hosts, found -> handler.post(() -> {
            looking = false;
            if (stale.getAsBoolean()) return;
            if (found == null) { // 没问成，不算没答
                absence.reset();
                return;
            }
            looked(found);
            if (net != null) count(asked, found);
        }));
    }

    /** 从现在起，这会儿又正常搜了一轮、离开过、换了网络或开始投了，结果就不要了。 */
    private java.util.function.BooleanSupplier staleCheck() {
        final int gen = discoveryGen;
        final int epoch = absence.epoch();
        return () -> gen != discoveryGen || epoch != absence.epoch() || !atHome()
                || !java.util.Objects.equals(lookNet, DeviceDiscovery.current(this));
    }

    /** 要问的：没有编号的记录认不准是不是它，留给正常搜索；没投过的，搜到过的才问。 */
    private List<DeviceHistory.Entry> watched() {
        List<DeviceHistory.Entry> out = new ArrayList<>();
        for (DeviceHistory.Entry e : DeviceHistory.load(this)) if (e.tvId != null) out.add(e);
        for (TvList.Item it : items()) {
            if (!it.inHistory && (it.found || it.tvId != null)) {
                out.add(new DeviceHistory.Entry(it.target.name, it.target.host, it.target.port, it.tvId));
            }
        }
        return out;
    }

    /** 同 {@link TvList.Item#key()}。 */
    private static String keyOf(DeviceHistory.Entry e) {
        return e.tvId != null ? e.tvId : Target.key(e.host, e.port);
    }

    /** 数一数写着「在线」却没答的；连着几轮没答的再连一次端口，也连不上才算不在（第 71 节）。 */
    private void count(List<DeviceHistory.Entry> asked, List<DeviceDiscovery.Found> answers) {
        long now = SystemClock.elapsedRealtime();
        List<TvList.Item> list = items();
        List<DeviceHistory.Entry> doubt = new ArrayList<>();
        for (DeviceHistory.Entry e : asked) {
            String key = keyOf(e);
            boolean online = false;
            int here = 0;
            for (TvList.Item it : list) {
                online |= it.found && it.key().equals(key);
                if (it.target.key().equals(Target.key(e.host, e.port))) here++;
            }
            // 是从别的地址搜到的（手填的地址不跟着改）：记着的那里没人答，说明不了什么
            for (DeviceDiscovery.Found f : lastFound) {
                online &= e.tvId == null || !e.tvId.equals(f.tvId) || e.host.equalsIgnoreCase(f.host);
            }
            if (!online || TvPresence.answered(e, answers, list)) {
                absence.clear(key);
                continue;
            }
            boolean other = here > 1;
            for (DeviceDiscovery.Found f : answers) other |= e.host.equalsIgnoreCase(f.host);
            if (!absence.missed(key, other, now)) continue;
            // 端口分不出是哪台：那里不止一台，就不连
            if (absence.taken(key)) absence.gone(key);
            else doubt.add(e);
        }
        dropGone();
        if (doubt.isEmpty()) return;
        looking = true;
        java.util.function.BooleanSupplier stale = staleCheck();
        final android.content.Context app = getApplicationContext();
        knocks.execute(() -> {
            List<DeviceDiscovery.Found> open = TvPresence.stillOpen(app, doubt, new ArrayList<>());
            handler.post(() -> {
                looking = false;
                if (stale.getAsBoolean()) return;
                for (DeviceHistory.Entry e : doubt) {
                    if (open.stream().anyMatch(f -> TvDelete.same(e, f.host, f.port, f.tvId))) {
                        absence.open(keyOf(e), SystemClock.elapsedRealtime());
                    } else {
                        absence.gone(keyOf(e));
                    }
                }
                dropGone();
            });
        });
    }

    /** 不在了的：「在线」改成「没找到」；没投过的收掉，正选中的留着。正弹着说它的框，等关了再改。 */
    private void dropGone() {
        List<String> gone = absence.gone();
        if (gone.isEmpty()) return;
        List<TvList.Item> list = items();
        TvList.Item selected = selected(list);
        List<DeviceDiscovery.Found> left = new ArrayList<>(lastFound);
        boolean changed = false;
        for (TvList.Item it : list) {
            if (!gone.contains(it.key()) || askingAbout(it)) continue;
            absence.clear(it.key());
            if (it == selected && !it.inHistory) manualItem = it;
            DeviceHistory.Entry e = new DeviceHistory.Entry(it.target.name, it.target.host, it.target.port, it.tvId);
            left.removeIf(f -> TvDelete.same(e, f.host, f.port, f.tvId));
            if (castSeen != null && TvDelete.same(e, castSeen.target.host, castSeen.target.port, castSeen.tvId)) castSeen = null;
            ScanAdded.gone(e);
            changed = true;
        }
        if (!changed) return;
        lastFound = left;
        refreshStatus();
    }

    /** 正弹着起名、换电视、「要删吗」，说的是（或可能是）这一台。 */
    private boolean askingAbout(TvList.Item it) {
        if (renaming != null && renaming.key().equals(it.key())) return true;
        return confirmation != null && confirmation.isShowing() && (switchTarget == null || isTv(it, switchTarget));
    }

    /**
     * 答了的：「没找到」改成「在线」，电视自己的名字变了就换上。按现在的记录认，刚删掉的不会回来；记录里只动名字，
     * 换了地址的等正常搜索去改。什么都没变就不写、不刷新。
     */
    private void looked(List<DeviceDiscovery.Found> answers) {
        List<DeviceHistory.Entry> history = DeviceHistory.load(this);
        List<TvList.Item> list = items(); // 前面几项和历史一一对应
        List<DeviceDiscovery.Found> all = new ArrayList<>(lastFound);
        boolean changed = false;
        for (int i = 0; i < history.size(); i++) {
            DeviceHistory.Entry e = history.get(i);
            DeviceDiscovery.Found f = TvPresence.answerOf(e, answers);
            if (f == null) continue;
            boolean back = !list.get(i).found;
            String name = TvPresence.nameIn(f);
            // 记录变了，图标和长按菜单自己会跟着变（CastShortcuts.watch）
            if (name != null) changed |= DeviceHistory.renameHeard(this, e.host, e.tvId, name);
            if (back || name != null) {
                changed |= TvPresence.put(all, TvPresence.found(name == null ? e.target() : e.target().withName(name), e.tvId));
            }
            if (back) lookFoundAtMs = SystemClock.elapsedRealtime();
        }
        // 没投过、写着「没找到」留在列表里的，也会回来
        for (TvList.Item it : list) {
            if (it.inHistory || it.found) continue;
            DeviceDiscovery.Found f = TvPresence.answerOf(
                    new DeviceHistory.Entry(it.target.name, it.target.host, it.target.port, it.tvId), answers);
            if (f != null) changed |= TvPresence.put(all, f);
        }
        if (!changed) return;
        lastFound = all;
        refreshStatus();
    }

    /** 正投着的、回了话在等确认的那台肯定在。停下以后马上搜一轮：停下也可能就是因为电视关了。 */
    private void watchCast(MirrorSession session, SessionStatus status) {
        if (status != null) {
            boolean on = status.phase == SessionStatus.Phase.CONNECTED
                    || status.phase == SessionStatus.Phase.WAIT_CONFIRM || status.phase == SessionStatus.Phase.BUSY;
            castSeen = on ? new ScanAdded.Entry(status.target, session.targetTvId(), SystemClock.elapsedRealtime()) : null;
            checkAfterCast |= on;
            // 电视改过名：连上时回的是新名，列表不用等下一轮搜索。只在刚连上时改，投着的时候又搜到的更新，不盖
            String named = status.phase == SessionStatus.Phase.CONNECTED ? status.target.key() + " " + status.target.name : null;
            if (named != null && !named.equals(castNamed)) {
                lastFound = TvPresence.renamed(lastFound, status.target, session.targetTvId());
            }
            castNamed = named;
            return;
        }
        castNamed = null;
        if (checkAfterCast && !discovering) {
            // 停下时正好有一轮在跑：那一轮说了不算，等它结束再搜
            checkAfterCast = false;
            handler.post(this::discover);
        }
    }

    // ---------------- 状态刷新 ----------------

    void refreshStatus() {
        if (ui == null) return;
        MirrorSession session = vdTest == null ? MirrorService.session() : null;
        SessionStatus status = vdTest != null ? vdTest.status() : session == null ? null : session.status();
        if (status != null && !status.running()) status = null;
        boolean running = status != null;
        if (vdTest == null) watchCast(session, status);
        if (undoShown && TvDelete.undo(SystemClock.elapsedRealtime()) == null) hideSnack();
        List<TvList.Item> list = items();
        boolean picking = manage.on();
        manage.sync(list, running);
        if (picking && !manage.on()) {
            dockKey = null;
            applyDock();
            updateBack();
        }
        TvList.Item selected = running ? null : selected(list);
        int resolution = TipsUi.resolution(this, session);
        String fit = DeviceHistory.loadFit(this);
        boolean crop = DeviceHistory.loadAutoCrop(this);
        String mode = status == null ? vdTest == null ? selectedMode() : Protocol.MODE_QUALITY : status.mode;
        boolean casting = running && status.phase == SessionStatus.Phase.CONNECTED;
        VdCaptureSources source = VdCaptureSources.of(session);
        vdLive = vdTest == null ? source == null ? null : source.snapshot() : vdTest.live();
        boolean vdCasting = vdLive != null && casting;
        screen.setVisibility(vdCasting ? View.GONE : View.VISIBLE);
        vdCast.bind(source, vdCasting ? vdLive : null, status == null ? 0 : status.castingSinceWallMs,
                vdTest, vdPages.open());

        EndReason end = vdTest == null ? MirrorService.lastEnd() : vdTestEnd;
        boolean dismissed = vdTest == null && MirrorService.lastEndDismissed();
        SessionUi.Card result = running || pendingHost != null || dismissed ? null
                : SessionUi.resultCard(end, resolution, SystemClock.elapsedRealtime(), vdPages.sdk());
        if (running) {
            SessionUi.Screen card = SessionUi.sessionScreen(status, System.currentTimeMillis());
            if (vdLive != null && status.phase == SessionStatus.Phase.CONNECTING)
                card.sub = Copy.f(Copy.VD_CONNECTING_SUB, vdLive.app.label);
            screen.bind(card);
            renderDock(SessionUi.sessionDock(status));
            resultSlot.bind(null, null, null);
            processSlot.bind(SessionUi.explainCard(status, MirrorSessionAndroid.deviceName(this)), null, this::onCardAction);
            renderSwitch(SessionUi.switchCard(status, t -> quotedName(t, switchNamePaint, 110)));
        } else {
            expanded = false;
            detailsExpanded = false;
            SessionUi.Home home = new SessionUi.Home();
            home.selected = pendingHost != null ? pendingTarget()
                    : selected != null ? selected.target : null;
            home.selectedFound = selected != null && selected.found;
            home.searching = vdTest == null && discovering;
            home.searchedOnce = vdTest != null || searchedOnce;
            home.foundCount = vdTest == null ? lastFound.size() : 1;
            home.noNetwork = vdTest == null && noNetwork;
            home.auth = pendingHost != null;
            home.card = result;
            home.mode = mode;
            home.resolution = resolution;
            home.fit = fit;
            SessionUi.Screen homeCard = SessionUi.homeScreen(home);
            if (vdPages.preparingTarget() != null) {
                // 点了开始、镜投助手还在准备：就绪后接着连（IMPL-SPEC §12.10.2 路线表 vd_hr_connecting_prep）
                homeCard.sub = CopyVdSetup.VD_HR_CONNECTING_PREP;
                homeCard.subNum = false;
                homeCard.sweep = true;
            }
            screen.bind(homeCard);
            SessionUi.Dock dock = SessionUi.homeDock(home);
            if (dock.action == SessionUi.DockAction.START && vdPages.wantsSingle() && !dock.pre.isEmpty()) {
                VdRoute.Route route = vdRoute();
                dock = new SessionUi.Dock(vdPages.builtinUi(route)
                        ? VdSetupFlow.dock(route, vdPages.sdk(), vdPages.helperBusy())
                        : VdUi.dock(vdPages.sdk(), vdPages.status(), vdPages.wasReady()),
                        dock.label, dock.name, dock.variant, dock.action);
            }
            renderDock(dock);
            resultSlot.bind(result, v -> {
                if (vdTest == null) MirrorService.dismissLastEnd();
                else vdTestEnd = null;
                refreshStatus();
            }, this::onCardAction);
            processSlot.bind(null, null, null);
            renderSwitch(null);
        }

        boolean audioJoinedRecently = false;
        if (casting && session != null && !vdCasting) {
            for (MirrorSession.Notice notice : session.notices(0, 3000)) {
                if (notice.kind == MirrorSession.Notice.Kind.AUDIO_JOINED) audioJoinedRecently = true;
            }
        }
        // 提示卡一次最多一张（BEHAVIOR-SPEC §53.3）：错误 / 结束 > 不让录屏 > 网络慢 > 图标入口 > 通知没开。
        // 中间两张谁先由 CastTips 定；结果卡、过程卡、图标入口的卡只在没投上时有，不会和下面几张碰上
        SessionUi.Card error = vdCasting ? SessionUi.vdAppCard(vdLive) : null;
        SessionUi.Card tip = casting ? TipsUi.card(session) : null;
        SessionUi.Card notifOff = casting && status.switching == null && vdTest == null && !areNotificationsEnabled()
                ? SessionUi.notificationsOffCard() : null;
        SessionUi.Card one = SessionUi.first(error, tip, notifOff);
        vdCard.bind(one == error ? one : null, null, this::onCardAction);
        tipSlot.bind(one == tip ? one : null, TipsUi.onClose(session), this::onCardAction);
        if ((cards.indexOfChild(infoSlot) < cards.indexOfChild(switchSlot)) != vdCasting) {
            cards.removeView(infoSlot);
            cards.addView(infoSlot, cards.indexOfChild(switchSlot) + (vdCasting ? 0 : 1));
        }
        renderInfo(!casting ? Collections.emptyList() : vdCasting ? VdUi.infoRows(vdLive, status.compatPlayback)
                : SessionUi.infoRows(status, audioJoinedRecently));
        renderVdMethod(!running);
        renderVdApp(vdCasting ? vdLive : null);
        notificationSlot.bind(one == notifOff ? one : null, null, this::onCardAction);
        renderLayout(running, casting, mode);
        renderList(list, selected, status);
        renderSettings(resolution, fit, crop);
        renderDetails(casting && session != null ? session.stats() : null,
                casting && session != null && session.tvPlaysCompat(), resolution);
        if (casting) renderCastTip(vdCasting ? vdLive : null);
        refreshVdOptions();
        shortcut.bind(status, selected, Math.max(lastFoundAtMs, lookFoundAtMs), result != null, vdTest != null);
        if (picture != null) picture.bind(running, resolution, fit, crop);
        if (vdTest == null) showNotices(session);
    }

    private void renderLayout(boolean running, boolean casting, String mode) {
        if (running != wasRunning) {
            wasRunning = running;
            body.removeView(tvSection);
            body.addView(tvSection, running ? body.indexOfChild(detailsSlot) : body.indexOfChild(cards) + 1);
        }
        if (!mode.equals(renderedMode) || renderedCasting != casting || modes.getChildCount() == 0) {
            renderedMode = mode;
            renderedCasting = casting;
            modes.removeAllViews();
            modes.addView(ui.sectionHeader(Copy.P_SECTION_MODE, ui.sectionNote(Copy.P_SECTION_MODE_NOTE)));
            modes.addView(ui.modeCards(mode, this::chooseMode));
            vdTipText = null;
            if (!casting) {
                pageTip.removeAllViews();
                pageTip.addView(ui.tip("shield", Copy.P_TIP_HOME));
            }
        }
        pageTip.setVisibility(!running || casting ? View.VISIBLE : View.GONE);
    }

    private void renderDock(SessionUi.Dock dock) {
        if (manage.on()) return; // 多选时这里是「删除（N）」
        List<Object> key = Arrays.asList(dock.pre, dock.label, dock.name, dock.variant, primary.getWidth());
        if (key.equals(dockKey)) return;
        dockKey = key;
        PhoneUi.updateText(dockPre, dock.pre);
        dockPre.setVisibility(dock.pre.isEmpty() ? View.GONE : View.VISIBLE);
        if (dock.variant != renderedDock) {
            renderedDock = dock.variant;
            boolean start = dock.variant == SessionUi.DockVariant.PRIMARY;
            boolean stop = dock.variant == SessionUi.DockVariant.STOP;
            int fg;
            switch (dock.variant) {
                case PRIMARY: fg = ui.c.ink; break;
                case STOP: fg = ui.c.red; break;
                case GHOST: fg = ui.c.text1; break;
                case BUSY: fg = ui.c.text2; break;
                default: fg = ui.c.text3;
            }
            primary.setTextColor(fg);
            ui.clickable(primary, ui.rect(start ? ui.c.amber : ui.c.surface2, 28, ui.c.redSoft, stop ? 1 : 0),
                    28, v -> onPrimary());
            primaryIcon = start ? "play" : stop ? "stop" : null;
            primary.setEnabled(dock.action != SessionUi.DockAction.NONE);
        }
        String label = dock.label;
        int width = primary.getWidth() > 0 ? primary.getWidth()
                : getResources().getDisplayMetrics().widthPixels - ui.dp(40);
        // 留 2dp 余量给省略号等字形的墨迹
        float maxWidth = Math.max(0, width - primary.getPaddingLeft() - primary.getPaddingRight() - ui.dp(2));
        Drawable icon = primaryIcon == null ? null
                : ui.iconDrawable(primaryIcon, "stop".equals(primaryIcon) ? 16 : 18, primary.getCurrentTextColor());
        CharSequence content = PhoneUi.dockText(primary.getPaint(), label, dock.name,
                PhoneColors.alpha(ui.c.ink, 0.55f), icon, maxWidth, ui.dp(190));
        if (!TextUtils.equals(primary.getText(), content)) primary.setText(content);
        primary.setContentDescription(dock.name == null ? label : label + " · " + dock.name);
    }

    private void renderSettings(int resolution, String fit, boolean crop) {
        String summary = SessionUi.settingsSummary(resolution, fit, crop);
        if (summary.equals(settingsSummary)) return;
        settingsSummary = summary;
        settingsSlot.removeAllViews();
        settingsSlot.addView(ui.row(ui.iconBox("sliders", false, false), Copy.P_SETTINGS_ROW, summary,
                ui.chevron(false), false, v -> showPictureSettings()));
    }

    private void renderDetails(MirrorSession.Stats stats, boolean compat, int resolution) {
        detailsSlot.setVisibility(stats == null ? View.GONE : View.VISIBLE);
        if (stats == null) return;
        if (detailSummary == null) {
            LinearLayout header = ui.row(ui.iconBox("wifi", false, false), Copy.P_DETAILS, "", null, false, v -> {
                detailsExpanded = !detailsExpanded;
                // 检视 m8：展开时立即用最新统计刷新数值（不先闪一下创建时的旧值）
                refreshStatus();
            });
            // row: 图标、标题/副文容器，末尾放展开指示。
            LinearLayout labels = (LinearLayout) header.getChildAt(1);
            detailSummary = (TextView) labels.getChildAt(1);
            detailIndicator = new FrameLayout(this);
            header.addView(detailIndicator);
            detailsSlot.addView(header);
            List<String[]> rows = SessionUi.detailsRows(stats, compat);
            detailValues = new TextView[rows.size()];
            detailTable = ui.kvTable(rows, detailValues);
            detailsSlot.addView(detailTable);
        }
        PhoneUi.updateText(detailSummary, SessionUi.detailsSummary(stats, resolution));
        updateDetailsExpanded();
        if (detailsExpanded) {
            List<String[]> rows = SessionUi.detailsRows(stats, compat);
            for (int i = 0; i < rows.size(); i++) {
                String value = rows.get(i)[1];
                if (i == 0 && vdLive != null && vdLive.portrait()) value += Copy.VD_SIZE_PORT;
                PhoneUi.updateNumText(detailValues[i], value, PhoneType.KV, PhoneType.KV_NUM);
            }
        }
    }

    private void updateDetailsExpanded() {
        if (detailTable == null) return;
        int visible = detailsExpanded ? View.VISIBLE : View.GONE;
        if (detailIndicator.getChildCount() == 0 || detailTable.getVisibility() != visible) {
            detailIndicator.removeAllViews();
            detailIndicator.addView(ui.chevron(detailsExpanded));
            detailTable.setVisibility(visible);
        }
    }

    private void renderSwitch(SessionUi.SwitchCard card) {
        List<String> key = card == null ? Collections.emptyList() : Arrays.asList(card.eyebrow, card.title, card.sub, card.button);
        if (!key.equals(switchKey)) {
            switchKey = key;
            switchSlot.removeAllViews();
            if (card != null) switchSlot.addView(ui.switchCard(card, switchMeta, v -> MirrorService.cancelSwitch()));
        }
        if (card != null) PhoneUi.updateNumText(switchMeta[0], card.meta, PhoneType.SCREEN_META, PhoneType.META_NUM);
    }

    private void renderInfo(List<SessionUi.InfoRow> rows) {
        List<String> key = new ArrayList<>();
        for (SessionUi.InfoRow row : rows) key.add(row.text);
        if (key.equals(infoKey)) return;
        infoKey = key;
        infoSlot.removeAllViews();
        for (SessionUi.InfoRow row : rows) {
            infoSlot.addView(ui.infoRow(row, v -> fixAudioPermission()), ui.topMargin(PhoneUi.fillW(), 10));
        }
    }

    private final class CardSlot {
        final LinearLayout view = ui.vbox();
        private final TextView[] extra = new TextView[1];
        private List<Object> key;

        void bind(SessionUi.Card card, View.OnClickListener onClose, PhoneUi.ButtonHandler action) {
            List<Object> next = new ArrayList<>();
            if (card != null) {
                next.addAll(Arrays.asList(card.icon, card.kind, card.title, card.body, card.code));
                for (SessionUi.CardButton button : card.buttons) next.addAll(Arrays.asList(button.label, button.action));
            }
            if (!next.equals(key)) {
                key = next;
                view.removeAllViews();
                extra[0] = null;
                if (card != null) view.addView(ui.notice(card, extra, onClose, action));
            }
            if (extra[0] != null && card != null) {
                PhoneUi.updateText(extra[0], card.extra);
                extra[0].setVisibility(card.extra == null ? View.GONE : View.VISIBLE);
            }
        }
    }

    private void showNotices(MirrorSession session) {
        if (session != null) {
            if (session != seenNoticeSession) {
                seenNoticeSession = session;
                seenNoticeSeq = 0;
            }
            for (MirrorSession.Notice notice : session.notices(seenNoticeSeq, NOTICE_MAX_AGE_MS)) {
                if (notice.kind == MirrorSession.Notice.Kind.FAIL || notice.kind == MirrorSession.Notice.Kind.INFO) {
                    showSnack(notice.text, notice.kind == MirrorSession.Notice.Kind.FAIL ? "alert" : "info",
                            SessionUi.snackDurationMs(notice.kind));
                }
                seenNoticeSeq = notice.seq;
            }
        }
        EndReason end = MirrorService.lastEnd();
        if (end != null && end != seenEnd) {
            seenEnd = end;
            if (end.byLocalUser()) showSnack(SessionUi.localStopSnack(end),
                    EndReason.CODE_VD_MOVED.equals(end.code) ? "tophone" : "check", 3000);
        }
    }

    View showSnack(String text, String icon, long duration) {
        return showSnack(text, icon, duration, null, null);
    }

    /** 结果过期时只撤回对应的轻提示，不影响后来替换它的提示。 */
    void dismissSnack(View snack) {
        if (snack != null && snack.getParent() == snackSlot) {
            handler.removeCallbacks(hideSnack);
            snackSlot.removeView(snack);
            showUndo();
        }
    }

    private View showSnack(String text, String icon, long duration, String button, View.OnClickListener onButton) {
        LinearLayout snack = snackView(text, icon, button, onButton);
        showSnack(snack, duration);
        return snack;
    }

    /** V57 用实际轻提示的宽度测出完整高度，容不下时由调用方改用可滚动的结果面板。 */
    View showUnpairSnackIfFits(String text, String icon, long duration) {
        int width = snackSlot.getWidth() - snackSlot.getPaddingLeft() - snackSlot.getPaddingRight();
        // 重建首帧可能尚未执行 dock.post，不能只读还为 0 的旧边距。
        int margin = ((FrameLayout.LayoutParams) snackSlot.getLayoutParams()).bottomMargin;
        int bottom = Math.max(margin, currentSnackBottomMargin());
        int height = root.getHeight() - vdInsets.top - Math.max(bottom, vdInsets.bottom);
        if (width <= 0 || height <= 0) return null;
        LinearLayout snack = snackView(text, icon, null, null);
        snack.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        if (snack.getMeasuredHeight() > height) return null;
        showSnack(snack, duration);
        return snack;
    }

    private LinearLayout snackView(String text, String icon, String button, View.OnClickListener onButton) {
        LinearLayout snack = ui.hbox();
        snack.setMinimumHeight(ui.dp(48));
        snack.setPadding(ui.dp(16), ui.dp(12), ui.dp(16), ui.dp(12));
        snack.setElevation(ui.dp(6));
        snack.setBackground(ui.rect(ui.c.snackBg, 12));
        snack.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        snack.addView(ui.icon(icon, 18, ui.c.snackIcon));
        LinearLayout.LayoutParams label = PhoneUi.weight1();
        label.leftMargin = ui.dp(10);
        snack.addView(ui.text(text, PhoneType.SNACK, ui.c.snackText), label);
        if (button != null) {
            TextView b = ui.text(button, PhoneType.BTN, ui.c.snackIcon);
            b.setGravity(Gravity.CENTER);
            b.setMinHeight(ui.dp(48));
            b.setMinWidth(ui.dp(64));
            ui.clickable(b, ui.rect(0, 12), 12, onButton);
            snack.setPadding(ui.dp(16), 0, ui.dp(4), 0);
            snack.addView(b);
        }
        return snack;
    }

    private void showSnack(LinearLayout snack, long duration) {
        undoShown = false;
        handler.removeCallbacks(hideSnack);
        snackSlot.removeAllViews();
        snackSlot.addView(snack, new FrameLayout.LayoutParams(-1, -2));
        if (PhoneUi.animationsOn()) {
            snack.setAlpha(0);
            snack.setTranslationY(ui.dp(8));
            snack.animate().alpha(1).translationY(0).setDuration(200).setInterpolator(PhoneUi.EASE_OUT).start();
        }
        handler.postDelayed(hideSnack, duration);
    }

    private void hideSnack() {
        if (!undoShown) {
            // 撤销条被别的提示顶掉过，时间还没到：放回来
            TvDelete.Undo u = TvDelete.undo(SystemClock.elapsedRealtime());
            if (u != null && u.untilMs - SystemClock.elapsedRealtime() >= 1000 && snackSlot.getChildCount() > 0) {
                showUndo();
                return;
            }
        }
        undoShown = false;
        View snack = snackSlot.getChildAt(0);
        if (snack == null) return;
        if (PhoneUi.animationsOn()) {
            snack.animate().alpha(0).setDuration(200).setInterpolator(PhoneUi.EASE_IN)
                    .withEndAction(() -> snackSlot.removeView(snack)).start();
        } else {
            snackSlot.removeView(snack);
        }
    }

    private void onCardAction(SessionUi.CardAction action) {
        if (TipsUi.onAction(action)) return;
        VdCaptureSources source = vdSource();
        switch (action) {
            case SCAN: openScan(); return;
            case VD_SHOW_OPTIONS: showVdOptions(); return;
            case VD_REACTIVATE: vdPages.reactivate(); return;
            case VD_HELPER_PREPARE:
                // V59「重新准备」（WP-P1-UI-B；IMPL-SPEC §12.10.7）：收起结果卡，按选路准备，就绪后不自动重新开始投屏
                if (vdTest == null) MirrorService.dismissLastEnd();
                else vdTestEnd = null;
                if (vdTest == null) vdHelper.prepareFromCard();
                refreshStatus();
                return;
            case VD_USE_SCREEN:
                vdPages.selectScreen();
                if (vdTest == null) MirrorService.dismissLastEnd();
                else vdTestEnd = null;
                showSnack(Copy.VD_SNACK_TOSCREEN, "check", 3000);
                refreshStatus();
                return;
            case VD_MOVE: moveVdToPhone(); return;
            case VD_CHANGE: vdPages.openApps(true, null, ""); return;
            case VD_RELAUNCH:
            case VD_MOVE_BACK:
                if (source != null && vdLive != null) {
                    source.select(vdLive.app, action == SessionUi.CardAction.VD_MOVE_BACK);
                }
                return;
            default: break;
        }
        if (action == SessionUi.CardAction.NOTIF_SETTINGS) {
            openNotificationSettings();
            return;
        }
        EndReason end = MirrorService.lastEnd();
        if (end == null || end.target == null) return;
        if (action == SessionUi.CardAction.EDIT_ADDRESS) {
            showAddressPanel(end.target.address(), -1, -1, false);
            return;
        }
        if (action == SessionUi.CardAction.RETRY_720) chooseResolution(720);
        requestStart(end.target);
    }

    private void onPrimary() {
        if (vdTest != null) return;
        SessionStatus status = runningStatus();
        if (status != null) {
            if (status.onlyCandidateLeft()) MirrorService.cancelSwitch();
            else MirrorService.stop(this);
            return;
        }
        TvList.Item selected = selected(items());
        if (selected != null) requestStart(selected.target);
    }

    private void confirmSwitch(Target target) {
        SessionStatus status = runningStatus();
        if (status == null) {
            requestStart(target);
            return;
        }
        if ((isCurrentTv(target, target.tvId, status) && !status.onlyCandidateLeft())
                || (status.switching != null && target.sameAddress(status.switching.to))) return;
        SessionUi.Ask ask = SessionUi.ask(status, target, to -> TvNames.given(to, null) == null && to.nameIsAddress()
                && AddressParser.isIpv4Literal(to.host)
                ? Copy.q(to.address()) : quotedName(to, dialogNamePaint, 144));
        if (confirmation != null) confirmation.dismiss();
        switchTarget = target;
        confirmation = Overlays.confirm(this, ui, ask.title, ask.body, ask.ok, () -> {
            TvDelete.settle();
            MirrorService.switchTo(ScanAdded.asScanned(target));
            ScanAdded.started();
            expanded = false;
            refreshStatus();
        });
        confirmation.setOnDismissListener(d -> {
            if (d == confirmation) {
                confirmation = null;
                switchTarget = null;
            }
        });
    }

    private String quotedName(Target target, TextPaint paint, int maxDp) {
        int windowWidth = getResources().getDisplayMetrics().widthPixels;
        int available = Math.max(ui.dp(24), (windowWidth - ui.dp(96)) * 4 / 9);
        return Copy.q(PhoneUi.ellipsizeName(TvNames.show(target), paint, Math.min(ui.dp(maxDp), available)).toString());
    }

    // ---------------- 面板 ----------------

    private enum Panel { ADDRESS, PICTURE, HELP, VD_OPTIONS, VD_MANUAL, VD_QR_PICK, FIND, RENAME, REMIND }
    private LinearLayout vdOptionBody;
    private List<Object> vdOptionKey;

    /**
     * 带用户去选投什么：没在投屏时两种投法就摆在首页，滚过去闪一下；投屏中首页没有这一块，弹面板（改动下次生效）。
     */
    void showVdOptions() {
        if (sheet != null && sheet.isShowing() && !Overlays.isDismissing(sheet)) return;
        if (vdTest == null && !isRunning()) {
            refreshStatus();
            root.post(this::revealChoice);
            return;
        }
        vdOptionBody = ui.vbox();
        vdOptionKey = null;
        refreshVdOptions();
        trackSheet(Panel.VD_OPTIONS, Overlays.sheet(this, ui, Copy.VD_SHEET_TITLE,
                isRunning() || vdTest != null && vdTest.status() != null ? Copy.VD_SHEET_DESC_LIVE : Copy.VD_SHEET_DESC,
                vdOptionBody));
    }

    private void revealChoice() {
        if (isDestroyed() || vdChoice.getVisibility() != View.VISIBLE) return;
        scroll.smoothScrollTo(0, Math.max(0, vdChoice.getTop() - ui.dp(8)));
        if (!PhoneUi.animationsOn()) return;
        GradientDrawable ring = ui.rect(0, 16, ui.c.amber, 2);
        vdChoice.setForeground(ring);
        android.animation.ValueAnimator fade = android.animation.ValueAnimator.ofInt(255, 0);
        fade.setStartDelay(500);
        fade.setDuration(700);
        fade.addUpdateListener(a -> ring.setAlpha((int) a.getAnimatedValue()));
        fade.addListener(new android.animation.AnimatorListenerAdapter() {
            @Override public void onAnimationEnd(android.animation.Animator a) {
                if (vdChoice.getForeground() == ring) vdChoice.setForeground(null);
            }
        });
        fade.start();
    }

    private void refreshVdOptions() {
        if (vdOptionBody == null) return;
        List<Object> keys = vdPages.optionKey();
        if (!keys.equals(vdOptionKey)) {
            vdOptionKey = keys;
            vdOptionBody.removeAllViews();
            vdOptionBody.addView(vdPages.options(this::refreshVdOptions, this::closeSheet), PhoneUi.fillW());
        }
    }

    boolean vdSheetOpen() { return openPanel == Panel.VD_OPTIONS && sheet != null; }

    /** V47 手动填码面板（IMPL-SPEC §12.10.4）。 */
    void showVdManual(View body) {
        if (sheet != null) Overlays.dismissNow(sheet);
        // 说明在 body 里（VdSetupPages.manualPanel）：窗口矮（分屏半屏）时收起
        trackSheet(Panel.VD_MANUAL, Overlays.sheet(this, ui, CopyVdSetup.VD_HP_MANUAL_TITLE, null, body));
    }

    void closeVdManual() {
        if (openPanel == Panel.VD_MANUAL && sheet != null) Overlays.dismissAnimated(sheet);
    }

    /** V68 选在哪台电视上显示二维码（DESIGN-qr-pairing §3.4）。 */
    void showVdQrPick(View body) {
        if (sheet != null) Overlays.dismissNow(sheet);
        trackSheet(Panel.VD_QR_PICK, Overlays.sheet(this, ui, CopyVdSetup.VD_HQ_PICK_TITLE, null, body));
    }

    void closeVdQrPick() {
        if (openPanel == Panel.VD_QR_PICK && sheet != null) Overlays.dismissAnimated(sheet);
    }

    FrameLayout root() { return root; }

    /** debug 夹具的变体（{@code --es vd_reason …}）。 */
    String vdReason() { return vdReason; }

    void closeVdOptionsNow() {
        if (openPanel == Panel.VD_OPTIONS && sheet != null) Overlays.dismissNow(sheet);
    }

    private void trackSheet(Panel kind, Dialog dialog) {
        sheet = dialog;
        openPanel = kind;
        dialog.setOnDismissListener(d -> {
            if (sheet == d) {
                sheet = null;
                openPanel = null;
                address = null;
                picture = null;
                rename = null;
                renaming = null;
                remindTarget = null;
                vdOptionBody = null;
                vdOptionKey = null;
            }
        });
    }

    private void closeSheet() {
        Overlays.dismissAnimated(sheet);
    }

    private void showHelp() {
        if (sheet != null) return;
        VdRoute.Route route = vdRoute();
        String vdTip = null;
        if (!route.disabled()) {
            vdTip = vdPages.builtinUi(route) ? CopyVdSetup.VD_HELP_TIP_IN : Copy.VD_HELP_TIP;
        }
        View help = PhonePanels.help(ui, vdTip, this::closeSheet, () -> {
            Overlays.dismissNow(sheet);
            // 面板打开后，助手或 Shizuku 的状态可能已变。
            if (vdPages.canSingle()) showVdOptions();
        }, () -> {
            Overlays.dismissNow(sheet);
            showFindTv();
        });
        trackSheet(Panel.HELP, Overlays.sheet(this, ui, Copy.P_HELP, null, help));
    }

    // ---------------- 找不到电视、起名、第一次投整个屏幕前的提醒 ----------------

    private boolean sheetOpen() {
        return sheet != null && sheet.isShowing();
    }

    private void showFindTv() {
        if (sheetOpen()) return;
        LinearLayout view = ui.vbox();
        view.addView(HomePanels.findTv(ui, v -> {
            Overlays.dismissNow(sheet);
            openScan();
        }, v -> openWifiSettings()), PhoneUi.fillW());
        view.addView(ui.btn2(Copy.P_HELP_OK, false, v -> closeSheet()));
        trackSheet(Panel.FIND, Overlays.sheet(this, ui, CopyHome.HM_FIND_ROW, null, view));
    }

    /** 手机连的是哪个 Wi‑Fi 只带用户去系统设置里看：App 自己读名字要定位权限，不申请。 */
    private void openWifiSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS));
        } catch (ActivityNotFoundException e) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (ActivityNotFoundException e2) {
                showSnack(Copy.P_SETTINGS_UNAVAILABLE, "info", 3000);
            }
        }
    }

    /** @param text 重建页面时输入框里原来的字；第一次打开传 null */
    private void showRename(TvList.Item item, String text) {
        if (sheetOpen() || vdTest != null) return;
        String given = TvNames.given(item.target, item.tvId);
        rename = new HomePanels.Rename(ui, text != null ? text : given == null ? "" : given, given != null,
                name -> HomePanels.taken(items(), item.target, item.tvId, name), name -> {
            TvNames.rename(this, item.target, item.tvId, name);
            MirrorService.nameChanged(this);
            CastShortcuts.sync(this); // 长按图标的菜单和桌面图标上也写着电视名
            closeSheet();
            showSnack(Copy.f(name.isEmpty() ? CopyHome.HM_NAME_RESTORED : CopyHome.HM_NAME_DONE,
                    TvNames.show(item)), "check", 3000);
            refreshStatus();
        }, this::closeSheet);
        HomePanels.Rename opened = rename;
        trackSheet(Panel.RENAME, Overlays.sheet(this, ui, CopyHome.HM_NAME_TITLE,
                Copy.f(CopyHome.HM_NAME_WAS, TvNames.original(item.target, item.tvId)) + "\n" + CopyHome.HM_NAME_DESC,
                opened.view));
        renaming = item;
    }

    private void remind(Target t) {
        if (sheet != null) Overlays.dismissNow(sheet);
        trackSheet(Panel.REMIND, ScreenCastReminder.show(this, ui, vdPages.canSingle(),
                () -> beginStart(t, null), () -> vdPages.startSingle(t)));
        remindTarget = t;
    }

    /** 从快捷图标进来，在第一次提醒里选了「改用只投一个 App」：和首页的提醒一样，接着投那台电视。 */
    private void castSingleFromShortcut() {
        TvList.Item tv = HomeShortcut.takeSingle();
        if (tv == null || isRunning() || pendingHost != null) return;
        if (sheet != null) Overlays.dismissNow(sheet);
        manualItem = tv;
        refreshStatus();
        vdPages.startSingle(tv.target);
    }

    private void showPictureSettings() {
        if (sheet != null) return;
        picture = new PhonePanels.Picture(ui, this::chooseResolution, this::chooseFit,
                () -> chooseCrop(!DeviceHistory.loadAutoCrop(this)), this::closeSheet);
        refreshStatus();
        trackSheet(Panel.PICTURE, Overlays.sheet(this, ui, Copy.P_SETTINGS_TITLE, null, picture.view));
    }

    private void showAddressPanel(String value, int selectionStart, int selectionEnd, boolean error) {
        if (sheet != null) return;
        String desc = Copy.P_MANUAL_DESC + (isRunning() ? "\n" + Copy.P_MANUAL_DESC_LIVE : "");
        String initial = value == null ? DeviceHistory.loadManualAddress(this) : value;
        address = new PhonePanels.Address(ui, initial, selectionStart, selectionEnd, error, parsed -> {
            DeviceHistory.saveManualAddress(this, parsed.normalized);
            TvDelete.showAgain(Collections.singletonList(parsed.host), parsed.port, null);
            sheet.dismiss();
            Target target = Target.of(null, parsed.host, parsed.port);
            if (isRunning()) confirmSwitch(target);
            else requestStart(target);
        }, this::closeSheet);
        trackSheet(Panel.ADDRESS, Overlays.sheet(this, ui, Copy.P_MANUAL_TITLE, desc, address.view));
    }

    private boolean areNotificationsEnabled() {
        return getSystemService(NotificationManager.class).areNotificationsEnabled();
    }

    private void openNotificationSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName()));
        } catch (ActivityNotFoundException ignored) {
            openAppSettings();
        }
    }

    // ---------------- 声音（A28） ----------------

    private void maybeEnableAudio() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            SessionStatus st = runningStatus();
            if (st != null && st.audio == SessionStatus.Audio.NO_PERMISSION) MirrorService.enableAudio();
        }
    }

    /** A28 b「去开启」：系统还允许弹权限对话框就在 App 内弹，否则跳应用详情设置页。 */
    private void fixAudioPermission() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            MirrorService.enableAudio();
            return;
        }
        if (shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
                || !DeviceHistory.audioPermissionAsked(this)) {
            DeviceHistory.setAudioPermissionAsked(this);
            audioRequestAtMs = SystemClock.elapsedRealtime();
            requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, REQ_AUDIO);
            return;
        }
        openAppSettings();
    }

    private void openAppSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null)));
        } catch (ActivityNotFoundException e) {
            showSnack(Copy.P_SETTINGS_UNAVAILABLE, "info", 3000);
        }
    }

    // ---------------- 单独投 App ----------------

    VdCaptureSources vdSource() {
        MirrorSession session = MirrorService.session();
        return vdTest != null ? null : VdCaptureSources.of(session);
    }

    VdUi.Live vdLive() { return vdLive; }

    /** 单独投现在走哪条路（Android 10 及以下 = 不支持）。 */
    private VdRoute.Route vdRoute() {
        return VdUi.supported(vdPages.sdk()) ? vdPages.route() : VdRoute.Route.UNSUPPORTED;
    }

    private void renderVdMethod(boolean visible) {
        vdChoice.setVisibility(visible ? View.VISIBLE : View.GONE);
        if (!visible) return;
        List<Object> key = vdPages.homeKey();
        if (key.equals(vdChoiceKey)) return;
        vdChoiceKey = key;
        vdChoice.removeAllViews();
        vdChoice.addView(ui.sectionHeader(Copy.VD_SECTION, null));
        vdChoice.addView(vdPages.homeChoices(this::refreshStatus), PhoneUi.fillW());
    }

    private void renderVdApp(VdUi.Live live) {
        VdUi.App app = live == null ? null : live.app;
        vdApp.setVisibility(app == null ? View.GONE : View.VISIBLE);
        if (app == null) return;
        String sub = VdUi.appRowSub(live);
        List<Object> key = Arrays.asList(app.pkg, app.label, sub);
        if (key.equals(vdAppKey)) return;
        vdAppKey = key;
        vdApp.removeAllViews();
        vdApp.addView(ui.row(vdPages.icon(app, false), Copy.f(Copy.VD_APP_ROW, app.label), sub,
                ui.chevron(false), false, v -> vdPages.openApps(true, null, "")));
    }

    private void renderCastTip(VdUi.Live live) {
        String text = live == null ? Copy.P_TIP_CASTING : Copy.f(VdUi.lockMayStop(live.sdk)
                ? Copy.VD_TIP_CASTING_A12 : Copy.VD_TIP_CASTING, live.app.label);
        if (text.equals(vdTipText)) return;
        vdTipText = text;
        pageTip.removeAllViews();
        pageTip.addView(ui.tip("lock", text));
    }

    void moveVdToPhone() {
        MirrorSession session = MirrorService.session();
        if (vdTest == null && session != null) session.moveVdToPhone();
    }

    void showVdOverlay(View overlay) {
        // R3-1：全屏层被别的页面顶掉或被直接拿掉时，也走 closeFull()，系统栏跟着恢复
        if (VdUi.closesFull(vdCast != null && vdCast.full(), vdCast != null && vdCast.isFullView(overlay))) {
            vdCast.closeFull();
        }
        if (vdOverlay != null) root.removeView(vdOverlay);
        vdOverlay = overlay;
        // WP-P1-UI-B：镜投助手设置页开着时，下面这一层换页也留在它下面
        if (overlay != null) {
            root.addView(overlay, root.indexOfChild(vdTop != null ? vdTop : snackSlot),
                    new FrameLayout.LayoutParams(-1, -1));
        }
        vdLayersChanged();
    }

    /**
     * WP-P1-UI-B：镜投助手设置页这一层（{@link VdHelperPages}）。盖在首页和 {@link #vdOverlay} 上面、轻提示下面，
     * 下面那一页照常刷新，关掉后原样露出来（IMPL-SPEC §12.10.9「返回 = 回进来的那一页」）。
     */
    void showVdTop(View top) {
        if (vdTop != null) root.removeView(vdTop);
        vdTop = top;
        if (top != null) root.addView(top, root.indexOfChild(snackSlot), new FrameLayout.LayoutParams(-1, -1));
        vdLayersChanged();
    }

    /** 镜投助手设置页和二级页的入口都从这里拿（UI-A 调 {@code vdHelper().openManage()} 等，WP-P1-UI-B）。 */
    VdHelperPages vdHelper() { return vdHelper; }

    /** 「投什么」面板开着（镜投助手设置链接从面板里点时先关面板，返回时再打开）。 */
    boolean vdOptionsShowing() {
        return openPanel == Panel.VD_OPTIONS && sheet != null && sheet.isShowing();
    }

    /**
     * 镜投助手设置页上的「现在设置」「重新配对」（V55 状态卡）、V58「用镜投自带的方式」：打开 UI-A 的首次设置页（V39）
     * 或重新配对页（V52）。调用方先关掉镜投助手设置页（它在上层，不关会挡住）。集成时换掉了 UI-B 的占位。
     */
    void openBuiltinSetup(boolean repair) {
        vdPages.openBuiltinSetup(repair);
    }

    /**
     * V58 授权 Shizuku 成功后（UI-B）：首次设置 / 恢复页还开着就按做完收掉（检视 m8：已经能用 Shizuku 单独投，
     * 别留着要求「用配对码配对」的页面）。
     */
    void finishBuiltinSetupIfOpen() {
        if (vdPages.builtinOpen()) vdPages.builtinDone();
    }

    /**
     * 先停止投屏再做 {@code then}（V56 停止镜投助手、V57 解除配对；IMPL-SPEC §12.10.9）：等会话真正结束（最多 3 秒）
     * 再停助手，免得投屏中途助手先没了、结果卡变成「镜投助手停了」。没在投屏直接做。
     */
    void stopCastThen(Runnable then) {
        if (vdTest != null || !isRunning()) {
            then.run();
            return;
        }
        MirrorService.stop(this);
        long until = SystemClock.elapsedRealtime() + 3000;
        Runnable[] wait = new Runnable[1];
        wait[0] = () -> {
            if (isRunning() && SystemClock.elapsedRealtime() < until) handler.postDelayed(wait[0], 100);
            else then.run();
        };
        handler.postDelayed(wait[0], 100);
    }

    private void vdLayersChanged() {
        boolean covered = vdOverlay != null || vdTop != null;
        homePage.setVisibility(covered ? View.INVISIBLE : View.VISIBLE);
        applyDock();
        ((View) dockPre.getParent()).setVisibility(covered ? View.INVISIBLE : View.VISIBLE);
        // 上层开着时，读屏不进下面那一页
        if (vdOverlay != null) vdOverlay.setImportantForAccessibility(vdTop != null
                ? View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS : View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
        if (covered) applyVdInsets();
        updateBack();
    }

    /** 开着上层页面或正在多选时，返回键归镜投自己处理。 */
    private void updateBack() {
        if (removeVdBack != null) {
            removeVdBack.run();
            removeVdBack = null;
        }
        if (Build.VERSION.SDK_INT >= 33 && ownsBack()) {
            android.window.OnBackInvokedCallback back = this::goBack;
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, back);
            removeVdBack = () -> getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(back);
        }
    }

    private boolean ownsBack() {
        return vdOverlay != null || vdTop != null || manage.on();
    }

    /** 上层页面先关；都没开着时退出多选。 */
    private boolean goBack() {
        if (vdOverlay != null || vdTop != null) return backFromVd();
        if (!manage.on()) return false;
        manage.exit();
        return true;
    }

    private void applyVdInsets() {
        if (vdTop != null) vdTop.setPadding(vdInsets.left, vdInsets.top, vdInsets.right, vdInsets.bottom);
        if (vdOverlay == null || vdCast.full()) return;
        vdOverlay.setPadding(vdInsets.left, vdInsets.top, vdInsets.right, vdInsets.bottom);
    }

    /**
     * WP-V-verify §7.3 第 1 条：按键 BACK 走的是下面的 dispatchKeyEvent，输入法收不到这一下，以前会直接关页
     * （关页时顺带收起了输入法）。现在输入法弹着时第一次只收起输入法。手势返回时系统先交给输入法自己的回调，
     * 到不了这里，行为不变。
     */
    private boolean backFromVd() {
        switch (VdUi.back(imeShown(), vdCast.full() && vdTop == null, vdPages.open() || vdHelper.open())) {
            case HIDE_IME:
                getSystemService(android.view.inputmethod.InputMethodManager.class)
                        .hideSoftInputFromWindow(getWindow().getDecorView().getWindowToken(), 0);
                return true;
            case CLOSE_FULL: return vdCast.closeFull();
            case CLOSE_PAGE: return vdHelper.open() ? vdHelper.back() : vdPages.back();
            default: return false;
        }
    }

    /** 输入法是否弹着（API 30+ 读窗口 inset；API 29 上输入法自己先处理按键 BACK，不需要判断）。 */
    private boolean imeShown() {
        if (Build.VERSION.SDK_INT < 30) return false;
        android.view.WindowInsets in = getWindow().getDecorView().getRootWindowInsets();
        return in != null && in.isVisible(android.view.WindowInsets.Type.ime());
    }

    /**
     * 真机走查 §6.3 第 5 条（Android 16 上注入 BACK 让镜投退到后台）与检视 M1：全屏层、二级页、选 App 页开着时，
     * 返回键在按键分发这一层就先关层。不论系统走 OnBackInvokedCallback 还是 onBackPressed，都只会处理一次：
     * 这里消费了按键，后两条路径就收不到。
     */
    @Override public boolean dispatchKeyEvent(android.view.KeyEvent event) {
        if (ui != null && event.getKeyCode() == android.view.KeyEvent.KEYCODE_BACK && ownsBack()) {
            if (event.getAction() == android.view.KeyEvent.ACTION_UP && !event.isCanceled()) goBack();
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @android.annotation.SuppressLint("GestureBackNavigation") // API 33+ 由上面的 OnBackInvokedCallback 接管。
    @SuppressWarnings("deprecation")
    @Override public void onBackPressed() {
        if (ui == null || !goBack()) super.onBackPressed();
    }

    @Override public boolean dispatchTouchEvent(android.view.MotionEvent event) {
        if (manage != null && event.getActionMasked() == android.view.MotionEvent.ACTION_DOWN) manage.touchedAt(event);
        return super.dispatchTouchEvent(event);
    }

    private int debugTheme(Intent intent) {
        return BuildConfig.DEBUG ? TestExtras.parseThemeOverride(getApplicationInfo().flags, intent) : -1;
    }

    private boolean restoreFixture(Bundle state) {
        int flags = getApplicationInfo().flags;
        if (!TestExtras.enabled(flags)) return false;
        vdReason = state.getString("vdReason");
        VdHelperFixture helper = VdHelperFixture.fromKey(flags, VdHelperPages.savedFixture(state));
        if (helper != null) {
            applyHelperFixture(helper, null);
        } else {
            String key = state.getString("vdFixture");
            if (key == null) return false;
            applyVdFixture(TestExtras.vdCase(flags, key), null);
        }
        return true;
    }

    private void applyVdFixture(TestExtras.VdCase sample, Intent intent) {
        // dev-verify-4 D6：不论之前是哪个状态都撤掉测试通知。换主题时 Activity 会重建，新实例不知道上一个实例
        // 发过 V20 / V22 的通知，只看 vdTest 会漏撤
        MirrorService.testVdNotification(this, false);
        Overlays.dismissNow(sheet);
        vdCast.closeFull();
        hideSnack();
        vdTest = sample;
        vdTestEnd = sample == TestExtras.VdCase.V24 || sample == TestExtras.VdCase.T50
                ? EndReason.of(EndReason.Kind.VD_LOST, TestExtras.TV, SystemClock.elapsedRealtime()) : null;
        vdPages.test(sample);
        refreshStatus();
        if (sample == TestExtras.VdCase.V18) vdCast.openFull();
        if (sample == TestExtras.VdCase.V23) showSnack(Copy.f(Copy.VD_SNACK_MOVED, TestExtras.APP.label), "tophone", 5000);
        if (sample == TestExtras.VdCase.V20 || sample == TestExtras.VdCase.V22) {
            root.post(() -> {
                if (sample == vdTest && !isDestroyed()) MirrorService.testVdNotification(this, true);
            });
        }
        if (sample == TestExtras.VdCase.T50 && intent != null) {
            AddressParser.Result host = AddressParser.parse(intent.getStringExtra("host"));
            if (host.ok()) TestExtras.sendVdLost(this, Target.of(null, host.host, host.port));
        }
    }

    /** WP-P1-UI-B：V54–V61 夹具（V59 = V24 的首页 + 结束原因换成「镜投助手停了」）。 */
    private void applyHelperFixture(VdHelperFixture sample, Intent intent) {
        // V59 的首页背景按内置路径画（集成时加；不然底部提示是 Shizuku 的），其余沿用原来的首页状态
        vdReason = sample.kind == VdHelperFixture.Case.V59 ? VdSetupFixtures.HELPER_LOST : null;
        applyVdFixture(sample.base(), intent);
        if (sample.kind == VdHelperFixture.Case.V59) {
            vdTestEnd = EndReason.vdLost(TestExtras.TV, SystemClock.elapsedRealtime(), true);
        }
        vdHelper.test(sample);
        refreshStatus();
    }

    // ---------------- 启动流程 ----------------

    /** 点镜投的填码通知回来（ENG-B 带 EXTRA_OPEN_PAIRING）：打开首次设置 / 重新配对页，停在配对那一步。 */
    private boolean openPairingFromNotif(Intent intent) {
        boolean open;
        try {
            open = intent.getBooleanExtra(com.jinyule.mirror.sender.adb.AdbPairingNotifier.EXTRA_OPEN_PAIRING, false);
        } catch (RuntimeException e) {
            return false; // 外部传来解不开的 extra：当普通启动
        }
        if (!open) return false;
        vdPages.openFromPairingNotif();
        return true;
    }

    private void handleIntent(Intent intent) {
        if (intent == null) return;
        if (openPairingFromNotif(intent)) return;
        // 本页是导出的启动页：联调用的 extra 只在 debug 构建里处理，防止其他应用停止投屏或拉起授权流程
        if (!BuildConfig.DEBUG || !TestExtras.enabled(getApplicationInfo().flags)) return;
        if (intent.getBooleanExtra("break_scan", false)) {
            // dev-verify-4 R3-4：断行核对，结果在 logcat「断行核对」；--ef break_scale 1.5 按 1.5 倍字号排
            BreakScan.run(ui, intent.getFloatExtra("break_scale", 1f));
            return;
        }
        if (intent.getBooleanExtra(TestExtras.EXTRA_REPAIR, false)) {
            // 不让助手失败、不解除配对就进「重新配对」页（投屏中叠码、日夜截图等真机自测用，DAY2-selftest）
            vdPages.openBuiltinSetup(true);
            return;
        }
        if (intent.hasExtra(TestExtras.EXTRA_VD_STATE)) {
            String key = intent.getStringExtra(TestExtras.EXTRA_VD_STATE);
            // WP-P1-UI-B：V54–V61 由镜投助手设置页的夹具处理，首页背景用它指定的现有状态
            VdHelperFixture helperFixture = VdHelperFixture.of(getApplicationInfo().flags, key,
                    intent.getStringExtra(VdHelperFixture.EXTRA_REASON));
            if (helperFixture != null) applyHelperFixture(helperFixture, intent);
            else {
                // WP-P1-UI-A：V37–V53 的变体（vd_reason）
                vdReason = intent.getStringExtra(TestExtras.EXTRA_VD_REASON);
                applyVdFixture(TestExtras.vdCase(getApplicationInfo().flags, key), intent);
                vdHelper.test(null);
            }
            return;
        }
        if (intent.getBooleanExtra("stop", false)) {
            MirrorService.stop(this);
            return;
        }
        String mode = intent.getStringExtra("mode");
        if (mode != null && (mode.equals(Protocol.MODE_LOW_LATENCY) || mode.equals(Protocol.MODE_QUALITY))) {
            chooseMode(mode);
        }
        String fit = intent.getStringExtra("fit");
        if (DeviceHistory.isFit(fit)) {
            // adb 测试用：--es fit contain|cover|stretch（与界面选项同步）
            chooseFit(fit);
            intent.removeExtra("fit");
        }
        String res = intent.getStringExtra("res");
        if ("720".equals(res) || "1080".equals(res)) {
            // adb 测试用：--es res 720|1080（与界面选项同步）
            chooseResolution(Integer.parseInt(res));
            intent.removeExtra("res");
        }
        if (intent.hasExtra("autocrop")) {
            // adb 测试用：--ez autocrop true|false（与界面开关同步）
            chooseCrop(intent.getBooleanExtra("autocrop", true));
            intent.removeExtra("autocrop");
        }
        String sw = intent.getStringExtra("switch");
        if (sw != null) {
            // adb 测试用：投屏中 --es switch 地址（A20，不弹确认）
            intent.removeExtra("switch");
            AddressParser.Result r = AddressParser.parse(sw);
            if (r.ok()) MirrorService.switchTo(Target.of(null, r.host, r.port));
        }
        String host = intent.getStringExtra("host");
        if (host != null) {
            AddressParser.Result r = AddressParser.parse(host);
            if (r.ok()) {
                extraTarget = Target.of(null, r.host, r.port);
                manualItem = new TvList.Item(extraTarget, null, false, false);
                renderedListKey = null;
            }
        }
        if (intent.getBooleanExtra("autostart", false) && !isRunning()) {
            intent.removeExtra("autostart");
            TvList.Item sel = selected(items());
            if (sel != null) {
                skipReminder = true;
                requestStart(sel.target);
                skipReminder = false;
            }
        }
    }

    /** 开始投了，之前在首页手动选的电视就不算了（A19）；快捷图标也从这里清。 */
    static void clearManualChoice() {
        TvDelete.settle(); // 投过的要排到最前，再撤销次序就对不上了
        manualItem = null;
        ScanAdded.started();
        extraTarget = null;
    }

    private void requestStart(Target t) {
        if (pendingHost == null && vdTest == null) vdPages.start(ScanAdded.asScanned(t));
    }

    void beginStart(Target t, VdUi.App app) {
        if (pendingHost != null) return;
        // 投整个屏幕都从这里走：第一次先提醒消息也会上电视
        if (app == null && !skipReminder && ScreenCastReminder.needed(this)) {
            remind(t);
            return;
        }
        pendingVdApp = app;
        pendingName = t.nameIsAddress() ? null : t.name;
        pendingHost = t.host;
        pendingPort = t.port;
        pendingTvId = t.tvId;
        refreshStatus();
        List<String> perms = new ArrayList<>();
        if (app == null && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.RECORD_AUDIO);
            DeviceHistory.setAudioPermissionAsked(this);
        }
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                && (app == null || !getPreferences(0).getBoolean("askedVdNotifications", false))) {
            getPreferences(0).edit().putBoolean("askedVdNotifications", true).apply();
            perms.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!perms.isEmpty()) {
            requestPermissions(perms.toArray(new String[0]), REQ_PERMISSIONS);
        } else {
            afterStartPermissions();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (ui == null) {
            deferResult("权限结果 " + requestCode, a -> a.permissionsResult(requestCode));
            return;
        }
        permissionsResult(requestCode);
    }

    private void permissionsResult(int requestCode) {
        if (requestCode == VdSetupPages.REQ_PAIR_NOTIF) {
            vdPages.permissionResult(requestCode, Build.VERSION.SDK_INT < 33
                    || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED);
            return;
        }
        if (requestCode == REQ_AUDIO) {
            // 授权后的中途接声音只在 onResume 里做（对话框关闭后马上会 onResume）：此刻 Activity 还是 paused，
            // 只试一次的机会不用在这里（检视给真机的观察点 3）
            boolean granted = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
            boolean noDialog = SystemClock.elapsedRealtime() - audioRequestAtMs < 500;
            if (!granted && noDialog && !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                // 检视 m10：之前版本里已经永久拒绝过，系统没弹框直接回了拒绝 → 当场跳设置页
                openAppSettings();
            }
            return;
        }
        if (requestCode != REQ_PERMISSIONS) return;
        // 没有录音权限时只投画面：投屏页常驻「没有声音 · 去开启」（A28 b），不再弹 Toast
        afterStartPermissions();
    }

    private Target takePendingTarget() {
        Target target = pendingHost == null ? null : pendingTarget();
        pendingHost = null;
        pendingName = null;
        pendingPort = 0;
        pendingTvId = null;
        return target;
    }

    /** A19/A22：授权通过才写历史，下一次开始后清掉手动选择。 */
    private void rememberStart(Target target) {
        DeviceHistory.remember(this, target.nameIsAddress() ? null : target.name, target.host, target.port,
                target.tvId);
        clearManualChoice();
        renderedListKey = null;
    }

    private void afterStartPermissions() {
        if (pendingVdApp == null) {
            requestCapture();
            return;
        }
        VdUi.App app = pendingVdApp;
        pendingVdApp = null;
        Target target = takePendingTarget();
        if (target != null) {
            rememberStart(target);
            MirrorService.startVd(this, target, selectedMode(), app);
        }
        refreshStatus();
    }

    private void requestCapture() {
        MediaProjectionManager mpm = getSystemService(MediaProjectionManager.class);
        Intent i;
        if (Build.VERSION.SDK_INT >= 34) {
            // 只允许整屏采集（单应用采集的尺寸会随应用窗口变化，这里不支持）
            i = mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay());
        } else {
            i = mpm.createScreenCaptureIntent();
        }
        startActivityForResult(i, REQ_CAPTURE);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (ui == null) {
            deferResult("授权结果 " + requestCode, a -> a.activityResult(requestCode, resultCode, data));
            return;
        }
        activityResult(requestCode, resultCode, data);
    }

    /**
     * 补检视 m2：过渡实例收到的回调结果先存着，新实例 onResume 时补处理（新实例这时已从状态里恢复了
     * pendingHost 等字段）。过渡实例只在 debug 构建换主题时出现。
     */
    private void deferResult(String what, java.util.function.Consumer<MainActivity> r) {
        Log.i(TAG, "换主题的过渡实例收到" + what + "，留给重建后的页面处理");
        deferredResults.add(r);
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        // 补检视 n6：退到后台后（投屏时可能很久）不留 App 图标位图
        if (level >= TRIM_MEMORY_UI_HIDDEN) VdPages.clearIconCache();
    }

    private void activityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode != REQ_CAPTURE) return;
        Target target = takePendingTarget();
        if (resultCode != RESULT_OK || data == null) {
            MirrorService.showStartResult(EndReason.Kind.AUTH_CANCELLED, target);
        } else if (target == null) {
            MirrorService.showStartResult(EndReason.Kind.TARGET_LOST, null);
        } else {
            rememberStart(target);
            MirrorService.start(this, target, selectedMode(), resultCode, data);
        }
        refreshStatus();
    }
}
