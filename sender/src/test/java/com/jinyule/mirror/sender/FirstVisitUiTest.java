package com.jinyule.mirror.sender;

import static org.junit.Assert.*;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import com.jinyule.mirror.proto.Protocol;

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
import java.util.ArrayList;
import java.util.List;

/** 第 51 节手机端的几张卡：说清楚去电视上按确认、也能扫码。设了 TRUST_SHOTS_DIR 时另存渲染图。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, qualifiers = "w384dp-h832dp-xxhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class FirstVisitUiTest {
    private static final Target X = Target.of("客厅电视-3F7K", "10.0.0.96", 27183);

    private static SessionStatus st(ConnectFailure f) {
        return new SessionStatus(f.waitsForTv() ? SessionStatus.Phase.WAIT_CONFIRM : SessionStatus.Phase.BUSY, X, 14_000,
                120_000, f, null, Protocol.MODE_LOW_LATENCY, Protocol.FIT_CONTAIN, 1080, SessionStatus.Audio.ON, 0, false, null);
    }

    private static EndReason denied(long atMs) {
        return EndReason.rejected(new Connection.RejectedException(Protocol.REASON_DENIED, 40_000,
                Protocol.DENY_SCOPE_BUSY, true, "tv-1"), X, atMs);
    }

    private static List<SessionUi.Card> cards() {
        List<SessionUi.Card> l = new ArrayList<>();
        l.add(SessionUi.explainCard(st(ConnectFailure.FIRST_VISIT), "小明的手机"));
        l.add(SessionUi.explainCard(st(ConnectFailure.FIRST_BUSY), "小明的手机"));
        l.add(SessionUi.explainCard(st(ConnectFailure.FIRST_SCAN), "小明的手机"));
        l.add(SessionUi.resultCard(denied(1000), 1080, 3000, 36));
        l.add(SessionUi.resultCard(EndReason.timeout(true, X, ConnectFailure.FIRST_VISIT, 0), 1080, 0, 36));
        l.add(SessionUi.resultCard(EndReason.timeout(true, X, ConnectFailure.FIRST_BUSY, 0), 1080, 0, 36));
        l.add(SessionUi.resultCard(EndReason.timeout(true, X, ConnectFailure.FIRST_SCAN, 0), 1080, 0, 36));
        return l;
    }

    @Test public void waitingCardSaysPressConfirmOrScan() {
        SessionUi.Card c = cards().get(0);
        assertEquals("第一次投到这台电视", c.title);
        assertTrue(c.body, c.body.contains("「小明的手机」") && c.body.contains("在电视上按「确认」") && c.body.contains("扫一下电视上的码"));
        assertFalse("不是换手机，别说另一台手机", c.body.contains("另一台手机"));
        assertEquals(CopyTrust.TR_WAIT_B_NONAME, SessionUi.explainCard(st(ConnectFailure.FIRST_VISIT), "").body);
        SessionUi.Screen s = SessionUi.sessionScreen(st(ConnectFailure.FIRST_VISIT), 0);
        assertEquals("请在电视上\n按「确认」键", s.title);
        assertEquals("请在电视上按确认键 · 已等 0:14", SessionUi.notification(st(ConnectFailure.FIRST_VISIT)).text);
    }

    @Test public void everyCardOffersScanning() {
        for (SessionUi.Card c : cards()) {
            assertEquals(c.title, 1, c.buttons.size());
            assertEquals(SessionUi.CardAction.SCAN, c.buttons.get(0).action);
            assertEquals("去扫码", c.buttons.get(0).label);
        }
    }

    /** 限频用完：处处都说扫码，不能说「处理完就会问到你」。 */
    @Test public void scanOnlyNeverPromisesToAsk() {
        SessionStatus s = st(ConnectFailure.FIRST_SCAN);
        assertEquals(SessionStatus.Phase.BUSY, s.phase);
        SessionUi.Screen scr = SessionUi.sessionScreen(s, 0);
        String all = scr.eyebrow + scr.title + SessionUi.explainCard(s, "").title + SessionUi.explainCard(s, "").body
                + SessionUi.sessionDock(s).pre + SessionUi.notification(s).text
                + SessionUi.resultCard(EndReason.timeout(true, X, ConnectFailure.FIRST_SCAN, 0), 1080, 0, 36).body;
        assertFalse(all, all.contains("处理") || all.contains("轮到") || all.contains("另一台") || all.contains("很忙"));
        assertEquals("现在只能扫码投屏", SessionUi.explainCard(s, "").title);
        assertTrue(ConnectFailure.FIRST_SCAN.retryEverySecond());
        assertTrue("看不到码怎么办", SessionUi.explainCard(s, "").body.endsWith("电视上没看到码，就在电视上打开镜投。"));
        assertTrue(SessionUi.resultCard(EndReason.timeout(true, X, ConnectFailure.FIRST_SCAN, 0), 1080, 0, 36).body
                .contains("电视上没看到码，就在电视上打开镜投。"));
    }

    @Test public void deniedCountsDownThenStops() {
        EndReason r = denied(1000);
        assertEquals("约 38 秒后再点开始，电视上会重新问。", SessionUi.resultCard(r, 1080, 3000, 36).extra);
        assertNull(SessionUi.resultCard(r, 1080, 50_000, 36).extra);
    }

    @Test public void takeoverWordsAreUnchanged() {
        assertEquals("电视正在投另一台手机", SessionUi.explainCard(st(ConnectFailure.NEED_CONFIRM), "手机").title);
        EndReason r = EndReason.rejected(new Connection.RejectedException(Protocol.REASON_DENIED, 40_000,
                Protocol.DENY_SCOPE_BUSY), X, 0);
        assertEquals("电视拒绝了这次投屏", SessionUi.resultCard(r, 1080, 0, 36).title);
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
                List<SessionUi.Card> all = cards();
                all.add(SessionUi.resultCard(EndReason.of(EndReason.Kind.TRUST_SAVE_FAILED, X, 0), 1080, 0));
                all.add(SessionUi.resultCard(EndReason.of(EndReason.Kind.TARGET_DELETED, X, 0), 1080, 0));
                for (SessionUi.Card c : all) {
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
                String dir = System.getenv("TRUST_SHOTS_DIR");
                if (dir == null || dir.isEmpty()) continue;
                new File(dir).mkdirs();
                Bitmap b = Bitmap.createBitmap(w, col.getMeasuredHeight(), Bitmap.Config.ARGB_8888);
                col.draw(new Canvas(b));
                try (OutputStream o = new FileOutputStream(new File(dir, "phone-" + look[0] + (scale > 1 ? "-big" : "") + ".png"))) {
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
