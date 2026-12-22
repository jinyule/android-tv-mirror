package com.jinyule.mirror.sender;

import static org.junit.Assert.*;

import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.Test;

/** REVIEW-textbreak 附带的回归测试（纯 JVM 部分），修复后作为契约保留；另补了几种字素和动态内容。 */
public class TextBreakRegressionTest {
    /** M1：ZWJ emoji、国旗、组合附标、变体选择符、希伯来文附标都不能被拆开。 */
    @Test public void preservesExtendedGraphemeClusters() {
        for (String cluster : new String[] {"👩‍💻", "🇸🇬", "e\u0301", "✈\uFE0F", "שָ", "葛\uDB40\uDD00", "👍🏽"}) {
            for (String prefix : new String[] {"示例电视名称为", "请检查电视是否开着然后再试一次"}) {
                String text = prefix + cluster;
                for (int point : PhoneType.gluePoints(text)) {
                    assertFalse(cluster + " UTF-16 " + point, point > prefix.length() && point < text.length());
                }
                // 簇后面再接汉字也一样
                String tail = text + "再试一次";
                for (int point : PhoneType.gluePoints(tail)) {
                    assertFalse(cluster + " UTF-16 " + point, point > prefix.length() && point <= text.length());
                }
            }
        }
    }

    /** RTL 文字夹在中文里：只在汉字之间插，阿拉伯文 / 希伯来文内部和两侧都不插。 */
    @Test public void leavesRtlRunsAlone() {
        String rtl = "مرحبا";
        String text = "电视名称是" + rtl + "请再试一次吧好的";
        int at = text.indexOf(rtl);
        for (int point : PhoneType.gluePoints(text)) assertFalse("@" + point, point >= at && point <= at + rtl.length());
    }

    @Test public void leavesStandaloneWesternLabelsAndAddressesToPlatform() {
        for (String text : new String[] {"LivingRoom", "12345678", "192.168.100.123", "2001:db8::1234"}) {
            assertTrue(text, PhoneType.gluePoints(text).isEmpty());
        }
    }

    @Test public void seesSupplementaryHanAtLineBoundaries() {
        String text = "𠮷野";
        int lineEnd = text.offsetByCodePoints(0, 1);
        assertEquals(Set.of(lineEnd), PhoneType.wordSplits(text, new int[] {lineEnd},
                s -> new int[] {0, s.length()}));
    }

    @Test public void neverInsertsJoinInsideSurrogatePairDuringWordRepair() {
        String text = "𠮷野家";
        int lineEnd = text.indexOf('家');
        assertEquals(Set.of(2, 3), PhoneType.wordSplits(text, new int[] {lineEnd},
                s -> new int[] {0, s.length()}));
    }

    /** 补充平面汉字参与段尾规则时，插入位置在码点边界上。 */
    @Test public void tailRuleCountsSupplementaryHanByCodePoint() {
        String text = "请检查电视是否开着然后𠮷野𠮷";
        for (int point : PhoneType.gluePoints(text)) {
            assertFalse("@" + point, Character.isLowSurrogate(text.charAt(point)));
        }
        assertEquals(2, PhoneType.gluePoints(text).size());
    }

    @Test public void thresholdCountsLettersNotPunctuation() {
        assertTrue(PhoneType.gluePoints("「电视开关」！。").isEmpty());
    }

    @Test public void shortAndExplicitNewlineTextIsSafe() {
        for (String text : new String[] {"", "\n", "\n\n", "甲", "甲乙", "甲\n乙\n", "甲\r\n乙"}) {
            assertTrue(text, PhoneType.gluePoints(text).isEmpty());
        }
        assertTrue(PhoneType.wordSplits("甲\n乙", new int[] {2}, s -> {
            fail("hard newline must not invoke word segmentation");
            return null;
        }).isEmpty());
    }

    @Test public void skipsIcuForAsciiAndMemoizesWithinOneScan() {
        AtomicInteger calls = new AtomicInteger();
        PhoneType.Words words = s -> {
            calls.incrementAndGet();
            return new int[] {0, s.length()};
        };
        assertTrue(PhoneType.wordSplits("12345678901234567890", new int[] {4, 8, 12}, words).isEmpty());
        assertEquals(0, calls.get());
        assertEquals(Set.of(1, 2, 3), PhoneType.wordSplits("示例电视", new int[] {1, 2}, words));
        assertEquals(1, calls.get());
    }
}
