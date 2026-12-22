package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.view.View;
import android.view.WindowInsetsController;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 防回归检查（dev-verify-3 问题 1 / PH-B1）：
 * 1) API 29 走旧 systemUiVisibility flags，API 30+ 走 setDecorFitsSystemWindows + InsetsController；
 * 2) edgeToEdge 必须在 DecorView 创建之后调用（缺失 decor 时立即失败）；
 * 3) 源码级检查：所有 edgeToEdge 调用点都在 setContentView 之后且传入 getDecorView()，
 *    且除 Overlays 外没有散落的 getInsetsController / setDecorFitsSystemWindows 调用。
 */
public class EdgeToEdgeOrderTest {
    private static final int LIGHT_BARS_30 = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
            | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
    @SuppressWarnings("deprecation")
    private static final int LAYOUT_FLAGS_29 = View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
    @SuppressWarnings("deprecation")
    private static final int LIGHT_FLAGS_29 = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
            | View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;

    private static final class RecordingTarget implements Overlays.BarTarget {
        final boolean decorCreated;
        boolean transparentCalled;
        Boolean decorFits;
        Integer appearance;
        Integer appearanceMask;
        Integer legacyFlags;

        RecordingTarget(boolean decorCreated) {
            this.decorCreated = decorCreated;
        }

        @Override
        public boolean hasDecor() {
            return decorCreated;
        }

        @Override
        public void setBarColorsTransparent() {
            transparentCalled = true;
        }

        @Override
        public void setDecorFitsSystemWindows(boolean fits) {
            decorFits = fits;
        }

        @Override
        public void setSystemBarsAppearance(int appearance, int mask) {
            this.appearance = appearance;
            this.appearanceMask = mask;
        }

        @Override
        public void setSystemUiVisibility(int flags) {
            this.legacyFlags = flags;
        }
    }

    @Test
    public void failsFastIfDecorNotCreated() {
        RecordingTarget target = new RecordingTarget(false);
        assertThrows(IllegalStateException.class, () -> Overlays.applyEdgeToEdge(target, 36, false));
        assertFalse(target.transparentCalled);
        assertEquals(null, target.decorFits);
        assertEquals(null, target.appearance);
        assertEquals(null, target.legacyFlags);
    }

    @Test
    public void rejectsNullWindowOrDecorView() {
        assertThrows(NullPointerException.class, () -> Overlays.edgeToEdge(null, null, PhoneColors.NIGHT));
    }

    @Test
    public void api30PlusUsesInsetsController() {
        for (int sdk : new int[] {30, 35, 36}) {
            RecordingTarget day = new RecordingTarget(true);
            Overlays.applyEdgeToEdge(day, sdk, false);
            assertTrue(day.transparentCalled);
            assertEquals(Boolean.FALSE, day.decorFits);
            assertEquals(Integer.valueOf(LIGHT_BARS_30), day.appearance);
            assertEquals(Integer.valueOf(LIGHT_BARS_30), day.appearanceMask);
            assertEquals(null, day.legacyFlags);

            RecordingTarget night = new RecordingTarget(true);
            Overlays.applyEdgeToEdge(night, sdk, true);
            assertTrue(night.transparentCalled);
            assertEquals(Boolean.FALSE, night.decorFits);
            assertEquals(Integer.valueOf(0), night.appearance);
            assertEquals(Integer.valueOf(LIGHT_BARS_30), night.appearanceMask);
            assertEquals(null, night.legacyFlags);
        }
    }

    @Test
    public void api29UsesLegacyFlags() {
        RecordingTarget day = new RecordingTarget(true);
        Overlays.applyEdgeToEdge(day, 29, false);
        assertTrue(day.transparentCalled);
        assertEquals(null, day.decorFits);
        assertEquals(null, day.appearance);
        assertEquals(Integer.valueOf(LAYOUT_FLAGS_29 | LIGHT_FLAGS_29), day.legacyFlags);

        RecordingTarget night = new RecordingTarget(true);
        Overlays.applyEdgeToEdge(night, 29, true);
        assertTrue(night.transparentCalled);
        assertEquals(null, night.decorFits);
        assertEquals(null, night.appearance);
        assertEquals(Integer.valueOf(LAYOUT_FLAGS_29), night.legacyFlags);
    }

    @Test
    public void allCallSitesCreateDecorBeforeEdgeToEdge() throws IOException {
        Path senderRoot = locateSenderDir();
        List<Path> javaFiles = new ArrayList<>();
        for (String sub : new String[] {"src/main/java", "src/debug/java"}) {
            Path dir = senderRoot.resolve(sub);
            if (!Files.isDirectory(dir)) continue;
            try (Stream<Path> walk = Files.walk(dir)) {
                walk.filter(p -> p.toString().endsWith(".java")).forEach(javaFiles::add);
            }
        }
        assertFalse("应扫描到 sender 源码", javaFiles.isEmpty());

        int callSites = 0;
        Pattern callPattern = Pattern.compile("\\bedgeToEdge\\s*\\(([^;]*?)\\);");
        for (Path file : javaFiles) {
            String name = file.getFileName().toString();
            String code = stripComments(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
            if (!"Overlays.java".equals(name)) {
                assertFalse(name + " 不应绕过 Overlays 直接调用 getInsetsController",
                        code.contains("getInsetsController("));
                assertFalse(name + " 不应绕过 Overlays 直接调用 setDecorFitsSystemWindows",
                        code.contains("setDecorFitsSystemWindows("));
            } else {
                assertTrue("Overlays.edgeToEdge 必须显式接收 View decorView 参数",
                        Pattern.compile("static\\s+void\\s+edgeToEdge\\s*\\(\\s*Window\\s+\\w+\\s*,\\s*View\\s+\\w+\\s*,")
                                .matcher(code).find());
                String baseDialogBody = methodBody(code, "baseDialog");
                assertNotNull("应存在 Overlays.baseDialog", baseDialogBody);
                assertFalse("baseDialog 在 setContentView 之前，不得调用 edgeToEdge",
                        baseDialogBody.contains("edgeToEdge("));
            }

            Matcher m = callPattern.matcher(code);
            while (m.find()) {
                // 跳过声明行（如果有匹配的签名不会以分号结尾，但再防一层）
                String args = m.group(1);
                if (args.contains("Window ") && args.contains("View ")) continue;
                callSites++;
                assertTrue(name + " 调用 edgeToEdge 必须传入 getDecorView(): " + args,
                        args.contains("getDecorView()"));
                String enclosing = enclosingMethodBody(code, m.start());
                assertNotNull(name + " 应能定位 edgeToEdge 所在方法体", enclosing);
                int setContentIdx = enclosing.indexOf("setContentView(");
                int edgeIdx = enclosing.indexOf("edgeToEdge(");
                assertTrue(name + " 中 edgeToEdge 必须在同一方法的 setContentView 之后调用",
                        setContentIdx >= 0 && setContentIdx < edgeIdx);
            }
        }
        assertTrue("至少应检查到 MainActivity 与 Overlays 两处 edgeToEdge 调用点", callSites >= 2);
    }

    /**
     * dev-verify-4 R3-1：任何关掉全屏层的路径都要恢复系统栏；Activity 重建（窗口被沿用）后新实例先显示系统栏。
     */
    @Test
    public void everyFullscreenExitRestoresSystemBars() throws IOException {
        Path src = locateSenderDir().resolve("src/main/java/com/jinyule/mirror/sender");
        String cast = stripComments(new String(Files.readAllBytes(src.resolve("VdCastView.java")), StandardCharsets.UTF_8));
        String main = stripComments(new String(Files.readAllBytes(src.resolve("MainActivity.java")), StandardCharsets.UTF_8));

        // 全屏层只在 closeFull() 里被置空，而 closeFull() 一定恢复系统栏
        Matcher nulling = Pattern.compile("\\bfullscreen\\s*=\\s*null\\s*;").matcher(cast);
        int count = 0;
        while (nulling.find()) {
            count++;
            String body = enclosingMethodBody(cast, nulling.start());
            assertNotNull(body);
            assertTrue("fullscreen = null 只能出现在 closeFull() 里", body.equals(methodBody(cast, "closeFull")));
        }
        assertEquals(1, count);
        assertTrue("closeFull() 必须恢复系统栏", methodBody(cast, "closeFull").contains("systemBars(true)"));

        // 覆盖层被换掉（全屏层被别的页面顶掉或被直接拿掉）时先走 closeFull()
        String show = methodBody(main, "showVdOverlay");
        assertNotNull(show);
        int close = show.indexOf("closeFull()");
        assertTrue("showVdOverlay 必须先关全屏层再换覆盖层", close >= 0 && close < show.indexOf("removeView("));

        // 新实例建好界面后先显示系统栏（重建时系统沿用原窗口，隐藏请求会留下来）
        String build = methodBody(main, "buildUi");
        assertNotNull(build);
        int edge = build.indexOf("edgeToEdge(");
        int bars = build.indexOf("immersive(");
        assertTrue("buildUi 必须在 edgeToEdge 之后显示系统栏", edge >= 0 && bars > edge);
        assertTrue(build.substring(bars, build.indexOf(';', bars)).contains("false"));

        // 带着全屏层销毁时也恢复
        String destroy = methodBody(main, "onDestroy");
        assertNotNull(destroy);
        assertTrue("onDestroy 必须恢复系统栏", destroy.contains("immersive("));
    }

    private static Path locateSenderDir() {
        Path direct = Paths.get("src/main/java");
        if (Files.isDirectory(direct)) return Paths.get("").toAbsolutePath();
        Path nested = Paths.get("sender/src/main/java");
        if (Files.isDirectory(nested)) return Paths.get("sender").toAbsolutePath();
        throw new AssertionError("Cannot locate sender module directory from " + Paths.get("").toAbsolutePath());
    }

    private static String stripComments(String src) {
        String withoutBlock = src.replaceAll("(?s)/\\*.*?\\*/", "");
        return withoutBlock.replaceAll("//[^\\n]*", "");
    }

    private static String methodBody(String code, String methodName) {
        Matcher m = Pattern.compile("\\b" + Pattern.quote(methodName) + "\\s*\\([^)]*\\)\\s*\\{").matcher(code);
        if (!m.find()) return null;
        int start = m.end() - 1;
        int end = matchingBrace(code, start);
        return end < 0 ? null : code.substring(start, end + 1);
    }

    private static String enclosingMethodBody(String code, int pos) {
        // 找到包含 pos 的最外层方法体（大括号深度从类体 1 进入方法体 2）
        int depth = 0;
        int methodStart = -1;
        for (int i = 0; i < code.length(); i++) {
            char ch = code.charAt(i);
            if (ch == '{') {
                depth++;
                if (depth == 2) methodStart = i;
            } else if (ch == '}') {
                if (depth == 2 && methodStart >= 0 && pos >= methodStart && pos <= i) {
                    return code.substring(methodStart, i + 1);
                }
                depth--;
            }
        }
        return null;
    }

    private static int matchingBrace(String code, int openIdx) {
        int depth = 0;
        for (int i = openIdx; i < code.length(); i++) {
            char ch = code.charAt(i);
            if (ch == '{') depth++;
            else if (ch == '}') {
                depth--;
                if (depth == 0) return i;
            }
        }
        return -1;
    }
}
