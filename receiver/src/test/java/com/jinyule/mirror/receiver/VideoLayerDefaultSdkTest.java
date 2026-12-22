package com.jinyule.mirror.receiver;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.net.InetAddress;
import java.net.Socket;

/** 真正建会话时：没有海思视频层的机器（跑测试的电脑就是），不管系统新旧，从一开始就走 MediaCodec。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21})
public class VideoLayerDefaultSdkTest {

    @Test
    public void sessionWithoutVideoLayerStartsWithMediaCodec() {
        Session s = new Session(new Socket() {
            @Override
            public InetAddress getInetAddress() {
                return InetAddress.getLoopbackAddress();
            }

            @Override
            public int getPort() {
                return 5555;
            }
        });
        assertFalse(HiVoVideoPipeline.availableOnThisDevice());
        assertNull(s.hiVo);
        assertFalse(s.video instanceof HiVoVideoPipeline);
    }
}
