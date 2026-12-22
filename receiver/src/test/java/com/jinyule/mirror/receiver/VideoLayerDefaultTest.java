package com.jinyule.mirror.receiver;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.net.Socket;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * 管线选择：有海思视频层的电视缺省走视频层，别的电视一开始就走 MediaCodec（不先试 5 秒再退）；
 * debug.mirror.vo=0 / 1 都能强制。
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 21)
public class VideoLayerDefaultTest {

    @Test
    public void followsWhatTheTvHas() {
        for (String prop : new String[] {null, "", "  ", "yes"}) {
            assertTrue(Session.useVideoLayer(prop, true));
            assertFalse(Session.useVideoLayer(prop, false));
        }
    }

    @Test
    public void propForcesEitherWay() {
        assertFalse(Session.useVideoLayer("0", true));
        assertFalse(Session.useVideoLayer(" 0\n", true));
        assertTrue(Session.useVideoLayer("1", false));
        assertTrue(Session.useVideoLayer(" 1 ", false));
    }

    @Test
    public void otherChipsNeverHaveTheVideoLayer() {
        for (int sdk : new int[] {19, 21, 28, 34}) {
            assertFalse(HiVoVideoPipeline.available(sdk, "amlogic", "t962", false));
            assertFalse(HiVoVideoPipeline.available(sdk, "mt5596", "mt5596", false));
            // 海思手机芯片：名字像，但没有 /proc/msp
            assertFalse(HiVoVideoPipeline.available(sdk, "hi3660", "hi3660", false));
        }
    }

    @Test
    public void hiSiliconTvsHaveTheVideoLayer() {
        assertTrue(HiVoVideoPipeline.available(21, "hi3751", "bigfish", true));
        // 5.0+ 有 /proc/msp 就够，属性写成别的也行
        assertTrue(HiVoVideoPipeline.available(28, "bigfish", "", true));
        assertTrue(HiVoVideoPipeline.available(19, " Hi3751 ", null, true));
        assertTrue(HiVoVideoPipeline.available(19, "bigfish", "hisilicon", true));
        assertFalse(HiVoVideoPipeline.available(19, "bigfish", null, true));
    }

    /** 真的新建一个连接：没有 /proc/msp 的机器（跑测试的电脑就是）从一开始就报兼容播放。 */
    @Test
    public void sessionOnOtherChipsStartsWithMediaCodec() {
        assertFalse(HiVoVideoPipeline.availableOnThisDevice());
        assertEquals("codec", pipelineOf(new Session(new LoopbackSocket())));
        assertEquals("vo", pipelineOf(new Session(new LoopbackSocket(), true)));
    }

    private static String pipelineOf(Session s) {
        return s.hiVo != null ? "vo" : "codec";
    }

    private static final class LoopbackSocket extends Socket {
        @Override public java.net.InetAddress getInetAddress() {
            return java.net.InetAddress.getLoopbackAddress();
        }
    }
}
