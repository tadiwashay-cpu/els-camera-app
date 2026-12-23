package com.elscamera.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

public class SizesTest {
    private static List<Dim> dims(String... s) {
        ArrayList<Dim> l = new ArrayList<>();
        for(String t : s)
            l.add(Dim.parse(t));
        return l;
    }

    /** Offers these sizes at 30, except those written like "2560x1440@26". */
    private static List<Dim> videos(Collection<String> failed, final String... camera) {
        return Sizes.videos(new Sizes.VideoLimits() {
            @Override
            public double cameraFps(Dim size) {
                for(String c : camera) {
                    String[] p = c.split("@");
                    if( p[0].equals(size.toString()) )
                        return p.length > 1 ? Double.parseDouble(p[1]) : 30.0;
                }
                return 0;
            }

            @Override
            public boolean encoderCan(Dim size) {
                return size.width <= 2560;
            }
        }, failed);
    }

    @Test
    public void parse() {
        assertEquals(new Dim(1920, 1080), Dim.parse("1920x1080"));
        assertNull(Dim.parse(null));
        assertNull(Dim.parse("big"));
        assertNull(Dim.parse("0x5"));
        assertNull(Dim.parse("5x"));
    }

    @Test
    public void photoIsTheWholeSensor() {
        // the Redmi 12C: 4080x3072 is not exactly 4:3
        assertEquals("4080x3072", Sizes.photo(dims("1920x1080", "4080x2296", "4080x3072", "3264x2448")).toString());
        // more pixels in another shape don't win
        assertEquals("4000x3000", Sizes.photo(dims("5000x2800", "4000x3000")).toString());
        // no 4:3 at all
        assertEquals("1920x1080", Sizes.photo(dims("1280x720", "1920x1080")).toString());
        assertNull(Sizes.photo(dims()));
        assertEquals("1920x1440", Sizes.photoUpTo(dims("4080x3072", "1920x1440", "640x480"), 3000000).toString());
    }

    @Test
    public void previewIsAsSharpAsTheScreen() {
        List<Dim> offered = dims("2560x1920", "1920x1440", "1440x1080", "1280x960", "960x720", "640x480", "1920x1080", "1280x720");
        assertEquals("960x720", Sizes.preview(offered, Sizes.FOUR_THREE, 720).toString()); // Redmi 12C's screen
        assertEquals("1440x1080", Sizes.preview(offered, Sizes.FOUR_THREE, 1440).toString()); // never over 1080
        assertEquals("1280x720", Sizes.preview(offered, Sizes.SIXTEEN_NINE, 700).toString());
        assertEquals("1440x1080", Sizes.preview(offered, 4080 / 3072.0, 1080).toString());
        // nothing of the shape: the nearest
        assertEquals("1440x1080", Sizes.preview(offered, 1.2, 1080).toString());
        assertNull(Sizes.preview(dims(), 1.2, 1080));
    }

    @Test
    public void videoSizes() {
        List<String> none = Collections.emptyList();
        String[] redmi = {"3840x2160", "2560x1440@26", "1920x1440", "1920x1080", "1440x1080", "1280x720", "640x480"};
        assertEquals("[2560x1440, 1920x1440, 1920x1080, 1280x720]", videos(none, redmi).toString());
        assertEquals("[2560x1440, 1920x1080, 1440x1080, 1280x720]", videos(Arrays.asList("1920x1440"), redmi).toString());
        assertEquals("[640x480]", videos(none, "640x480", "1920x1080@15").toString());
        List<Dim> all = videos(none, redmi);
        assertEquals("1920x1440", Sizes.pickVideo(all, null).toString());
        assertEquals("1280x720", Sizes.pickVideo(all, new Dim(1280, 720)).toString());
        assertEquals("1920x1440", Sizes.pickVideo(all, new Dim(3840, 2160)).toString()); // the other camera's size
        assertNull(Sizes.pickVideo(dims(), null));
    }

    @Test
    public void labels() {
        assertEquals("1440 \u00b7 4:3 \u00b7 30", Sizes.label(new Dim(1920, 1440), 30));
        assertEquals("1080 \u00b7 16:9 \u00b7 30", Sizes.label(new Dim(1920, 1080), 30));
        assertEquals("4K \u00b7 16:9 \u00b7 30", Sizes.label(new Dim(3840, 2160), 30));
    }

    @Test
    public void frameRates() {
        int[][] redmi = {{5, 30}, {15, 30}, {20, 20}, {30, 30}};
        assertArrayEquals(new int[]{30, 30}, Sizes.fpsRange(redmi, 30, true));
        assertArrayEquals(new int[]{15, 30}, Sizes.fpsRange(redmi, 30, false));
        assertArrayEquals(new int[]{15, 24}, Sizes.fpsRange(new int[][]{{15, 15}, {15, 24}}, 30, true));
        assertArrayEquals(new int[]{30, 30}, Sizes.fpsRange(new int[][]{{60, 60}, {30, 60}, {30, 30}}, 30, true));
        assertNull(Sizes.fpsRange(new int[0][], 30, true));
    }

    @Test
    public void darkness() {
        assertArrayEquals(new int[]{20, 20}, Sizes.darkRange(new int[][]{{10, 10}, {15, 15}, {15, 20}, {20, 20}, {5, 30}, {30, 30}}));
        assertArrayEquals(new int[]{24, 24}, Sizes.darkRange(new int[][]{{24, 24}, {30, 30}}));
        assertNull(Sizes.darkRange(new int[][]{{15, 30}, {30, 30}}));

        LowLight l = new LowLight();
        long frame = 33333333L;
        assertFalse(l.add(null, 3200, 100, 0));
        assertFalse(l.add(frame, 3200, 100, 0));
        assertFalse(l.add(frame, 100, 100, 500)); // it didn't last
        assertFalse(l.add(frame, 3200, 100, 1000));
        assertTrue(l.add(frame, 3200, 100, 1800));
        assertTrue(l.isDark());
        // the same light at 20 fps: longer, less gain. It stays
        for(int t = 2000; t < 9000; t += 50)
            assertFalse(l.add(50000000L, 2133, 100, t));
        assertFalse(l.add(10000000L, 200, 100, 9000));
        assertTrue(l.add(10000000L, 200, 100, 9800));
        assertFalse(l.isDark());
    }

    @Test
    public void names() {
        FileNames n = new FileNames();
        java.util.Date d = new java.util.Date(1000000000000L), later = new java.util.Date(1000000002000L);
        String first = n.photo(d);
        assertTrue(first, first.matches("IMG_\\d{8}_\\d{6}"));
        assertEquals(first + "_2", n.photo(d));
        assertEquals(first + "_3", n.photo(d));
        assertTrue(n.video(d).matches("VID_\\d{8}_\\d{6}"));
        assertTrue(n.photo(later).matches("IMG_\\d{8}_\\d{6}"));
    }
}
