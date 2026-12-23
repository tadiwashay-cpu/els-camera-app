package com.elscamera.camera;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/** Chooses picture, preview and video sizes from what the camera offers. No Android classes. */
public final class Sizes {
    public static final double FOUR_THREE = 4.0 / 3.0, SIXTEEN_NINE = 16.0 / 9.0;
    /** Sensors aren't exactly 4:3 (4080x3072 on the Redmi 12C). */
    private static final double SAME_SHAPE = 0.02;
    /** The largest preview every phone promises to run next to a full size photo or a video. */
    private static final int MAX_PREVIEW_SHORT = 1080;
    /** Video sizes on offer, biggest first. */
    private static final Dim[] VIDEO = {new Dim(3840, 2160), new Dim(2560, 1440), new Dim(1920, 1440),
            new Dim(1920, 1080), new Dim(1440, 1080), new Dim(1280, 720), new Dim(640, 480)};
    /** A size is only offered if the camera can fill it at this rate. (2560x1440 gives about 26
     *  on the Redmi 12C: still offered, and shown as such.) */
    private static final double LEAST_FPS = 23.5;

    private Sizes() {
    }

    public static boolean sameShape(double a, double b) {
        return Math.abs(a - b) <= SAME_SHAPE * b;
    }

    /** The largest 4:3 size (the sensor's own shape on nearly every phone), or the largest. */
    public static Dim photo(Collection<Dim> offered) {
        Dim best = largest(offered, FOUR_THREE);
        return best != null ? best : largest(offered, 0.0);
    }

    /** The largest of a shape (0: any), or null. */
    private static Dim largest(Collection<Dim> offered, double ratio) {
        Dim best = null;
        for(Dim d : offered) {
            if( (ratio == 0.0 || sameShape(d.ratio(), ratio)) && (best == null || d.pixels() > best.pixels()) )
                best = d;
        }
        return best;
    }

    /** The largest size with no more than this many pixels, preferring 4:3: for phones that
     *  refuse the full size next to the preview. */
    public static Dim photoUpTo(Collection<Dim> offered, long pixels) {
        ArrayList<Dim> small = new ArrayList<>();
        for(Dim d : offered) {
            if( d.pixels() <= pixels )
                small.add(d);
        }
        return photo(small);
    }

    /** The preview for pictures of this shape: the smallest that is as sharp as the screen, to
     *  leave the phone's power for the recording. Null if nothing is offered.
     *  @param shortSide The short side of the preview on the screen, in pixels. */
    public static Dim preview(Collection<Dim> offered, double ratio, int shortSide) {
        int want = Math.min(Math.max(shortSide, 480), MAX_PREVIEW_SHORT);
        Dim enough = null, most = null;
        for(Dim d : offered) {
            if( !sameShape(d.ratio(), ratio) || d.shortSide() > MAX_PREVIEW_SHORT || d.width < d.height )
                continue;
            if( d.shortSide() >= want && (enough == null || d.pixels() < enough.pixels()) )
                enough = d;
            if( most == null || d.pixels() > most.pixels() )
                most = d;
        }
        if( enough != null )
            return enough;
        if( most != null )
            return most;
        // no preview of this shape: the nearest shape (the picture is then cut a little differently)
        Dim near = null;
        for(Dim d : offered) {
            if( d.shortSide() > MAX_PREVIEW_SHORT || d.width < d.height )
                continue;
            if( near == null || Math.abs(d.ratio() - ratio) < Math.abs(near.ratio() - ratio) - 1e-6
                    || (Math.abs(d.ratio() - near.ratio()) < 1e-6 && d.pixels() > near.pixels()) )
                near = d;
        }
        return near;
    }

    /** What the camera and the encoder say about a video size. */
    public interface VideoLimits {
        /** Frames a second the camera can fill this size at, or 0 if it doesn't offer it. */
        double cameraFps(Dim size);

        boolean encoderCan(Dim size);
    }

    /** The video sizes to offer, biggest first. */
    public static List<Dim> videos(VideoLimits limits, Collection<String> failed) {
        ArrayList<Dim> list = new ArrayList<>();
        for(Dim d : VIDEO) {
            if( failed.contains(d.toString()) )
                continue;
            // the small ones are only for phones with nothing better
            if( d.shortSide() < 720 && !list.isEmpty() )
                continue;
            if( d.width == 1440 && (list.contains(new Dim(1920, 1440))) )
                continue; // the same shape in a better size
            if( limits.cameraFps(d) >= LEAST_FPS && limits.encoderCan(d) )
                list.add(d);
        }
        return list;
    }

    /** The user's choice if this camera has it, or the best size every tested phone can keep up
     *  with: 1920x1440, or 1080p. Null if there are none. */
    public static Dim pickVideo(List<Dim> offered, Dim wanted) {
        if( wanted != null && offered.contains(wanted) )
            return wanted;
        for(Dim d : new Dim[]{new Dim(1920, 1440), new Dim(1920, 1080), new Dim(1440, 1080), new Dim(1280, 720)}) {
            if( offered.contains(d) )
                return d;
        }
        return offered.isEmpty() ? null : offered.get(offered.size() - 1);
    }

    /** "1440 · 4:3 · 30" */
    public static String label(Dim d, int fps) {
        String size = d.shortSide() == 2160 ? "4K" : String.valueOf(d.shortSide());
        return size + " \u00b7 " + shape(d) + " \u00b7 " + fps;
    }

    private static String shape(Dim d) {
        if( sameShape(d.ratio(), FOUR_THREE) )
            return "4:3";
        if( sameShape(d.ratio(), SIXTEEN_NINE) )
            return "16:9";
        return String.format(java.util.Locale.US, "%.2f:1", d.ratio());
    }

    /** The frame rate range to ask for. {lower, upper}, or null if none are offered.
     *  @param steady Video: the same rate in all light. Otherwise the camera may slow down in
     *                the dark, for a brighter picture. */
    public static int[] fpsRange(int[][] offered, int fps, boolean steady) {
        int[] best = null;
        for(int[] r : offered) {
            if( best == null || better(r, best, fps, steady) )
                best = r;
        }
        return best;
    }

    /** The frame rate for filming in the dark: 20 to 25 a second, the longest exposure of these;
     *  null if the camera has none. */
    public static int[] darkRange(int[][] offered) {
        int[] best = null;
        for(int[] r : offered) {
            if( r[1] >= 20 && r[1] <= 25 && (best == null || better(r, best, 20, true)) )
                best = r;
        }
        return best;
    }

    private static boolean better(int[] a, int[] b, int fps, boolean steady) {
        int da = Math.abs(a[1] - fps), db = Math.abs(b[1] - fps);
        if( da != db )
            return da < db;
        // slower than 15 the preview stutters
        return steady ? a[0] > b[0] : Math.abs(a[0] - 15) < Math.abs(b[0] - 15);
    }
}
