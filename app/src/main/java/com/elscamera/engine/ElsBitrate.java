package com.elscamera.engine;

/** ELS: the video bitrate for the "Default" setting, chosen for the phone.
 *
 *  Android's own recording profiles are low (about 17 Mbps for 1080p), and a video that is
 *  stabilized after filming is encoded twice, so detail lost while filming can't come back.
 *  The other way, a phone with little memory or a weak encoder drops frames when the bitrate is
 *  too high. No Android classes here, so it can be tested on a computer.
 */
public class ElsBitrate {
    /** Bits per pixel: phones with enough memory, phones under 4 GB, and the least for any. */
    static final double FULL = 0.84, SMALL = 0.60, LEAST = 0.30;
    static final long MAX = 100000000L;
    /** Found by filming on it (Dec 2026): 70 Mbps at 1920x1440, steady at 29 fps. */
    static final long REDMI_12C_MAX = 70000000L;
    /** Never more than this share of what the encoder says it can do. */
    static final double ENCODER_SHARE = 0.6;

    /** Whether Build.DEVICE and Build.MODEL are a Redmi 12C. */
    public static boolean isRedmi12C(String device, String model) {
        if( "earth".equalsIgnoreCase(device) || "aether".equalsIgnoreCase(device) )
            return true;
        return model != null && (model.startsWith("22120RN86") || model.startsWith("22126RN91") || model.startsWith("2212ARNC4"));
    }

    /**
     * @param encoderMax The encoder's highest bitrate, bits a second (Long.MAX_VALUE if not known).
     * @param ramBytes   The phone's memory, 0 if not known.
     */
    public static long defaultFor(int width, int height, double fps, long encoderMax, long ramBytes, boolean redmi12C) {
        if( width <= 0 || height <= 0 )
            return 0;
        if( !(fps > 0.0) )
            fps = 30.0;
        // twice the frames don't need twice the bits: neighbouring frames are more alike
        double frames = fps <= 30.0 ? fps : 30.0 + (fps - 30.0) * 0.5;
        double pixels = (double)width * height * frames;
        boolean small = !redmi12C && ramBytes > 0 && ramBytes < 3800000000L;
        double rate = pixels * (small ? SMALL : FULL);
        rate = Math.min(rate, redmi12C ? REDMI_12C_MAX : MAX);
        if( encoderMax > 0 && encoderMax != Long.MAX_VALUE ) {
            rate = Math.min(rate, encoderMax * ENCODER_SHARE);
            // the size's least, if the encoder can do it at all
            rate = Math.max(rate, Math.min(encoderMax, Math.min(MAX, pixels * LEAST)));
        }
        return Math.round(rate / 1000000.0) * 1000000L;
    }

    /** A file's average bits a second (0 if it can't be known), at most 200 Mbps. */
    public static int averageBitrate(long bytes, long durationUs) {
        if( bytes <= 0 || durationUs < 100000 )
            return 0;
        return (int)Math.min(200000000L, (long)(bytes * 8.0e6 / durationUs));
    }

    /** Whether a finished video of finishedUs is the whole of one of originalUs: within half a
     *  second, or 2% for long ones. An unknown original length can't be checked. */
    public static boolean isWhole(long finishedUs, long originalUs) {
        return finishedUs > 0 && (originalUs <= 0 || finishedUs >= originalUs - Math.max(500000L, originalUs / 50));
    }
}
