package com.jinyule.mirror.receiver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.jinyule.mirror.proto.KeyValues;
import com.jinyule.mirror.proto.Message;
import com.jinyule.mirror.proto.Protocol;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;

/**
 * MediaCodec 管线 quality 模式的积压（备用房间 4.4 12-20 实测）：转屏时旧解码器释放约 0.9 秒，队列积压约 30 帧，
 * V500 解 1080p 只比实时快一点，积压要 10 多秒才消化完，期间每帧都严重迟到被丢、画面不动。
 * 现在 quality 积压超过 {@link VideoPipeline#QUALITY_MAX_BACKLOG_US} 也请求关键帧，关键帧一到就丢掉之前的积压。
 * 不启动管线线程，只看读线程侧的队列处理。
 */
public class VideoPipelineBacklogTest {

    private static final class Host implements VideoPipeline.Host {
        final boolean quality;
        final List<String> keyRequests = new ArrayList<String>();

        Host(boolean quality) {
            this.quality = quality;
        }

        @Override
        public boolean isQualityMode() {
            return quality;
        }

        @Override
        public void requestKeyframe(String why) {
            keyRequests.add(why);
        }

        @Override
        public void onVideoSize(int width, int height) {
        }

        @Override
        public void onNewPlayer() {
        }

        @Override
        public void onVideoLayerFailed(String reason) {
        }
    }

    private static Message frame(long ptsUs, boolean key) {
        return new Message(Protocol.VIDEO_DATA, key ? Protocol.FLAG_KEY_FRAME : 0, ptsUs, new byte[16]);
    }

    /** 模拟转屏：新格式 + 配置 + IDR，之后解码器还没起来，普通帧一直积压。返回最后一帧的 pts。 */
    private static long rotateAndBacklog(VideoPipeline p, int frames) {
        p.onFormat(new KeyValues().put("codec", Protocol.CODEC_AVC).put("width", 1920).put("height", 1080).put("fps", 30));
        p.enqueue(new Message(Protocol.VIDEO_DATA, Protocol.FLAG_CODEC_CONFIG, 0, new byte[] {0, 0, 0, 1, 0x67}));
        long pts = 10000000L;
        p.enqueue(frame(pts, true));
        for (int i = 0; i < frames; i++) {
            pts += 33333L;
            p.enqueue(frame(pts, false));
        }
        return pts;
    }

    @Test
    public void qualityBacklogRequestsKeyframeAndSkipsWhenItArrives() {
        Host host = new Host(true);
        VideoPipeline p = new VideoPipeline(host, new Stats(), new PlayoutClock());
        long pts = rotateAndBacklog(p, 30); // 约 1 秒积压
        assertTrue("积压约 1 秒应请求关键帧，实际 " + host.keyRequests, host.keyRequests.contains("画质模式积压"));

        int before = p.queueSize();
        p.enqueue(frame(pts + 33333L, true));
        // 新关键帧到了：之前的帧全部丢掉，只剩格式 / 配置标记和新关键帧
        assertTrue("积压前 " + before + " 项", before > 30);
        assertEquals(3, p.queueSize());
    }

    @Test
    public void qualityShortBacklogIsKept() {
        Host host = new Host(true);
        VideoPipeline p = new VideoPipeline(host, new Stats(), new PlayoutClock());
        rotateAndBacklog(p, 15); // 0.5 秒：网络抖动级别的积压，照常解码
        assertTrue(host.keyRequests.isEmpty());
        assertEquals(2 + 1 + 15, p.queueSize());
    }
}
