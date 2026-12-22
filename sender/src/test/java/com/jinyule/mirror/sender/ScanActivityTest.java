package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Application;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.util.Size;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;
import com.jinyule.mirror.proto.DiscoveryQr;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;

/** WP-SCAN：扫码页（解码往返、深链、相机权限各状态）。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, qualifiers = "w384dp-h832dp-xxhdpi")
public class ScanActivityTest {
    private static final String ID = "11111111-1111-1111-1111-111111111111";

    @Before public void setUp() { ScanAdded.clear(); }

    @After public void tearDown() {
        ScanAdded.clear();
        ScanActivity.fakePreview = null;
    }

    /** 把码画进一帧亮度（stride 比宽多 64，模拟相机的行对齐），放在帧中间，再用扫码页同一条路解出来。 */
    @Test public void decodesTvCodeFromCameraLuma() throws Exception {
        String qr = DiscoveryQr.buildLegacy(Arrays.asList("10.0.0.96", "192.168.6.11"), 27183, ID,
                "示例电视加长名字测试一下", "ABCD2345");
        Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
        hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
        hints.put(EncodeHintType.MARGIN, 4);
        BitMatrix m = new QRCodeWriter().encode(qr, com.google.zxing.BarcodeFormat.QR_CODE, 300, 300, hints);
        int w = 1280, h = 720, stride = w + 64;
        byte[] luma = new byte[stride * h];
        Arrays.fill(luma, (byte) 200);
        int ox = (w - m.getWidth()) / 2, oy = (h - m.getHeight()) / 2;
        for (int y = 0; y < m.getHeight(); y++) {
            for (int x = 0; x < m.getWidth(); x++) {
                luma[(oy + y) * stride + ox + x] = (byte) (m.get(x, y) ? 20 : 220);
            }
        }
        // 整块、中间放大两种看法按帧交替，两种都要解得出
        QrFrameDecoder d = new QrFrameDecoder();
        for (String pass : new String[] {"whole", "center2"}) {
            QrFrameDecoder.Outcome o = d.decode(luma, stride, w, h);
            assertEquals(pass, o.pass);
            assertEquals(pass, qr, o.text);
            assertEquals(DiscoveryQr.Kind.DISCOVERY, DiscoveryQr.kindOf(o.text));
        }
        byte[] blank = new byte[stride * h];
        assertNull(d.decode(blank, stride, w, h).text);
        assertNull(d.decode(blank, stride, w, h).text);
    }

    @Test public void chooseSizeKeepsAspectAndCap() {
        Size[] yuv = {new Size(4000, 3000), new Size(1920, 1440), new Size(1920, 1080), new Size(1280, 720),
                new Size(640, 480), new Size(1080, 1080)};
        Size a = ScanActivity.choose(yuv, null);
        assertEquals(new Size(4000, 3000), a);
        Size[] prev = {new Size(1920, 1080), new Size(1440, 1080), new Size(960, 720)};
        assertEquals(new Size(1440, 1080), ScanActivity.choose(prev, a));
        assertEquals("没有同比例的就退回 4:3 / 16:9 最大", new Size(1920, 1080),
                ScanActivity.choose(new Size[] {new Size(1920, 1080), new Size(1280, 720)}, a));
    }

    /** 连这台电视时 HELLO 里会带的令牌（归 {@link TvTrust}，存在手机上）。 */
    private static String tokenFor(Target t) {
        return DiscoveryQr.qrToken(TvTrust.sign(RuntimeEnvironment.getApplication(),
                new com.jinyule.mirror.proto.KeyValues().put("id", "phone"), t.host, t.port));
    }

    @Test public void deepLinkAddsTvAndGoesHome() {
        String qr = DiscoveryQr.buildLegacy(Arrays.asList("10.0.0.96"), 27183, ID, "示例电视", "ABCD2345");
        assertTrue(qr, qr.startsWith("https://"));
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(qr));
        ActivityController<ScanActivity> c = Robolectric.buildActivity(ScanActivity.class, i).setup();
        ScanActivity a = c.get();
        assertTrue(a.isFinishing());
        Intent next = shadowOf(a).getNextStartedActivity();
        assertNotNull(next);
        assertEquals(MainActivity.class.getName(), next.getComponent().getClassName());
        List<TvList.Item> list = new ArrayList<>();
        ScanAdded.addTo(list, -1, false);
        assertEquals(1, list.size());
        assertEquals("示例电视", list.get(0).target.name);
        assertEquals("10.0.0.96", list.get(0).target.host);
        assertEquals("ABCD2345", tokenFor(list.get(0).target));
    }

    /** 清单里的两个 VIEW intent-filter：电视上的 https 码、说明页拉起用的 jingtou:// 都落到扫码页；别的网址不抢。 */
    @Test public void intentFiltersResolveBothForms() {
        PackageManager pm = RuntimeEnvironment.getApplication().getPackageManager();
        String web = DiscoveryQr.buildLegacy(Arrays.asList("10.0.0.98"), 27183, ID, "示例电视", "ABCD2345");
        assertTrue(web, web.startsWith("https://jinyule.github.io/android-tv-mirror/tv/#"));
        String[] ours = {
            web,
            "https://jinyule.github.io/android-tv-mirror/tv",
            "https://jinyule.github.io/android-tv-mirror/tv/index.html#v=1&h=1.2.3.4&p=5",
            DiscoveryQr.toAppLink(web),
        };
        for (String u : ours) {
            List<android.content.pm.ResolveInfo> r = pm.queryIntentActivities(view(u), 0);
            assertEquals(u, 1, r.size());
            assertEquals(u, ScanActivity.class.getName(), r.get(0).activityInfo.name);
        }
        String[] others = {
            "https://jinyule.github.io/android-tv-mirror/",
            "https://jinyule.github.io/other/tv/#v=1&h=1.2.3.4&p=5",
            "https://example.com/android-tv-mirror/tv/#v=1&h=1.2.3.4&p=5",
            "http://jinyule.github.io/android-tv-mirror/tv/#v=1&h=1.2.3.4&p=5",
            "jingtou://phone?v=1",
        };
        for (String u : others) {
            for (android.content.pm.ResolveInfo ri : pm.queryIntentActivities(view(u), 0)) {
                assertTrue(u, !ScanActivity.class.getName().equals(ri.activityInfo.name));
            }
        }
    }

    private static Intent view(String u) {
        return new Intent(Intent.ACTION_VIEW, Uri.parse(u)).addCategory(Intent.CATEGORY_BROWSABLE)
                .setPackage(RuntimeEnvironment.getApplication().getPackageName());
    }

    /**
     * 新电视的紧凑码（12-20 起，不带名字和 tvId）：https 网址和说明页拉起用的 jingtou://tv?2:… 都直接加好回首页；
     * 列表里先按地址显示，轻提示不拿地址冒充电视名。
     */
    @Test public void compactDeepLinkBothForms() {
        String web = DiscoveryQr.build(Arrays.asList("10.0.0.98", "192.168.6.10"), 27183, "ABCD2345");
        assertEquals("https://jinyule.github.io/android-tv-mirror/tv/#2:H10.0.0.98+192.168.6.10:TABCD2345", web);
        PackageManager pm = RuntimeEnvironment.getApplication().getPackageManager();
        for (String u : new String[] {web, DiscoveryQr.toAppLink(web)}) {
            ScanAdded.clear();
            List<android.content.pm.ResolveInfo> r = pm.queryIntentActivities(view(u), 0);
            assertEquals(u, 1, r.size());
            assertEquals(u, ScanActivity.class.getName(), r.get(0).activityInfo.name);
            ScanActivity a = Robolectric.buildActivity(ScanActivity.class, new Intent(Intent.ACTION_VIEW, Uri.parse(u)))
                    .setup().get();
            assertTrue(u, a.isFinishing());
            List<TvList.Item> list = new ArrayList<>();
            ScanAdded.addTo(list, -1, false);
            assertEquals(1, list.size());
            assertEquals("10.0.0.98", list.get(0).target.host);
            assertEquals("10.0.0.98", list.get(0).target.name);
            assertNull(list.get(0).tvId);
            assertNull("码里没名字时不拿地址当名字提示", ScanAdded.takeAddedName());
            assertEquals("ABCD2345", tokenFor(list.get(0).target));
        }
    }

    /** 旧电视的 jingtou:// 码（和说明页拉起用的）照样直接加好回首页。 */
    @Test public void legacyDeepLinkStillWorks() {
        String web = DiscoveryQr.buildLegacy(Arrays.asList("10.0.0.97"), 27183, ID, "备用电视", "WXYZ2345");
        String app = DiscoveryQr.toAppLink(web);
        assertTrue(app, app.startsWith("jingtou://tv?v=1&"));
        ScanActivity a = Robolectric.buildActivity(ScanActivity.class, new Intent(Intent.ACTION_VIEW, Uri.parse(app)))
                .setup().get();
        assertTrue(a.isFinishing());
        List<TvList.Item> list = new ArrayList<>();
        ScanAdded.addTo(list, -1, false);
        assertEquals(1, list.size());
        assertEquals("备用电视", list.get(0).target.name);
        assertEquals("10.0.0.97", list.get(0).target.host);
    }

    @Test public void deepLinkWithWrongCodeStaysAndSays() {
        grantCamera();
        ScanActivity.fakePreview = ScanActivity.fakePreviewDrawable();
        Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("jingtou://tv?v=9&h=1.2.3.4&p=1"));
        ScanActivity a = Robolectric.buildActivity(ScanActivity.class, i).setup().get();
        assertTrue(!a.isFinishing());
        assertEquals(ScanActivity.State.CAMERA, a.state());
        assertTrue(hasText(a.getWindow().getDecorView(), CopyScan.SC_WRONG_OLD));
    }

    @Test public void pairingCodeIsNotCalledInvalid() {
        grantCamera();
        ScanActivity.fakePreview = ScanActivity.fakePreviewDrawable();
        ScanActivity a = Robolectric.buildActivity(ScanActivity.class).setup().get();
        a.onScanned("WIFI:T:ADB;S:ADB_WIFI_abc;P:123456;;");
        assertTrue(hasText(a.getWindow().getDecorView(), CopyScan.SC_WRONG_PAIR));
        a.onScanned("hello");
        assertTrue(hasText(a.getWindow().getDecorView(), CopyScan.SC_WRONG_OTHER));
        assertTrue(!a.isFinishing());
    }

    @Test public void firstTimeAsksThenDeniedOffersSettings() {
        ScanActivity a = Robolectric.buildActivity(ScanActivity.class).setup().get();
        assertEquals(ScanActivity.State.ASK, a.state());
        assertEquals(Manifest.permission.CAMERA,
                shadowOf(a).getLastRequestedPermission().requestedPermissions[0]);
        a.onRequestPermissionsResult(11, new String[] {Manifest.permission.CAMERA},
                new int[] {PackageManager.PERMISSION_DENIED});
        assertEquals(ScanActivity.State.DENIED, a.state());
        assertTrue(hasText(a.getWindow().getDecorView(), CopyScan.SC_OPEN_SETTINGS));
        // 下次进来：系统不再弹框 → 直接给说明
        ScanActivity b = Robolectric.buildActivity(ScanActivity.class).setup().get();
        assertEquals(ScanActivity.State.DENIED, b.state());
    }

    @Test public void grantedOpensCameraState() {
        grantCamera();
        ScanActivity.fakePreview = ScanActivity.fakePreviewDrawable();
        ScanActivity a = Robolectric.buildActivity(ScanActivity.class).setup().get();
        assertEquals(ScanActivity.State.CAMERA, a.state());
        assertTrue(hasText(a.getWindow().getDecorView(), CopyScan.SC_HINT));
        assertTrue(hasText(a.getWindow().getDecorView(), "在电视上打开「镜投接收端」，二维码就在屏幕正中间"));
    }

    static void grantCamera() {
        shadowOf((Application) RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.CAMERA);
    }

    static boolean hasText(View v, String s) {
        if (v instanceof TextView && v.getVisibility() == View.VISIBLE
                && s.contentEquals(((TextView) v).getText().toString().replace("\u2060", ""))) return true;
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) if (hasText(g.getChildAt(i), s)) return true;
        }
        return false;
    }
}
