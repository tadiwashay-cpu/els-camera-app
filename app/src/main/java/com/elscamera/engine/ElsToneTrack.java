package com.elscamera.engine;

import java.util.ArrayList;

/** ELS: the light engine's values for every frame of a video that has already been filmed.
 *  While filming, brightness can only follow a change after it happens. Here the whole video is
 *  known, so the values are smoothed from both sides: they start to move before the change, and
 *  never lag behind it. No Android classes, so it can be tested on a computer.
 */
public class ElsToneTrack {
    /** Seconds of smoothing, each way. */
    static final double TAU = 0.5;
    /** Local brightness changes slowly (it is eased too): one grid every so many frames. */
    static final int GRID_EVERY = 5;

    private final boolean adaptive, local;
    private final ElsToneAdapter adapter = new ElsToneAdapter();
    private final ElsLocalTone localTone = new ElsLocalTone();
    private final ArrayList<float[]> values = new ArrayList<>();
    private final ArrayList<byte[]> grids = new ArrayList<>();

    public ElsToneTrack(boolean adaptive, boolean local) {
        this.adaptive = adaptive;
        this.local = local;
    }

    /** Only brightens dark scenes, and only where there are any: see isNeutral(). */
    public static ElsToneTrack forDark() {
        ElsToneTrack t = new ElsToneTrack(true, false);
        t.adapter.setDarkOnly(true);
        return t;
    }

    /** Whether it wouldn't change any frame visibly. */
    public boolean isNeutral() {
        if( local )
            return false;
        for(float[] v : values) {
            if( v[0] > 0.004f || Math.abs(v[1] - 1.0f) > 0.02f || v[2] > 0.02f )
                return false;
        }
        return true;
    }

    /** The strongest lift, for the log: {gamma, lift}. */
    public float[] strongest() {
        float[] s = {1.0f, 0.0f};
        for(float[] v : values) {
            s[0] = Math.min(s[0], v[1]);
            s[1] = Math.max(s[1], v[2]);
        }
        return s;
    }

    /** Measures the next frame's grey copy. */
    public void add(byte[] luma, int width, int height) {
        values.add(adaptive ? adapter.measureTargets(luma, width, height) : new float[]{0.0f, 1.0f, 0.0f});
        if( local ) {
            localTone.measure(luma, width, height);
            if( (values.size() - 1) % GRID_EVERY == 0 )
                grids.add(localTone.getGrid());
        }
    }

    /** Sees a frame that was already measured (when carrying on after an interruption). */
    public void warm(byte[] luma, int width, int height) {
        if( adaptive )
            adapter.measureTargets(luma, width, height);
        if( local )
            localTone.measure(luma, width, height);
    }

    /** What the last add() stored, to save it: its values, and its grid or null. Before finish(). */
    public float[] lastValues() {
        return values.get(values.size() - 1);
    }

    public byte[] lastGrid() {
        return local && (values.size() - 1) % GRID_EVERY == 0 ? grids.get(grids.size() - 1) : null;
    }

    /** Puts back a frame saved earlier. */
    public void restore(float[] v, byte[] grid) {
        values.add(v);
        if( grid != null )
            grids.add(grid);
    }

    /** After the last frame. */
    public void finish(double fps) {
        float keep = (float)Math.exp(-1.0 / (TAU * Math.max(1.0, fps)));
        for(int i = 1; i < values.size(); i++)
            ease(values.get(i), values.get(i - 1), keep);
        for(int i = values.size() - 2; i >= 0; i--)
            ease(values.get(i), values.get(i + 1), keep);
    }

    private static void ease(float[] v, float[] neighbour, float keep) {
        for(int j = 0; j < v.length; j++)
            v[j] += (neighbour[j] - v[j]) * keep;
    }

    /** {black, gamma, lift} for a frame. */
    public float[] get(int frame) {
        if( values.isEmpty() )
            return new float[]{0.0f, 1.0f, 0.0f};
        return values.get(Math.max(0, Math.min(values.size() - 1, frame)));
    }

    /** The local brightness grid (see ElsLocalTone.getGrid()) for a frame, or null. */
    public byte[] getGrid(int frame) {
        if( grids.isEmpty() )
            return null;
        return grids.get(Math.max(0, Math.min(grids.size() - 1, frame / GRID_EVERY)));
    }
}
