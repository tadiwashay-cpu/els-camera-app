package com.elscamera.engine;

/** ELS finish-after: slows sound down the way a tape does, so the pitch drops with the speed.
 *  Interleaved 16 bit samples in and out; the sample rate stays the same, there are just more
 *  samples. Cubic (Catmull-Rom) between samples. No Android classes.
 */
public class ElsResampler {
    private final int channels;
    private final double step;
    private short[] kept; // frames not finished with yet, interleaved
    private int frames; // in kept
    private double at; // where the next output frame is, in kept's frames
    private boolean started;

    /** @param speed 0.995 plays at 99.5% speed. */
    public ElsResampler(int channels, double speed) {
        this.channels = channels;
        this.step = speed;
        this.kept = new short[channels * 4096];
    }

    /** Adds samples (whole frames) and returns what can be made so far. */
    public short[] push(short[] in, int count) {
        int n = count / channels;
        if( n == 0 )
            return new short[0];
        if( !started ) {
            // one frame before the first, for the curve
            need(1);
            System.arraycopy(in, 0, kept, 0, channels);
            frames = 1;
            at = 1.0;
            started = true;
        }
        need(frames + n);
        System.arraycopy(in, 0, kept, frames * channels, n * channels);
        frames += n;
        return make(frames - 2);
    }

    /** The rest, after the last push. */
    public short[] end() {
        if( !started )
            return new short[0];
        int real = frames;
        need(frames + 2);
        for(int i = 0; i < 2; i++)
            System.arraycopy(kept, (real - 1) * channels, kept, (real + i) * channels, channels);
        frames += 2;
        return make(real);
    }

    /** Output frames whose place is before `limit`. */
    private short[] make(int limit) {
        int n = limit > at ? (int)Math.ceil((limit - at) / step - 1.0e-9) : 0;
        short[] out = new short[n * channels];
        for(int i = 0; i < n; i++) {
            double p = at + i * step;
            int b = (int)p;
            double t = p - b;
            for(int c = 0; c < channels; c++) {
                int k = b * channels + c;
                double y0 = kept[k - channels], y1 = kept[k], y2 = kept[k + channels], y3 = kept[k + 2 * channels];
                double v = y1 + 0.5 * t * (y2 - y0 + t * (2 * y0 - 5 * y1 + 4 * y2 - y3 + t * (3 * (y1 - y2) + y3 - y0)));
                out[i * channels + c] = (short)Math.max(-32768, Math.min(32767, Math.round(v)));
            }
        }
        at += n * step;
        // keep from one frame before the next place
        int drop = Math.min(frames, (int)at - 1);
        if( drop > 0 ) {
            System.arraycopy(kept, drop * channels, kept, 0, (frames - drop) * channels);
            frames -= drop;
            at -= drop;
        }
        return out;
    }

    private void need(int total) {
        if( total * channels > kept.length )
            kept = java.util.Arrays.copyOf(kept, Math.max(total * channels, kept.length * 2));
    }
}
