package com.elscamera.camera;

/** Takes out the lowest sounds, where wind rumbles, and leaves voices nearly as they are: a
 *  fourth order high-pass (Butterworth) for 16 bit sound, changed in place. It can't bring back
 *  what a strong gust has already overdriven. No Android classes. */
public final class WindFilter {
    private static final double CUT_HZ = 140;
    private static final double[] Q = {0.54119610, 1.30656296};
    private final int channels;
    private final double[][] k = new double[2][];
    private final double[][] z; // per channel: two values for each half

    public WindFilter(int rate, int channels) {
        this.channels = channels;
        z = new double[channels][4];
        double w = 2 * Math.PI * CUT_HZ / rate, cos = Math.cos(w);
        for(int i = 0; i < 2; i++) {
            double a = Math.sin(w) / (2 * Q[i]), a0 = 1 + a;
            k[i] = new double[]{(1 + cos) / 2 / a0, -(1 + cos) / a0, (1 + cos) / 2 / a0, -2 * cos / a0, (1 - a) / a0};
        }
    }

    /** @param samples For each channel. Low byte first. */
    public void apply(byte[] data, int samples) {
        for(int i = 0; i < samples * channels; i++) {
            double[] s = z[i % channels];
            double v = (short)((data[2 * i] & 0xff) | (data[2 * i + 1] << 8));
            for(int h = 0; h < 2; h++) {
                double[] c = k[h];
                double out = c[0] * v + s[2 * h];
                s[2 * h] = c[1] * v - c[3] * out + s[2 * h + 1];
                s[2 * h + 1] = c[2] * v - c[4] * out;
                v = out;
            }
            int o = (int)Math.max(-32768, Math.min(32767, Math.round(v)));
            data[2 * i] = (byte)o;
            data[2 * i + 1] = (byte)(o >> 8);
        }
    }
}
