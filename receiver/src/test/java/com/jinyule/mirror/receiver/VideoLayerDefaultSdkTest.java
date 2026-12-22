package com.jinyule.mirror.receiver;

import static org.junit.Assert.assertEquals;

import android.os.Build;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.net.InetAddress;
import java.net.Socket;

/** 真正建会话时按系统版本选管线：sdk 19 走 MediaCodec，sdk 21 走视频层（没有 setprop 时）。 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = {19, 21})
public class VideoLayerDefaultSdkTest {

    @Test
    public void sessionPicksPipelineBySdk() {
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
        boolean lollipop = Build.VERSION.SDK_INT >= 21;
        assertEquals("sdk " + Build.VERSION.SDK_INT, lollipop, s.hiVo != null);
        assertEquals("sdk " + Build.VERSION.SDK_INT, lollipop, s.video instanceof HiVoVideoPipeline);
    }
}
