package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.robolectric.Shadows.shadowOf;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

import com.jinyule.mirror.proto.DiscoveryQr;
import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.TrustProof;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;
import org.robolectric.shadows.ShadowActivity;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** 路由器重启后电视的地址对调、或一台占了另一台的旧地址（第 70 节）：记录一台不少，也绝不投错。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 36, qualifiers = "w384dp-h832dp-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class TvSwapTest {
    private static final String ID_A = "3f2a9c1e-7b4d-4e8a-9f00-1234567890ab";
    private static final String ID_B = "b7c10000-0000-4000-8000-000000000002";
    private static final String ID_C = "c8d20000-0000-4000-8000-000000000003";
    private static final String H1 = "192.0.2.11";
    private static final String H2 = "192.0.2.12";
    private static final String H3 = "192.0.2.13";
    private static final int PORT = 27183;

    private ActivityController<MainActivity> home;

    @Before public void setUp() {
        ScreenCastReminder.markSeen(ctx());
        shadowOf(RuntimeEnvironment.getApplication())
                .grantPermissions(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS);
        ReflectionHelpers.setStaticField(MirrorService.class, "session", null);
        ReflectionHelpers.setStaticField(MirrorService.class, "lastEnd", null);
        // 甲在 .11（上次投的）、乙在 .12
        DeviceHistory.remember(ctx(), "示例乙", H2, PORT, ID_B);
        DeviceHistory.remember(ctx(), "示例甲", H1, PORT, ID_A);
    }

    @After public void tearDown() {
        if (home != null) home.pause().stop().destroy();
    }

    private static Context ctx() {
        return RuntimeEnvironment.getApplication();
    }

    private static DeviceDiscovery.Found tv(String name, String host, String id) {
        return new DeviceDiscovery.Found(name, host, PORT, id);
    }

    private static DeviceDiscovery.Found a(String host) {
        return tv("示例甲", host, ID_A);
    }

    private static DeviceDiscovery.Found b(String host) {
        return tv("示例乙", host, ID_B);
    }

    private static void found(DeviceDiscovery.Found... f) {
        DeviceHistory.onFound(ctx(), Arrays.asList(f));
    }

    private static String saved() {
        StringBuilder out = new StringBuilder();
        for (DeviceHistory.Entry e : DeviceHistory.load(ctx())) {
            out.append(e.name).append(' ').append(e.host).append(' ')
                    .append(ID_A.equals(e.tvId) ? "A" : ID_B.equals(e.tvId) ? "B" : ID_C.equals(e.tvId) ? "C" : e.tvId).append('\n');
        }
        return out.toString();
    }

    private static Target target(String id) {
        for (DeviceHistory.Entry e : DeviceHistory.load(ctx())) if (id.equals(e.tvId)) return e.target();
        throw new AssertionError("记录里没有 " + id + "：\n" + saved());
    }

    private static void idle(long ms) {
        ShadowLooper.idleMainLooper(ms, TimeUnit.MILLISECONDS);
    }

    // ---------------- 1. 都答了，地址对调 ----------------

    @Test public void swappedAddressesKeepBothWhateverTheOrder() {
        String swapped = "示例甲 " + H2 + " A\n示例乙 " + H1 + " B\n";
        found(a(H2), b(H1));
        assertEquals(swapped, saved());
        found(b(H2), a(H1));
        assertEquals("换回来，先答的是另一台", "示例甲 " + H1 + " A\n示例乙 " + H2 + " B\n", saved());
        found(b(H1), a(H2));
        assertEquals(swapped, saved());
        assertEquals("地址现在是谁的也跟着换", ID_A, TvNames.idAt(H2 + ":" + PORT));
        assertEquals(ID_B, TvNames.idAt(H1 + ":" + PORT));
    }

    @Test public void threeTvsRotatingKeepAllInEveryOrder() {
        DeviceHistory.remember(ctx(), "示例丙", H3, PORT, ID_C);
        String before = ctx().getSharedPreferences(DeviceHistory.PREFS, 0).getString("history", "");
        DeviceDiscovery.Found[] now = {a(H2), b(H3), tv("示例丙", H1, ID_C)};
        for (int[] o : new int[][] {{0, 1, 2}, {0, 2, 1}, {1, 0, 2}, {1, 2, 0}, {2, 0, 1}, {2, 1, 0}}) {
            ctx().getSharedPreferences(DeviceHistory.PREFS, 0).edit().putString("history", before).commit();
            found(now[o[0]], now[o[1]], now[o[2]]);
            assertEquals(Arrays.toString(o), "示例丙 " + H1 + " C\n示例甲 " + H2 + " A\n示例乙 " + H3 + " B\n", saved());
        }
    }

    /** 没见过的一台占了甲的旧地址，甲同一轮从新地址答了：先后都一样，甲留着，新的不进记录。 */
    @Test public void strangerOnTheOldAddressDoesNotReplaceATvThatMoved() {
        DeviceDiscovery.Found c = tv("示例丙", H1, ID_C);
        found(c, a(H3));
        assertEquals("示例甲 " + H3 + " A\n示例乙 " + H2 + " B\n", saved());
        found(a(H3), c);
        assertEquals("示例甲 " + H3 + " A\n示例乙 " + H2 + " B\n", saved());
    }

    // ---------------- 2. 一台占了另一台的旧地址，另一台关着 ----------------

    @Test public void theSilentTvKeepsEverything() {
        TvNames.rename(ctx(), target(ID_A), ID_A, "我起的甲");
        TvTrust.accepted(ctx(), H1, PORT, ack(ID_A, KEY_A), Integer.MAX_VALUE);
        TvTrust.accepted(ctx(), H2, PORT, ack(ID_B, KEY_B), Integer.MAX_VALUE);
        found(b(H1));
        assertEquals("甲的地址、次序都没动", "示例甲 " + H1 + " A\n示例乙 " + H1 + " B\n", saved());
        assertEquals("我起的甲", TvNames.show(target(ID_A)));
        assertEquals("示例乙-B7C1", TvNames.show(target(ID_B)));
        assertTrue("甲的凭证还在", proves(target(ID_A), KEY_A, ID_A));
        assertTrue("同一个地址上，给乙的是乙的凭证", proves(target(ID_B), KEY_B, ID_B));
        List<TvList.Item> items = TvList.merge(DeviceHistory.load(ctx()), Collections.singletonList(b(H1)));
        assertEquals(2, items.size());
        assertFalse("甲没找到", items.get(0).found);
        assertTrue(items.get(1).found);
        assertFalse("两行各选各的", items.get(0).key().equals(items.get(1).key()));
        assertEquals(ID_B, TvList.select(items, items.get(1).key()).tvId);
    }

    /** 镜投重新打开：记录里两台写着同一个地址，还没搜之前不能认定是谁的。 */
    @Test public void sharedAddressSurvivesARestart() {
        TvNames.rename(ctx(), target(ID_A), ID_A, "我起的甲");
        found(b(H1));
        TvNames.clear();
        TvNames.load(ctx());
        assertNull(TvNames.idAt(H1 + ":" + PORT));
        assertEquals("我起的甲", TvNames.show(target(ID_A)));
        assertEquals("示例乙-B7C1", TvNames.show(target(ID_B)));
        found(a(H3), b(H1));
        assertEquals("示例甲 " + H3 + " A\n示例乙 " + H1 + " B\n", saved());
    }

    @Test public void homeShowsOneOnlineAndOneMissing() {
        FakeLan.get().answer(b(H1)).open(H1 + ":" + PORT);
        openHome();
        String t = texts();
        assertTrue(t, t.contains(H1 + " · " + Copy.P_DEV_ONLINE) && t.contains(H1 + " · " + Copy.P_DEV_MISSING));
        assertFalse("端口是乙开着的，不能算甲在线：" + FakeLan.get().knocked(), FakeLan.get().knocked().contains(H1 + ":" + PORT));
        assertEquals("示例甲 " + H1 + " A\n示例乙 " + H1 + " B\n", saved());
        idle(11_000);
        assertTrue("单独问几次以后也一样", texts().contains(H1 + " · " + Copy.P_DEV_MISSING));
    }

    // ---------------- 3. 点没找到的那台，绝不投到占了它地址的那台 ----------------

    @Test public void lookingForTheSilentTvFindsNothing() {
        found(b(H1));
        FakeLan.get().answer(b(H1));
        assertNull(TvPresence.locate(ctx(), target(ID_A), false));
        assertEquals(1, FakeLan.get().sought().size());
        Target b = target(ID_B);
        assertSame("乙就在那里，直接连", b, TvPresence.locate(ctx(), b, false));
        assertEquals("不多搜", 1, FakeLan.get().sought().size());
        // 甲开机了，在别的地址
        FakeLan.get().answer(b(H1), a(H3));
        Target now = TvPresence.locate(ctx(), target(ID_A), false);
        assertEquals(H3, now.host);
        assertEquals(ID_A, now.tvId);
        assertEquals("示例甲 " + H3 + " A\n示例乙 " + H1 + " B\n", saved());
    }

    /** 地址没有别人占的，照旧直接连，一轮都不多搜。 */
    @Test public void normalConnectNeverSearches() {
        for (Target t : Arrays.asList(target(ID_A), target(ID_B), Target.of(null, H1, PORT), Target.of("没投过的", H3, PORT).withId(ID_C))) {
            assertSame(t, TvPresence.locate(ctx(), t, false));
        }
        assertEquals(0, FakeLan.get().sought().size());
    }

    /** 握手时才发现是乙：记下来，下一次就不再连那个地址。 */
    @Test public void handshakeRevealsTheOtherTv() {
        MirrorSessionAndroid env = env();
        Target a = target(ID_A);
        assertFalse("没记录的编号：可能是甲重装过，照旧", env.isAnother(a, "示例丙", ID_C));
        assertSame(a, env.locate(a));
        assertTrue(env.isAnother(a, "示例乙", ID_B));
        assertEquals("示例甲 " + H1 + " A\n示例乙 " + H1 + " B\n", saved());
        FakeLan.get().answer(b(H1));
        assertNull(env.locate(a));
        FakeLan.get().answer();
        assertNull("搜索包被挡了也一样，这一场不再连它", env.locate(a));
        assertSame("下一场另算：地址可能又换回来了", a, env().locate(a));
    }

    /** 搜索包全被挡、镜投又重开过，两台写着同一个地址：谁都没答，照原来的地址连，靠握手认。 */
    @Test public void blockedSearchStillLetsBothTry() {
        found(b(H1));
        restart();
        MirrorSessionAndroid env = env();
        for (String id : new String[] {ID_A, ID_B}) {
            Target t = target(id);
            assertSame(id, t, env.locate(t));
        }
        assertEquals("先搜过", 2, FakeLan.get().sought().size());
        assertTrue("投甲，接话的是乙", env.isAnother(target(ID_A), "示例乙", ID_B));
        assertNull(env.locate(target(ID_A)));
        Target b = target(ID_B);
        assertSame("乙照投", b, env.locate(b));
    }

    /** 凭证记得最近在那里连上的是乙：重开后乙不用搜、端口通就算在线，图标也进得去；甲照旧没找到。 */
    @Test public void theCredentialRemembersWhoWasThere() {
        found(b(H1));
        TvTrust.accepted(ctx(), H1, PORT, ack(ID_B, KEY_B), Integer.MAX_VALUE);
        restart();
        FakeLan.get().open(H1 + ":" + PORT);
        Target b = target(ID_B);
        assertSame(b, TvPresence.locate(ctx(), b, false));
        assertEquals("没多搜", 0, FakeLan.get().sought().size());
        List<DeviceDiscovery.Found> open = TvPresence.stillOpen(ctx(), DeviceHistory.load(ctx()), Collections.emptyList());
        assertEquals(1, open.size());
        assertEquals(ID_B, open.get(0).tvId);
        assertEquals(ID_B, grant(tapIcon(ID_B)).getStringExtra(MirrorService.EXTRA_TV_ID));
        assertNull(prompt(tapIcon(ID_A)));
    }

    /** 服务把编号交给会话：丢了它，后面的核对全都不算数。 */
    @Test public void theServiceHandsTheIdToTheSession() {
        Intent start = new Intent(ctx(), MirrorService.class).setAction(MirrorService.ACTION_START)
                .putExtra(MirrorService.EXTRA_HOST, H1).putExtra(MirrorService.EXTRA_PORT, PORT)
                .putExtra(MirrorService.EXTRA_TV_ID, ID_A);
        // 没给授权：不真投，结束原因里就是要交给会话的那个目标
        Robolectric.buildService(MirrorService.class, start).create().startCommand(0, 1);
        assertEquals(ID_A, MirrorService.lastEnd().target.tvId);
    }

    /** 首页选着没找到的甲点开始：交给服务的是甲的编号，不只是地址。 */
    @Test public void startFromHomeCarriesTheTvsId() {
        FakeLan.get().answer(b(H1));
        openHome();
        ReflectionHelpers.callInstanceMethod(home.get(), "requestStart", ReflectionHelpers.ClassParameter.from(Target.class, target(ID_A)));
        idle(300);
        Intent start = grant(home.get());
        assertEquals(ID_A, start.getStringExtra(MirrorService.EXTRA_TV_ID));
        assertEquals("记录次序：甲仍是上次的", "示例甲 " + H1 + " A\n示例乙 " + H1 + " B\n", saved());
    }

    @Test public void iconNeverGoesToTheOtherTv() {
        FakeLan.get().answer(b(H1)).open(H1 + ":" + PORT);
        Activity a = tapIcon(ID_A);
        assertNull("不弹录屏询问", prompt(a));
        assertEquals(HomeShortcut.Kind.NOT_FOUND, HomeShortcut.notice().kind);
        assertEquals("甲的图标还认得", "示例甲 " + H1 + " A\n示例乙 " + H1 + " B\n", saved());
        // 应答全丢了，只剩端口连得上：记录里那个地址有两台，不能猜
        TvNames.clear();
        FakeLan.get().answer();
        assertNull(prompt(tapIcon(ID_A)));
    }

    @Test public void iconFollowsTheTvToItsNewAddress() {
        FakeLan.get().answer(b(H1), a(H2));
        Intent start = grant(tapIcon(ID_A));
        assertEquals(H2, start.getStringExtra(MirrorService.EXTRA_HOST));
        assertEquals(ID_A, start.getStringExtra(MirrorService.EXTRA_TV_ID));
        assertEquals("示例甲 " + H2 + " A\n示例乙 " + H1 + " B\n", saved());
    }

    // ---------------- 扫码：码不带编号，要认出是哪台 ----------------

    /** 甲没答、排在前面，乙占了它的地址：扫的是乙的码，选中、按钮、开始投的都是乙。 */
    @Test public void scanningOnASharedAddressPicksTheTvThatAnswersThere() {
        FakeLan.get().answer(b(H1)).open(H1 + ":" + PORT);
        openHome();
        scan(H1);
        assertButton("示例乙-B7C1");
        idle(3_000);
        assertButton("示例乙-B7C1");
        Intent start = startSelected();
        assertEquals(H1, start.getStringExtra(MirrorService.EXTRA_HOST));
        assertEquals("示例乙 " + H1 + " B\n示例甲 " + H1 + " A\n", saved());
    }

    /** 上次搜索以后乙才搬进甲的地址：扫完马上再问一声，不等 10 秒；问出来就换成乙，令牌也归乙。 */
    @Test public void scanningAsksAgainWhoIsThere() {
        FakeLan.get().answer(a(H1), b(H2));
        openHome();
        int n = FakeLan.get().searches();
        FakeLan.get().holdLooks();
        scan(H1);
        assertEquals("只问扫的那个地址", Collections.singletonList(Collections.singletonList(H1)), FakeLan.get().looks());
        FakeLan.get().releaseLook(b(H1));
        idle(100);
        assertButton("示例乙-B7C1");
        assertEquals("ABCD2345", DiscoveryQr.qrToken(hello(b(H3))));
        assertNull("甲没扫过", DiscoveryQr.qrToken(hello(a(H3))));
        scan(H3);
        assertEquals("那里没记着有编号的，不多问", 1, FakeLan.get().looks().size());
        assertEquals("都不另搜一轮", n, FakeLan.get().searches());
    }

    /** 等着问的时候用户点了别的，不抢。 */
    @Test public void theAnswerDoesNotStealAnotherChoice() {
        DeviceHistory.remember(ctx(), "示例丙", H3, PORT, ID_C);
        FakeLan.get().answer(a(H1), b(H2), tv("示例丙", H3, ID_C));
        openHome();
        FakeLan.get().holdLooks();
        scan(H1);
        ReflectionHelpers.setStaticField(MainActivity.class, "manualItem", new TvList.Item(target(ID_C), ID_C, true, true));
        FakeLan.get().releaseLook(b(H1));
        idle(100);
        assertButton("示例丙-C8D2");
    }

    /** 搜索包被挡、镜投重开过、两台同地址：认不准就不写成甲也不写成乙；按地址投，带上令牌，连上再认。 */
    @Test public void scanningWhenNobodyCanTellCastsByAddress() {
        // 凭证说最近在那里的是甲，首页照它把甲写成在线：扫码不能信这个
        TvTrust.accepted(ctx(), H1, PORT, ack(ID_A, KEY_A), Integer.MAX_VALUE);
        found(b(H1));
        restart();
        FakeLan.get().answer().open(H1 + ":" + PORT);
        openHome();
        scan(H1);
        for (int i = 0; i < 2; i++) {
            assertButton(H1);
            idle(3_000);
        }
        Intent start = startSelected();
        assertEquals(H1, start.getStringExtra(MirrorService.EXTRA_HOST));
        assertNull(start.getStringExtra(MirrorService.EXTRA_TV_ID));
        Target t = Target.of(null, H1, PORT);
        MirrorSessionAndroid env = env();
        assertSame("不搜，直接连", t, env.locate(t));
        assertEquals(0, FakeLan.get().sought().size());
        KeyValues hello = new KeyValues().put("id", PHONE);
        env.signHello(hello, t);
        assertEquals("ABCD2345", DiscoveryQr.qrToken(hello));
        env.learnTvId(t, ID_B);
        assertEquals("示例乙 " + H1 + " B\n示例甲 " + H1 + " A\n", saved());
    }

    /** 地址没有争议、但搜索被挡：选中的还是记录里那台，投的时候也按地址，那里换了人照样投得上。 */
    @Test public void scanningAKnownTvWithSearchBlockedCastsByAddress() {
        FakeLan.get().answer().open(H1 + ":" + PORT);
        openHome();
        scan(H1);
        idle(3_000);
        assertButton("示例甲-3F2A");
        Intent start = startSelected();
        assertEquals(H1, start.getStringExtra(MirrorService.EXTRA_HOST));
        assertNull(start.getStringExtra(MirrorService.EXTRA_TV_ID));
        env().learnTvId(Target.of("示例乙", H1, PORT), ID_B);
        assertEquals("示例乙 " + H1 + " B\n示例甲 " + H1 + " A\n", saved());
    }

    // ---------------- 凭证：原来能直接投的，一直能直接投 ----------------

    /** 只知道地址、猜错了凭证：电视回绝时说了自己是谁，下一次就带对，不用在电视上按。 */
    @Test public void aWrongGuessIsRightTheSecondTime() {
        trustBoth();
        found(b(H1));
        restart();
        Target typed = Target.of(null, H1, PORT);
        MirrorSessionAndroid env = env();
        KeyValues first = new KeyValues().put("id", PHONE);
        env.signHello(first, typed);
        assertTrue("凭证说最近在那里的是甲", proof(first, KEY_A, ID_A));
        env.tvRejected(typed, new Connection.RejectedException("need_confirm", -1, null, false, ID_B));
        KeyValues second = new KeyValues().put("id", PHONE);
        env.signHello(second, typed);
        assertTrue(proof(second, KEY_B, ID_B));
    }

    /** 那个地址只写着甲、现在却是乙：回绝时乙说了自己是谁，下一次不能还拿甲的去。 */
    @Test public void aWrongGuessFromTheRecordIsRightTheSecondTime() {
        trustBoth();
        restart();
        Target typed = Target.of(null, H1, PORT);
        MirrorSessionAndroid env = env();
        KeyValues first = new KeyValues().put("id", PHONE);
        env.signHello(first, typed);
        assertTrue(proof(first, KEY_A, ID_A));
        env.tvRejected(typed, new Connection.RejectedException("need_confirm", -1, null, false, ID_B));
        KeyValues second = new KeyValues().put("id", PHONE);
        env.signHello(second, typed);
        assertTrue(proof(second, KEY_B, ID_B));
    }

    /** 扫不带编号的码，不抹掉「最近在这个地址上连上的是谁」：重开后还要靠它认。 */
    @Test public void aBareCodeKeepsWhoWasThere() {
        trustBoth();
        TvTrust.scanned(ctx(), newCode(H1));
        restart();
        assertEquals(ID_A, TvTrust.lastAt(ctx(), Target.key(H1, PORT)));
    }

    /** 知道编号、编号又不一样的，同地址也是两台；有一边不知道编号就按地址。 */
    @Test public void sameAddressDifferentIdsAreTwoTvs() {
        Target a = Target.of("示例甲", H1, PORT).withId(ID_A);
        assertFalse(a.sameAddress(Target.of("示例乙", H1, PORT).withId(ID_B)));
        assertTrue(a.sameAddress(Target.of(null, H1, PORT)));
        assertFalse(a.sameAddress(Target.of("示例甲", H2, PORT).withId(ID_A)));
    }

    /** 迟到的「连上了」：用户已经改投地址不同的另一台，不把次序改回去。 */
    @Test public void aLateConnectionKeepsTheOrder() {
        DeviceHistory.connected(ctx(), "示例乙", H2, PORT, ID_B, Integer.MAX_VALUE);
        assertEquals("示例甲 " + H1 + " A\n示例乙 " + H2 + " B\n", saved());
    }

    /** 手填地址：记到最前的和带的凭证是同一台，重开前后都是。 */
    @Test public void typedAddressRecordsAndProvesTheSameTv() {
        trustBoth();
        found(b(H1));
        TvTrust.accepted(ctx(), H1, PORT, ack(ID_B, null), Integer.MAX_VALUE);
        for (int i = 0; i < 2; i++) {
            DeviceHistory.remember(ctx(), null, H1, PORT);
            assertEquals("示例乙 " + H1 + " B\n示例甲 " + H1 + " A\n", saved());
            assertTrue(proves(Target.of(null, H1, PORT), KEY_B, ID_B));
            DeviceHistory.remember(ctx(), "示例甲", H1, PORT, ID_A);
            restart();
        }
    }

    /** 带编号的旧码扫的是甲，那个地址的凭证是乙的：乙的不动，令牌给甲。 */
    @Test public void anOldCodeNeverRelabelsAnotherTvsCredential() {
        TvTrust.accepted(ctx(), H2, PORT, ack(ID_B, KEY_B), Integer.MAX_VALUE);
        TvTrust.scanned(ctx(), oldCode(H2, ID_A));
        assertTrue(proves(b(H3), KEY_B, ID_B));
        assertNull(DiscoveryQr.qrToken(hello(b(H3))));
        assertEquals("ABCD2345", DiscoveryQr.qrToken(hello(a(H2))));
    }

    /** 令牌归了甲以后，乙在那个地址上接受了连接：密钥照记给乙，令牌还是甲的。 */
    @Test public void aTokenIsNotMovedToAnotherTv() {
        TvTrust.scanned(ctx(), oldCode(H1, ID_A));
        TvTrust.accepted(ctx(), H1, PORT, ack(ID_B, KEY_B), Integer.MAX_VALUE);
        assertEquals("ABCD2345", DiscoveryQr.qrToken(hello(a(H3))));
        assertNull(DiscoveryQr.qrToken(hello(b(H1))));
        assertTrue(proves(target(ID_B), KEY_B, ID_B));
    }

    /** 扫了乙的码，再把同地址没找到的甲删掉：乙的令牌还在。 */
    @Test public void deletingTheSilentTvKeepsTheFreshToken() {
        found(b(H1));
        TvTrust.scanned(ctx(), newCode(H1));
        TvDelete.delete(ctx(), Collections.singletonList(new TvList.Item(target(ID_A), ID_A, true, false)));
        assertEquals("ABCD2345", DiscoveryQr.qrToken(hello(b(H1))));
    }

    /** 扫过很多别的码，也不能把有密钥的挤掉。 */
    @Test public void scansNeverPushOutAKey() {
        trustBoth();
        for (int i = 0; i < 3 * TvTrust.MAX; i++) TvTrust.scanned(ctx(), newCode("192.0.2." + (100 + i)));
        assertTrue(proves(target(ID_A), KEY_A, ID_A));
        assertTrue(proves(target(ID_B), KEY_B, ID_B));
        assertEquals("最近扫的还在", "ABCD2345", DiscoveryQr.qrToken(hello(tv("x", "192.0.2." + (99 + 3 * TvTrust.MAX), null))));
    }

    /**
     * 两台假电视照真电视的规矩验证明、记计数，地址随便换，手机随便扫、随便连、镜投随便重开、记录删了又撤销：
     * 投原来认得的那台，每一次都直接接受。
     */
    @Test public void knownTvsNeverAskAgain() {
        trustBoth();
        java.util.Random r = new java.util.Random(11);
        String[] ids = {ID_A, ID_B}, keys = {KEY_A, KEY_B}, names = {"示例甲", "示例乙"}, hosts = {H1, H2, H3};
        String[] at = {H1, H2};
        long[] ctr = {0, 0};
        for (int i = 0; i < 1_500; i++) {
            int n = r.nextInt(2);
            switch (r.nextInt(9)) {
                case 0: { // 路由器重启：换地址，不会两台同一个
                    at[n] = hosts[r.nextInt(3)];
                    if (at[0].equals(at[1])) at[1 - n] = at[n].equals(H1) ? H2 : H1;
                    break;
                }
                case 1: found(tv(names[n], at[n], ids[n])); break;
                case 2: found(a(at[0]), b(at[1])); break;
                case 3: TvTrust.scanned(ctx(), newCode(at[n])); break;
                case 4: TvTrust.scanned(ctx(), oldCode(at[n], ids[n])); break;
                case 5: TvTrust.scanned(ctx(), newCode(at[n])); TvTrust.heard(ctx(), at[n], PORT, ids[n]); break;
                case 6: restart(); break;
                case 7: {
                    TvDelete.Undo u = TvDelete.delete(ctx(), Collections.singletonList(new TvList.Item(target(ids[n]), ids[n], true, false)));
                    if (r.nextBoolean()) TvTrust.scanned(ctx(), newCode(at[n]));
                    TvDelete.restore(ctx(), u);
                    break;
                }
                default: { // 连到另一台上去了：只会被回绝或接受，都不能碰坏谁
                    MirrorSessionAndroid env = env();
                    Target wrong = Target.of(names[n], at[1 - n], PORT).withId(ids[n]);
                    KeyValues hello = new KeyValues().put("id", PHONE);
                    env.signHello(hello, wrong);
                    assertFalse("给乙看的不能是乙的证明", proof(hello, keys[1 - n], ids[1 - n]));
                    if (r.nextBoolean()) env.tvAccepted(at[1 - n], PORT, ack(ids[1 - n], null));
                    env.isAnother(wrong, names[1 - n], ids[1 - n]);
                }
            }
            for (int k = 0; k < 2; k++) {
                KeyValues hello = new KeyValues().put("id", PHONE);
                MirrorSessionAndroid env = env();
                Target t = Target.of(names[k], at[k], PORT).withId(ids[k]);
                env.signHello(hello, t);
                assertTrue("第 " + i + " 步，" + names[k] + "：" + trust(), proof(hello, keys[k], ids[k]));
                long c = TrustProof.read(hello).ctr;
                assertTrue("计数只增不减", c > ctr[k]);
                ctr[k] = c;
                if (r.nextInt(4) == 0) {
                    env.tvAccepted(at[k], PORT, ack(ids[k], null));
                    env.learnTvId(t, ids[k]);
                }
            }
        }
    }

    // ---------------- 4. 后来开机了 ----------------

    @Test public void theSilentTvComesBackAtItsNewAddress() {
        found(b(H1));
        found(b(H1), a(H2));
        assertEquals("示例甲 " + H2 + " A\n示例乙 " + H1 + " B\n", saved());
        assertFalse("恢复正常：可以直接连", TvPresence.taken(ctx(), H2, PORT, ID_A));
    }

    /** 乙空出来的 .12 两条记录里都没有了：广播过不了路由器时，也要单独问到那里，甲才回得来。 */
    @Test public void theVacatedAddressIsStillAsked() {
        TvTrust.accepted(ctx(), H1, PORT, ack(ID_A, KEY_A), Integer.MAX_VALUE);
        TvTrust.accepted(ctx(), H2, PORT, ack(ID_B, KEY_B), Integer.MAX_VALUE);
        DeviceHistory.remember(ctx(), "示例丙", H3, PORT, ID_C);
        DeviceHistory.remember(ctx(), "示例甲", H1, PORT, ID_A);
        TvTrust.accepted(ctx(), "192.0.2.50", PORT, ack(ID_C, KEY_B), Integer.MAX_VALUE);
        assertTrue("地址各是各的，不多问", TvTrust.vacated(ctx(), DeviceHistory.load(ctx())).isEmpty());
        found(b(H1));
        FakeLan.get().answer(b(H1));
        List<String> both = Arrays.asList(H1, H3, H2);
        assertNull(TvPresence.locate(ctx(), target(ID_A), false));
        assertEquals("要连的时候；不相干的丙只问记着的地址，不问它的旧地址", both, FakeLan.get().sought().get(0));
        tapIcon(ID_A);
        assertEquals("从图标投", both, FakeLan.get().asked().get(0));
        openHome();
        assertEquals("首页搜索", both, FakeLan.get().asked().get(1));
    }

    // ---------------- 5. 没有编号的照旧 ----------------

    @Test public void recordsWithoutAnIdStillGoByAddress() {
        DeviceHistory.remember(ctx(), "老电视", H3, PORT, null);
        found(a(H3));
        assertEquals("同一地址算同一台，并成一条", "示例甲 " + H3 + " A\n示例乙 " + H2 + " B\n", saved());
        DeviceHistory.remember(ctx(), null, H2, PORT);
        assertEquals("只知道地址的还是那一条", "示例乙 " + H2 + " B\n示例甲 " + H3 + " A\n", saved());
    }

    /** 记着的编号没见过、地址只有一台：和以前一样当成重装过。 */
    @Test public void reinstalledTvIsStillOneRecord() {
        found(tv("示例甲", H1, ID_C));
        assertEquals("示例甲 " + H1 + " C\n示例乙 " + H2 + " B\n", saved());
        DeviceHistory.rememberUnlessDeleted(ctx(), "示例甲", H1, PORT, ID_A, Integer.MAX_VALUE);
        assertEquals("投上时才知道的也一样", "示例甲 " + H1 + " A\n示例乙 " + H2 + " B\n", saved());
    }

    /** 甲、乙同地址，投甲，接话的是没见过的编号：换甲那一条的编号，乙不动，不多出第三条。 */
    @Test public void aNewIdReplacesTheRecordBeingCast() {
        found(b(H1));
        env().learnTvId(target(ID_A), ID_C);
        assertEquals("示例甲 " + H1 + " C\n示例乙 " + H1 + " B\n", saved());
        env().remember(Target.of("示例乙", H1, PORT).withId(ID_B), ID_A);
        assertEquals("示例乙 " + H1 + " A\n示例甲 " + H1 + " C\n", saved());
    }

    /** 不报编号的老电视占了记着两台的地址：两条都不改名，列表里它自己一行。 */
    @Test public void anOldTvOnASharedAddressRenamesNobody() {
        found(b(H1));
        String before = saved();
        env().rename(Target.of("老电视", H1, PORT).withId(ID_A));
        assertEquals(before, saved());
        found(tv("老电视", H1, null));
        List<TvList.Item> items = TvList.merge(DeviceHistory.load(ctx()), Collections.singletonList(tv("老电视", H1, null)));
        assertEquals(3, items.size());
        assertFalse(items.get(0).found || items.get(1).found);
    }

    /** 一个地址记着两台、又来了第三个编号：认不准是哪台重装的，都不动。 */
    @Test public void unknownIdOnASharedAddressChangesNothing() {
        found(b(H1));
        String before = saved();
        found(tv("示例丙", H1, ID_C));
        assertEquals(before, saved());
    }

    // ---------------- 6. 别的写入路径 ----------------

    @Test public void castingToOneNeverDropsTheOther() {
        found(b(H1));
        DeviceHistory.remember(ctx(), "示例乙", H1, PORT, ID_B);
        assertEquals("示例乙 " + H1 + " B\n示例甲 " + H1 + " A\n", saved());
        DeviceHistory.connected(ctx(), "示例乙", H1, PORT, ID_B, Integer.MAX_VALUE);
        assertEquals("示例乙 " + H1 + " B\n示例甲 " + H1 + " A\n", saved());
    }

    /** 投上时电视改了名：只改它自己那条，不能把写着同一个地址的甲也改名。 */
    @Test public void connectedNameGoesToThatTvOnly() {
        found(b(H1));
        DeviceHistory.remember(ctx(), "示例乙", H1, PORT, ID_B);
        DeviceHistory.connected(ctx(), "新乙", H1, PORT, ID_B, Integer.MAX_VALUE);
        assertEquals("新乙 " + H1 + " B\n示例甲 " + H1 + " A\n", saved());
    }

    /** 手填的地址原来是甲的，连上才知道是乙：上次投的是乙，甲留着。 */
    @Test public void typedAddressThatTurnsOutToBeTheOtherTv() {
        DeviceHistory.remember(ctx(), null, H1, PORT);
        assertEquals("还没连上，只能当是甲", "示例甲 " + H1 + " A\n示例乙 " + H2 + " B\n", saved());
        DeviceHistory.connected(ctx(), "示例乙", H1, PORT, ID_B, Integer.MAX_VALUE);
        assertEquals("示例乙 " + H1 + " B\n示例甲 " + H1 + " A\n", saved());
    }

    /** 手填过的地址平时不跟着应答改；那里明明是另一台在答，就不能再守着。 */
    @Test public void typedAddressIsLetGoWhenAnotherTvAnswersThere() {
        DeviceHistory.saveManualAddress(ctx(), H1);
        found(a(H3));
        assertEquals("照旧不跟", "示例甲 " + H1 + " A\n示例乙 " + H2 + " B\n", saved());
        List<DeviceDiscovery.Found> f = Arrays.asList(a(H2), b(H1));
        assertEquals(H2, TvList.merge(DeviceHistory.load(ctx()), f, DeviceHistory.manualKey(ctx())).get(0).target.host);
        DeviceHistory.onFound(ctx(), f);
        assertEquals("示例甲 " + H2 + " A\n示例乙 " + H1 + " B\n", saved());
    }

    @Test public void scanningTheMovedTvKeepsTheOther() {
        ScanAdded.add(DiscoveryQr.parse(DiscoveryQr.buildLegacy(Collections.singletonList(H1), PORT, ID_B, "示例乙", "ABCD2345")),
                H1, SystemClock.elapsedRealtime());
        DeviceHistory.onDiscovered(ctx(), H1, PORT, ID_B, "示例乙"); // 扫码页写记录走的就是这里
        assertEquals("示例甲 " + H1 + " A\n示例乙 " + H1 + " B\n", saved());
        List<ScanAdded.Entry> entries = ReflectionHelpers.getStaticField(ScanAdded.class, "entries");
        assertEquals(ID_B, entries.get(0).target.tvId);
    }

    @Test public void deletingTheSilentTvLeavesTheOtherAlone() {
        TvNames.rename(ctx(), target(ID_B), ID_B, "我起的乙");
        DeviceHistory.saveManualAddress(ctx(), H1);
        found(b(H1));
        TvDelete.delete(ctx(), Collections.singletonList(new TvList.Item(target(ID_A), ID_A, true, false)));
        assertEquals("示例乙 " + H1 + " B\n", saved());
        assertEquals("我起的乙", TvNames.show(target(ID_B)));
        assertEquals("手填的地址现在是乙的，留着", H1, DeviceHistory.loadManualAddress(ctx()));
    }

    /** 重开以后再删：不知道那里是谁，可是留下的乙也写着这个地址，不清；两台都删了才清。 */
    @Test public void deletingAfterARestartKeepsTheTypedAddress() {
        DeviceHistory.saveManualAddress(ctx(), H1);
        found(b(H1));
        restart();
        TvDelete.delete(ctx(), Collections.singletonList(new TvList.Item(target(ID_A), ID_A, true, false)));
        assertEquals(H1, DeviceHistory.loadManualAddress(ctx()));
        TvDelete.delete(ctx(), Collections.singletonList(new TvList.Item(target(ID_B), ID_B, true, false)));
        assertEquals("", DeviceHistory.loadManualAddress(ctx()));
    }

    /** 乱来一通，同一编号也只有一条。 */
    @Test public void oneRecordPerIdWhateverHappens() {
        java.util.Random r = new java.util.Random(7);
        String[] ids = {ID_A, ID_B, ID_C, null};
        String[] hosts = {H1, H2, H3};
        for (int i = 0; i < 2_000; i++) {
            String id = ids[r.nextInt(4)], id2 = ids[r.nextInt(4)], h = hosts[r.nextInt(3)], h2 = hosts[r.nextInt(3)];
            switch (r.nextInt(4)) {
                case 0: found(tv("示例", h, id), tv("示例", h2, id2)); break;
                case 1: DeviceHistory.remember(ctx(), "示例", h, PORT, id); break;
                case 2: DeviceHistory.rememberUnlessDeleted(ctx(), "示例", h, PORT, id, Integer.MAX_VALUE); break;
                default: if (id != null) DeviceHistory.connected(ctx(), "示例", h, PORT, id, Integer.MAX_VALUE);
            }
            List<String> seen = new ArrayList<>();
            for (DeviceHistory.Entry e : DeviceHistory.load(ctx())) {
                if (e.tvId == null) continue;
                assertFalse("第 " + i + " 步：\n" + saved(), seen.contains(e.tvId));
                seen.add(e.tvId);
            }
        }
    }

    // ---------------- 7. 存储格式 ----------------

    /** 每行还是「名字、地址、端口、编号」；两条同地址的记录写了再读，一条不少。 */
    @Test public void storedFormatIsUnchanged() {
        found(b(H1));
        assertEquals("示例甲\t" + H1 + "\t27183\t" + ID_A + "\n示例乙\t" + H1 + "\t27183\t" + ID_B + "\n",
                ctx().getSharedPreferences(DeviceHistory.PREFS, 0).getString("history", ""));
    }

    // ---------------- 助手 ----------------

    private static final String KEY_A = "00112233445566778899aabbccddeeff";
    private static final String KEY_B = "ffeeddccbbaa99887766554433221100";
    private static final String PHONE = "00000000-0000-4000-8000-000000000001";

    private static void restart() {
        TvNames.clear();
        TvNames.load(ctx());
    }

    private static void trustBoth() {
        TvTrust.accepted(ctx(), H1, PORT, ack(ID_A, KEY_A), Integer.MAX_VALUE);
        TvTrust.accepted(ctx(), H2, PORT, ack(ID_B, KEY_B), Integer.MAX_VALUE);
    }

    private static String trust() {
        return ctx().getSharedPreferences("tv_trust", 0).getString("tvs", "");
    }

    /** 现在电视上显示的码，不带编号。 */
    private static DiscoveryQr.Info newCode(String host) {
        return DiscoveryQr.parse(DiscoveryQr.build(Collections.singletonList(host), PORT, "ABCD2345"));
    }

    private static DiscoveryQr.Info oldCode(String host, String id) {
        return DiscoveryQr.parse(DiscoveryQr.buildLegacy(Collections.singletonList(host), PORT, id, "示例", "ABCD2345"));
    }

    private void scan(String host) {
        home.pause();
        ScanAdded.add(newCode(host), host, SystemClock.elapsedRealtime());
        TvTrust.scanned(ctx(), newCode(host));
        home.resume();
        idle(50);
    }

    private void assertButton(String name) {
        String t = texts();
        assertTrue("按钮应写「" + name + "」：\n" + t, t.contains("开始投屏 · " + name + "\n"));
    }

    private Intent startSelected() {
        ReflectionHelpers.callInstanceMethod(home.get(), "onPrimary");
        idle(300);
        return grant(home.get());
    }

    private static KeyValues hello(DeviceDiscovery.Found f) {
        KeyValues hello = new KeyValues().put("id", PHONE);
        env().signHello(hello, Target.of(f.name, f.host, f.port).withId(f.tvId));
        return hello;
    }

    private static boolean proof(KeyValues hello, String key, String id) {
        TrustProof.Proof p = TrustProof.read(hello);
        return p != null && TrustProof.verify(p, key, id, PHONE);
    }

    private static KeyValues ack(String id, String key) {
        return TrustProof.putKey(new KeyValues().put(com.jinyule.mirror.proto.Protocol.KEY_TV_ID, id), key);
    }

    private static boolean proves(DeviceDiscovery.Found f, String key, String id) {
        return proof(hello(f), key, id);
    }

    private static boolean proves(Target t, String key, String id) {
        KeyValues hello = new KeyValues().put("id", PHONE);
        env().signHello(hello, t);
        TrustProof.Proof p = TrustProof.read(hello);
        return p != null && TrustProof.verify(p, key, id, PHONE);
    }

    private static MirrorSessionAndroid env() {
        return ReflectionHelpers.callConstructor(MirrorSessionAndroid.class,
                ReflectionHelpers.ClassParameter.from(Context.class, ctx()),
                ReflectionHelpers.ClassParameter.from(CaptureSources.class, null));
    }

    private void openHome() {
        home = Robolectric.buildActivity(MainActivity.class, new Intent()).setup();
        idle(600);
    }

    private String texts() {
        StringBuilder out = new StringBuilder();
        collect(home.get().getWindow().getDecorView(), out);
        return out.toString();
    }

    private static void collect(View v, StringBuilder out) {
        if (v.getVisibility() != View.VISIBLE) return;
        if (v instanceof TextView) {
            out.append(((TextView) v).getText().toString().replaceAll("[\u2060\u200b]", "").replace((char) 0xa0, ' ')).append('\n');
        }
        if (v instanceof ViewGroup) {
            for (int i = 0; i < ((ViewGroup) v).getChildCount(); i++) collect(((ViewGroup) v).getChildAt(i), out);
        }
    }

    private static Activity tapIcon(String id) {
        ActivityController<CastShortcutActivity> c = Robolectric.buildActivity(CastShortcutActivity.class,
                CastShortcuts.intent(ctx(), CastShortcuts.Ref.of(new DeviceHistory.Entry("x", "192.0.2.99", PORT, id)))).setup();
        idle(100);
        return c.get();
    }

    private static ShadowActivity.IntentForResult prompt(Activity a) {
        for (ShadowActivity.IntentForResult i = shadowOf(a).getNextStartedActivityForResult(); i != null;
                i = shadowOf(a).getNextStartedActivityForResult()) {
            if (i.requestCode >= 0 && i.intent.getComponent() != null
                    && i.intent.getComponent().getClassName().contains("mediaprojection")) return i;
        }
        return null;
    }

    private static Intent grant(Activity a) {
        ShadowActivity.IntentForResult ask = prompt(a);
        assertNotNull("弹了录屏询问", ask);
        shadowOf(a).receiveResult(ask.intent, Activity.RESULT_OK, new Intent("grant"));
        return shadowOf(RuntimeEnvironment.getApplication()).getNextStartedService();
    }
}
