package com.local.mirror.sender;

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
import android.util.Size;
import android.view.Gravity;
import android.view.Surface;
import android.view.TextureView;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.BinaryBitmap;
import com.google.zxing.DecodeHintType;
import com.google.zxing.MultiFormatReader;
import com.google.zxing.PlanarYUVLuminanceSource;
import com.google.zxing.ReaderException;
import com.google.zxing.Result;
import com.google.zxing.common.HybridBinarizer;
import com.local.mirror.proto.DiscoveryQr;

import java.net.Inet4Address;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 扫码添加电视（WP-SCAN D-Phone）：全屏相机预览 + 取景框，扫电视等待页上的发现二维码（{@link DiscoveryQr}）。
 * <ul>
 *   <li>相机用 Camera2 直接写（TextureView 预览 + ImageReader 取 YUV 亮度），解码用 ZXing core，不依赖 Google Play 服务。</li>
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
    /** 分析用的 YUV 尺寸上限（长边）：太大解码慢，太小远处扫不到。 */
    private static final int MAX_ANALYSIS_LONG = 1920;
    /** 「拉近」的数码变焦倍数（远处扫码时一个模块要占够像素）。 */
    static final float ZOOM = 2f;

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
    private boolean zoomed;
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
    /** 相机支持连续对焦才设（定焦相机设了会让请求失败）。 */
    private boolean continuousAf;
    private Size previewSize;
    private final AtomicBoolean decoding = new AtomicBoolean();
    private MultiFormatReader decoder;
    /** 相机会话的代次：onPause 关掉后，旧回调不再动界面。 */
    private int cameraGen;

    private final Runnable hideMessage = () -> {
        if (message != null) message.setVisibility(View.GONE);
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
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
        zoomBtn = pill(zoomed ? CopyScan.SC_ZOOM_OUT : CopyScan.SC_ZOOM_IN, v -> toggleZoom());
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
            Log.i(TAG, "扫到发现码：" + info + "，用 " + host);
            ScanAdded.add(info, host, SystemClock.elapsedRealtime());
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
        continuousAf = false;
        int[] afModes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES);
        if (afModes != null) {
            for (int m : afModes) if (m == CameraCharacteristics.CONTROL_AF_MODE_CONTINUOUS_PICTURE) continuousAf = true;
        }
        decoder = newDecoder();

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

    private void repeat() {
        if (session == null || request == null) return;
        try {
            session.setRepeatingRequest(request.build(), null, cameraHandler);
        } catch (CameraAccessException | RuntimeException e) {
            Log.w(TAG, "相机预览失败: " + e);
        }
    }

    private void applyZoom() {
        if (request == null || activeArray == null) return;
        float z = zoomed ? ZOOM : 1f;
        int w = Math.round(activeArray.width() / z);
        int h = Math.round(activeArray.height() / z);
        int l = activeArray.left + (activeArray.width() - w) / 2;
        int t = activeArray.top + (activeArray.height() - h) / 2;
        request.set(CaptureRequest.SCALER_CROP_REGION, new Rect(l, t, l + w, t + h));
    }

    private void toggleZoom() {
        zoomed = !zoomed;
        if (zoomBtn != null) zoomBtn.setText(zoomed ? CopyScan.SC_ZOOM_OUT : CopyScan.SC_ZOOM_IN);
        applyZoom();
        repeat();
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
            byte[] data = new byte[stride * h];
            buf.get(data, 0, Math.min(buf.remaining(), data.length));
            final int gen = cameraGen;
            final MultiFormatReader d = decoder;
            final Handler dh = decodeHandler;
            if (d == null || dh == null || !dh.post(() -> decode(d, data, stride, w, h, gen))) decoding.set(false);
        } catch (RuntimeException e) {
            decoding.set(false);
        } finally {
            img.close();
        }
    }

    /** 解码线程：只看中间的正方形（取景框那块），省一半时间。 */
    private void decode(MultiFormatReader decoder, byte[] data, int stride, int w, int h, int gen) {
        String text;
        try {
            text = decodeLuma(decoder, data, stride, w, h);
        } finally {
            decoding.set(false);
        }
        if (text == null) return;
        final String t = text;
        main.post(() -> {
            if (gen == cameraGen && !isFinishing()) onScanned(t);
        });
    }

    /** 一帧亮度（每行 stride 字节）中间正方形里的二维码文字；没有码时 null。 */
    static String decodeLuma(MultiFormatReader decoder, byte[] data, int stride, int w, int h) {
        try {
            int side = Math.min(w, h);
            PlanarYUVLuminanceSource src = new PlanarYUVLuminanceSource(data, stride, h, (w - side) / 2,
                    (h - side) / 2, side, side, false);
            Result res = decoder.decodeWithState(new BinaryBitmap(new HybridBinarizer(src)));
            return res.getText();
        } catch (ReaderException | RuntimeException ignored) {
            return null; // 这一帧没有码
        } finally {
            decoder.reset();
        }
    }

    static MultiFormatReader newDecoder() {
        Map<DecodeHintType, Object> hints = new EnumMap<>(DecodeHintType.class);
        hints.put(DecodeHintType.POSSIBLE_FORMATS, Collections.singletonList(BarcodeFormat.QR_CODE));
        MultiFormatReader r = new MultiFormatReader();
        r.setHints(hints);
        return r;
    }

    private void stopCamera() {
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
