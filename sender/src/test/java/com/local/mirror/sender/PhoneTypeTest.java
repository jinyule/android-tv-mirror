package com.local.mirror.sender;

import static org.junit.Assert.*;

import org.junit.Test;

/** dev-verify-4 G1：行高 = 字号 × 倍数（CSS line-height），每行高度固定。 */
public class PhoneTypeTest {
    @Test
    public void lineHeightIsFontSizeTimesMultiplier() {
        // 引导段 14 sp × 1.7，在 3.5 倍密度（iQOO 12，560 dpi）上：14 × 3.5 = 49 px，行高 83.3 → 83 px = 23.7 dp
        assertEquals(83, PhoneType.lineHeightPx(49f, 1.7f));
        // 结果卡正文 13 sp × 1.6 → 45.5 px × 1.6 = 72.8 → 73 px（20.8 dp）
        assertEquals(73, PhoneType.lineHeightPx(45.5f, 1.6f));
        // 没设行高的样式不改
        assertEquals(0, PhoneType.lineHeightPx(49f, 0f));
    }

    @Test
    public void fitLineKeepsBaselineRatioAndExactHeight() {
        // 字体自带 ascent -40、descent 10（高 50），要 80：按比例放大，上下各分一部分
        int[] fit = PhoneType.fitLine(-40, 10, 80);
        assertEquals(80, fit[1] - fit[0]);
        assertEquals(16, fit[1]);
        assertEquals(-64, fit[0]);
        // 字体自带行高比目标还大时（中文回退字体）也压到正好目标高度
        fit = PhoneType.fitLine(-58, 15, 60);
        assertEquals(60, fit[1] - fit[0]);
        // 非法输入原样返回
        assertArrayEquals(new int[] {0, 0}, PhoneType.fitLine(0, 0, 60));
    }

    @Test
    public void vdStylesFollowPrototype() {
        assertEquals(14f, PhoneType.VD_LEAD.sp, 0);
        assertEquals(1.7f, PhoneType.VD_LEAD.lineMult, 0);
        assertEquals(1.65f, PhoneType.VD_STEP_BODY.lineMult, 0);
        assertEquals(1.45f, PhoneType.VD_STEP_TITLE.lineMult, 0);
        assertEquals(1.6f, PhoneType.NOTICE_BODY.lineMult, 0);
        // §2.3.1：银幕卡副文行高 1.5（WP-V-verify 修改轮第 4 条补上）
        assertEquals(1.5f, PhoneType.SCREEN_SUB.lineMult, 0);
        // G2：预览计时数字 13 sp
        assertEquals(13f, PhoneType.VD_TIMER_NUM.sp, 0);
        assertSame(PhoneType.NUM, PhoneType.VD_TIMER_NUM.face);
    }

    private static String join(String s) {
        StringBuilder b = new StringBuilder(s);
        java.util.List<Integer> points = PhoneType.gluePoints(s);
        for (int i = points.size() - 1; i >= 0; i--) b.insert((int) points.get(i), '|');
        return b.toString();
    }

    /** 段尾最后 3 个汉字连在一起，末行不会只剩一两个字（dev-verify-4 §5.3 P13 / P47 / P32）。 */
    @Test
    public void tailIsGlued() {
        assertEquals("请检查电视是否开着，然后再试|一|次。", join("请检查电视是否开着，然后再试一次。"));
        // 结尾空白不算；太短的段落不处理
        assertEquals("铺满，但画面变形|看|看 ", join("铺满，但画面变形看看 "));
        assertEquals("开始投屏", join("开始投屏"));
        // 多段各自处理
        assertEquals("第一段文字比较长的一|段|落。\n第二段文字也比较长的|一|段。",
                join("第一段文字比较长的一段落。\n第二段文字也比较长的一段。"));
        // 段末不是汉字（英文、技术信息）就交给系统，不插（REVIEW-textbreak m2）
        assertEquals("电视发来 BYE reason=receiver_exit", join("电视发来 BYE reason=receiver_exit"));
        // 「」不再整体粘（名字是动态内容，词由分词补粘）；段尾跨不过标点
        assertEquals("「哔哩哔哩」的声音转不到电视，这次从手机|外|放", join("「哔哩哔哩」的声音转不到电视，这次从手机外放"));
    }

    /** 标点两边不插（不打断全角标点挤压）。 */
    @Test
    public void punctuationIsNotJoined() {
        assertEquals("在 Shizuku 里点「通过无线调试启动」→「配|对」。", join("在 Shizuku 里点「通过无线调试启动」→「配对」。"));
    }

    /** P25 标题按 Copy 里登记的词组：词组内部不断，词组之间可以断（dev-verify-4 §5.3）。文案本身不带不可见字符。 */
    @Test
    public void phrasesKeepWordsTogether() {
        assertEquals("电|视|正|在|处|理另|一|台|手|机|的|请|求", join(Copy.P_SCREEN_BUSY_TITLE));
        String s = Copy.P_SCREEN_BUSY_TITLE;
        assertArrayEquals(new int[] {0, 6, s.length()}, PhoneType.phraseBounds(s, 0, s.length()));
        assertNull(PhoneType.phraseBounds("电视正在处理另一台手机的请求了", 0, 15));
    }

    /** Copy.f 套进去的名字、Copy.verbatim 登记的名字：一个字符都不插（REVIEW-textbreak M1 / m2）。 */
    @Test
    public void dynamicContentIsLeftAlone() {
        String name = "我家示例电视里那台很大的电视机";
        String text = Copy.f(Copy.VD_PREV_ONPHONE, name);
        int at = text.indexOf(name);
        for (int p : PhoneType.gluePoints(text, Copy.dynamicRanges(text))) {
            assertFalse(text + " @" + p, p >= at && p <= at + name.length());
        }
        String alone = Copy.verbatim("示例电视里那台很大的创维电视机呀");
        assertTrue(PhoneType.gluePoints(alone, Copy.dynamicRanges(alone)).isEmpty());
        // 换行落在名字里面时也不按分词补粘
        assertTrue(PhoneType.wordSplits(alone, new int[] {3}, s -> new int[] {0, s.length()},
                Copy.dynamicRanges(alone)).isEmpty());
    }

    /** 测试用分词：文案里用「/」标出词边界（「/」本身不算字）。 */
    private static final class Marked implements PhoneType.Words {
        final String text;
        final int[] bounds;

        Marked(String marked) {
            StringBuilder sb = new StringBuilder();
            java.util.List<Integer> b = new java.util.ArrayList<>();
            b.add(0);
            for (char c : marked.toCharArray()) {
                if (c == '/') b.add(sb.length());
                else sb.append(c);
            }
            b.add(sb.length());
            text = sb.toString();
            bounds = b.stream().distinct().mapToInt(Integer::intValue).toArray();
        }

        @Override
        public int[] boundaries(String s) {
            assertEquals(text, s);
            return bounds;
        }
    }

    /** dev-verify-4 R3-4：P47「没启 / 动」、P32「画 / 面变形」这种断在词中间的换行，要把整个词粘住。 */
    @Test
    public void lineBreakInsideWordGluesTheWord() {
        Marked p47 = new Marked("电视/已/开机/，/但/接收端/一直/没/启动/。/在/电视/上/打开/一次/「/镜/投/接收端/」/再/试/。");
        int dong = p47.text.indexOf('动');
        assertEquals(java.util.Collections.singleton(dong), PhoneType.wordSplits(p47.text, new int[] {dong}, p47));
        // 已经在词边界上的换行不动
        int zai = p47.text.indexOf('在');
        assertTrue(PhoneType.wordSplits(p47.text, new int[] {zai}, p47).isEmpty());
        // 标点旁边的换行不查分词
        assertTrue(PhoneType.wordSplits(p47.text, new int[] {p47.text.indexOf('。')}, p47).isEmpty());

        // 显示文字里已有 JOIN 时，按原文下标返回；三个字的词整个粘住
        Marked p32 = new Marked("铺满/，/但/画面/变形/接收端");
        String shown = "铺满，但画面\u2060变\u2060形接收端";
        int mian = shown.indexOf('面');
        assertEquals(java.util.Collections.singleton(p32.text.indexOf('面')),
                PhoneType.wordSplits(shown, new int[] {mian}, p32));
        int shou = shown.indexOf('收');
        java.util.Set<Integer> got = PhoneType.wordSplits(shown, new int[] {shou}, p32);
        assertEquals(new java.util.TreeSet<>(java.util.Arrays.asList(p32.text.indexOf('收'), p32.text.indexOf('端'))), got);
    }

    /**
     * dev-verify-4 R3-3 / REVIEW-textbreak：文案里不放不可见的断行字符（词组改在 {@link PhoneType#PHRASES} 登记），
     * 读屏、contentDescription、通知拿到的都是干净的原文。
     */
    @Test
    public void invisibleBreakCharsOnlyInKnownCopy() throws IllegalAccessException {
        java.util.Set<String> found = new java.util.TreeSet<>();
        for (java.lang.reflect.Field f : Copy.class.getDeclaredFields()) {
            if (f.getType() != String.class || !java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
            f.setAccessible(true);
            String v = (String) f.get(null);
            if (v == null) continue;
            for (char c : new char[] {'\u200B', '\u2060', '\u200C', '\u200D', '\uFEFF', '\u00AD'}) {
                if (v.indexOf(c) >= 0) found.add(f.getName());
            }
        }
        assertEquals(java.util.Collections.emptySet(), found);
    }

    /** 逐字切分，模拟 ICU 不认识的词。 */
    private static final PhoneType.Words PER_CHAR = s -> {
        int[] b = new int[s.length() + 1];
        for (int i = 0; i <= s.length(); i++) b[i] = i;
        return b;
    };

    /** R3-4：Android 的 ICU 把「投屏」「重启」「配对」这类词切成单字，词表把它们补回来。 */
    @Test
    public void glossaryKeepsDomainWordsTogether() {
        PhoneType.Words words = PhoneType.withGlossary(PER_CHAR);
        String s = "开始投屏，镜投会自动重启";
        int[] b = words.boundaries(s);
        for (String w : new String[] {"投屏", "镜投", "自动", "重启"}) {
            int at = s.indexOf(w);
            assertTrue(w, java.util.Arrays.binarySearch(b, at) >= 0);
            assertTrue(w, java.util.Arrays.binarySearch(b, at + w.length()) >= 0);
            for (int i = at + 1; i < at + w.length(); i++) assertTrue(w, java.util.Arrays.binarySearch(b, i) < 0);
        }
        // 「会」两边仍可断
        assertTrue(java.util.Arrays.binarySearch(b, s.indexOf('会')) >= 0);

        // 两条回归文案：断点落在「启动」「画面」中间时要粘住
        String p47 = Copy.P_HINT_REFUSED;
        int dong = p47.indexOf("启动") + 1;
        assertEquals(java.util.Collections.singleton(dong), PhoneType.wordSplits(p47, new int[] {dong}, words));
        String p32 = Copy.P_FIT_STRETCH_DESC;
        int mian = p32.indexOf("画面") + 1;
        assertEquals(java.util.Collections.singleton(mian), PhoneType.wordSplits(p32, new int[] {mian}, words));
    }

    /** 真机 break_scan 补的词：在逐字切分上也不被拆开。 */
    @Test
    public void glossaryCoversDeviceScanAdditions() {
        PhoneType.Words words = PhoneType.withGlossary(PER_CHAR);
        String s = "按了主页键，付费片画质会降，点按传过去，接上声音";
        int[] b = words.boundaries(s);
        for (String w : new String[] {"主页", "付费", "画质", "点按", "接上"}) {
            int at = s.indexOf(w);
            for (int i = at + 1; i < at + w.length(); i++) {
                assertTrue(w, java.util.Arrays.binarySearch(b, i) < 0);
            }
            assertTrue(w, java.util.Arrays.binarySearch(b, at) >= 0);
        }
    }

    /** 词表里不能有重复、空串或单字（单字没意义，还会让人误以为它起作用）。 */
    @Test
    public void glossaryIsClean() {
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (String w : PhoneType.GLOSSARY) {
            assertTrue(w, w.length() >= 2);
            assertTrue("重复：" + w, seen.add(w));
        }
    }
}
