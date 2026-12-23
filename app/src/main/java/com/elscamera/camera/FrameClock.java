package com.elscamera.camera;

/** Puts video frames on the clock the sound uses (System.nanoTime()). Cameras stamp frames with
 *  one of Android's two clocks, which differ by the time the phone has slept, or with a clock of
 *  their own. Times always go up. Microseconds. No Android classes. */
public class FrameClock {
    private static final long NEAR_US = 2000000;
    private boolean known;
    private long shift, last = Long.MIN_VALUE;
    private String name = "?";

    /** @param nano,boot The two clocks now: System.nanoTime() and elapsedRealtimeNanos(). */
    public long toNano(long frameUs, long nanoUs, long bootUs) {
        if( !known ) {
            known = true;
            long toNano = Math.abs(frameUs - nanoUs), toBoot = Math.abs(frameUs - bootUs);
            if( toNano <= toBoot && toNano < NEAR_US ) {
                name = "uptime";
            }
            else if( toBoot < NEAR_US ) {
                name = "since boot";
                shift = nanoUs - bootUs;
            }
            else {
                name = "its own";
                shift = nanoUs - frameUs;
            }
        }
        long t = frameUs + shift;
        if( last != Long.MIN_VALUE && t <= last )
            t = last + 1;
        last = t;
        return t;
    }

    public String describe() {
        return name + (shift != 0 ? ", moved " + shift / 1000 + " ms" : "");
    }
}
