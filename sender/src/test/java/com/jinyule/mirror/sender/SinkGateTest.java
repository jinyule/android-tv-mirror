package com.jinyule.mirror.sender;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Protocol;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/** 检视 m4：编码输出闸门——接上新去向时补发缓存；编码器等着重建时不补发旧格式、挡住旧输出。 */
public class SinkGateTest {
    static final class Rec implements VideoPipeline.Sink {
        final List<String> log = new ArrayList<>();

        @Override
        public void onVideoFormat(KeyValues kv) {
            log.add("format:" + kv.get("width", "") + ":" + kv.get("bitrate", ""));
        }

        @Override
        public void onVideoData(byte[] data, int flags, long ptsUs) {
            log.add((flags & Protocol.FLAG_CODEC_CONFIG) != 0 ? "config" : (flags & Protocol.FLAG_KEY_FRAME) != 0 ? "key" : "frame");
        }
    }

    private static KeyValues fmt(int w) {
        return new KeyValues().put("codec", Protocol.CODEC_AVC).put("width", w).put("height", 1080);
    }

    @Test
    public void replaysCacheWhenNotStale() {
        SinkGate g = new SinkGate();
        g.format(fmt(1920));
        g.config(new byte[] {1});
        g.frame(new byte[] {2}, Protocol.FLAG_KEY_FRAME, 0);
        Rec r = new Rec();
        assertTrue(g.attach(r, false, 4_000_000));
        g.frame(new byte[] {3}, 0, 1);
        assertEquals(List.of("format:1920:4000000", "config", "frame"), r.log);
    }

    @Test
    public void staleCacheIsHeldUntilNewFormat() {
        SinkGate g = new SinkGate();
        g.format(fmt(1920));
        g.config(new byte[] {1});
        Rec r = new Rec();
        // 新电视能力不同：编码器等着重建 → 不补发旧格式；旧编码器退出前吐出的 SPS/PPS 和帧也挡住
        assertFalse(g.attach(r, true, 4_000_000));
        assertTrue(g.holding());
        g.config(new byte[] {9});
        g.frame(new byte[] {2}, 0, 0);
        assertTrue(r.log.isEmpty());
        // 重建后的新格式放行
        g.format(fmt(1280));
        g.config(new byte[] {1});
        g.frame(new byte[] {2}, Protocol.FLAG_KEY_FRAME, 0);
        assertFalse(g.holding());
        assertEquals(List.of("format:1280:", "config", "key"), r.log);
    }

    @Test
    public void detachStopsOutputAndClearsHold() {
        SinkGate g = new SinkGate();
        Rec r = new Rec();
        assertFalse("还没有格式时没有可补发的", g.attach(r, false, 0));
        g.format(fmt(1920));
        g.attach(null, true, 0);
        assertFalse(g.holding());
        g.frame(new byte[] {2}, 0, 0);
        assertEquals(List.of("format:1920:"), r.log);
    }
}
