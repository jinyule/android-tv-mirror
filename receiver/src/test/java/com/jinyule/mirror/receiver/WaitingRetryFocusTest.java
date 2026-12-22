package com.jinyule.mirror.receiver;

import static org.junit.Assert.*;

import android.app.Activity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.jinyule.mirror.proto.DiscoveryQr;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.util.Collections;

/** 等待页监听失败时的焦点（A17）：「重试」一出来就有焦点；正在重试、恢复正常后没有。4.4 / 5.0 各一遍。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21}, qualifiers = "w1920dp-h1080dp-land-mdpi")
public class WaitingRetryFocusTest {
    private static WaitingView.State state(boolean failed, boolean retrying) {
        WaitingView.State st = new WaitingView.State();
        st.page = failed ? WaitingView.Page.LISTEN_FAILED : WaitingView.Page.WAITING;
        st.tvName = "示例电视";
        st.tvCode = "7F3A";
        st.ips = Collections.singletonList("10.0.0.98");
        st.retrying = retrying;
        st.tech = failed ? "x" : null;
        st.qr = failed ? null : DiscoveryQr.build(st.ips, 27183, "ABCD2345");
        return st;
    }

    private static void layout(View v) {
        v.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY));
        v.layout(0, 0, 1920, 1080);
    }

    private static TextView retry(View v) {
        if (v instanceof TextView) {
            String t = ((TextView) v).getText().toString();
            return t.equals(TvText.TV_RETRY) || t.equals(TvText.TV_RETRYING) ? (TextView) v : null;
        }
        if (v instanceof ViewGroup) {
            for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) {
                TextView t = retry(((ViewGroup) v).getChildAt(i));
                if (t != null) return t;
            }
        }
        return null;
    }

    @Test
    public void focusFollowsState() {
        Activity a = Robolectric.buildActivity(Activity.class).setup().get();
        WaitingView w = new WaitingView(a);
        a.setContentView(w.content);
        w.bind(state(false, false));
        layout(w.content);
        assertNull("平时整页没有焦点", w.content.findFocus());
        w.bind(state(true, false));
        // 系统只在控件有尺寸时才会随 setFocusable(false) 清掉焦点；真机上按重试时早就排好版了
        layout(w.content);
        TextView b = retry(w.content);
        assertTrue(b.isShown());
        assertTrue("一出来就有焦点", b.isFocused());
        w.bind(state(true, true));
        assertEquals(TvText.TV_RETRYING, b.getText().toString());
        assertFalse("正在重试不能再按", b.isFocused());
        w.bind(state(true, false));
        assertTrue("又失败了，焦点回来", b.isFocused());
        w.bind(state(false, false));
        assertFalse(b.isShown());
        assertNull(w.content.findFocus());
    }
}
