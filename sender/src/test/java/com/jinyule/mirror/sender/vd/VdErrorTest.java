package com.jinyule.mirror.sender.vd;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

import java.lang.reflect.InvocationTargetException;
import java.util.HashSet;
import java.util.Set;

public class VdErrorTest {
    @Test
    public void codesAreUniqueAndRoundTrip() {
        Set<Integer> seen = new HashSet<>();
        for (VdError e : VdError.values()) {
            assertEquals(e.name(), true, seen.add(e.code));
            assertEquals(e, VdError.fromCode(e.code));
        }
        assertEquals(VdError.UNKNOWN, VdError.fromCode(12345));
    }

    @Test
    public void encodeDecodeAcrossProcessMessage() {
        String m = VdError.encode(VdError.APP_NOT_FOUND, "tv.danmaku.bili");
        assertEquals(VdError.APP_NOT_FOUND, VdError.decode(m));
        assertEquals("tv.danmaku.bili", VdError.detailOf(m));
        assertEquals(VdError.START_APP_FAILED, VdError.classify(new IllegalStateException(
                VdError.encode(VdError.START_APP_FAILED, null))));
        assertNull(VdError.decode("随便一个消息"));
        assertNull(VdError.decode(null));
        assertNull(VdError.decode("VdError#abc: x"));
        assertEquals("随便一个消息", VdError.detailOf("随便一个消息"));
    }

    @Test
    public void classifyReflectionAndSecurity() {
        assertEquals(VdError.HIDDEN_API, VdError.classify(new NoSuchMethodException("x")));
        assertEquals(VdError.HIDDEN_API, VdError.classify(new ClassNotFoundException("x")));
        assertEquals(VdError.HIDDEN_API, VdError.classify(new RuntimeException(new NoSuchFieldException("x"))));
        assertEquals(VdError.SECURITY, VdError.classify(new InvocationTargetException(new SecurityException("no"))));
        assertEquals(VdError.AUDIO_POLICY_FAILED, VdError.classify(
                new VdError.VdException(VdError.AUDIO_POLICY_FAILED, null)));
        assertEquals(VdError.UNKNOWN, VdError.classify(new IllegalStateException("plain")));
        assertEquals(VdError.UNKNOWN, VdError.classify(null));
    }

    @Test
    public void vdExceptionMessage() {
        VdError.VdException e = new VdError.VdException(VdError.MOVE_FAILED, "任务 3");
        assertEquals(VdError.MOVE_FAILED.message + "：任务 3", e.getMessage());
        assertEquals(VdError.MOVE_FAILED.message, new VdError.VdException(VdError.MOVE_FAILED, null).getMessage());
    }
}
