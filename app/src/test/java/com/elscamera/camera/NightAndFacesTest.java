package com.elscamera.camera;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Random;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/** Night photos, the 9:16 cut that follows a face, and clearer voices. */
public class NightAndFacesTest {
    private static final int W = 640, H = 480;

    private static double scene(double x, double y) {
        return 60 + 25 * Math.sin(x / 9) * Math.cos(y / 13) + 15 * Math.sin((x + 2 * y) / 31) + (((int)Math.floor(x / 40) + (int)Math.floor(y / 40)) % 2 == 0 ? 12 : 0);
    }

    /** The scene as the hand moved, with noise, and a bright thing in one place. */
    private static NightMerge.Frame frame(double dx, double dy, double noise, int thing, long seed) {
        Random r = new Random(seed);
        byte[] y = new byte[W * H], vu = new byte[W * H / 2];
        for(int j = 0; j < H; j++) {
            for(int i = 0; i < W; i++) {
                double v = scene(i + dx, j + dy);
                if( thing >= 0 && i >= thing && i < thing + 60 && j >= 200 && j < 260 )
                    v = 170;
                y[j * W + i] = (byte)Math.max(0, Math.min(255, Math.round(v + r.nextGaussian() * noise)));
            }
        }
        java.util.Arrays.fill(vu, (byte)140);
        return new NightMerge.Frame(y, vu);
    }

    private static double error(byte[] a, int l, int t, int r, int b) {
        double s = 0;
        for(int j = t; j < b; j++) {
            for(int i = l; i < r; i++) {
                double d = (a[j * W + i] & 0xff) - scene(i, j);
                s += d * d;
            }
        }
        return Math.sqrt(s / ((r - l) * (b - t)));
    }

    @Test
    public void severalPicturesBecomeACleanerOne() {
        NightMerge m = new NightMerge(W, H, frame(0, 0, 8, -1, 1));
        for(int k = 1; k < 6; k++)
            m.add(frame(3 * k, -2 * k, 8, -1, 1 + k));
        byte[] out = m.finish(false);
        double e = error(out, 40, 40, W - 40, H - 40);
        assertTrue(m.describe() + ": error " + e, e < 4.6); // 8 / sqrt(6) would be 3.3
        assertEquals("colours stay", 140, out[W * H + 100 * W + 100] & 0xff, 1);
    }

    @Test
    public void movingThingsAreNotDoubled() {
        NightMerge m = new NightMerge(W, H, frame(0, 0, 4, 100, 1));
        for(int k = 1; k < 6; k++)
            m.add(frame(0, 0, 4, 100 + 70 * k, 1 + k));
        byte[] out = m.finish(false);
        assertEquals(170, out[230 * W + 130] & 0xff, 14);
        assertTrue("no ghosts", error(out, 180, 205, 500, 255) < 5);
    }

    @Test
    public void darkPicturesGetBrighter() {
        byte[] y = new byte[W * H], vu = new byte[W * H / 2];
        for(int i = 0; i < y.length; i++)
            y[i] = (byte)(4 + i % 12);
        java.util.Arrays.fill(vu, (byte)128);
        byte[] out = new NightMerge(W, H, new NightMerge.Frame(y, vu)).finish(true);
        assertTrue("" + (out[6] & 0xff), (out[6] & 0xff) > 30);
        assertEquals("grey stays grey", 128, out[W * H + 50] & 0xff);
    }

    @Test
    public void jpegIsTurned() {
        byte[] jpeg = {(byte)0xff, (byte)0xd8, (byte)0xff, (byte)0xdb, 1, 2};
        byte[] t = NightMerge.withTurn(jpeg, 6, "2026:12:24 09:23:47");
        assertEquals(0xe1, t[3] & 0xff);
        int length = (t[4] & 0xff) << 8 | (t[5] & 0xff);
        assertArrayEquals("the rest follows", new byte[]{(byte)0xff, (byte)0xdb, 1, 2}, java.util.Arrays.copyOfRange(t, 4 + length, t.length));
        assertEquals("turn", 6, t[12 + 8 + 2 + 9]);
        assertTrue(new String(t, java.nio.charset.StandardCharsets.ISO_8859_1).contains("2026:12:24 09:23:47"));
        assertSame(NightMerge.class, NightMerge.class);
        assertArrayEquals(new byte[]{1, 2}, NightMerge.withTurn(new byte[]{1, 2}, 6, "2026:12:24 09:23:47"));
    }

    @Test
    public void nightExposure() {
        // the dark room of the logs: already at the most ISO
        long[] e = NightLight.exposure(30000000L, 7400, 100000L, 8000000000L, 100, 7400);
        assertEquals(100000000L, e[0], 1000000);
        assertEquals(5550, e[1], 60);
        // a lit room
        e = NightLight.exposure(30000000L, 700, 100000L, 8000000000L, 100, 7400);
        assertTrue(e[0] <= 100000000L && e[0] >= 30000000L);
        assertEquals(30e6 * 700 * 2.5, e[0] * (double)e[1], 30e6 * 700 * 0.05);
        // sunlight is left as it is
        e = NightLight.exposure(500000L, 100, 100000L, 8000000000L, 100, 7400);
        assertEquals(500000L, e[0], 1000);
        assertEquals(100, e[1]);
    }

    private static ArrayList<Long> times(int n) {
        ArrayList<Long> t = new ArrayList<>();
        for(int i = 0; i < n; i++)
            t.add(500000 + i * 33333L);
        return t;
    }

    private static ArrayList<Long> slow(int n) {
        ArrayList<Long> t = new ArrayList<>();
        for(int i = 0; i < n; i++)
            t.add(i * 66666L);
        return t;
    }

    @Test
    public void cutFollowsTheFaceGently() {
        assertEquals(new Dim(1920, 1080), FaceTrack.tall(1920, 1440, 90));
        assertEquals(new Dim(608, 1080), FaceTrack.tall(1920, 1080, 0));
        assertNull(FaceTrack.tall(2560, 1440, 90)); // it is 9:16 already
        FaceTrack f = new FaceTrack();
        for(int i = 0; i < 300; i++)
            f.add(i * 33333L, 0.5f, i < 150 ? 0.4f : 0.62f, 0.2f);
        FaceTrack back = FaceTrack.read(f.write() + "12 0.");
        assertEquals(300, back.size());
        int[] cut = back.follow(times(300), false, 1440, 1080, 1.0);
        assertEquals(0.4 * 1440 - 540, cut[30], 6);
        assertEquals(0.62 * 1440 - 540, cut[270], 6);
        for(int i = 1; i < cut.length; i++) {
            assertTrue(cut[i] >= 0 && cut[i] <= 360);
            assertTrue("a jump at " + i, Math.abs(cut[i] - cut[i - 1]) <= 9);
        }
        assertEquals(new Dim(1920, 1080), FaceTrack.shared(new Dim(2560, 1440)));
        assertEquals(new Dim(1920, 1080), FaceTrack.shared(new Dim(1920, 1080)));
        assertEquals(new Dim(608, 1080), FaceTrack.shared(new Dim(608, 1080))); // never enlarged
        assertEquals(cut[270], back.finished(0.5, 1.0).follow(slow(300), false, 1440, 1080, 1.0)[270], 25);
        // nobody there: the middle
        cut = new FaceTrack().follow(times(10), false, 1440, 1080, 1.15);
        assertEquals(180, cut[5]);
        // at the edge it stops
        f = new FaceTrack();
        f.add(0, 0.5f, 0.02f, 0.1f);
        assertEquals(0, f.follow(times(5), false, 1440, 1080, 1.0)[2]);
    }

    private static double[] loudness(double level, double hz) {
        int rate = 48000, n = rate;
        byte[] b = new byte[n * 2];
        for(int i = 0; i < n; i++) {
            short v = (short)(32767 * level * Math.sin(2 * Math.PI * hz * i / rate));
            b[2 * i] = (byte)v;
            b[2 * i + 1] = (byte)(v >> 8);
        }
        new VoiceFilter(rate, 1).apply(b, n);
        double s = 0, most = 0;
        for(int i = n / 2; i < n; i++) {
            double v = (short)((b[2 * i] & 0xff) | b[2 * i + 1] << 8) / 32767.0;
            s += v * v;
            most = Math.max(most, Math.abs(v));
        }
        return new double[]{Math.sqrt(2 * s / (n / 2)) / level, most};
    }

    @Test
    public void voicesAreEvenedOut() {
        double quiet = loudness(0.04, 500)[0], loud = loudness(0.6, 500)[0];
        assertTrue("quiet " + quiet, quiet > 1.4);
        assertTrue("loud " + loud, loud < 0.9);
        assertTrue("never cut off", loudness(1.0, 3000)[1] < 0.95);
        assertTrue("speech is lifted", loudness(0.04, 3000)[0] > 1.2 * quiet);
        assertTrue("rumble", loudness(0.04, 25)[0] < 0.2);
        assertTrue("the room isn't made louder", loudness(0.001, 500)[0] < 1.3);
    }
}
