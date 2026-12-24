package com.elscamera.camera;

import android.media.Image;

import java.nio.ByteBuffer;

/** The parts of night photos that need the camera: how to expose, and copying the pictures. */
final class NightLight {
    /** Longer than this a hand shakes too much. */
    private static final long LONGEST_NS = 100000000L;
    /** Exposure times gain from which it counts as dark, as ISO 300 at 1/30 s. */
    private static final double DARK = 10.0;
    private static final double MORE = 2.5;

    private NightLight() {
    }

    /** {nanoseconds, ISO} for each picture: in the dark more light in all than the preview has,
     *  from a longer exposure first, as gain only adds noise. */
    static long[] exposure(long previewNs, int previewIso, long timeMin, long timeMax, int isoMin, int isoMax) {
        double light = previewNs / 1.0e9 * previewIso, wanted = light >= DARK ? light * MORE : light;
        long most = Math.min(LONGEST_NS, timeMax);
        // where there is enough light, a time short enough to stay sharp
        long time = (long)Math.min(most, Math.max(wanted / Math.max(1, isoMin * 4) * 1.0e9, Math.min(previewNs, most)));
        double iso = wanted / (time / 1.0e9);
        if( iso < isoMin ) {
            iso = isoMin;
            time = (long)(wanted / isoMin * 1.0e9);
        }
        return new long[]{Math.max(timeMin, Math.min(most, time)), Math.round(Math.min(isoMax, iso))};
    }

    static NightMerge.Frame copy(Image image) {
        int w = image.getWidth(), h = image.getHeight();
        Image.Plane[] p = image.getPlanes();
        byte[] y = new byte[w * h], vu = new byte[w * h / 2];
        ByteBuffer b = p[0].getBuffer();
        int stride = p[0].getRowStride();
        for(int row = 0; row < h; row++) {
            b.position(row * stride);
            b.get(y, row * w, w);
        }
        for(int i = 0; i < 2; i++) {
            Image.Plane c = p[2 - i]; // V first
            ByteBuffer d = c.getBuffer();
            int rs = c.getRowStride(), ps = c.getPixelStride();
            byte[] line = new byte[(w / 2 - 1) * ps + 1];
            for(int row = 0; row < h / 2; row++) {
                d.position(row * rs);
                d.get(line, 0, line.length);
                for(int x = 0; x < w / 2; x++)
                    vu[row * w + 2 * x + i] = line[x * ps];
            }
        }
        return new NightMerge.Frame(y, vu);
    }
}
