package com.elscamera.camera;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** Where the biggest face was while filming, and how a narrow picture cut from the video follows
 *  it: slowly, as somebody turning a camera would. No Android classes. */
public final class FaceTrack {
    /** Without a face for this long the picture goes back to the middle. */
    private static final double FORGET_S = 2.0;
    private static final double SMOOTH_S = 0.9;

    private final ArrayList<double[]> places = new ArrayList<>(); // {microseconds, x, y, size}

    /** @param us Since the video's first frame. @param x,y 0 to 1 from the video's top left, as it is stored. */
    public void add(long us, float x, float y, float size) {
        if( !places.isEmpty() && us <= places.get(places.size() - 1)[0] )
            return;
        places.add(new double[]{us, x, y, size});
    }

    public int size() {
        return places.size();
    }

    public String write() {
        StringBuilder sb = new StringBuilder();
        for(double[] p : places)
            sb.append(String.format(Locale.US, "%d %.3f %.3f %.3f\n", (long)p[0], p[1], p[2], p[3]));
        return sb.toString();
    }

    public static FaceTrack read(String text) {
        FaceTrack t = new FaceTrack();
        for(String line : text.split("\n")) {
            String[] v = line.split(" ");
            if( v.length < 4 )
                continue;
            try {
                t.add(Long.parseLong(v[0]), Float.parseFloat(v[1]), Float.parseFloat(v[2]), Float.parseFloat(v[3]));
            }
            catch(NumberFormatException ignored) {
                // half a line, if ELS was closed while writing
            }
        }
        return t;
    }

    /** The same faces in the finished video. @param speed What it was slowed to. @param zoom How
     *  much stabilizing enlarged the picture. */
    public FaceTrack finished(double speed, double zoom) {
        FaceTrack t = new FaceTrack();
        for(double[] p : places)
            t.add(Math.round(p[0] / speed), (float)(0.5 + (p[1] - 0.5) * zoom), (float)(0.5 + (p[2] - 0.5) * zoom), (float)(p[3] * zoom));
        return t;
    }

    /** For each frame where the cut begins, in pixels from the left (or the top).
     *  @param times  Of the frames, microseconds, the first one's is the start.
     *  @param across Whether the cut moves sideways in the video as it is stored, else up and down.
     *  @param size   Of the video in that direction. @param cut Of the picture cut from it.
     *  @param zoom   How much the stabilizing enlarged the picture. */
    public int[] follow(List<Long> times, boolean across, int size, int cut, double zoom) {
        int n = times.size();
        double[] at = new double[n];
        int next = 0;
        for(int i = 0; i < n; i++) {
            double us = times.get(i) - times.get(0);
            while( next < places.size() && places.get(next)[0] <= us )
                next++;
            double[] before = next > 0 ? places.get(next - 1) : null, after = next < places.size() ? places.get(next) : null;
            double since = before != null ? (us - before[0]) / 1e6 : 1e9, until = after != null ? (after[0] - us) / 1e6 : 1e9;
            double p = 0.5;
            if( since < FORGET_S && until < FORGET_S )
                p = (place(before, across) * until + place(after, across) * since) / Math.max(1e-9, since + until);
            else if( since < FORGET_S )
                p = place(before, across);
            else if( until < FORGET_S )
                p = place(after, across);
            at[i] = 0.5 + (p - 0.5) * zoom;
        }
        double seconds = n > 1 ? (times.get(n - 1) - times.get(0)) / 1e6 / (n - 1) : 1;
        double keep = Math.exp(-Math.max(1e-4, seconds) / SMOOTH_S * Math.sqrt(2));
        // both ways, so it doesn't come late; twice, so it sets off gently
        for(int pass = 0; pass < 2; pass++) {
            for(int i = 1; i < n; i++)
                at[i] += (at[i - 1] - at[i]) * keep;
            for(int i = n - 2; i >= 0; i--)
                at[i] += (at[i + 1] - at[i]) * keep;
        }
        int[] out = new int[n];
        for(int i = 0; i < n; i++)
            out[i] = (int)Math.round(Math.max(0, Math.min(size - cut, at[i] * size - cut / 2.0)));
        return out;
    }

    private static double place(double[] p, boolean across) {
        return across ? p[1] : p[2];
    }

    /** The size to save a 9:16 picture at for sharing: at most 1080 by 1920, never enlarged. */
    public static Dim shared(Dim cut) {
        double by = Math.min(1.0, Math.min(1080.0 / Math.min(cut.width, cut.height), 1920.0 / Math.max(cut.width, cut.height)));
        return new Dim((int)Math.round(cut.width * by / 2) * 2, (int)Math.round(cut.height * by / 2) * 2);
    }

    /** The size, as it is stored, of the 9:16 picture cut from a video, or null if there is nothing
     *  to cut. @param turn How the video is turned when it is played. */
    public static Dim tall(int width, int height, int turn) {
        boolean sideways = turn % 180 != 0;
        int w = sideways ? height : width, h = sideways ? width : height; // as it is seen
        int cut = (int)Math.round(h * 9.0 / 16.0 / 2) * 2;
        if( cut >= w )
            return null;
        return sideways ? new Dim(width, cut) : new Dim(cut, height);
    }
}
