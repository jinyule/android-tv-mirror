package com.jinyule.mirror.sender;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.SurfaceTexture;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.MeteringRectangle;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Range;
import android.util.Size;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.jinyule.mirror.proto.DiscoveryQr;

import java.net.Inet4Address;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 扫码添加电视（WP-SCAN D-Phone）：全屏相机预览 + 取景框，扫电视等待页上的发现二维码（{@link DiscoveryQr}）。
 * <ul>
 *   <li>相机用 Camera2 直接写（TextureView 预览 + ImageReader 取 YUV 亮度），解码用 ZXing core，不依赖 Google Play 服务。</li>
 *   <li>远处扫码（DAY-scan-range）：解码见 {@link QrFrameDecoder}（整块 / 中间放大 2 倍按帧交替），
 *       看到码但一直解不出就平滑拉近（{@link ScanZoom}），拉近时锁住对焦；对焦区域固定在取景中间。</li>
 *   <li>第一次进来申请相机权限；被拒绝时给说明和「打开设置」；从设置回来已允许就直接开相机。</li>
 *   <li>扫到发现码：记进 {@link ScanAdded}、选中它、回到首页；配对码（WIFI:T:ADB;）和其他码只提示，继续扫。</li>
 *   <li>深链：系统相机扫到 {@code https://jinyule.github.io/android-tv-mirror/tv/#...}，或说明页「用镜投打开」的
 *       {@code jingtou://tv?...} 拉起本页（清单里的两个 VIEW intent-filter），按同样的流程处理，
 *       码不对时留在本页提示并开相机。</li>
 * </ul>
 * 页面固定是暗色（相机取景），日夜只影响没有相机时的说明卡片。
 */
public class ScanActivity extends Activity {
    private static final String TAG = "镜投.扫码";
    private static final int REQ_CAMERA = 11;
    private static final String PREF_ASKED = "scanCameraAsked";
    /** 同一个不对的码，提示多久以内不再重复提示。 */
    private static final long SAME_MESSAGE_MS = 3_000;
    private static final long MESSAGE_SHOW_MS = 3_000;
    /** 分析用的 YUV 尺寸上限。高分辨率流只复制中间正方形到解码线程。 */
    private static final int MAX_ANALYSIS_LONG = 4096;
    /** 每帧解码结果的标签，同时进入 logcat 和 debug 包的 App 日志文件。 */
    private static final String FRAME_TAG = "镜投.扫码帧";

    /** 单测 / 渲染图用：不开相机，用这个背景假装预览（null = 正常开相机）。 */
    static android.graphics.drawable.Drawable fakePreview;

    enum State { CAMERA, ASK, DENIED, NO_CAMERA, CAMERA_FAILED }

    private final Handler main = new Handler(Looper.getMainLooper());
    private PhoneUi ui;
    private FrameLayout root;
    private TextureView preview;
    private FrameLayout overlay;
    private LinearLayout panel;
    private TextView message;
    private TextView zoomBtn;
    private State state;
    /** 变焦（手动按钮 + 自动拉近），主线程用；相机重开时保留手动档。 */
    private ScanZoom zoom = new ScanZoom(1f);
    private String lastWrong;
    private long lastWrongAtMs;
    private boolean done;

    // ---- 相机（cameraThread 上） ----
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private HandlerThread decodeThread;
    private Handler decodeHandler;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader reader;
    private CaptureRequest.Builder request;
    private Rect activeArray;
    private Size analysisSize;
    /** 从高分辨率分析流复制的中间正方形边长。 */
    private int decodeSide;
    /** 相机支持的对焦区域个数（0 = 不能设）。 */
    private int maxAfRegions;
    /** 本次开相机以来分析过的帧数和开始时间（日志用）。 */
    private int frames;
    private long scanStartMs;
    private long firstRecognitionMs = -1;
    private String scanResult = "未识别";
    /** 相机支持连续对焦才设（定焦相机设了会让请求失败）。 */
    private boolean continuousAf;
    /** API 30+ 的系统变焦范围。可用时让相机选择长焦，避免只做 SCALER_CROP_REGION 数码裁切。 */
    private Range<Float> zoomRatioRange;
    private Size previewSize;
    private final AtomicBoolean decoding = new AtomicBoolean();
    private QrFrameDecoder decoder;
    /** 相机会话的代次：onPause 关掉后，旧回调不再动界面。 */
    private int cameraGen;

    private final Runnable hideMessage = () -> {
        if (message != null) message.setVisibility(View.GONE);
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        FileLog.init(this);
        ui = new PhoneUi(this, PhoneColors.of(this));
        // 深链（系统相机扫到电视上的 https 网址，或说明页拉起 jingtou://tv?...）：码对就直接加好回首页，不开相机；不对就照常进扫码页并提示
        String link = linkText(getIntent());
        if (link != null && DiscoveryQr.kindOf(link) == DiscoveryQr.Kind.DISCOVERY) {
            onScanned(link);
            return;
        }
        enterInitialState();
        if (link != null) onScanned(link);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleLink(intent);
    }

    private void handleLink(Intent intent) {
        String link = linkText(intent);
        if (link != null) onScanned(link);
    }

    /** 深链的内容（只取一次）；不是 VIEW 或没有数据时 null。 */
    private static String linkText(Intent intent) {
        Uri data = intent == null ? null : intent.getData();
        if (data == null || !Intent.ACTION_VIEW.equals(intent.getAction())) return null;
        intent.setData(null);
        return data.toString();
    }

    private void enterInitialState() {
        if (fakePreview == null && checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            // 第一次点「扫码」时申请；以前拒绝过且系统不再弹框 → 直接给说明和「打开设置」
            boolean asked = getPreferences(0).getBoolean(PREF_ASKED, false);
            if (!asked || shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) {
                showState(State.ASK);
                requestCamera();
            } else {
                showState(State.DENIED);
            }
            return;
        }
        showState(State.CAMERA);
    }

    private void requestCamera() {
        getPreferences(0).edit().putBoolean(PREF_ASKED, true).apply();
        requestPermissions(new String[] {Manifest.permission.CAMERA}, REQ_CAMERA);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_CAMERA) return;
        boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        showState(granted ? State.CAMERA : State.DENIED);
        if (granted) startCamera();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (done) return;
        // 从系统设置回来：已经允许了就直接开相机
        if (state == State.DENIED && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            showState(State.CAMERA);
        }
        if (state == State.CAMERA) startCamera();
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopCamera();
    }

    // ---------------- 界面 ----------------

    /** 每换一个状态整页重建（相机状态之间切换时相机已经关了），建好后按状态设系统栏。 */
    private void build(boolean cam) {
        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        preview = new TextureView(this);
        root.addView(preview, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        if (fakePreview != null) preview.setVisibility(View.GONE);
        overlay = new FrameLayout(this);
        root.addView(overlay, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        if (fakePreview != null) root.setBackground(fakePreview);
        root.setOnApplyWindowInsetsListener((v, in) -> {
            android.graphics.Insets bars = Overlays.bars(in, false);
            overlay.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return in;
        });
        setContentView(root);
        // 相机取景一直是暗的：系统栏用浅色图标；说明卡片跟随日夜
        Overlays.edgeToEdge(getWindow(), getWindow().getDecorView(), cam ? PhoneColors.NIGHT : ui.c);
    }

    /** 换页面状态（主线程）。 */
    void showState(State s) {
        state = s;
        main.removeCallbacks(hideMessage);
        // 整页重建：旧的预览面没了，相机先关（要开的由调用方随后 startCamera）
        stopCamera();
        message = null;
        zoomBtn = null;
        boolean cam = s == State.CAMERA;
        build(cam);
        preview.setVisibility(cam && fakePreview == null ? View.VISIBLE : View.GONE);
        if (cam && fakePreview != null) root.setBackground(fakePreview);
        else root.setBackgroundColor(cam ? Color.BLACK : ui.c.bg);
        if (cam) buildCameraOverlay();
        else buildPanel(s);
    }

    private void buildCameraOverlay() {
        FinderView finder = new FinderView(this, ui);
        overlay.addView(finder, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));

        overlay.addView(topBar(Color.WHITE), new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        // 取景框下面：说明 + 不对的码的提示
        LinearLayout below = ui.vbox();
        below.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView hint = ui.text(CopyScan.SC_HINT, PhoneType.SW_TITLE, Color.WHITE);
        hint.setGravity(Gravity.CENTER);
        below.addView(hint, PhoneUi.wrap());
        TextView sub = ui.text(CopyScan.SC_HINT_SUB, PhoneType.SW_SUB, 0xCCFFFFFF);
        sub.setGravity(Gravity.CENTER);
        below.addView(sub, ui.topMargin(PhoneUi.wrap(), 6));
        message = ui.text("", PhoneType.SNACK, ui.c.snackText);
        message.setGravity(Gravity.CENTER);
        message.setPadding(ui.dp(16), ui.dp(10), ui.dp(16), ui.dp(10));
        message.setBackground(ui.rect(ui.c.snackBg, 12));
        message.setVisibility(View.GONE);
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        below.addView(message, ui.topMargin(PhoneUi.wrap(), 16));
        below.setPadding(ui.dp(28), 0, ui.dp(28), 0);
        finder.below = below;
        overlay.addView(below, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));

        // 底部：拉近 + 改用搜索
        LinearLayout bottom = ui.hbox();
        bottom.setGravity(Gravity.CENTER);
        zoomBtn = pill(zoom.zoomedIn() ? CopyScan.SC_ZOOM_OUT : CopyScan.SC_ZOOM_IN, v -> toggleZoom());
        bottom.addView(zoomBtn);
        TextView back = pill(CopyScan.SC_USE_SEARCH, v -> finish());
        LinearLayout.LayoutParams bp = PhoneUi.wrap();
        bp.leftMargin = ui.dp(12);
        bottom.addView(back, bp);
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
        blp.bottomMargin = ui.dp(28);
        overlay.addView(bottom, blp);
    }

    private TextView pill(String label, View.OnClickListener l) {
        TextView b = ui.text(label, PhoneType.BTN, Color.WHITE);
        b.setGravity(Gravity.CENTER);
        b.setMinHeight(ui.dp(44));
        b.setPadding(ui.dp(18), 0, ui.dp(18), 0);
        ui.clickable(b, ui.rect(0x33FFFFFF, 22, 0x55FFFFFF, 1), 22, l);
        return b;
    }

    private View topBar(int color) {
        LinearLayout bar = ui.hbox();
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(ui.dp(4), ui.dp(4), ui.dp(16), ui.dp(4));
        FrameLayout close = new FrameLayout(this);
        close.addView(ui.icon("x", 22, color), new FrameLayout.LayoutParams(ui.dp(22), ui.dp(22), Gravity.CENTER));
        close.setContentDescription(CopyScan.SC_CLOSE);
        ui.clickable(close, ui.rect(0, 24), 24, v -> finish());
        bar.addView(close, PhoneUi.lp(ui.dp(48), ui.dp(48)));
        TextView title = ui.text(CopyScan.SC_TITLE, PhoneType.ROW_TITLE, color);
        title.setAccessibilityHeading(true);
        LinearLayout.LayoutParams tp = PhoneUi.weight1();
        tp.leftMargin = ui.dp(4);
        bar.addView(title, tp);
        return bar;
    }

    /** 没有相机可用时的说明（申请中 / 被拒绝 / 没有相机 / 打不开）。 */
    private void buildPanel(State s) {
        overlay.addView(topBar(ui.c.text1), new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP));
        panel = ui.vbox();
        panel.setGravity(Gravity.CENTER_HORIZONTAL);
        panel.setPadding(ui.dp(28), 0, ui.dp(28), 0);
        FrameLayout badge = new FrameLayout(this);
        badge.setBackground(ui.rect(ui.c.amberSoft, 20));
        badge.addView(ui.icon("scan", 30, ui.c.amberText), new FrameLayout.LayoutParams(ui.dp(30), ui.dp(30), Gravity.CENTER));
        panel.addView(badge, PhoneUi.lp(ui.dp(64), ui.dp(64)));
        String title;
        String body;
        switch (s) {
            case ASK:
                title = CopyScan.SC_CAM_ASK_TITLE;
                body = CopyScan.SC_CAM_ASK_BODY;
                break;
            case DENIED:
                title = CopyScan.SC_CAM_DENIED_TITLE;
                body = CopyScan.SC_CAM_DENIED_BODY;
                break;
            case NO_CAMERA:
                title = CopyScan.SC_TITLE;
                body = CopyScan.SC_NO_CAMERA;
                break;
            default:
                title = CopyScan.SC_TITLE;
                body = CopyScan.SC_CAM_FAIL;
                break;
        }
        TextView t = ui.text(title, PhoneType.DIALOG_TITLE, ui.c.text1);
        t.setGravity(Gravity.CENTER);
        panel.addView(t, ui.topMargin(PhoneUi.wrap(), 20));
        TextView b = ui.text(body, PhoneType.DIALOG_BODY, ui.c.text2);
        b.setGravity(Gravity.CENTER);
        panel.addView(b, ui.topMargin(PhoneUi.wrap(), 8));
        LinearLayout buttons = ui.vbox();
        buttons.setPadding(0, ui.dp(16), 0, 0);
        switch (s) {
            case ASK:
                buttons.addView(ui.btn2(CopyScan.SC_CAM_ALLOW, true, v -> requestCamera()));
                break;
            case DENIED:
                buttons.addView(ui.btn2(CopyScan.SC_OPEN_SETTINGS, true, v -> openAppSettings()));
                break;
            case CAMERA_FAILED:
                buttons.addView(ui.btn2(CopyScan.SC_RETRY, true, v -> {
                    showState(State.CAMERA);
                    startCamera();
                }));
                break;
            default:
                break;
        }
        buttons.addView(ui.btn2(CopyScan.SC_USE_SEARCH, false, v -> finish()));
        panel.addView(buttons, PhoneUi.fillW());
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        overlay.addView(panel, lp);
    }

    private void openAppSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.fromParts("package", getPackageName(), null)));
        } catch (ActivityNotFoundException e) {
            showMessage(Copy.P_SETTINGS_UNAVAILABLE);
        }
    }

    void showMessage(String text) {
        if (message == null || state != State.CAMERA) return;
        message.setText(text);
        message.setVisibility(View.VISIBLE);
        main.removeCallbacks(hideMessage);
        main.postDelayed(hideMessage, MESSAGE_SHOW_MS);
    }

    // ---------------- 扫到的内容 ----------------

    /** 扫到一段文字（相机解码或深链）；加好了电视返回 true（页面已结束）。主线程调用。 */
    boolean onScanned(String text) {
        if (done) return true;
        DiscoveryQr.Kind kind = DiscoveryQr.kindOf(text);
        if (kind == DiscoveryQr.Kind.DISCOVERY) {
            DiscoveryQr.Info info = DiscoveryQr.parse(text);
            String host = ScanAdded.pickHost(info.hosts, phoneNets(this));
            scanResult = "发现码";
            if (firstRecognitionMs < 0) firstRecognitionMs = scanStartMs == 0 ? 0 : SystemClock.elapsedRealtime() - scanStartMs;
            Log.i(TAG, String.format(Locale.ROOT, "扫码结果=发现码（第 %d 帧，%dms，变焦 %.2f）",
                    frames, scanStartMs == 0 ? 0 : SystemClock.elapsedRealtime() - scanStartMs, zoom.zoom()));
            ScanAdded.add(info, host, SystemClock.elapsedRealtime());
            TvTrust.scanned(this, info);
            // 同 tvId 的历史条目地址跟着码走（和搜索应答同一条规则）
            if (info.tvId != null) {
                DeviceHistory.onDiscovered(getApplicationContext(), host, info.port, info.tvId, info.name);
            }
            done = true;
            stopCamera();
            startActivity(new Intent(this, MainActivity.class)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
            finish();
            return true;
        }
        String msg = messageFor(kind);
        long now = SystemClock.elapsedRealtime();
        if (text != null && text.equals(lastWrong) && now - lastWrongAtMs < SAME_MESSAGE_MS) return false;
        lastWrong = text;
        lastWrongAtMs = now;
        scanResult = "非发现码/" + kind;
        Log.i(TAG, "扫到的不是发现码（" + kind + "）");
        if (state == null) showState(State.CAMERA);
        showMessage(msg);
        return false;
    }

    static String messageFor(DiscoveryQr.Kind kind) {
        switch (kind) {
            case ADB_PAIRING: return CopyScan.SC_WRONG_PAIR;
            case DISCOVERY_UNSUPPORTED: return CopyScan.SC_WRONG_OLD;
            default: return CopyScan.SC_WRONG_OTHER;
        }
    }

    /** 手机当前网络的 IPv4 地址和前缀（多个地址的码挑同网段那个）。 */
    static List<int[]> phoneNets(Context ctx) {
        List<int[]> out = new ArrayList<>();
        try {
            ConnectivityManager cm = ctx.getSystemService(ConnectivityManager.class);
            Network n = cm == null ? null : cm.getActiveNetwork();
            LinkProperties lp = n == null ? null : cm.getLinkProperties(n);
            if (lp == null) return out;
            for (LinkAddress la : lp.getLinkAddresses()) {
                if (!(la.getAddress() instanceof Inet4Address)) continue;
                byte[] a = la.getAddress().getAddress();
                int ip = ((a[0] & 0xFF) << 24) | ((a[1] & 0xFF) << 16) | ((a[2] & 0xFF) << 8) | (a[3] & 0xFF);
                out.add(new int[] {ip, la.getPrefixLength()});
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "读手机地址失败: " + e);
        }
        return out;
    }

    // ---------------- 相机 ----------------

    private void startCamera() {
        if (fakePreview != null || camera != null || cameraThread != null || done) return;
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return;
        CameraManager cm = getSystemService(CameraManager.class);
        String id = null;
        CameraCharacteristics chars = null;
        try {
            for (String c : cm.getCameraIdList()) {
                CameraCharacteristics cc = cm.getCameraCharacteristics(c);
                Integer facing = cc.get(CameraCharacteristics.LENS_FACING);
                if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                    id = c;
                    chars = cc;
                    break;
                }
                if (id == null) {
                    id = c;
                    chars = cc;
                }
            }
        } catch (CameraAccessException | RuntimeException e) {
            Log.w(TAG, "列相机失败: " + e);
        }
        if (id == null) {
            showState(State.NO_CAMERA);
            return;
        }
        StreamConfigurationMap map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        if (map == null) {
            showState(State.CAMERA_FAILED);
            return;
        }
        Size analysis = choose(map.getOutputSizes(ImageFormat.YUV_420_888), null);
        previewSize = choose(map.getOutputSizes(SurfaceTexture.class), analysis);
        if (analysis == null || previewSize == null) {
            showState(State.CAMERA_FAILED);
            return;
        }
        activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        analysisSize = analysis;
        decodeSide = Math.min(analysis.getWidth(), analysis.getHeight());
        zoomRatioRange = android.os.Build.VERSION.SDK_INT >= 30
                ? chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) : null;
        continuousAf = false;
        int[] afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        if (afModes != null) {
            for (int m : afModes) if (m == CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_PICTURE) continuousAf = true;
        }
        maxAfRegions = intOr(chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF));
        Float maxDigital = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
        zoom = zoom.withMax(maxDigital == null ? 1f : maxDigital);
        decoder = new QrFrameDecoder();
        frames = 0;
        scanStartMs = SystemClock.elapsedRealtime();
        firstRecognitionMs = -1;
        scanResult = "未识别";
        Log.i(TAG, "扫码段开始：分析流 " + analysis + "，解码区 " + decodeSide + "×" + decodeSide
                + "，系统变焦 " + (zoomRatioRange == null ? "不可用" : zoomRatioRange));
        logCamera(id, chars, analysis);

        final int gen = ++cameraGen;
        cameraThread = new HandlerThread("镜投-扫码相机");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());
        decodeThread = new HandlerThread("镜投-扫码解码");
        decodeThread.start();
        decodeHandler = new Handler(decodeThread.getLooper());
        reader = ImageReader.newInstance(analysis.getWidth(), analysis.getHeight(), ImageFormat.YUV_420_888, 2);
        reader.setOnImageAvailableListener(this::onImage, cameraHandler);
        final String cameraId = id;
        try {
            cm.openCamera(cameraId, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice device) {
                    main.post(() -> {
                        if (gen != cameraGen) {
                            device.close();
                            return;
                        }
                        camera = device;
                        whenPreviewReady(gen);
                    });
                }

                @Override
                public void onDisconnected(CameraDevice device) {
                    device.close();
                }

                @Override
                public void onError(CameraDevice device, int error) {
                    device.close();
                    main.post(() -> {
                        if (gen != cameraGen) return;
                        Log.w(TAG, "相机出错 " + error);
                        stopCamera();
                        showState(State.CAMERA_FAILED);
                    });
                }
            }, cameraHandler);
        } catch (CameraAccessException | SecurityException | IllegalArgumentException e) {
            Log.w(TAG, "开相机失败: " + e);
            stopCamera();
            showState(State.CAMERA_FAILED);
        }
    }

    private static int intOr(Integer v) {
        return v == null ? 0 : v;
    }

    /** 开相机时记一笔：分析尺寸、短边视角（焦距和传感器尺寸算）、最大数码变焦、能不能设对焦区域。 */
    private void logCamera(String id, CameraCharacteristics chars, Size analysis) {
        float[] focal = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        android.util.SizeF phys = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        Float maxDigital = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
        String fov = "?";
        if (focal != null && focal.length > 0 && phys != null && focal[0] > 0) {
            double s = Math.toDegrees(2 * Math.atan(Math.min(phys.getWidth(), phys.getHeight()) / 2 / focal[0]));
            double l = Math.toDegrees(2 * Math.atan(Math.max(phys.getWidth(), phys.getHeight()) / 2 / focal[0]));
            fov = String.format(Locale.ROOT, "%.1f°×%.1f°（焦距 %.2fmm，传感器 %.2f×%.2fmm）", l, s, focal[0],
                    phys.getWidth(), phys.getHeight());
        }
        Log.i(TAG, "开相机 " + id + "：有效区 " + activeArray + "，分析 " + analysis + "，解码区 "
                + decodeSide + "×" + decodeSide + "，预览 " + previewSize + "，视角 " + fov
                + "，最大数码变焦 " + maxDigital + "，系统变焦 " + zoomRatioRange + "，对焦区域 "
                + maxAfRegions + "，连续对焦 " + continuousAf);
    }

    /** 和分析尺寸同比例、长边不超过上限的最大尺寸；match 为 null 时取 4:3 或 16:9 里最大的一个。 */
    static Size choose(Size[] sizes, Size match) {
        if (sizes == null) return null;
        Size best = null;
        for (Size s : sizes) {
            int lng = Math.max(s.getWidth(), s.getHeight());
            if (lng > MAX_ANALYSIS_LONG) continue;
            if (match != null) {
                if ((long) s.getWidth() * match.getHeight() != (long) s.getHeight() * match.getWidth()) continue;
            } else {
                long w = s.getWidth(), h = s.getHeight();
                if (w * 3 != h * 4 && w * 9 != h * 16) continue;
            }
            if (best == null || (long) s.getWidth() * s.getHeight() > (long) best.getWidth() * best.getHeight()) best = s;
        }
        if (best == null && match != null) return choose(sizes, null);
        return best;
    }

    private void whenPreviewReady(int gen) {
        if (preview.isAvailable()) {
            createSession(gen);
            return;
        }
        preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture st, int w, int h) {
                if (gen == cameraGen) createSession(gen);
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture st, int w, int h) {
                fitPreview();
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture st) {
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture st) {
            }
        });
    }

    private void createSession(int gen) {
        if (camera == null) return;
        SurfaceTexture st = preview.getSurfaceTexture();
        st.setDefaultBufferSize(previewSize.getWidth(), previewSize.getHeight());
        fitPreview();
        Surface previewSurface = new Surface(st);
        List<OutputConfiguration> outs = new ArrayList<>();
        outs.add(new OutputConfiguration(previewSurface));
        outs.add(new OutputConfiguration(reader.getSurface()));
        try {
            request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
            request.addTarget(previewSurface);
            request.addTarget(reader.getSurface());
            if (continuousAf) {
                request.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE);
            }
            applyZoom();
            applyRegions();
            camera.createCaptureSession(new SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs,
                    cameraHandler::post, new CameraCaptureSession.StateCallback() {
                        @Override
                        public void onConfigured(CameraCaptureSession s) {
                            main.post(() -> {
                                if (gen != cameraGen) {
                                    s.close();
                                    return;
                                }
                                session = s;
                                repeat();
                            });
                        }

                        @Override
                        public void onConfigureFailed(CameraCaptureSession s) {
                            main.post(() -> {
                                if (gen != cameraGen) return;
                                stopCamera();
                                showState(State.CAMERA_FAILED);
                            });
                        }
                    }));
        } catch (CameraAccessException | RuntimeException e) {
            Log.w(TAG, "建相机会话失败: " + e);
            stopCamera();
            showState(State.CAMERA_FAILED);
        }
    }

    /** 最近一帧的对焦状态和对焦距离（屈光度，0 = 无穷远），只进帧日志，看拉近后变糊是不是重新对焦。 */
    private volatile int afState = -1;
    private volatile float focusDiopter = -1;
    private final CameraCaptureSession.CaptureCallback focusWatch = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest r, TotalCaptureResult res) {
            Integer st = res.get(CaptureResult.CONTROL_AF_STATE);
            Float d = res.get(CaptureResult.LENS_FOCUS_DISTANCE);
            afState = st == null ? -1 : st;
            focusDiopter = d == null ? -1 : d;
        }
    };

    private void repeat() {
        if (session == null || request == null) return;
        try {
            session.setRepeatingRequest(request.build(), focusWatch, cameraHandler);
        } catch (CameraAccessException | RuntimeException e) {
            Log.w(TAG, "相机预览失败: " + e);
        }
    }

    /** 当前时刻的裁切区域（变焦过渡中按 {@link ScanZoom#cropAt} 插值）写进请求。 */
    @android.annotation.SuppressLint("NewApi")
    private void applyZoom() {
        if (request == null || activeArray == null) return;
        float z = zoom.zoom();
        if (zoomRatioRange != null) {
            // Android 11 起由逻辑多摄自行选择长焦 / 光学路径。该 key 与 SCALER_CROP_REGION
            // 同时设置会再次裁切，所以系统变焦可用时保持传感器中心，避免二次放大。
            float ratio = Math.max(zoomRatioRange.getLower(), Math.min(zoomRatioRange.getUpper(), z));
            request.set(CaptureRequest.CONTROL_ZOOM_RATIO, ratio);
            request.set(CaptureRequest.SCALER_CROP_REGION, new Rect(0, 0, activeArray.width(), activeArray.height()));
        } else {
            request.set(CaptureRequest.SCALER_CROP_REGION, toArray(zoom.cropAt(SystemClock.elapsedRealtime())));
        }
    }

    /**
     * 对焦区域：传感器正中间 1/6 见方（取景框中间那块），开相机时设一次，变焦时不跟着改——
     * 区域一变对焦就可能重新搜一遍、画面糊一下（第一版跟着裁切改，用户反馈拉近后反而更差）。
     * 不设测光区域：等待页大片暗底，只测中间会把画面提亮、白底冲掉、黑格变细（第一版 3 米反而变差的嫌疑之一）。
     */
    private void applyRegions() {
        if (request == null || activeArray == null) return;
        int side = Math.min(activeArray.width(), activeArray.height()) / 6;
        int cx = activeArray.width() / 2, cy = activeArray.height() / 2;
        MeteringRectangle[] mid = {new MeteringRectangle(new Rect(cx - side / 2, cy - side / 2, cx + side / 2,
                cy + side / 2), MeteringRectangle.METERING_WEIGHT_MAX - 1)};
        if (maxAfRegions > 0) request.set(CaptureRequest.CONTROL_AF_REGIONS, mid);
    }

    /** 变焦过渡：每 33ms 刷一次裁切，直到过渡结束。 */
    private final Runnable zoomStep = new Runnable() {
        @Override
        public void run() {
            if (session == null || request == null) return;
            applyZoom();
            repeat();
            if (zoom.animating(SystemClock.elapsedRealtime())) main.postDelayed(this, 33);
            else applyZoomFinal();
        }
    };

    private void applyZoomFinal() {
        if (request == null) return;
        applyZoom();
        repeat();
    }

    /** 整幅比例 {左, 上, 右, 下} → 裁切区域坐标（以有效区左上角为 0,0，不加 activeArray.left/top）。 */
    private Rect toArray(float[] r) {
        int aw = activeArray.width(), ah = activeArray.height();
        int l = Math.round(r[0] * aw), t = Math.round(r[1] * ah);
        int ri = Math.round(r[2] * aw), b = Math.round(r[3] * ah);
        return new Rect(l, t, Math.max(l + 1, ri), Math.max(t + 1, b));
    }

    private void toggleZoom() {
        boolean wasAuto = zoom.auto();
        zoom.toggle(SystemClock.elapsedRealtime());
        if (wasAuto) afTrigger(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
        Log.i(TAG, "手动变焦 → " + zoom);
        zoomChanged();
    }

    private void zoomChanged() {
        if (zoomBtn != null) zoomBtn.setText(zoom.zoomedIn() ? CopyScan.SC_ZOOM_OUT : CopyScan.SC_ZOOM_IN);
        main.removeCallbacks(zoomStep);
        zoomStep.run();
    }

    /** 主线程：一帧没解出来，交给自动拉近看看要不要变焦。 */
    private void onOutcome(QrFrameDecoder.Outcome o, int w, int h) {
        if (activeArray == null || analysisSize == null || state != State.CAMERA) return;
        float[] vis = ScanZoom.visible(zoom.crop(), activeArray.width(), activeArray.height(),
                analysisSize.getWidth(), analysisSize.getHeight());
        if (zoom.onFrame(o, w, h, vis, SystemClock.elapsedRealtime())) {
            Log.i(TAG, "自动变焦 → " + zoom + "（" + o + "）");
            // 拉近前锁住对焦（码已经看得到，焦点是对的）：裁切一变，连续对焦可能重新搜一遍、画面糊一下；退回时解锁
            afTrigger(zoom.auto() ? CaptureRequest.CONTROL_AF_TRIGGER_START : CaptureRequest.CONTROL_AF_TRIGGER_CANCEL);
            zoomChanged();
        }
    }

    /** 发一次对焦触发（锁住 / 解锁连续对焦）；重复请求里不带触发。 */
    private void afTrigger(int trigger) {
        if (!continuousAf || session == null || request == null) return;
        try {
            request.set(CaptureRequest.CONTROL_AF_TRIGGER, trigger);
            session.capture(request.build(), null, cameraHandler);
        } catch (CameraAccessException | RuntimeException e) {
            Log.w(TAG, "对焦触发失败: " + e);
        } finally {
            request.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE);
        }
    }

    /** 预览铺满（居中裁切，不变形）。相机帧经系统旋转后是竖的：宽高互换。 */
    private void fitPreview() {
        int vw = preview.getWidth();
        int vh = preview.getHeight();
        if (vw == 0 || vh == 0 || previewSize == null) return;
        float bw = Math.min(previewSize.getWidth(), previewSize.getHeight());
        float bh = Math.max(previewSize.getWidth(), previewSize.getHeight());
        float s = Math.max(vw / bw, vh / bh);
        Matrix m = new Matrix();
        m.setScale(bw * s / vw, bh * s / vh, vw / 2f, vh / 2f);
        preview.setTransform(m);
    }

    /** 相机线程：取最新一帧的亮度，解码线程空着时交给它（忙时丢帧）。 */
    private void onImage(ImageReader r) {
        Image img = r.acquireLatestImage();
        if (img == null) return;
        try {
            if (!decoding.compareAndSet(false, true)) return;
            Image.Plane y = img.getPlanes()[0];
            int w = img.getWidth();
            int h = img.getHeight();
            int stride = y.getRowStride();
            ByteBuffer buf = y.getBuffer();
            // 高分辨率流只拷中心正方形。取景框和解码器本来就只看这里，避免把边缘无关像素
            // 复制到解码线程。坐标仍以这个正方形为准，onOutcome 用同样的宽高换算可见区域。
            int side = Math.min(w, h);
            int left = (w - side) / 2;
            int top = (h - side) / 2;
            byte[] data = new byte[side * side];
            ByteBuffer copy = buf.duplicate();
            for (int row = 0; row < side; row++) {
                int pos = (top + row) * stride + left;
                if (pos < 0 || pos + side > copy.limit()) throw new IllegalStateException("Y 平面越界");
                copy.position(pos);
                copy.get(data, row * side, side);
            }
            final int gen = cameraGen;
            final QrFrameDecoder d = decoder;
            final Handler dh = decodeHandler;
            if (d == null || dh == null || !dh.post(() -> decode(d, data, side, side, side, gen))) decoding.set(false);
        } catch (RuntimeException e) {
            decoding.set(false);
        } finally {
            img.close();
        }
    }

    /** 解码线程：只看中间的正方形（取景框那块），见 {@link QrFrameDecoder}。 */
    private void decode(QrFrameDecoder decoder, byte[] data, int stride, int w, int h, int gen) {
        QrFrameDecoder.Outcome o;
        try {
            o = decoder.decode(data, stride, w, h);
        } catch (RuntimeException e) {
            o = new QrFrameDecoder.Outcome();
        } finally {
            decoding.set(false);
        }
        final QrFrameDecoder.Outcome r = o;
        main.post(() -> {
            if (gen != cameraGen || isFinishing()) return;
            frames++;
            // 每帧一行，只走 logcat（真机对账：分析尺寸、用时、定位点、变焦）
            Log.d(FRAME_TAG, String.format(Locale.ROOT, "#%d 解码区 %dx%d %s 变焦 %.2f%s 对焦 %d/%.2f", frames, w, h,
                    r, zoom.zoom(), zoom.auto() ? "自动" : "", afState, focusDiopter));
            if (r.text != null) {
                if (firstRecognitionMs < 0) firstRecognitionMs = scanStartMs == 0 ? 0 : SystemClock.elapsedRealtime() - scanStartMs;
                onScanned(r.text);
            }
            else onOutcome(r, w, h);
        });
    }

    private void stopCamera() {
        if (scanStartMs != 0) {
            long elapsed = Math.max(0, SystemClock.elapsedRealtime() - scanStartMs);
            Log.i(TAG, String.format(Locale.ROOT,
                    "扫码段结束：分析流 %s，帧数 %d，首次识别 %s，结果 %s，总耗时 %dms，当前变焦 %.2f",
                    analysisSize == null ? "?" : analysisSize.toString(), frames,
                    firstRecognitionMs < 0 ? "未识别" : firstRecognitionMs + "ms", scanResult, elapsed, zoom.zoom()));
            scanStartMs = 0;
        }
        cameraGen++;
        if (session != null) {
            try {
                session.close();
            } catch (RuntimeException ignored) {
            }
            session = null;
        }
        if (camera != null) {
            camera.close();
            camera = null;
        }
        if (reader != null) {
            reader.close();
            reader = null;
        }
        request = null;
        if (cameraThread != null) {
            cameraThread.quitSafely();
            cameraThread = null;
            cameraHandler = null;
        }
        if (decodeThread != null) {
            decodeThread.quitSafely();
            decodeThread = null;
            decodeHandler = null;
        }
        decoding.set(false);
    }

    State state() { return state; }

    /** 取景框：四周压暗，中间留一个圆角方框，四角琥珀色。框下面的说明排在框的下边。 */
    @android.annotation.SuppressLint("ViewConstructor") // 只在代码里建，不进布局文件
    static final class FinderView extends View {
        private final PhoneUi ui;
        private final Paint dim = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint corner = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final RectF box = new RectF();
        private final RectF inner = new RectF();
        private final Path cornerPath = new Path();
        View below;

        FinderView(Context ctx, PhoneUi ui) {
            super(ctx);
            this.ui = ui;
            dim.setColor(0x99000000);
            corner.setColor(ui.c.amber);
            corner.setStyle(Paint.Style.STROKE);
            corner.setStrokeWidth(ui.dp(4));
            corner.setStrokeCap(Paint.Cap.ROUND);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        /** 方框：宽度的 72%（最大 300dp），中心在可用高度的 42% 处。 */
        static RectF box(int w, int h, int top, int bottom, float maxPx) {
            float side = Math.min(w * 0.72f, maxPx);
            float cy = top + (h - top - bottom) * 0.42f;
            return new RectF((w - side) / 2f, cy - side / 2f, (w + side) / 2f, cy + side / 2f);
        }

        @Override
        protected void onLayout(boolean changed, int l, int t, int r, int b) {
            super.onLayout(changed, l, t, r, b);
            ViewGroup parent = (ViewGroup) getParent();
            box.set(box(getWidth(), getHeight() + parent.getPaddingTop() + parent.getPaddingBottom(),
                    parent.getPaddingTop(), parent.getPaddingBottom(), ui.dp(300)));
            box.offset(0, -parent.getPaddingTop());
            if (below != null) {
                FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) below.getLayoutParams();
                int top = Math.round(box.bottom) + ui.dp(24);
                if (lp.topMargin != top) {
                    lp.topMargin = top;
                    post(below::requestLayout);
                }
            }
        }

        @Override
        protected void onDraw(Canvas c) {
            float r = ui.dp(18);
            path.reset();
            path.setFillType(Path.FillType.EVEN_ODD);
            path.addRect(0, 0, getWidth(), getHeight(), Path.Direction.CW);
            path.addRoundRect(box, r, r, Path.Direction.CW);
            c.drawPath(path, dim);
            float len = ui.dp(28);
            float inset = corner.getStrokeWidth() / 2f;
            RectF b = inner;
            b.set(box.left + inset, box.top + inset, box.right - inset, box.bottom - inset);
            drawCorner(c, b.left, b.top, 1, 1, len, r);
            drawCorner(c, b.right, b.top, -1, 1, len, r);
            drawCorner(c, b.left, b.bottom, 1, -1, len, r);
            drawCorner(c, b.right, b.bottom, -1, -1, len, r);
        }

        private void drawCorner(Canvas c, float x, float y, int dx, int dy, float len, float r) {
            Path p = cornerPath;
            p.reset();
            p.moveTo(x, y + dy * len);
            p.lineTo(x, y + dy * r);
            p.quadTo(x, y, x + dx * r, y);
            p.lineTo(x + dx * len, y);
            c.drawPath(p, corner);
        }
    }

    /** 渲染图用的假预览：深色渐变。 */
    static GradientDrawable fakePreviewDrawable() {
        return new GradientDrawable(GradientDrawable.Orientation.TL_BR, new int[] {0xFF3A3F47, 0xFF16181C});
    }
}
