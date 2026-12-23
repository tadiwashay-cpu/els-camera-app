package com.elscamera.camera;

import java.util.Locale;

/** Settings the user has taken over from the camera; null (or 0 for white) leaves them to it.
 *  Exposure time and ISO only come together: a camera sets both itself or neither. Also where
 *  the sliders' positions, 0 to 1, lead. No Android classes. */
public final class Manual {
    public static final Manual AUTO = new Manual(null, null, null, 0);
    private static final int[] ISO = {50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800};
    /** One over this many seconds; negative for whole seconds. */
    private static final double[] SPEEDS = {8000, 6400, 5000, 4000, 3200, 2500, 2000, 1600, 1250, 1000, 800, 640, 500, 400, 320, 250, 200, 160, 125, 100, 80, 60, 50, 40, 30,
            25, 20, 15, 13, 10, 8, 6, 5, 4, 3, 2.5, 2, 1.6, 1.3, 1, 1 / 1.3, 1 / 1.6, 0.5, 1 / 2.5, 1 / 3.0, 0.25};

    public final Integer iso;
    public final Long exposureNs;
    /** One over the distance in metres; 0 is far away. */
    public final Float focus;
    /** 0: automatic; else CaptureRequest.CONTROL_AWB_MODE. */
    public final int white;

    private Manual(Integer iso, Long exposureNs, Float focus, int white) {
        this.iso = iso;
        this.exposureNs = exposureNs;
        this.focus = focus;
        this.white = white;
    }

    public Manual exposed(int iso, long exposureNs) {
        return new Manual(iso, exposureNs, focus, white);
    }

    public Manual autoExposed() {
        return new Manual(null, null, focus, white);
    }

    public Manual focused(Float focus) {
        return new Manual(iso, exposureNs, focus, white);
    }

    public Manual whited(int white) {
        return new Manual(iso, exposureNs, focus, white);
    }

    public boolean isExposed() {
        return iso != null && exposureNs != null;
    }

    public boolean isAuto() {
        return !isExposed() && focus == null && white == 0;
    }

    /** The ISO values a camera has, in steps of a third. */
    public static int[] isos(int least, int most) {
        int n = 0;
        for(int v : ISO)
            n += v >= least && v <= most ? 1 : 0;
        if( n == 0 )
            return new int[]{least};
        int[] list = new int[n];
        n = 0;
        for(int v : ISO) {
            if( v >= least && v <= most )
                list[n++] = v;
        }
        return list;
    }

    /** The exposure times a camera has, short to long, in steps of a third. */
    public static long[] times(long least, long most) {
        int n = 0;
        for(double v : SPEEDS)
            n += in(ns(v), least, most) ? 1 : 0;
        if( n == 0 )
            return new long[]{most};
        long[] list = new long[n];
        n = 0;
        for(double v : SPEEDS) {
            if( in(ns(v), least, most) )
                list[n++] = ns(v);
        }
        return list;
    }

    private static boolean in(long v, long least, long most) {
        return v >= least && v <= most + 1000; // 1/30 s against a limit of 33.33 ms
    }

    private static long ns(double speed) {
        return Math.round(1.0e9 / speed);
    }

    /** Which one a place on the slider means. */
    public static int index(double place, int count) {
        return (int)Math.max(0, Math.min(count - 1, Math.round(place * (count - 1))));
    }

    public static int nearest(int[] list, int v) {
        int best = 0;
        for(int i = 1; i < list.length; i++) {
            if( Math.abs(Math.log(list[i] / (double)Math.max(1, v))) < Math.abs(Math.log(list[best] / (double)Math.max(1, v))) )
                best = i;
        }
        return best;
    }

    public static int nearest(long[] list, long v) {
        int best = 0;
        for(int i = 1; i < list.length; i++) {
            if( Math.abs(Math.log(list[i] / (double)Math.max(1, v))) < Math.abs(Math.log(list[best] / (double)Math.max(1, v))) )
                best = i;
        }
        return best;
    }

    /** "1/60" or "2 s". */
    public static String timeLabel(long ns) {
        double s = ns / 1.0e9;
        if( s >= 0.35 )
            return trim(s) + " s";
        return "1/" + Math.round(1 / s);
    }

    /** "0.5 m", or an infinity sign. */
    public static String focusLabel(float dioptres) {
        if( dioptres < 0.05f )
            return "\u221e";
        double m = 1 / dioptres;
        return m < 1 ? Math.round(m * 100) + " cm" : trim(m) + " m";
    }

    private static String trim(double v) {
        String s = String.format(Locale.US, "%.1f", v);
        return s.endsWith(".0") ? s.substring(0, s.length() - 2) : s;
    }

    @Override
    public String toString() {
        return isAuto() ? "auto" : (isExposed() ? "iso " + iso + ", " + timeLabel(exposureNs) : "light auto") + ", focus " + (focus == null ? "auto" : focusLabel(focus)) + ", white " + white;
    }
}
