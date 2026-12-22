package com.jinyule.mirror.receiver;

import android.text.TextPaint;
import android.text.TextUtils;

import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * 测试用：Robolectric 自带的 TextUtils.ellipsize 按「字符数 = 像素数」截，长名字其实不会省略。
 * 这里按画笔真实量宽截短（末尾加 …），让「长名字缩到码左边」这类版面检查和真机一致。
 */
@Implements(TextUtils.class)
public class MeasuringEllipsizeShadow {
    @Implementation
    protected static CharSequence ellipsize(CharSequence text, TextPaint p, float avail, TextUtils.TruncateAt where) {
        if (avail <= 0) return "";
        String s = text.toString();
        if (p.measureText(s) <= avail) return text;
        float ell = p.measureText("…");
        int end = s.length();
        while (end > 0 && p.measureText(s, 0, end) + ell > avail) end--;
        if (end > 0 && Character.isHighSurrogate(s.charAt(end - 1))) end--;
        return end == 0 ? "" : s.substring(0, end) + "…";
    }
}
