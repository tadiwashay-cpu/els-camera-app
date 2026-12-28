package com.elscamera.camera;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Which way was down while a video was filmed, kept until it is stabilized afterwards, so its
 *  horizon can be levelled. Written into the same file as FaceTrack's places. No Android classes. */
public final class LevelTrack {
    private static final long FAR_US = 100000;
    private final ArrayList<double[]> down = new ArrayList<>(); // {microseconds, x, y, z}

    /** @param us Since the video's first frame. @param g Unit length, in the camera's coordinates
     *            (x right, y down, z forward in the picture as it is stored). */
    public void add(long us, double[] g) {
        if( down.isEmpty() || us > down.get(down.size() - 1)[0] )
            down.add(new double[]{us, g[0], g[1], g[2]});
    }

    public int size() {
        return down.size();
    }

    public String write() {
        StringBuilder sb = new StringBuilder();
        for(double[] p : down)
            sb.append(String.format(Locale.US, "g %d %.4f %.4f %.4f\n", (long)p[0], p[1], p[2], p[3]));
        return sb.toString();
    }

    public static LevelTrack read(String text) {
        LevelTrack t = new LevelTrack();
        for(String line : text.split("\n")) {
            String[] v = line.split(" ");
            if( v.length != 5 || !v[0].equals("g") )
                continue;
            try {
                t.add(Long.parseLong(v[1]), new double[]{Double.parseDouble(v[2]), Double.parseDouble(v[3]), Double.parseDouble(v[4])});
            }
            catch(NumberFormatException ignored) {
                // half a line, if ELS was closed while writing
            }
        }
        return t;
    }

    /** For each frame the reading nearest to it, or null where there is none near.
     *  @param times Of the frames, microseconds, the first one's is the start. */
    public double[][] at(List<Long> times) {
        double[][] out = new double[times.size()][];
        int k = 0;
        for(int i = 0; i < out.length && !down.isEmpty(); i++) {
            double us = times.get(i) - times.get(0);
            while( k + 1 < down.size() && Math.abs(down.get(k + 1)[0] - us) <= Math.abs(down.get(k)[0] - us) )
                k++;
            double[] p = down.get(k);
            if( Math.abs(p[0] - us) <= FAR_US )
                out[i] = new double[]{p[1], p[2], p[3]};
        }
        return out;
    }
}
