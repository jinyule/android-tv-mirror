package com.local.mirror.receiver;

import static org.junit.Assert.*;

import com.local.mirror.proto.DiscoveryQr;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import org.junit.Test;

/** 发现二维码的刷新规则（协调者规则 2）。 */
public class DiscoveryQrRefreshTest {
    private static final List<String> IPS = Arrays.asList("10.0.0.98");
    private static final String ID = "3f2a9c1e-7b4d-4e8a-9f00-1234567890ab";
    private final List<String> issued = new ArrayList<String>();
    private final DiscoveryQrRefresh r = new DiscoveryQrRefresh(new Random(7), new DiscoveryQrRefresh.Issued() {
        @Override
        public void onIssued(String token) {
            issued.add(token);
        }
    });

    private String at(long now) {
        return r.update(now, IPS, 27183, ID, "示例电视");
    }

    @Test
    public void notStartedShowsNothing() {
        assertNull(at(0));
        assertTrue(issued.isEmpty());
        assertEquals(-1, r.msUntilRefresh(0));
    }

    @Test
    public void startGeneratesImmediatelyAndContentParses() {
        r.start();
        String c = at(1000);
        assertNotNull(c);
        DiscoveryQr.Info i = DiscoveryQr.parse(c);
        assertEquals(IPS, i.hosts);
        assertEquals(27183, i.port);
        assertEquals(ID, i.tvId);
        assertEquals("示例电视", i.name);
        assertEquals(r.token(), i.token);
        assertEquals(Collections.singletonList(r.token()), issued);
    }

    @Test
    public void sameCodeUntilThreeMinutesThenNewToken() {
        r.start();
        String c0 = at(1000);
        for (long t = 1000; t < 1000 + DiscoveryQr.REFRESH_MS; t += 2000) assertSame(c0, at(t));
        assertEquals(2000, r.msUntilRefresh(1000 + DiscoveryQr.REFRESH_MS - 2000));
        String c1 = at(1000 + DiscoveryQr.REFRESH_MS);
        assertNotEquals(c0, c1);
        assertNotEquals(DiscoveryQr.parse(c0).token, DiscoveryQr.parse(c1).token);
        assertEquals(2, issued.size());
        // 再过 3 分钟又换
        assertSame(c1, at(1000 + 2 * DiscoveryQr.REFRESH_MS - 1));
        assertNotEquals(c1, at(1000 + 2 * DiscoveryQr.REFRESH_MS));
        assertEquals(3, issued.size());
    }

    @Test
    public void ipChangeRegeneratesImmediately() {
        r.start();
        String c0 = at(1000);
        String c1 = r.update(3000, Arrays.asList("192.168.1.11"), 27183, ID, "示例电视");
        assertNotEquals(c0, c1);
        assertEquals("192.168.1.11", DiscoveryQr.parse(c1).firstHost());
        assertNotEquals(DiscoveryQr.parse(c0).token, DiscoveryQr.parse(c1).token);
        // 计时从换码那一刻重新开始
        assertEquals(DiscoveryQr.REFRESH_MS, r.msUntilRefresh(3000));
        // 名字变了也立刻换
        String c2 = r.update(5000, Arrays.asList("192.168.1.11"), 27183, ID, "备用电视");
        assertEquals("备用电视", DiscoveryQr.parse(c2).name);
        assertEquals(3, issued.size());
    }

    @Test
    public void noUsableAddressHidesThenComesBackAtOnce() {
        r.start();
        assertNotNull(at(1000));
        assertNull(r.update(3000, Collections.<String>emptyList(), 27183, ID, "示例电视"));
        assertNull(r.update(5000, Arrays.asList("127.0.0.1"), 27183, ID, "示例电视"));
        assertNull(r.token());
        String back = at(7000);
        assertNotNull(back);
        assertEquals(2, issued.size());
    }

    @Test
    public void stopThenStartGivesFreshCode() {
        r.start();
        String c0 = at(1000);
        r.stop();
        assertFalse(r.active());
        assertNull(at(2000));
        assertNull(r.token());
        r.start();
        String c1 = at(3000);
        assertNotNull(c1);
        assertNotEquals(DiscoveryQr.parse(c0).token, DiscoveryQr.parse(c1).token);
    }

    @Test
    public void clockGoingBackwardsRegenerates() {
        r.start();
        String c0 = at(100000);
        assertNotEquals(c0, at(50000));
    }

    @Test
    public void pausedWhileDimmedThenFreshCodeOnResume() {
        r.start();
        String c0 = at(1000);
        r.pause();
        assertTrue(r.paused());
        // 暗场期间：不显示、到点也不换令牌
        assertNull(at(2000));
        assertNull(at(1000 + 5 * DiscoveryQr.REFRESH_MS));
        assertEquals(1, issued.size());
        r.resume();
        assertFalse(r.paused());
        String c1 = at(1000 + 5 * DiscoveryQr.REFRESH_MS + 10);
        assertNotNull(c1);
        assertNotEquals(DiscoveryQr.parse(c0).token, DiscoveryQr.parse(c1).token);
        assertEquals(2, issued.size());
        // 之后按新码重新计时 3 分钟
        assertSame(c1, at(1000 + 6 * DiscoveryQr.REFRESH_MS));
    }

    @Test
    public void resumeWithoutPauseKeepsCode() {
        r.start();
        String c0 = at(1000);
        r.resume();
        assertSame(c0, at(3000));
    }

    @Test
    public void pauseEvenIfVeryShortStillGivesNewCode() {
        r.start();
        String c0 = at(1000);
        r.pause();
        r.resume();
        assertNotEquals(c0, at(1001));
    }
}
