package com.elscamera.camera;

/** Times for the recorded sound, so it stays with the picture: follows the microphone's own
 *  clock slowly, and says how much silence to add where sound was lost (another app had the
 *  microphone, or the phone was too busy to read it). Microseconds. No Android classes. */
public class SoundClock {
    private static final long GAP_US = 80000;
    /** Several in a row: one late reading doesn't mean anything was lost. */
    private static final int GAPS = 3;
    private static final int MOST_SILENCE_SECONDS = 5;

    private final int rate;
    private boolean started;
    private double nextUs;
    private int gaps;
    private long added;

    public SoundClock(int rate) {
        this.rate = rate;
    }

    /** How many samples of silence belong before a block recorded at atUs. */
    public int silenceBefore(long atUs) {
        if( !started ) {
            started = true;
            nextUs = atUs;
            return 0;
        }
        double late = atUs - nextUs;
        if( late < GAP_US ) {
            gaps = 0;
            return 0;
        }
        if( ++gaps < GAPS )
            return 0;
        gaps = 0;
        int samples = (int)Math.min((long)MOST_SILENCE_SECONDS * rate, Math.round(late * rate / 1.0e6));
        added += samples;
        return samples;
    }

    /** When a block just read was recorded. Some phones report a wrong position for the
     *  microphone: what can't be true is replaced by the time of reading.
     *  @param reported From AudioTimestamp, or negative if there is none.
     *  @param nowUs    The time now, just after reading.
     *  @param bufferUs How much sound may have been waiting. */
    public static long recordedAt(long reported, long nowUs, int samples, int rate, long bufferUs) {
        long newest = nowUs - samples * 1000000L / rate;
        boolean possible = reported >= 0 && reported <= newest + 50000 && reported >= newest - bufferUs - 500000;
        return possible ? reported : newest;
    }

    /** The time of the next block of this many samples. @param atUs When the microphone says it
     *  was recorded, or negative if not known (for added silence). */
    public long stamp(int samples, long atUs) {
        double length = samples * 1.0e6 / rate, from = nextUs;
        nextUs += length;
        if( atUs >= 0 && started ) {
            double off = atUs - from;
            if( Math.abs(off) < GAP_US ) // at most half a percent faster or slower
                nextUs += Math.max(-0.005 * length, Math.min(0.005 * length, off * 0.05));
        }
        return Math.round(from);
    }

    /** Silence added so far, in milliseconds. */
    public long addedMs() {
        return added * 1000 / rate;
    }
}
