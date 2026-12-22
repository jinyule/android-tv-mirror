package com.jinyule.mirror.sender.vd;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

public class PcmFramingTest {
    @Test
    public void blockSizeMatchesAudioPipeline() {
        assertEquals(1920, PcmFraming.BLOCK_BYTES);
    }

    @Test
    public void roundTripSeveralFrames() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] a = new byte[PcmFraming.BLOCK_BYTES];
        Arrays.fill(a, (byte) 7);
        byte[] b = {1, 2, 3, 4};
        PcmFraming.write(out, a, a.length, 123_456_789_012L);
        PcmFraming.write(out, b, b.length, -5);
        InputStream in = new ByteArrayInputStream(out.toByteArray());
        PcmFraming.Frame f1 = PcmFraming.read(in);
        assertArrayEquals(a, f1.pcm);
        assertEquals(123_456_789_012L, f1.ptsUs);
        PcmFraming.Frame f2 = PcmFraming.read(in);
        assertArrayEquals(b, f2.pcm);
        assertEquals(-5, f2.ptsUs);
        assertNull(PcmFraming.read(in)); // 帧边界上的 EOF = 正常结束
    }

    @Test
    public void readsAcrossShortReads() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] a = new byte[100];
        for (int i = 0; i < a.length; i++) a[i] = (byte) i;
        PcmFraming.write(out, a, a.length, 42);
        // 每次只给 3 个字节（管道可能这样）
        InputStream trickle = new FilterInputStream(new ByteArrayInputStream(out.toByteArray())) {
            @Override
            public int read(byte[] buf, int off, int len) throws IOException {
                return super.read(buf, off, Math.min(3, len));
            }
        };
        PcmFraming.Frame f = PcmFraming.read(trickle);
        assertArrayEquals(a, f.pcm);
        assertEquals(42, f.ptsUs);
    }

    @Test
    public void truncatedFrameThrows() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        PcmFraming.write(out, new byte[10], 10, 1);
        byte[] all = out.toByteArray();
        try {
            PcmFraming.read(new ByteArrayInputStream(Arrays.copyOf(all, all.length - 1)));
            fail();
        } catch (EOFException expected) {
        }
        try {
            PcmFraming.read(new ByteArrayInputStream(Arrays.copyOf(all, 5)));
            fail();
        } catch (EOFException expected) {
        }
    }

    @Test
    public void badLengthThrows() {
        byte[] h = new byte[PcmFraming.HEADER_BYTES];
        PcmFraming.putInt(h, 0, PcmFraming.MAX_FRAME_BYTES + 1);
        try {
            PcmFraming.read(new ByteArrayInputStream(h));
            fail();
        } catch (IOException expected) {
        }
        PcmFraming.putInt(h, 0, -1);
        try {
            PcmFraming.read(new ByteArrayInputStream(h));
            fail();
        } catch (IOException expected) {
        }
        try {
            PcmFraming.write(new ByteArrayOutputStream(), new byte[4], 5, 0);
            fail();
        } catch (IOException expected) {
        }
    }

    @Test
    public void longEncodingIsBigEndian() {
        byte[] b = new byte[8];
        PcmFraming.putLong(b, 0, 0x0102030405060708L);
        assertArrayEquals(new byte[] {1, 2, 3, 4, 5, 6, 7, 8}, b);
        assertEquals(0x0102030405060708L, PcmFraming.getLong(b, 0));
        PcmFraming.putLong(b, 0, -1L);
        assertEquals(-1L, PcmFraming.getLong(b, 0));
    }
}
