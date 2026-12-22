package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Dialog;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.Paint;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.ScrollView;
import android.widget.TextView;

import com.jinyule.mirror.sender.VdBuiltinUi.Pair;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowDialog;
import org.robolectric.shadows.ShadowLooper;

/**
 * V47 手动填码面板的自带数字键盘（产品决定 12-21，走查 #11「键盘挡住验证码」）：分屏时一弹系统输入法，系统就把另一半屏
 * （「设置」的配对码弹框）压扁或盖住，所以面板不弹系统输入法、自带键盘；全屏和半屏（分屏上下各半）里输入框、键盘、
 * 「配对」都要一屏看得见。另有两个输入框（V47、手填电视地址）在系统输入法弹出时不被挡的回归。
 *
 * <p>设了 {@code VD_SHOTS_DIR} 时顺带出图：{@code vd-in-pair-manual[-port]-{full,split-top,split-bottom}-{day,night}.png}
 * （半屏 360 × 380 dp，按分屏真实 inset：上半屏只有状态栏，下半屏只有手势条）。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, qualifiers = "w384dp-h832dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class VdManualKeypadTest {
    private ActivityController<MainActivity> controller;
    private VdBuiltinUi.Fake engine;

    @After public void tearDown() {
        if (controller != null) {
            controller.get().finish();
            controller.pause().stop().destroy();
        }
        for (Dialog d : ShadowDialog.getShownDialogs()) if (d.isShowing()) d.dismiss();
        VdBuiltinUi.override = null;
    }

    // ---------------- 键盘行为 ----------------

    @Test public void keypadTypesIntoCodeWithoutSystemKeyboard() {
        View root = openManual(false);
        EditText code = edits(root).get(0);
        assertFalse("不弹系统输入法", code.getShowSoftInputOnFocus());
        assertTrue("面板一出来光标就在 6 位码框里", code.hasFocus());
        TextView submit = (TextView) find(root, CopyVdSetup.VD_HP_MANUAL_SUBMIT);
        assertEquals(.4f, submit.getAlpha(), 0.001f);
        for (char d : "1234567".toCharArray()) key(root, String.valueOf(d)).performClick();
        assertEquals("最多 6 位", "123456", code.getText().toString());
        assertEquals("满 6 位「配对」立即可点", 1f, submit.getAlpha(), 0.001f);
        ShadowLooper.idleMainLooper(2, TimeUnit.SECONDS);
        assertNull("满 6 位不自动提交", engine.lastCode);
        assertTrue(dialog().isShowing());

        View del = key(root, CopyVdSetup.VD_HP_MANUAL_DEL);
        del.performClick();
        assertEquals("12345", code.getText().toString());
        code.setSelection(2);
        key(root, "9").performClick();
        assertEquals("在光标处插入", "129345", code.getText().toString());
        del.performLongClick();
        assertEquals("长按删除清空", "", code.getText().toString());
        assertTrue("点键不抢输入框的焦点", code.hasFocus());

        for (char d : "654321".toCharArray()) key(root, String.valueOf(d)).performClick();
        submit.performClick();
        ShadowLooper.idleMainLooper();
        assertEquals("654321", engine.lastCode);
        assertNull(engine.lastPort);
    }

    @Test public void everyKeyHasSpokenLabel() {
        View root = openManual(false);
        List<View> keys = keys(root);
        assertEquals(11, keys.size());
        List<String> labels = new ArrayList<>();
        for (View k : keys) {
            assertTrue(k.isClickable());
            assertFalse("键不抢焦点", k.isFocusable());
            labels.add(String.valueOf(k.getContentDescription()));
        }
        assertEquals(List.of("1", "2", "3", "4", "5", "6", "7", "8", "9", "0", CopyVdSetup.VD_HP_MANUAL_DEL), labels);
    }

    @Test public void portSharesKeypadAndShowsWhichFieldIsActive() {
        View root = openManual(true);
        List<EditText> fields = edits(root);
        assertEquals(2, fields.size());
        EditText code = fields.get(0);
        EditText port = fields.get(1);
        assertFalse(port.getShowSoftInputOnFocus());
        for (char d : "111222".toCharArray()) key(root, String.valueOf(d)).performClick();
        port.requestFocus();
        ShadowLooper.idleMainLooper();
        for (char d : "37971".toCharArray()) key(root, String.valueOf(d)).performClick();
        assertEquals("111222", code.getText().toString());
        assertEquals("37971", port.getText().toString());
        // 焦点样式：正在填的框用琥珀色粗边 + 浅琥珀底，另一个是普通灰边
        assertEquals(PhoneColors.of(controller.get()).amberSoft, fill(port));
        assertEquals(PhoneColors.of(controller.get()).bg, fill(code));
        key(root, CopyVdSetup.VD_HP_MANUAL_DEL).performClick();
        assertEquals("删除也只动正在填的框", "3797", port.getText().toString());
        key(root, "1").performClick();
        find(root, CopyVdSetup.VD_HP_MANUAL_SUBMIT).performClick();
        ShadowLooper.idleMainLooper();
        assertEquals("111222", engine.lastCode);
        assertEquals(Integer.valueOf(37971), engine.lastPort);
    }

    /** 实体键盘回车 = 点「配对」；长按粘贴不受影响（输入框照常可编辑、可长按）。 */
    @Test public void hardwareEnterSubmitsAndPasteStillWorks() {
        View root = openManual(false);
        EditText code = edits(root).get(0);
        assertTrue(code.isLongClickable());
        android.content.ClipboardManager cb = controller.get().getSystemService(android.content.ClipboardManager.class);
        cb.setPrimaryClip(android.content.ClipData.newPlainText("code", "246810"));
        assertTrue(code.onTextContextMenuItem(android.R.id.paste));
        assertEquals("246810", code.getText().toString());
        code.onEditorAction(android.view.inputmethod.EditorInfo.IME_ACTION_DONE);
        ShadowLooper.idleMainLooper();
        assertEquals("246810", engine.lastCode);
    }

    @Test public void deleteKeyLinesUpWithKeysFiveAndSix() {
        for (int w : new int[] {320, 344, 1000}) {
            int g = 18;
            float key = (w - 5f * g) / 6f;
            float x = PhoneNumPad.delWeight(w, g);
            float unit = (w - 4f * g) / (4 + x);
            assertEquals(key, unit, 0.01f);
            assertEquals(2 * key + g, x * unit, 0.01f);
        }
        View root = openManual(false);
        View five = key(root, "5");
        View six = key(root, "6");
        View del = key(root, CopyVdSetup.VD_HP_MANUAL_DEL);
        int[] a = new int[2];
        int[] b = new int[2];
        five.getLocationInWindow(a);
        del.getLocationInWindow(b);
        assertEquals(a[0], b[0], 1);
        six.getLocationInWindow(a);
        assertEquals(a[0] + six.getWidth(), b[0] + del.getWidth(), 1);
    }

    // ---------------- 全屏 / 半屏：一屏看得见 ----------------

    @Test public void fullScreenShowsEverything() throws IOException {
        for (boolean port : new boolean[] {false, true}) {
            Shot s = shoot(port, 384, 832, 32, 24, 0, "full");
            assertFalse(s.compact);
            assertTrue(s.descShown);
            s.assertVisible("6 位码框", s.code);
            if (port) s.assertVisible("端口框", s.port);
            for (View k : s.keys) s.assertVisible("键 " + k.getContentDescription(), k);
            s.assertVisible("配对", s.submit);
            s.assertVisible("取消", s.cancel);
        }
    }

    @Test public void splitHalvesShowFieldsKeypadAndPair() throws IOException {
        for (boolean port : new boolean[] {false, true}) {
            for (boolean top : new boolean[] {true, false}) {
                // 分屏半屏：360 × 380 dp（约 780 dp 高的小屏手机上下各半）；上半屏只有状态栏、下半屏只有手势条
                Shot s = shoot(port, 360, 380, top ? 32 : 0, top ? 0 : 24, 0, top ? "split-top" : "split-bottom");
                assertTrue(s.compact);
                assertFalse("半屏收起说明", s.descShown);
                s.assertVisible("6 位码框", s.code);
                if (port) s.assertVisible("端口框", s.port);
                for (View k : s.keys) s.assertVisible("键 " + k.getContentDescription(), k);
                s.assertVisible("配对", s.submit);
                s.assertVisible("取消", s.cancel);
                if (port) {
                    int[] c = new int[2];
                    int[] p = new int[2];
                    s.code.getLocationInWindow(c);
                    s.port.getLocationInWindow(p);
                    assertEquals("半屏两个框并排", c[1], p[1]);
                }
                }
        }
    }

    /** 系统输入法弹出（全屏、手填电视地址；V47 用实体键盘时也可能弹）：输入框和主按钮都在输入法上方。 */
    @Test public void systemKeyboardNeverCoversFieldOrButton() throws Exception {
        Shot s = shoot(true, 384, 832, 32, 24, 300, "ime");
        s.assertVisible("6 位码框", s.code);
        s.assertVisible("配对", s.submit);

        launchPlain();
        java.lang.reflect.Method open = MainActivity.class.getDeclaredMethod("showAddressPanel",
                String.class, int.class, int.class, boolean.class);
        open.setAccessible(true);
        open.invoke(controller.get(), "", -1, -1, false);
        ShadowLooper.idleMainLooper();
        View dv = dialog().getWindow().getDecorView();
        Shot a = new Shot(controller.get(), dv, 384, 832, 32, 24, 300);
        a.code = edits(dv).get(0);
        a.submit = find(dv, Copy.P_MANUAL_GO);
        a.settle();
        a.assertVisible("地址框", a.code);
        a.assertVisible("连接", a.submit);
    }

    @Test public void mainActivityResizesForKeyboard() throws Exception {
        ActivityInfo info = RuntimeEnvironment.getApplication().getPackageManager().getActivityInfo(
                new ComponentName(RuntimeEnvironment.getApplication(), MainActivity.class), 0);
        assertEquals("Android 10 上选 App 搜索页靠 adjustResize 拿到输入法 inset",
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE,
                info.softInputMode & WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST);
    }

    @Test public void shortWindowCapsSheetHigher() {
        assertTrue(Overlays.shortWindow(380));
        assertTrue(Overlays.shortWindow(599));
        assertFalse(Overlays.shortWindow(600));
        assertFalse(Overlays.shortWindow(832));
        assertFalse("没有配置时按全屏", Overlays.shortWindow(0));
        assertEquals(0.86f, Overlays.sheetCapFraction(832), 0f);
        assertEquals(0.94f, Overlays.sheetCapFraction(380), 0f);
        // 半屏 380 dp、手势条 24 dp：86% 只剩约 241 dp，放宽后约 271 dp
        assertEquals(241, Overlays.sheetContentMax(380, 1000, 62, 24));
        assertEquals(271, Overlays.sheetContentMax(380, 1000, 62, 24, Overlays.sheetCapFraction(380)));
    }

    // ---------------- 工具 ----------------

    private View openManual(boolean askPort) {
        VdBuiltinUi.override = true;
        VdUi.setSingle(RuntimeEnvironment.getApplication(), true);
        controller = Robolectric.buildActivity(MainActivity.class, new Intent());
        controller.get().getApplicationInfo().flags |= ApplicationInfo.FLAG_DEBUGGABLE;
        controller.create();
        engine = new VdBuiltinUi.Fake(new VdBuiltinUi.Builder().pair(askPort ? Pair.ERR_WINDOW : Pair.WAITING)
                .askPort(askPort).build());
        VdPages pages = (VdPages) field(controller.get(), "vdPages");
        pages.useEngine(engine, new VdBuiltinUi.Sys(true, true, com.jinyule.mirror.sender.vd.VdRoute.Wd.ON));
        controller.start().resume().visible();
        ShadowLooper.idleMainLooper();
        pages.start(TestExtras.TV);
        ShadowLooper.idleMainLooper();
        pages.openManual();
        ShadowLooper.idleMainLooper();
        View root = dialog().getWindow().getDecorView();
        int w = controller.get().getResources().getDisplayMetrics().widthPixels;
        int h = controller.get().getResources().getDisplayMetrics().heightPixels;
        layout(root, w, h);
        ShadowLooper.idleMainLooper();
        return root;
    }

    private void launchPlain() {
        if (controller != null) {
            controller.get().finish();
            controller.pause().stop().destroy();
        }
        for (Dialog d : ShadowDialog.getShownDialogs()) if (d.isShowing()) d.dismiss();
        controller = Robolectric.buildActivity(MainActivity.class, new Intent());
        controller.setup();
        ShadowLooper.idleMainLooper();
    }

    /** V47 夹具（同 VdSetupShotsTest），按给定窗口大小和 inset 排版；设了 VD_SHOTS_DIR 时出日夜两张图。断言用白天那份。 */
    private Shot shoot(boolean port, int wdp, int hdp, int topDp, int navDp, int imeDp, String tag) throws IOException {
        String dir = System.getenv("VD_SHOTS_DIR");
        boolean shots = dir != null && !dir.isEmpty();
        String name = "vd-in-pair-manual" + (port ? "-port" : "") + "-" + tag;
        if (shots) write(render(port, wdp, hdp, topDp, navDp, imeDp, true).bmp, dir, name + "-night");
        Shot day = render(port, wdp, hdp, topDp, navDp, imeDp, false);
        if (shots) write(day.bmp, dir, name + "-day");
        return day;
    }

    private Shot render(boolean port, int wdp, int hdp, int topDp, int navDp, int imeDp, boolean night) {
        if (controller != null) {
            controller.pause().stop().destroy();
            controller = null;
        }
        for (Dialog d : ShadowDialog.getShownDialogs()) if (d.isShowing()) d.dismiss();
        RuntimeEnvironment.setQualifiers("w" + wdp + "dp-h" + hdp + "dp" + (night ? "-night" : "-notnight") + "-xxhdpi");
        VdBuiltinUi.override = true;
        Intent intent = new Intent().putExtra("vd_state", "V47");
        if (port) intent.putExtra("vd_reason", "port");
        controller = Robolectric.buildActivity(MainActivity.class, intent);
        controller.get().getApplicationInfo().flags |= ApplicationInfo.FLAG_DEBUGGABLE;
        controller.setup();
        ShadowLooper.idleMainLooper(400, TimeUnit.MILLISECONDS);
        View dv = dialog().getWindow().getDecorView();
        Shot s = new Shot(controller.get(), dv, wdp, hdp, topDp, navDp, imeDp);
        List<EditText> fields = edits(dv);
        s.code = fields.get(0);
        s.port = port ? fields.get(1) : null;
        s.keys = keys(dv);
        s.submit = find(dv, CopyVdSetup.VD_HP_MANUAL_SUBMIT);
        s.cancel = find(dv, Copy.P_MANUAL_CANCEL);
        s.bmp = s.settle();
        View desc = find(dv, CopyVdSetup.VD_HP_MANUAL_DESC);
        s.descShown = desc != null && desc.isShown();
        s.compact = Overlays.shortWindow(controller.get().getResources().getConfiguration().screenHeightDp);
        return s;
    }

    private static void write(Bitmap bmp, String dir, String name) throws IOException {
        File out = new File(dir);
        if (!out.isDirectory() && !out.mkdirs()) throw new IOException("建不了目录 " + out);
        try (FileOutputStream os = new FileOutputStream(new File(out, name + ".png"))) {
            bmp.compress(Bitmap.CompressFormat.PNG, 100, os);
        }
    }

    /** 一次排版：活动窗口 + 面板窗口按给定 inset 排好，滚动动画走完。 */
    private final class Shot {
        final MainActivity a;
        final View dv;
        final int w;
        final int h;
        final int top;
        final int nav;
        final int ime;
        EditText code;
        EditText port;
        List<View> keys = new ArrayList<>();
        View submit;
        View cancel;
        boolean descShown;
        boolean compact;
        Bitmap bmp;

        Shot(MainActivity a, View dv, int wdp, int hdp, int topDp, int navDp, int imeDp) {
            this.a = a;
            this.dv = dv;
            float d = a.getResources().getDisplayMetrics().density;
            w = Math.round(wdp * d);
            h = Math.round(hdp * d);
            top = Math.round(topDp * d);
            nav = Math.round(navDp * d);
            ime = Math.round(imeDp * d);
        }

        Bitmap settle() {
            WindowInsets.Builder b = new WindowInsets.Builder()
                    .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, top, 0, 0))
                    .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, nav));
            if (ime > 0) {
                b.setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, ime + nav)).setVisible(WindowInsets.Type.ime(), true);
            }
            dv.dispatchApplyWindowInsets(b.build());
            layout(dv, w, h);
            ShadowLooper.idleMainLooper(400, TimeUnit.MILLISECONDS);
            layout(dv, w, h);
            Bitmap bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            View decor = a.getWindow().getDecorView();
            layout(decor, w, h);
            c.drawColor(PhoneColors.of(a).bg);
            decor.draw(c);
            c.drawColor(Color.argb(Math.round(255 * dialog().getWindow().getAttributes().dimAmount), 0, 0, 0));
            dv.draw(c); // 走一遍 computeScroll，平滑滚动落到终点
            ShadowLooper.idleMainLooper(400, TimeUnit.MILLISECONDS);
            layout(dv, w, h);
            c.drawColor(PhoneColors.of(a).bg);
            decor.draw(c);
            c.drawColor(Color.argb(Math.round(255 * dialog().getWindow().getAttributes().dimAmount), 0, 0, 0));
            dv.draw(c);
            Paint p = new Paint();
            if (ime > 0) {
                p.setColor(Color.argb(230, 90, 90, 100));
                c.drawRect(0, h - ime - nav, w, h, p);
            }
            return bmp;
        }

        /** 整个 View 都在面板滚动区的可见范围里，并且在手势条 / 输入法上方。 */
        void assertVisible(String what, View v) {
            assertNotNull(what, v);
            assertTrue(what + " 没显示", v.isShown());
            ScrollView scroll = scrollOf(v);
            int[] sl = new int[2];
            scroll.getLocationInWindow(sl);
            int[] vl = new int[2];
            v.getLocationInWindow(vl);
            int visTop = sl[1];
            int visBottom = Math.min(sl[1] + scroll.getHeight(), h - nav - ime);
            assertTrue(what + " 上沿 " + vl[1] + " 被滚出去了（可见区 " + visTop + "）", vl[1] >= visTop - 1);
            assertTrue(what + " 下沿 " + (vl[1] + v.getHeight()) + " 被挡（可见区到 " + visBottom + "）",
                    vl[1] + v.getHeight() <= visBottom + 1);
        }
    }

    private static ScrollView scrollOf(View v) {
        for (android.view.ViewParent p = v.getParent(); p != null; p = p.getParent()) {
            if (p instanceof ScrollView) return (ScrollView) p;
        }
        throw new AssertionError("不在滚动区里");
    }

    private static Dialog dialog() {
        Dialog shown = null;
        for (Dialog d : ShadowDialog.getShownDialogs()) if (d.isShowing()) shown = d;
        assertNotNull("面板没打开", shown);
        return shown;
    }

    private static int fill(EditText f) {
        android.graphics.drawable.Drawable bg = f.getBackground();
        if (bg instanceof android.graphics.drawable.RippleDrawable) bg = ((android.graphics.drawable.RippleDrawable) bg).getDrawable(0);
        android.content.res.ColorStateList c = ((android.graphics.drawable.GradientDrawable) bg).getColor();
        return c == null ? 0 : c.getDefaultColor();
    }

    private static void layout(View v, int w, int h) {
        v.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY));
        v.layout(0, 0, w, h);
    }

    private static View key(View root, String label) {
        for (View k : keys(root)) if (label.contentEquals(k.getContentDescription())) return k;
        throw new AssertionError("没有键 " + label);
    }

    /** 键盘上的键：内容描述是一位数字或「删除」、可点。 */
    private static List<View> keys(View root) {
        List<View> out = new ArrayList<>();
        collectKeys(root, out);
        return out;
    }

    private static void collectKeys(View v, List<View> out) {
        CharSequence cd = v.getContentDescription();
        if (v.isClickable() && cd != null && !(v instanceof EditText)
                && (cd.toString().matches("[0-9]") || CopyVdSetup.VD_HP_MANUAL_DEL.contentEquals(cd))) {
            out.add(v);
            return;
        }
        if (v instanceof ViewGroup) {
            for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) collectKeys(((ViewGroup) v).getChildAt(i), out);
        }
    }

    private static List<EditText> edits(View v) {
        List<EditText> out = new ArrayList<>();
        collectEdits(v, out);
        return out;
    }

    private static void collectEdits(View v, List<EditText> out) {
        if (v instanceof EditText) out.add((EditText) v);
        if (v instanceof ViewGroup) {
            for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) collectEdits(((ViewGroup) v).getChildAt(i), out);
        }
    }

    private static View find(View v, String text) {
        if (v instanceof TextView && text.contentEquals(((TextView) v).getText())) return v;
        if (v instanceof ViewGroup) {
            for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) {
                View f = find(((ViewGroup) v).getChildAt(i), text);
                if (f != null) return f;
            }
        }
        return null;
    }

    private static Object field(Object owner, String name) {
        try {
            var f = owner.getClass().getDeclaredField(name);
            f.setAccessible(true);
            return f.get(owner);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
