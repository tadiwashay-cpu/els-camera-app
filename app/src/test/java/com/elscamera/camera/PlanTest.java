package com.elscamera.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.elscamera.engine.ElsRenderer;

import org.junit.Test;

import java.util.Arrays;
import java.util.List;

public class PlanTest {
    private static final Dim HD = new Dim(1920, 1080), TALL = new Dim(1920, 1440), QHD = new Dim(2560, 1440);
    private static final List<Dim> OFFERED = Arrays.asList(new Dim(3840, 2160), QHD, new Dim(2560, 1920), TALL, HD, new Dim(1280, 720));

    private static Plan.Phone phone(long mb, boolean weak) {
        Plan.Phone p = new Plan.Phone();
        p.frameMemory = mb << 20;
        p.weak = weak;
        p.frames = 13; // Standard
        return p;
    }

    private static Plan choose(boolean on, boolean after, Dim size, Plan.Phone phone) {
        return Plan.choose(on, after, size, OFFERED, phone, 1.2, 1.1, 0.7, 3);
    }

    @Test
    public void ways() {
        assertEquals(Plan.Way.OFF, choose(false, true, HD, phone(224, false)).way);
        Plan after = choose(true, true, TALL, phone(224, false));
        assertEquals(Plan.Way.AFTER, after.way);
        assertEquals(TALL, after.capture); // filmed as it is
        assertEquals(Plan.AFTER_CROP, after.crop, 0);
    }

    @Test
    public void strongPhoneFilmsLarger() {
        Plan p = choose(true, false, HD, phone(224, false));
        assertEquals(Plan.Way.LIVE, p.way);
        assertEquals(QHD, p.capture);
        assertEquals(1.2, p.crop, 0);
        // 4:3 from a larger 4:3
        assertEquals("2560x1920", choose(true, false, TALL, phone(224, false)).capture.toString());
        // nothing larger in reach
        assertEquals(QHD, choose(true, false, QHD, phone(320, false)).capture);
    }

    @Test
    public void sameSizeWhenLargerIsTooMuch() {
        // the Redmi 12C: 72 MB
        Plan p = choose(true, false, HD, phone(72, true));
        assertEquals(Plan.Way.LIVE, p.way);
        assertEquals(HD, p.capture);
        assertEquals(1.1, p.crop, 0);
        // too little memory for the frames, though the phone is quick
        assertEquals(HD, choose(true, false, HD, phone(60, false)).capture);
        // learned from an earlier recording
        Plan.Phone slow = phone(224, false);
        slow.slowCapturePixels = QHD.pixels();
        assertEquals(HD, choose(true, false, HD, slow).capture);
        // so big that it can't be stored: afterwards
        assertEquals(Plan.Way.AFTER, choose(true, false, new Dim(3840, 2160), phone(40, false)).way);
    }

    @Test
    public void lens() {
        // the Redmi 12C's kind of lens: about 26 mm on film, so 0.72 of the picture's width
        assertEquals(0.75, Plan.focal(3.6f, 4.8, 4000, 3000, 1.0f, 4 / 3.0), 1e-6);
        assertEquals(0.75, Plan.focal(3.6f, 4.8, 4000, 3000, 1.0f, 16 / 9.0), 1e-6); // the full width too
        assertEquals(1.5, Plan.focal(3.6f, 4.8, 4000, 3000, 2.0f, 4 / 3.0), 1e-6);
        assertEquals(1.0, Plan.focal(3.6f, 4.8, 4000, 2250, 1.0f, 4 / 3.0), 1e-6); // only the middle of a wide sensor
        assertTrue(Double.isNaN(Plan.focal(0, 4.8, 4000, 3000, 1, 1.3)));
        assertTrue(Double.isNaN(Plan.focal(3.6f, 0, 4000, 3000, 1, 1.3)));
    }

    @Test
    public void notes() {
        Plan p = Plan.fromNote(choose(true, true, TALL, phone(224, false)).note());
        assertEquals(Plan.Way.AFTER, p.way);
        assertEquals(0.7, p.focal, 1e-6);
        assertEquals(1.15, p.crop, 1e-6);
        assertEquals(3, p.sharpness);
        assertNull(Plan.fromNote(choose(true, false, HD, phone(224, false)).note())); // stabilized already
        assertNull(Plan.fromNote(null)); // from build 1
        assertNull(Plan.fromNote("AFTER|x|y|z"));
        assertTrue(Double.isNaN(Plan.fromNote("AFTER|NaN|1.15|3").focal)); // the finisher uses a usual one
    }

    @Test
    public void sharpnessAfterFilming() {
        assertArrayEquals(new float[]{0, 0}, ElsRenderer.afterSharpness(2), 0);
        assertArrayEquals(new float[]{0, 0}, ElsRenderer.afterSharpness(10), 0); // the phone's own
        assertArrayEquals(new float[]{0, 0}, ElsRenderer.afterSharpness(-1), 0);
        assertArrayEquals(new float[]{0.3f, 0}, ElsRenderer.afterSharpness(0), 1e-6f);
        assertArrayEquals(new float[]{0, 0.06f}, ElsRenderer.afterSharpness(3), 1e-6f);
        assertTrue(ElsRenderer.afterSharpness(9)[1] > ElsRenderer.afterSharpness(8)[1]);
    }
}
