package com.elscamera.camera;

/** Makes voices easier to understand: takes out the rumble below them, lifts the range that
 *  carries the consonants a little, and evens out loud and quiet. 16 bit sound, changed in
 *  place. No Android classes. */
public final class VoiceFilter {
    private static final double LOW_HZ = 90, CLEAR_HZ = 3000, CLEAR_DB = 4, CLEAR_Q = 0.8;
    /** Above this (of full scale) the sound is held back, by this ratio; then all is made louder. */
    private static final double THRESHOLD = 0.08, RATIO = 2.2, LOUDER = 1.7, MOST = 0.94;
    /** Below this it is only the room: not made louder. */
    private static final double SILENCE = 0.006;

    private final int channels;
    private final double[] low, clear;
    private final double[][] z;
    private final double attack, release;
    private double level, gain = 1;

    public VoiceFilter(int rate, int channels) {
        this.channels = channels;
        z = new double[channels][4];
        double w = 2 * Math.PI * LOW_HZ / rate, cos = Math.cos(w), a = Math.sin(w) / Math.sqrt(2), a0 = 1 + a;
        low = new double[]{(1 + cos) / 2 / a0, -(1 + cos) / a0, (1 + cos) / 2 / a0, -2 * cos / a0, (1 - a) / a0};
        w = 2 * Math.PI * CLEAR_HZ / rate;
        cos = Math.cos(w);
        a = Math.sin(w) / (2 * CLEAR_Q);
        double k = Math.pow(10, CLEAR_DB / 40);
        a0 = 1 + a / k;
        clear = new double[]{(1 + a * k) / a0, -2 * cos / a0, (1 - a * k) / a0, -2 * cos / a0, (1 - a / k) / a0};
        attack = 1 - Math.exp(-1.0 / (0.004 * rate));
        release = 1 - Math.exp(-1.0 / (0.18 * rate));
    }

    private static double pass(double v, double[] c, double[] s, int at) {
        double out = c[0] * v + s[at];
        s[at] = c[1] * v - c[3] * out + s[at + 1];
        s[at + 1] = c[2] * v - c[4] * out;
        return out;
    }

    /** @param samples For each channel. Low byte first. */
    public void apply(byte[] data, int samples) {
        double[] v = new double[channels];
        for(int i = 0; i < samples; i++) {
            double loud = 0;
            for(int c = 0; c < channels; c++) {
                int at = 2 * (i * channels + c);
                v[c] = pass(pass((short)((data[at] & 0xff) | (data[at + 1] << 8)) / 32768.0, low, z[c], 0), clear, z[c], 2);
                loud = Math.max(loud, Math.abs(v[c]));
            }
            level += (loud - level) * (loud > level ? attack : release);
            double g = LOUDER;
            if( level > THRESHOLD )
                g *= Math.pow(level / THRESHOLD, 1 / RATIO - 1);
            else if( level < SILENCE )
                g = 1 + (LOUDER - 1) * level / SILENCE;
            gain += (g - gain) * attack;
            for(int c = 0; c < channels; c++) {
                double o = v[c] * gain;
                double size = Math.abs(o);
                if( size > 0.8 ) // rounds peaks off instead of cutting them
                    o = Math.signum(o) * (0.8 + (MOST - 0.8) * Math.tanh((size - 0.8) / (MOST - 0.8)));
                int s = (int)Math.round(o * 32767), at = 2 * (i * channels + c);
                data[at] = (byte)s;
                data[at + 1] = (byte)(s >> 8);
            }
        }
    }
}
