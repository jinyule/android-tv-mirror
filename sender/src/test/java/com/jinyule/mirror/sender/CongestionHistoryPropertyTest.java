package com.jinyule.mirror.sender;

import static org.junit.Assert.*;

import com.jinyule.mirror.proto.Protocol;
import com.jinyule.mirror.proto.testing.Prop;
import org.junit.Test;

public class CongestionHistoryPropertyTest {
    // d5b0ec0d. Two messages in flight. Advancing the ACK by exactly the first
    // message makes the second one's age the entire backlog, independent of bitrate.
    @Test public void risingBacklogShortensOnlyTheSecondCooldown() {
        Prop.forAll("repeat cut", 100, random -> {
            for (String mode : new String[]{Protocol.MODE_LOW_LATENCY, Protocol.MODE_QUALITY}) {
                boolean quality = Protocol.MODE_QUALITY.equals(mode);
                int cooldown = quality ? 1_500_000 : 1_000_000;
                long first = random.nextInt(4_000_000, 8_000_000);
                long ageMs = quality ? random.nextInt(860, 990) : random.nextInt(260, 490);
                int bytes = random.nextInt(64, 1400);
                for (int dt : new int[]{399999, 400000, 400001, cooldown, cooldown + 1}) {
                    for (int growth : new int[]{149, 150, 151, random.nextInt(0, 300)}) {
                        CongestionController cc = new CongestionController(new CongestionController.Actions() {
                            public void setVideoBitrate(int bps) {}
                            public void requestKeyFrame() {}
                            public void onEvent(String msg) {}
                        }, mode, 20_000_000, false, 0, first - 2_000_000);
                        cc.onRttSample(10000);
                        int initial = cc.bitrate();
                        long a = first - ageMs * 1000;
                        long b = first + dt - (ageMs + growth) * 1000;
                        cc.onSent(bytes, a);
                        // Quality requires 500 ms of sustained delay before the first cut.
                        if (quality && b < first - 500000) cc.onSent(bytes, b);
                        if (quality) cc.onReport(0, first - 500000);
                        if ((!quality || b >= first - 500000) && b <= first) cc.onSent(bytes, b);
                        cc.onReport(0, first);
                        int afterFirst = cc.bitrate();
                        assertTrue(afterFirst < initial);
                        if (b > first) cc.onSent(bytes, b);
                        cc.onReport(bytes, first + dt);
                        assertEquals(ageMs + growth, cc.netDelayMs());
                        boolean cut = dt > cooldown || (dt > 400000 && growth > 150);
                        String trace = mode + " intervalUs=" + dt + " growthMs=" + growth;
                        if (cut) assertTrue(trace, cc.bitrate() < afterFirst);
                        else assertEquals(trace, afterFirst, cc.bitrate());
                    }
                }
            }
        });
    }
}
