package com.elscamera.camera;

import com.elscamera.engine.ElsTemporalNr;

import org.junit.Test;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Settings by hand, the histogram, zebras and peaking, and the wind filter. */
public class ToolsTest {
    @Test
    public void isoAndTimes() {
        int[] isos = Manual.isos(100, 7400);
        assertEquals(100, isos[0]);
        assertEquals(6400, isos[isos.length - 1]);
        long[] video = Manual.times(100000L, 1000000000L / 30);
        assertEquals("1/8000", Manual.timeLabel(video[0]));
        assertEquals("1/30", Manual.timeLabel(video[video.length - 1]));
        long[] photo = Manual.times(100000L, 4000000000L);
        assertEquals("4 s", Manual.timeLabel(photo[photo.length - 1]));
        for(int i = 1; i < photo.length; i++)
            assertTrue(photo[i] > photo[i - 1]);
        // a camera with odd limits still has something
        assertArrayEquals(new int[]{30}, Manual.isos(30, 40));
        assertArrayEquals(new long[]{7}, Manual.times(5, 7));
        assertEquals(0, Manual.index(-0.2, 5));
        assertEquals(4, Manual.index(1.3, 5));
        assertEquals(800, isos[Manual.nearest(isos, 790)]);
        assertEquals("1/60", Manual.timeLabel(photo[Manual.nearest(photo, 16700000L)]));
    }

    @Test
    public void settingsByHand() {
        assertTrue(Manual.AUTO.isAuto());
        Manual m = Manual.AUTO.exposed(400, 10000000L).focused(2.0f).whited(5);
        assertTrue(m.isExposed());
        assertEquals("50 cm", Manual.focusLabel(m.focus));
        assertEquals("\u221e", Manual.focusLabel(0.0f));
        assertEquals("2 m", Manual.focusLabel(0.5f));
        m = m.autoExposed();
        assertFalse(m.isExposed());
        assertFalse(m.isAuto());
        assertTrue(m.focused(null).whited(0).isAuto());
    }

    private static int grey(int v) {
        return 0xff000000 | v << 16 | v << 8 | v;
    }

    @Test
    public void histogramZebraPeaking() {
        int w = 40, h = 30;
        int[] p = new int[w * h];
        for(int y = 0; y < h; y++) {
            for(int x = 0; x < w; x++)
                p[y * w + x] = grey(x < 20 ? 60 : y < 15 ? 160 : 255);
        }
        PictureTools t = new PictureTools();
        t.look(p, w, h, true, true, 0xff112233);
        assertEquals(1.0f, t.histogram[60 * PictureTools.BINS / 256], 0.0f);
        assertEquals(0.5f, t.histogram[160 * PictureTools.BINS / 256], 0.01f);
        assertEquals(0, t.marks[5 * w + 5]);
        assertEquals("the edge", 0xff112233, t.marks[5 * w + 20]);
        assertTrue("too bright", t.marks[25 * w + 30] != 0);
        assertEquals("only bright", 0, t.marks[5 * w + 30]);
        t.look(p, w, h, false, false, 0);
        for(int m : t.marks)
            assertEquals(0, m);
        // a soft edge isn't sharp
        for(int i = 0; i < p.length; i++)
            p[i] = grey(i % w * 6);
        t.look(p, w, h, false, true, -1);
        for(int m : t.marks)
            assertEquals(0, m);
    }

    private static double through(double hz) {
        int rate = 48000, n = 48000;
        byte[] b = new byte[n * 4];
        for(int i = 0; i < n; i++) {
            short v = (short)(10000 * Math.sin(2 * Math.PI * hz * i / rate));
            b[4 * i] = (byte)v;
            b[4 * i + 1] = (byte)(v >> 8); // the other channel stays silent
        }
        WindFilter f = new WindFilter(rate, 2);
        byte[] part = new byte[4096];
        double most = 0;
        for(int at = 0; at + part.length <= b.length; at += part.length) {
            System.arraycopy(b, at, part, 0, part.length);
            f.apply(part, part.length / 4);
            for(int i = 0; i < part.length; i += 4) {
                assertEquals(0, part[i + 2]);
                if( at > n )
                    most = Math.max(most, Math.abs((short)((part[i] & 0xff) | part[i + 1] << 8)));
            }
        }
        return most / 10000;
    }

    @Test
    public void windIsTakenOutAndVoicesStay() {
        assertTrue("30 Hz: " + through(30), through(30) < 0.01);
        assertTrue("60 Hz: " + through(60), through(60) < 0.05);
        assertEquals(1.0, through(300), 0.05);
        assertEquals(1.0, through(3000), 0.02);
    }

    @Test
    public void darkGhostsAreNotTakenForNoise() {
        // a moving thing a little brighter than a dark room: 0.02 apart
        assertEquals(0.0f, ElsTemporalNr.patchWeight(0.02f, 0.03f), 0.01f);
        // noise there still is, once averaged over a patch
        assertTrue(ElsTemporalNr.patchWeight(0.004f, 0.03f) > 0.45f);
        // in normal light more noise is let through, as before
        assertTrue(ElsTemporalNr.patchWeight(0.012f, 0.5f) > 0.49f);
        assertEquals(0.0f, ElsTemporalNr.patchWeight(0.05f, 0.5f), 0.0f);
    }

    @Test
    public void specialPlans() {
        Dim d = new Dim(1920, 1440);
        Plan p = Plan.special(d, true, 0.8, 3, Plan.SLOW + Plan.GIMBAL);
        assertEquals(Plan.GIMBAL_CROP, p.crop, 0.0);
        Plan back = Plan.fromNote(p.note());
        assertEquals(p.extra, back.extra);
        assertEquals(Plan.AFTER_CROP, Plan.special(d, true, 0.8, 3, Plan.SLOW).crop, 0.0);
        assertEquals("", Plan.fromNote("AFTER|0.8|1.15|3").extra); // a journal from an older version
        assertEquals("", Plan.fromNote(new Plan(Plan.Way.AFTER, d, 1.15, 0.8, 3).note()).extra);
        assertNull(Plan.fromNote(new Plan(Plan.Way.OFF, d, 1, 0.8, 3).note()));
    }

    @Test
    public void darkWithAShorterExposure() {
        LowLight l = new LowLight();
        assertFalse(l.add(20000000L, 7400, 100, 0));
        assertTrue(l.add(20000000L, 7400, 100, 800));
    }
}
