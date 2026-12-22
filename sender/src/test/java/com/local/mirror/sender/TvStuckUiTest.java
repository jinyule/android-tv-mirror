package com.local.mirror.sender;

import static org.junit.Assert.*;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.local.mirror.proto.KeyValues;
import com.local.mirror.proto.ProtocolFields;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStream;

/** 第 58 节：电视说它自带的播放功能卡住了，手机上写怎么办，不再重试。设了 STUCK_SHOTS_DIR 时另存渲染图。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, qualifiers = "w384dp-h832dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TvStuckUiTest {
    private static final Target X = Target.of("示例电视", "10.0.0.96", 27183);
    private static final Target Y = Target.of("备用电视", "10.0.0.98", 27183);
    private static final String REASON = "电视自带的播放功能卡住了，把电视关机，拔掉电源等 10 秒，再开机就好";

    private static Connection.RejectedException stuck() {
        return Connection.RejectedException.fromAck(ProtocolFields.putMediaStuck(new KeyValues(), REASON));
    }

    @Test public void cardSaysWhatToDo() {
        assertNull("不重试", ConnectFailure.classify(stuck()));
        EndReason r = EndReason.rejected(stuck(), X, 0);
        SessionUi.Card c = SessionUi.resultCard(r, 1080, 0, 36);
        assertEquals("电视自带的播放功能卡住了，现在投不了", c.title);
        assertTrue(c.body, c.body.contains("拔掉电源等 10 秒"));
        assertEquals(c.title, SessionUi.resultNotification(r)[1]);
    }

    @Test public void switchNotice() {
        assertEquals("连不上「备用电视」（它的播放功能卡住了，要关机、拔电源再开），仍在投「示例电视」",
                ConnectFailure.switchRejectedText(Y, EndReason.rejected(stuck(), Y, 0), X));
    }

    /** 0.1.5 的手机不认 rejectCode，走的是下面这条：整句话写在括号里，读得通。 */
    @Test public void oldPhoneShowsTheSentence() {
        EndReason r = EndReason.rejected(new Connection.RejectedException(REASON), X, 0);
        assertEquals("电视拒绝了这次连接（" + REASON + "）。", SessionUi.resultCard(r, 1080, 0, 36).body);
    }

    @Test public void fitsNarrowScreenAndLargeText() throws Exception {
        String[][] looks = {{"day", ""}, {"night", "+night"}, {"narrow", "+w320dp-notnight"}};
        for (String[] look : looks) {
            for (float scale : new float[] {1f, 1.6f}) {
                if (!look[1].isEmpty()) RuntimeEnvironment.setQualifiers(look[1]);
                RuntimeEnvironment.setFontScale(scale);
                Activity a = Robolectric.buildActivity(Activity.class).setup().get();
                PhoneUi ui = new PhoneUi(a, PhoneColors.of(a));
                LinearLayout col = new LinearLayout(a);
                col.setOrientation(LinearLayout.VERTICAL);
                col.setBackgroundColor(ui.c.bg);
                int pad = ui.dp(16);
                col.setPadding(pad, pad, pad, pad);
                for (SessionUi.Card c : new SessionUi.Card[] {SessionUi.resultCard(EndReason.rejected(stuck(), X, 0), 1080, 0, 36),
                        SessionUi.resultCard(EndReason.rejected(new Connection.RejectedException(REASON), X, 0), 1080, 0, 36)}) {
                    TextView[] extra = new TextView[1];
                    View v = ui.notice(c, extra, null, action -> { });
                    if (extra[0] != null && c.extra != null) PhoneUi.updateText(extra[0], c.extra);
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
                    lp.bottomMargin = pad;
                    col.addView(v, lp);
                }
                ScrollView sv = new ScrollView(a);
                sv.addView(col);
                a.setContentView(sv);
                int w = a.getResources().getDisplayMetrics().widthPixels;
                col.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED);
                col.layout(0, 0, w, col.getMeasuredHeight());
                noClippedText(col);
                String dir = System.getenv("STUCK_SHOTS_DIR");
                if (dir == null || dir.isEmpty()) continue;
                new File(dir).mkdirs();
                Bitmap b = Bitmap.createBitmap(w, col.getMeasuredHeight(), Bitmap.Config.ARGB_8888);
                col.draw(new Canvas(b));
                try (OutputStream o = new FileOutputStream(new File(dir, "phone-stuck-" + look[0] + (scale > 1 ? "-big" : "") + ".png"))) {
                    b.compress(Bitmap.CompressFormat.PNG, 100, o);
                }
            }
        }
    }

    private static void noClippedText(View v) {
        if (v instanceof TextView && v.getVisibility() == View.VISIBLE) {
            android.text.Layout l = ((TextView) v).getLayout();
            if (l == null) return;
            for (int i = 0; i < l.getLineCount(); i++) {
                assertEquals("被截断：" + ((TextView) v).getText(), 0, l.getEllipsisCount(i));
            }
            assertTrue("高度不够：" + ((TextView) v).getText(), l.getHeight() <= v.getHeight());
        }
        if (v instanceof android.view.ViewGroup) {
            for (int i = 0; i < ((android.view.ViewGroup) v).getChildCount(); i++) noClippedText(((android.view.ViewGroup) v).getChildAt(i));
        }
    }
}
