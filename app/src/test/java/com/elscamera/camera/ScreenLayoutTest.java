package com.elscamera.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class ScreenLayoutTest {
    @Test
    public void likeTheMockups() {
        ScreenLayout main = ScreenLayout.of(390, 844, 1, 0.75);
        assertArrayEquals(new int[]{0, 64, 390, 584}, main.preview);
        assertArrayEquals(new int[]{0, 584, 390, 636}, main.modes);
        assertEquals(78, main.shutter[2] - main.shutter[0]);
        assertEquals(36, main.gallery[0]);
        assertEquals(390 - 36, main.flip[2]);
        ScreenLayout small = ScreenLayout.of(360, 640, 1, 0.75);
        assertArrayEquals(new int[]{15, 56, 345, 496}, small.preview);
        assertEquals(496, small.modes[1]);
        ScreenLayout tablet = ScreenLayout.of(600, 1000, 1, 0.75);
        assertEquals(64, tablet.preview[1]);
        assertTrue(tablet.preview[3] - tablet.preview[1] >= 736);
        assertEquals(300 - 39 - 120 - 52, tablet.gallery[0]);
    }

    /** On any screen: the preview keeps its shape and stays on the screen, and the buttons don't
     *  touch each other or leave the screen. */
    @Test
    public void everyScreen() {
        int[][] screens = {{720, 1540}, {720, 1280}, {1080, 2340}, {1080, 1920}, {1080, 2520}, {1200, 1920}, {1200, 2000},
                {1920, 1200}, {2000, 1200}, {1080, 1080}, {1536, 2048}, {2048, 1536}, {1768, 2208}, {480, 800}, {1080, 1300}, {2340, 1080}};
        for(int[] s : screens) {
            for(double aspect : new double[]{0.75, 0.5625, 3072 / 4080.0, 4 / 3.0, 16 / 9.0, 1.0}) {
                for(float dp : new float[]{1.5f, 2f, 2.75f}) {
                    if( Math.min(s[0], s[1]) / dp < 320 )
                        continue; // Android phones are at least 320 dp wide
                    ScreenLayout l = ScreenLayout.of(s[0], s[1], dp, aspect);
                    String at = s[0] + "x" + s[1] + " dp " + dp + " aspect " + aspect;
                    inside(at, l.preview, s);
                    double shape = (l.preview[2] - l.preview[0]) / (double)(l.preview[3] - l.preview[1]);
                    assertEquals(at, 1.0, shape / aspect, 0.02);
                    assertTrue(at, l.preview[2] - l.preview[0] >= 90 * dp);
                    int[][] buttons = {l.gallery, l.shutter, l.flip};
                    for(int i = 0; i < 3; i++) {
                        inside(at, buttons[i], s);
                        assertTrue(at, buttons[i][2] - buttons[i][0] >= 40 * dp);
                        assertTrue(at, apart(buttons[i], l.modes));
                        for(int j = 0; j < i; j++)
                            assertTrue(at, apart(buttons[i], buttons[j]));
                    }
                }
            }
        }
    }

    private static void inside(String at, int[] r, int[] s) {
        assertTrue(at + " " + java.util.Arrays.toString(r), r[0] >= 0 && r[1] >= 0 && r[2] <= s[0] && r[3] <= s[1] && r[0] < r[2] && r[1] < r[3]);
    }

    private static boolean apart(int[] a, int[] b) {
        return a[2] <= b[0] || b[2] <= a[0] || a[3] <= b[1] || b[3] <= a[1];
    }
}
