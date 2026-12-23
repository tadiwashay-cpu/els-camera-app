package com.elscamera.camera;

/** Decides when it is so dark that filming with fewer frames a second is better: each frame can
 *  then collect light for longer. Uses what the camera reports about its exposure. Doesn't flip
 *  back and forth: it takes much more light to go back, and either has to last a moment. No
 *  Android classes. */
public final class LowLight {
    /** The light collected, as exposure time times gain (gain 100 as in ISO): at 1/30 s, a gain
     *  of 1200 or more is a dark room, of 600 or less isn't. */
    private static final double DARK = 1200.0 / 30, LIGHT = 600.0 / 30;
    /** Dark only counts if the exposure is long: some phones keep to 1/60 or 1/50 s
     *  for lamps (the 12C never got dark with a limit of 28 ms). */
    private static final long LONG_NS = 14000000L;
    private static final long LAST_MS = 700;

    private boolean dark;
    private long since = -1;

    /** @param exposureNs,iso Null if the camera doesn't say.
     *  @param boost The gain applied after the sensor, 100 for none, or null.
     *  @return Whether that changed isDark(). */
    public boolean add(Long exposureNs, Integer iso, Integer boost, long nowMs) {
        if( exposureNs == null || iso == null )
            return false;
        double light = exposureNs / 1.0e9 * iso * (boost != null && boost > 0 ? boost : 100) / 100.0;
        boolean other = dark ? light < LIGHT : light >= DARK && exposureNs >= LONG_NS;
        if( !other ) {
            since = -1;
            return false;
        }
        if( since < 0 )
            since = nowMs;
        if( nowMs - since < LAST_MS )
            return false;
        dark = !dark;
        since = -1;
        return true;
    }

    public boolean isDark() {
        return dark;
    }

    public void reset() {
        dark = false;
        since = -1;
    }
}
