package com.elscamera.camera;

import java.util.Collection;
import java.util.Locale;

/** How one recording is stabilized: while filming, afterwards, or not at all, and what the
 *  camera has to deliver for that. No Android classes. */
public final class Plan {
    public enum Way { OFF, LIVE, AFTER }

    /** The crop for stabilizing afterwards. */
    public static final double AFTER_CROP = 1.15;
    /** A larger camera picture is the margin for the corrections: less than this isn't worth its
     *  cost, more than MOST_EXTRA only costs. (2560x1440 for 1080p is 1.33.) */
    private static final double LEAST_EXTRA = 1.2, MOST_EXTRA = 1.55;
    private static final int MOST_WIDTH = 2560;
    /** No camera reports 30 exactly. */
    private static final double FULL_RATE = 29.0;

    public final Way way;
    /** What the camera writes: the recording's size, or more. */
    public final Dim capture;
    /** How much smaller the finished view is than the camera's picture. */
    public final double crop;
    /** The lens's focal length divided by the width of the picture. */
    public final double focal;
    /** 0 to 10. */
    public final int sharpness;

    /** What else to do when finishing: any of these joined, or empty. */
    public final String extra;
    public static final String SLOW = "slow", LAPSE = "lapse", GIMBAL = "gimbal";
    /** The gimbal style needs more room for its corrections. */
    public static final double GIMBAL_CROP = 1.33;

    public Plan(Way way, Dim capture, double crop, double focal, int sharpness) {
        this(way, capture, crop, focal, sharpness, "");
    }

    public Plan(Way way, Dim capture, double crop, double focal, int sharpness, String extra) {
        this.extra = extra;
        this.way = way;
        this.capture = capture;
        this.crop = crop;
        this.focal = focal;
        this.sharpness = sharpness;
    }

    /** The same recording, stabilized afterwards: when doing it live didn't work out. */
    public Plan afterInstead(Dim size) {
        return new Plan(Way.AFTER, size, extra.contains(GIMBAL) ? GIMBAL_CROP : AFTER_CROP, focal, sharpness, extra);
    }

    /** Finished afterwards in a special way. @param steady Whether to stabilize it too. */
    public static Plan special(Dim size, boolean steady, double focal, int sharpness, String extra) {
        return new Plan(Way.AFTER, size, !steady ? 1.0 : extra.contains(GIMBAL) ? GIMBAL_CROP : AFTER_CROP, focal, sharpness, extra);
    }

    /** What a phone can do, for choose(). */
    public static class Phone {
        /** Memory for stored frames, and what a pixel takes. */
        public long frameMemory;
        public double bytesPerPixel = 1.5;
        public boolean weak;
        /** Learned: camera pictures from this many pixels on were too much. */
        public long slowCapturePixels = Long.MAX_VALUE;
        /** The frames needed at once: looking ahead, and on their way through the measuring. */
        public int frames;
        /** The fewest it works with at all. */
        public int leastFrames = 4;
    }

    /**
     * @param on      ELS is switched on.
     * @param after   The user or the phone check wants this size done afterwards.
     * @param offered Camera sizes that reach the full frame rate (see fullRate()).
     * @param cropBig,cropSame The crop with a larger camera picture and with one of the same size.
     */
    public static Plan choose(boolean on, boolean after, Dim size, Collection<Dim> offered, Phone phone, double cropBig, double cropSame, double focal, int sharpness) {
        if( !on )
            return new Plan(Way.OFF, size, 1.0, focal, sharpness);
        if( after || !fits(size, phone, phone.leastFrames) )
            return new Plan(Way.AFTER, size, AFTER_CROP, focal, sharpness);
        Dim best = null;
        for(Dim d : offered) {
            double extra = d.width / (double)size.width;
            if( phone.weak || !Sizes.sameShape(d.ratio(), size.ratio()) || extra < LEAST_EXTRA || extra > MOST_EXTRA || d.width > MOST_WIDTH )
                continue;
            if( d.pixels() < phone.slowCapturePixels && fits(d, phone, phone.frames) && (best == null || d.pixels() > best.pixels()) )
                best = d;
        }
        return best != null ? new Plan(Way.LIVE, best, cropBig, focal, sharpness) : new Plan(Way.LIVE, size, cropSame, focal, sharpness);
    }

    private static boolean fits(Dim d, Phone phone, int frames) {
        return d.pixels() * phone.bytesPerPixel * frames <= phone.frameMemory;
    }

    public static boolean fullRate(double fps) {
        return fps >= FULL_RATE;
    }

    /** The focal length as a share of the picture's width.
     *  @param focalMm The lens's.
     *  @param sensorMm The width of the sensor's active area.
     *  @param ratio   The picture's width divided by its height.
     *  @return NaN if the camera doesn't say. */
    public static double focal(float focalMm, double sensorMm, int sensorWidth, int sensorHeight, float zoom, double ratio) {
        if( !(focalMm > 0) || !(sensorMm > 0) || sensorWidth <= 0 || sensorHeight <= 0 || !(zoom > 0) )
            return Double.NaN;
        // a 4:3 picture from a wide sensor only uses its middle
        double used = Math.min(1.0, sensorHeight * ratio / sensorWidth);
        return focalMm / (sensorMm * used / zoom);
    }

    /** For the journal of a recording, so a video that was cut off is still finished. */
    public String note() {
        return String.format(Locale.US, "%s|%.4f|%.4f|%d|%s", way, focal, crop, sharpness, extra);
    }

    /** Null if there is none, or it wasn't to be finished afterwards. */
    public static Plan fromNote(String note) {
        String[] p = note == null ? new String[0] : note.split("\\|");
        if( p.length < 4 || !p[0].equals(Way.AFTER.name()) )
            return null;
        try {
            return new Plan(Way.AFTER, null, Double.parseDouble(p[2]), Double.parseDouble(p[1]), Integer.parseInt(p[3]), p.length > 4 ? p[4] : "");
        }
        catch(NumberFormatException e) {
            return null;
        }
    }

    @Override
    public String toString() {
        return String.format(Locale.US, "ELS %s, camera writes %s, crop %.2f, focal %.3f, sharpness %d%s", way, capture, crop, focal, sharpness, extra.isEmpty() ? "" : ", " + extra);
    }
}
