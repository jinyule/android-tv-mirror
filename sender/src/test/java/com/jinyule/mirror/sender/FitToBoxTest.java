package com.jinyule.mirror.sender;

import static org.junit.Assert.assertArrayEquals;

import org.junit.Test;

public class FitToBoxTest {
    @Test
    public void portraitAndLandscapeIn1080pBox() {
        // iQOO 12：1260×2800
        assertArrayEquals(new int[] {480, 1072}, VideoPipeline.fitToBox(1260, 2800, 1920, 1080));
        assertArrayEquals(new int[] {1920, 864}, VideoPipeline.fitToBox(2800, 1260, 1920, 1080));
    }

    @Test
    public void exactMultipleOf16NotLostToRounding() {
        assertArrayEquals(new int[] {320, 720}, VideoPipeline.fitToBox(1260, 2800, 1280, 720));
    }

    @Test
    public void neverUpscale() {
        assertArrayEquals(new int[] {640, 352}, VideoPipeline.fitToBox(640, 360, 1920, 1080));
    }
}
