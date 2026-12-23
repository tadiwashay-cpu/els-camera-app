package com.elscamera.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class TurnZoomTest {
    @Test
    public void picturesAreUpright() {
        // a normal phone: back camera at 90, front at 270
        assertEquals(90, Turn.picture(90, 0, false));
        assertEquals(180, Turn.picture(90, 90, false)); // on its right side
        assertEquals(0, Turn.picture(90, 270, false)); // on its left side: as the sensor lies
        assertEquals(270, Turn.picture(270, 0, true));
        assertEquals(180, Turn.picture(270, 90, true));
        assertEquals(0, Turn.picture(270, 270, true));
        assertEquals(6, Turn.exif(90));
        assertEquals(3, Turn.exif(180));
        assertEquals(8, Turn.exif(270));
        assertEquals(1, Turn.exif(360));
    }

    @Test
    public void previewFollowsTheScreen() {
        assertEquals(90, Turn.preview(90, 0, false));
        assertEquals(0, Turn.preview(90, 90, false));
        // a tablet that is naturally on its side, held upright
        assertEquals(270, Turn.preview(0, 90, false));
        assertTrue(Turn.sideways(270));
        assertEquals(90, Turn.preview(0, 90, true));
    }

    @Test
    public void snapping() {
        assertEquals(0, Turn.snap(-1, 0)); // lying flat
        assertEquals(0, Turn.snap(50, 0)); // just past the diagonal: not yet
        assertEquals(90, Turn.snap(60, 0));
        assertEquals(90, Turn.snap(40, 90));
        assertEquals(0, Turn.snap(20, 90));
        assertEquals(270, Turn.snap(290, 0));
        assertEquals(0, Turn.snap(350, 0));
        assertEquals(0, Turn.snap(350, 270));
        assertEquals(180, Turn.snap(180, 0));
    }

    @Test
    public void icons() {
        assertEquals(0, Turn.icons(0, 0));
        assertEquals(-90, Turn.icons(90, 0)); // phone turned clockwise: icons the other way
        assertEquals(90, Turn.icons(270, 0));
        assertEquals(0, Turn.icons(270, 90)); // the screen has turned with it
    }

    /** Turning a point of the sensor's picture onto the screen and touching it there gives the
     *  point back. */
    @Test
    public void touches() {
        float u = 0.2f, v = 0.7f;
        for(int turn = 0; turn < 360; turn += 90) {
            for(int front = 0; front < 2; front++) {
                float x = u, y = v;
                for(int i = 0; i < turn / 90; i++) { // a quarter turn clockwise: the top goes right
                    float t = x;
                    x = 1 - y;
                    y = t;
                }
                if( front == 1 )
                    x = 1 - x; // the mirror
                assertArrayEquals("turn " + turn, new float[]{u, v}, Turn.toSensor(x, y, turn, front == 1), 1e-5f);
            }
        }
    }

    @Test
    public void crops() {
        assertArrayEquals(new int[]{0, 0, 4080, 3072}, Zoom.crop(4080, 3072, 1.0f));
        assertArrayEquals(new int[]{1020, 768, 3060, 2304}, Zoom.crop(4080, 3072, 2.0f));
        assertArrayEquals(new int[]{0, 0, 4080, 3072}, Zoom.crop(4080, 3072, 0.6f)); // never outside
        // 16:9 video uses the middle of a 4:3 sensor
        assertArrayEquals(new int[]{0, 375, 4000, 2625}, Zoom.shown(new int[]{0, 0, 4000, 3000}, 16 / 9.0));
        // and 4:3 the middle of a wide one
        assertArrayEquals(new int[]{500, 0, 3500, 2250}, Zoom.shown(new int[]{0, 0, 4000, 2250}, 4 / 3.0));
    }

    @Test
    public void areasStayInThePicture() {
        int[] shown = {0, 375, 4000, 2625};
        assertArrayEquals(new int[]{1888, 1388, 2113, 1613}, Zoom.area(shown, 0.5f, 0.5f, 0.1f));
        assertArrayEquals(new int[]{0, 375, 225, 600}, Zoom.area(shown, 0f, 0f, 0.1f));
        assertArrayEquals(new int[]{3775, 2400, 4000, 2625}, Zoom.area(shown, 1f, 1.5f, 0.1f));
    }

    @Test
    public void zoomButtons() {
        assertEquals("[1.0, 2.0]", Zoom.buttons(1, 8).toString());
        assertEquals("[0.6, 1.0, 2.0]", Zoom.buttons(0.6f, 8).toString());
        assertEquals("[1.0]", Zoom.buttons(1, 1).toString());
        assertEquals("1\u00d7", Zoom.label(1.0f));
        assertEquals("1.5\u00d7", Zoom.label(1.52f));
        assertEquals(".6\u00d7", Zoom.label(0.6f));
        assertEquals("2\u00d7", Zoom.label(1.98f));
        assertEquals(1, Zoom.chosen(Zoom.buttons(0.6f, 8), 1.4f));
        assertEquals(0, Zoom.chosen(Zoom.buttons(0.6f, 8), 0.7f));
        assertEquals(10f, Zoom.limit(30, 1, 40), 0);
        assertEquals(4f, Zoom.limit(30, 1, 4), 0);
        assertEquals(1f, Zoom.limit(0.2f, 1, 4), 0);
    }

    @Test
    public void exposure() {
        float third = 1 / 3f;
        assertEquals(6, Zoom.exposure(1, -12, 12, third));
        assertEquals(-3, Zoom.exposure(-0.5f, -12, 12, third));
        assertEquals(4, Zoom.exposure(1, -4, 4, third));
        assertEquals(0, Zoom.exposure(1, 0, 0, third));
    }
}
