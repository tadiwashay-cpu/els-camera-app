package com.elscamera.camera;

/** Looks at a small copy of the preview: how the brightness is spread, what is too bright, and
 *  what is sharp. No Android classes. */
public final class PictureTools {
    public static final int BINS = 64;
    /** Brightness (0-255) from which a place counts as too bright. */
    static final int TOO_BRIGHT = 242;
    /** How strongly neighbouring pixels have to differ to count as sharp. */
    static final int SHARP = 56;

    /** How many pixels there are of each brightness, as a share of the most common one. */
    public final float[] histogram = new float[BINS];
    /** Colours to draw over the picture, 0 for none. */
    public int[] marks = new int[0];
    private int[] light = new int[0];

    /** @param argb The picture, row by row. */
    public void look(int[] argb, int width, int height, boolean zebra, boolean peaking, int peakColour) {
        int n = width * height;
        if( marks.length != n ) {
            marks = new int[n];
            light = new int[n];
        }
        int[] counts = new int[BINS];
        for(int i = 0; i < n; i++) {
            int c = argb[i];
            int y = (77 * (c >> 16 & 0xff) + 150 * (c >> 8 & 0xff) + 29 * (c & 0xff)) >> 8;
            light[i] = y;
            counts[y * BINS >> 8]++;
        }
        int most = 1;
        // pure black and white would flatten everything else
        for(int i = 1; i < BINS - 1; i++)
            most = Math.max(most, counts[i]);
        for(int i = 0; i < BINS; i++)
            histogram[i] = Math.min(1.0f, counts[i] / (float)most);
        for(int y = 0; y < height; y++) {
            for(int x = 0; x < width; x++) {
                int i = y * width + x, mark = 0;
                if( peaking && x > 0 && y > 0 && x < width - 1 && y < height - 1 ) {
                    int across = Math.abs(light[i + 1] - light[i - 1]), down = Math.abs(light[i + width] - light[i - width]);
                    if( Math.max(across, down) > SHARP )
                        mark = peakColour;
                }
                if( zebra && light[i] >= TOO_BRIGHT )
                    mark = (x + y) / 3 % 2 == 0 ? 0xc0000000 : 0x60ffffff;
                marks[i] = mark;
            }
        }
    }
}
