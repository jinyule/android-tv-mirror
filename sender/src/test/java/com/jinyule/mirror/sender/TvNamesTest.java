package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.text.TextPaint;

import com.jinyule.mirror.proto.Protocol;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

import java.util.Collections;

/** 电视的显示名：没起名带短号、起名、恢复原名、按 tvId 记、没有 tvId 的按地址记，和用到它的各处文字。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TvNamesTest {
    private static final String ID = "3f2a9c1e-7b4d-4e8a-9f00-1234567890ab";
    private static final String ID2 = "b7c10000-0000-4000-8000-000000000002";
    private static final Target TV = Target.of("示例电视", "10.0.0.11", 27183);
    private static final Target MOVED = Target.of("示例电视", "10.0.0.25", 27183);

    private static Context ctx() {
        return RuntimeEnvironment.getApplication();
    }

    /** 进程重启：内存里的清掉，存下来的留着。 */
    private static void restart() {
        TvNames.clear();
        TvNames.load(ctx());
    }

    @Test public void unnamedShowsNameWithCode() {
        TvNames.load(ctx());
        assertEquals("还不知道是哪台：只有电视名", "示例电视", TvNames.show(TV));
        TvNames.learn(ctx(), TV.host, TV.port, ID);
        assertEquals("示例电视-3F2A", TvNames.show(TV));
        assertEquals("示例电视-3F2A", TvNames.show(TV, ID));
        assertEquals("示例电视-3F2A", TvNames.show(new TvList.Item(TV, ID, true, true)));
        assertNull(TvNames.given(TV, null));
    }

    /** 空白都算空白：全角空格、不断行空格、看不见的零宽字符；拼表情用的那个不动。 */
    @Test public void cleanKnowsEveryKindOfBlank() {
        for (String s : new String[] {" ", "\u3000", "\u00a0\u3000 \n", "\u200b", "\u2060\ufeff"}) {
            assertEquals("", TvNames.clean(s));
        }
        assertEquals("客厅 大电视", TvNames.clean("\u3000客厅\u3000\u200b 大电视\u200b"));
        assertEquals("客厅", TvNames.clean("\ufeff客厅\u3000"));
        String family = "\ud83d\udc68\u200d\ud83d\udc67";
        assertEquals(family, TvNames.clean(family));
    }

    /** 电视换了地址，原来的地址上来了一台不报 tvId 的老电视：不能顶着前一台的名字和短号，改名也不能改到前一台。 */
    @Test public void oldAddressDoesNotNameAnotherTv() {
        DeviceHistory.remember(ctx(), TV.name, TV.host, TV.port, ID);
        TvNames.rename(ctx(), TV, ID, "客厅");
        Target old = Target.of("老电视", TV.host, TV.port);
        DeviceHistory.onFound(ctx(), java.util.Arrays.asList(
                new DeviceDiscovery.Found(TV.name, MOVED.host, MOVED.port, ID),
                new DeviceDiscovery.Found(old.name, old.host, old.port, null)));
        assertEquals("客厅", TvNames.show(MOVED));
        assertEquals("老电视", TvNames.show(new TvList.Item(old, null, false, true)));
        TvNames.rename(ctx(), old, null, "书房");
        assertEquals("书房", TvNames.show(old));
        assertEquals("客厅", TvNames.show(MOVED));
    }

    @Test public void addressOnlyNameHasNoCode() {
        TvNames.load(ctx());
        Target t = Target.of(null, TV.host, TV.port);
        TvNames.learn(ctx(), t.host, t.port, ID);
        assertEquals("10.0.0.11", TvNames.show(t));
        assertEquals("10.0.0.11", TvNames.original(t, ID));
    }

    @Test public void nameFollowsTvIdAcrossAddressesAndRestart() {
        TvNames.rename(ctx(), TV, ID, "客厅");
        assertEquals("客厅", TvNames.show(TV, ID));
        assertEquals("示例电视-3F2A", TvNames.original(TV, ID));
        restart();
        TvNames.learn(ctx(), MOVED.host, MOVED.port, ID);
        assertEquals("电视换了地址也认得", "客厅", TvNames.show(MOVED));
        TvNames.learn(ctx(), TV.host, TV.port, ID2);
        assertEquals("原来的地址换成另一台，不沿用名字", "示例电视-B7C1", TvNames.show(TV));
    }

    @Test public void emptyNameRestoresOriginal() {
        TvNames.rename(ctx(), TV, ID, "客厅");
        TvNames.rename(ctx(), TV, ID, "  ");
        assertEquals("示例电视-3F2A", TvNames.show(TV, ID));
        restart();
        assertEquals("示例电视-3F2A", TvNames.show(TV, ID));
    }

    /** 老电视没有 tvId：按地址记；升级后应答里带了 tvId，名字跟着转过去。 */
    @Test public void addressNameMovesToTvIdOnceKnown() {
        TvNames.rename(ctx(), TV, null, "书房");
        restart();
        assertEquals("书房", TvNames.show(TV));
        assertEquals("示例电视", TvNames.show(MOVED));
        TvNames.learn(ctx(), TV.host, TV.port, ID);
        assertEquals("书房", TvNames.show(TV));
        restart();
        assertEquals("书房", TvNames.show(MOVED, ID));
        assertEquals("地址上不再留一份", "示例电视", TvNames.show(TV));
    }

    @Test public void nameAlreadyGivenByTvIdWinsOverAddressName() {
        TvNames.rename(ctx(), TV, null, "书房");
        TvNames.rename(ctx(), MOVED, ID, "主卧");
        TvNames.learn(ctx(), TV.host, TV.port, ID);
        assertEquals("主卧", TvNames.show(TV));
    }

    @Test public void cleanTrimsAndLimits() {
        assertEquals("", TvNames.clean(null));
        assertEquals("", TvNames.clean(" \n "));
        assertEquals("爸妈 家", TvNames.clean("  爸妈 \n 家 "));
        assertEquals("一二三四五六七八九十一二", TvNames.clean("一二三四五六七八九十一二三"));
        String tv = new String(Character.toChars(0x1F4FA));
        assertEquals("不把一个表情切成两半", String.join("", Collections.nCopies(12, tv)),
                TvNames.clean(String.join("", Collections.nCopies(13, tv))));
    }

    /** 历史里的 tvId 开进程就认得；记历史、搜到电视时也顺带记。 */
    @Test public void historyTeachesTvId() {
        DeviceHistory.remember(ctx(), "示例电视", TV.host, TV.port, ID);
        assertEquals("示例电视-3F2A", TvNames.show(TV));
        restart();
        assertEquals("示例电视-3F2A", TvNames.show(TV));
        DeviceHistory.onDiscovered(ctx(), MOVED.host, MOVED.port, ID, "示例电视");
        assertEquals("示例电视-3F2A", TvNames.show(MOVED));
    }

    /** 投屏页、通知、结束说明、主按钮、银幕卡都写起的名字。 */
    @Test public void everySurfaceUsesGivenName() {
        TvNames.learn(ctx(), TV.host, TV.port, ID);
        SessionUi.Home home = new SessionUi.Home();
        home.selected = TV;
        assertEquals("示例电视-3F2A", SessionUi.homeDock(home).name);
        assertEquals("示例电视-3F2A", SessionUi.homeScreen(home).title.replace("\u2060", ""));
        assertEquals("10.0.0.11", SessionUi.homeScreen(home).sub);

        TvNames.rename(ctx(), TV, null, "客厅");
        assertEquals("客厅", SessionUi.homeDock(home).name);
        SessionUi.Screen screen = SessionUi.homeScreen(home);
        assertEquals("客厅", screen.title);
        assertEquals("小字写原名，带短号", "原名 示例电视-3F2A", screen.sub);

        SessionStatus casting = new SessionStatus(SessionStatus.Phase.CONNECTED, TV, 0, 0, null, null,
                Protocol.MODE_QUALITY, Protocol.FIT_CONTAIN, 1080, SessionStatus.Audio.ON, 1, false, null);
        assertEquals("客厅", SessionUi.sessionScreen(casting, 1000).title);
        assertTrue(SessionUi.notification(casting).title, SessionUi.notification(casting).title.contains("「客厅」"));
        EndReason end = EndReason.bye(Protocol.BYE_USER, TV, 0);
        assertEquals("电视「客厅」结束了投屏", SessionUi.resultNotification(end)[1]);
        assertEquals("和「客厅」的连接断了，「备用电视」也没有接上", SessionUi.resultCard(EndReason.switchFailedOldLost(TV,
                Target.of("备用电视", "10.0.0.12", 27183), null, 0), 1080, 0).title);
    }

    /** 名字太长要截时留住短号：两台同名的电视截完不能一模一样。 */
    @Test public void longNameKeepsCode() {
        Target t = Target.of("客厅里那台很大很大的电视", "10.0.0.11", 27183);
        TvNames.learn(ctx(), t.host, t.port, ID);
        assertEquals("「客厅里那台很大…-3F2A」", SessionUi.shortName(t));

        TextPaint paint = new TextPaint();
        paint.setTextSize(40);
        String full = TvNames.show(t);
        String cut = PhoneUi.ellipsizeName(full, paint, paint.measureText(full) * .6f).toString();
        assertTrue(cut, cut.endsWith("…-3F2A"));
        assertTrue(cut, paint.measureText(cut) <= paint.measureText(full) * .6f);
        assertEquals("放得下就不动", full, PhoneUi.ellipsizeName(full, paint, 10_000).toString());
        assertFalse("自己起的名字末尾是英文词不当短号", TvNames.endsWithCode("Sample-word"));
    }
}
