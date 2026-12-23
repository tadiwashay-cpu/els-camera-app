package com.elscamera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.elscamera.app.ElsMotionPhotoFile;
import com.elscamera.engine.ElsBitrate;
import com.elscamera.engine.ElsToneTrack;

import org.junit.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** The bitrate for each phone, the light engine's two-sided smoothing, and motion photo files. */
public class ElsFinishExtrasTest {
    private static final long GB = 1000000000L;

    @Test
    public void bitrateFollowsThePhone() {
        assertTrue(ElsBitrate.isRedmi12C("earth", "22120RN86G"));
        assertTrue(!ElsBitrate.isRedmi12C("bonito", "Pixel 3a XL"));
        assertEquals(70000000L, ElsBitrate.defaultFor(1920, 1440, 30, 168000000L, 3 * GB, true));
        assertEquals(70000000L, ElsBitrate.defaultFor(2560, 1440, 30, 168000000L, 3 * GB, true));
        // another phone with little memory gets less, one with plenty the same or more
        long small = ElsBitrate.defaultFor(1920, 1440, 30, 168000000L, 3 * GB, false);
        long big = ElsBitrate.defaultFor(1920, 1440, 30, 300000000L, 8 * GB, false);
        assertTrue(small >= 40000000L && small < 70000000L);
        assertTrue(big >= 70000000L && big <= 100000000L);
        // never above the cap or the encoder
        assertEquals(100000000L, ElsBitrate.defaultFor(3840, 2160, 60, Long.MAX_VALUE, 12 * GB, false));
        assertTrue(ElsBitrate.defaultFor(1920, 1080, 30, 20000000L, 2 * GB, false) <= 20000000L);
    }

    @Test
    public void finishedVideosAreChecked() {
        // 60 Mbps for 17 s; nothing to go by; a nonsense length
        assertEquals(60000000, ElsBitrate.averageBitrate(127500000L, 17000000L), 1000);
        assertEquals(0, ElsBitrate.averageBitrate(-1, 17000000L));
        assertEquals(0, ElsBitrate.averageBitrate(127500000L, 0));
        // the last frame's length may be missing, but not seconds of the video
        assertTrue(ElsBitrate.isWhole(16960000L, 17000000L));
        assertTrue(!ElsBitrate.isWhole(12000000L, 17000000L));
        assertTrue(ElsBitrate.isWhole(595000000L, 600000000L));
        assertTrue(!ElsBitrate.isWhole(500000000L, 600000000L));
        assertTrue(!ElsBitrate.isWhole(-1, 0));
        assertTrue(ElsBitrate.isWhole(5000000L, 0));
    }

    @Test
    public void toneMovesBeforeTheChangeAndEndsRight() {
        ElsToneTrack track = new ElsToneTrack(true, true);
        int w = 64, h = 36, n = 120;
        byte[] dark = new byte[w * h], bright = new byte[w * h];
        for(int i = 0; i < w * h; i++) {
            dark[i] = (byte)(20 + i % 40);
            bright[i] = (byte)(110 + i % 140);
        }
        for(int i = 0; i < n; i++)
            track.add(i < n / 2 ? dark : bright, w, h);
        track.finish(30);
        float start = track.get(0)[1], before = track.get(n / 2 - 5)[1], after = track.get(n / 2 + 5)[1], end = track.get(n - 1)[1];
        assertTrue("dark is lifted more: " + start + " " + end, start < end - 0.1f);
        assertTrue(before > start && before < after && after < end); // under way before the change
        for(int i = 1; i < n; i++)
            assertTrue("no jumps", Math.abs(track.get(i)[1] - track.get(i - 1)[1]) < 0.04f);
        assertTrue(track.getGrid(n - 1) != null && track.getGrid(n + 100) != null);
    }

    private static byte[] join(byte[]... parts) {
        int n = 0;
        for(byte[] p : parts)
            n += p.length;
        byte[] out = new byte[n];
        n = 0;
        for(byte[] p : parts) {
            System.arraycopy(p, 0, out, n, p.length);
            n += p.length;
        }
        return out;
    }

    private static byte[] block(int marker, String text) {
        byte[] t = text.getBytes(StandardCharsets.ISO_8859_1);
        return join(new byte[]{(byte)0xFF, (byte)marker, (byte)((t.length + 2) >> 8), (byte)(t.length + 2)}, t);
    }

    @Test
    public void motionPhotoKeepsThePhoto() throws IOException {
        byte[] start = {(byte)0xFF, (byte)0xD8};
        byte[] exif = block(0xE1, "Exif\0\0something");
        byte[] picture = join(block(0xDB, "tables"), new byte[]{1, 2, 3, (byte)0xFF, (byte)0xD9});
        byte[] out = ElsMotionPhotoFile.jpegPart(join(start, exif, picture), 123456, 1500000);
        // Exif first, then the new block, then the picture as it was
        assertArrayEquals(join(start, exif), Arrays.copyOf(out, 2 + exif.length));
        assertArrayEquals(picture, Arrays.copyOfRange(out, out.length - picture.length, out.length));
        String text = new String(out, StandardCharsets.UTF_8);
        assertTrue(text.contains("GCamera:MotionPhoto=\"1\""));
        assertTrue(text.contains("Item:Semantic=\"MotionPhoto\" Item:Length=\"123456\""));
        int at = 2 + exif.length;
        int length = ((out[at + 2] & 0xFF) << 8) | (out[at + 3] & 0xFF);
        assertEquals(out.length - picture.length, at + 2 + length);

        // done twice: only the new block is left
        byte[] plainXmp = block(0xE1, "http://ns.adobe.com/xap/1.0/\0<x/>");
        assertArrayEquals(out, ElsMotionPhotoFile.jpegPart(join(start, exif, plainXmp, picture), 123456, 1500000));
        // Ultra HDR has its own directory: left alone
        try {
            ElsMotionPhotoFile.jpegPart(join(start, block(0xE1, "http://ns.adobe.com/xap/1.0/\0 hdrgm:Version"), picture), 1, 1);
            fail();
        }
        catch(IOException expected) {
            // right
        }
        try {
            ElsMotionPhotoFile.jpegPart(new byte[]{1, 2, 3, 4, 5}, 1, 1);
            fail();
        }
        catch(IOException expected) {
            // right
        }
    }
}
