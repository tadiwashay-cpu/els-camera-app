package com.elscamera.camera;

import com.elscamera.engine.ElsToneAdapter;

import java.util.Arrays;
import java.util.stream.IntStream;

/** Night photos: several short, noisy pictures taken after each other become one with less noise,
 *  which can then be brightened. Each picture is lined up with the first in tiles (a hand never
 *  holds still), and where something moved it isn't mixed in, so nothing is doubled. No Android
 *  classes. Pictures are NV21: brightness, then the two colours for every 2x2 pixels. */
public final class NightMerge {
    /** A picture. Width and height are even. */
    public static final class Frame {
        final byte[] y, vu;

        public Frame(byte[] y, byte[] vu) {
            this.y = y;
            this.vu = vu;
        }

        /** This picture alone. */
        byte[] nv21() {
            byte[] all = Arrays.copyOf(y, y.length + vu.length);
            System.arraycopy(vu, 0, all, y.length, vu.length);
            return all;
        }
    }

    private static final int BLOCK = 8, TILE = 128, FULL = 16;
    /** The most frames: 16 * 255 * 8 still fits. */
    public static final int MOST = 8;

    private final int w, h, bw, bh, tw, th;
    private final Frame first;
    private final byte[] half, small; // of the first picture
    private final short[] sumY, sumC;
    private final int[] weights; // per block
    private int frames = 1;
    private double noise = -1;
    private long mixed, possible;

    public NightMerge(int width, int height, Frame first) {
        w = width;
        h = height;
        bw = (w + BLOCK - 1) / BLOCK;
        bh = (h + BLOCK - 1) / BLOCK;
        tw = Math.max(2, (w + TILE / 2) / TILE);
        th = Math.max(2, (h + TILE / 2) / TILE);
        this.first = first;
        half = smaller(first.y, w, h, 2);
        small = smaller(half, w / 2, h / 2, 4);
        sumY = new short[w * h];
        sumC = new short[w * h / 2];
        weights = new int[bw * bh];
        Arrays.fill(weights, FULL);
        IntStream.range(0, h).parallel().forEach(row -> {
            for(int i = row * w; i < (row + 1) * w; i++)
                sumY[i] = (short)((first.y[i] & 0xff) * FULL);
        });
        for(int i = 0; i < sumC.length; i++)
            sumC[i] = (short)((first.vu[i] & 0xff) * FULL);
    }

    private static byte[] smaller(byte[] in, int w, int h, int by) {
        int nw = w / by, nh = h / by;
        byte[] out = new byte[nw * nh];
        IntStream.range(0, nh).parallel().forEach(y -> {
            for(int x = 0; x < nw; x++) {
                int s = 0;
                for(int j = 0; j < by; j++) {
                    int at = (y * by + j) * w + x * by;
                    for(int i = 0; i < by; i++)
                        s += in[at + i] & 0xff;
                }
                out[y * nw + x] = (byte)((s + by * by / 2) / (by * by));
            }
        });
        return out;
    }

    /** The mean difference between a part of a and that part of b moved by dx, dy. */
    private static double differ(byte[] a, byte[] b, int w, int h, int l, int t, int r, int u, int dx, int dy, int step) {
        l = Math.max(l, Math.max(0, -dx));
        t = Math.max(t, Math.max(0, -dy));
        r = Math.min(r, Math.min(w, w - dx));
        u = Math.min(u, Math.min(h, h - dy));
        long s = 0;
        int n = 0;
        for(int y = t; y < u; y += step) {
            int i = y * w, j = (y + dy) * w + dx;
            for(int x = l; x < r; x += step) {
                s += Math.abs((a[i + x] & 0xff) - (b[j + x] & 0xff));
                n++;
            }
        }
        return n < 16 ? 1e9 : s / (double)n;
    }

    private static int[] best(byte[] a, byte[] b, int w, int h, int l, int t, int r, int u, int cx, int cy, int reach, int step, double pull) {
        double least = Double.MAX_VALUE;
        int bx = cx, by = cy;
        for(int dy = cy - reach; dy <= cy + reach; dy++) {
            for(int dx = cx - reach; dx <= cx + reach; dx++) {
                // flat places say nothing: they stay near where the rest went
                double d = differ(a, b, w, h, l, t, r, u, dx, dy, step) + pull * (Math.abs(dx - cx) + Math.abs(dy - cy));
                if( d < least ) {
                    least = d;
                    bx = dx;
                    by = dy;
                }
            }
        }
        return new int[]{bx, by};
    }

    /** Mixes in another picture. */
    public void add(Frame f) {
        if( frames >= MOST )
            return;
        frames++;
        final byte[] fHalf = smaller(f.y, w, h, 2), fSmall = smaller(fHalf, w / 2, h / 2, 4);
        final int sw = w / 8, sh = h / 8;
        final int[] all = best(small, fSmall, sw, sh, sw / 10, sh / 10, sw * 9 / 10, sh * 9 / 10, 0, 0, Math.max(4, sw / 24), 3, 0.002);
        final int[] tx = new int[tw * th], ty = new int[tw * th];
        final double[] left = new double[tw * th];
        IntStream.range(0, tw * th).parallel().forEach(i -> {
            int cx = (int)((i % tw + 0.5) * w / tw), cy = (int)((i / tw + 0.5) * h / th), r = TILE;
            int[] d = best(small, fSmall, sw, sh, (cx - r) / 8, (cy - r) / 8, (cx + r) / 8, (cy + r) / 8, all[0], all[1], 3, 1, 0.05);
            r = TILE * 5 / 8;
            d = best(half, fHalf, w / 2, h / 2, (cx - r) / 2, (cy - r) / 2, (cx + r) / 2, (cy + r) / 2, d[0] * 4, d[1] * 4, 3, 2, 0.02);
            d = best(first.y, f.y, w, h, cx - r, cy - r, cx + r, cy + r, d[0] * 2, d[1] * 2, 1, 3, 0.01);
            tx[i] = d[0];
            ty[i] = d[1];
            left[i] = differ(first.y, f.y, w, h, cx - r, cy - r, cx + r, cy + r, d[0], d[1], 3);
        });
        if( noise < 0 ) {
            double[] sorted = left.clone();
            Arrays.sort(sorted);
            // the mean difference of two noisy pictures is 1.13 times the noise of one
            noise = sorted[sorted.length / 3] / 1.13;
        }
        // a block's mean has an eighth of a pixel's noise; the difference of two a little more
        final double same = 1.2 + 0.30 * noise, other = 3.0 + 0.75 * noise;
        final int[] w1 = new int[bw * bh], mx = new int[bw * bh], my = new int[bw * bh];
        IntStream.range(0, bh).parallel().forEach(by -> {
            double gy = Math.max(0, Math.min(th - 1.001, (by * BLOCK + BLOCK / 2.0) * th / h - 0.5));
            int iy = (int)gy;
            double fy = gy - iy;
            for(int bx = 0; bx < bw; bx++) {
                double gx = Math.max(0, Math.min(tw - 1.001, (bx * BLOCK + BLOCK / 2.0) * tw / w - 0.5));
                int ix = (int)gx, i = iy * tw + ix;
                double fx = gx - ix;
                int dx = (int)Math.round(mix(tx, i, fx, fy)), dy = (int)Math.round(mix(ty, i, fx, fy)), b = by * bw + bx;
                mx[b] = dx;
                my[b] = dy;
                int l = bx * BLOCK, t = by * BLOCK, r = Math.min(w, l + BLOCK), u = Math.min(h, t + BLOCK);
                if( l + dx < 0 || t + dy < 0 || r + dx > w || u + dy > h )
                    continue;
                // the block with what is around it: movement is hardly ever that small
                double d = Math.abs(mean(first.y, l - 2, t - 2, r + 2, u + 2, 0, 0) - mean(f.y, l - 2, t - 2, r + 2, u + 2, dx, dy)), parts = 0;
                // two different patterns can be equally bright: the quarters tell them apart
                int mh = (l + r) / 2, mv = (t + u) / 2;
                for(int q = 0; q < 4; q++) {
                    int ql = q % 2 == 0 ? l - 2 : mh, qr = q % 2 == 0 ? mh : r + 2, qt = q < 2 ? t - 2 : mv, qu = q < 2 ? mv : u + 2;
                    parts += Math.abs(mean(first.y, ql, qt, qr, qu, 0, 0) - mean(f.y, ql, qt, qr, qu, dx, dy)) / 4;
                }
                d = Math.max(d, parts);
                w1[b] = (int)Math.round(FULL * Math.max(0, Math.min(1, (other - d) / (other - same))));
            }
        });
        // next to something that moved, a little less
        final int[] w2 = new int[bw * bh];
        IntStream.range(0, bh).parallel().forEach(by -> {
            for(int bx = 0; bx < bw; bx++) {
                int least = w1[by * bw + bx];
                for(int y = Math.max(0, by - 1); y <= Math.min(bh - 1, by + 1); y++) {
                    for(int x = Math.max(0, bx - 1); x <= Math.min(bw - 1, bx + 1); x++)
                        least = Math.min(least, w1[y * bw + x] + 4);
                }
                w2[by * bw + bx] = least;
            }
        });
        IntStream.range(0, bh).parallel().forEach(by -> {
            for(int bx = 0; bx < bw; bx++) {
                int b = by * bw + bx, k = w2[b];
                if( k <= 0 )
                    continue;
                weights[b] += k;
                int dx = mx[b], dy = my[b], l = bx * BLOCK, t = by * BLOCK, r = Math.min(w, l + BLOCK), u = Math.min(h, t + BLOCK);
                for(int y = t; y < u; y++) {
                    int i = y * w, j = (y + dy) * w + dx;
                    for(int x = l; x < r; x++)
                        sumY[i + x] += k * (f.y[j + x] & 0xff);
                }
                int cx = Math.floorDiv(dx, 2), cy = Math.floorDiv(dy, 2);
                for(int y = t / 2; y < u / 2; y++) {
                    int i = y * w + l, j = (y + cy) * w + l + 2 * cx;
                    for(int x = 0; x < r - l; x++)
                        sumC[i + x] += k * (f.vu[j + x] & 0xff);
                }
            }
        });
        for(int k : w2)
            mixed += k;
        possible += (long)FULL * w2.length;
    }

    private double mix(int[] v, int i, double fx, double fy) {
        return (v[i] * (1 - fx) + v[i + 1] * fx) * (1 - fy) + (v[i + tw] * (1 - fx) + v[i + tw + 1] * fx) * fy;
    }

    private double mean(byte[] a, int l, int t, int r, int u, int dx, int dy) {
        long s = 0;
        int n = 0;
        // the same places in both pictures
        for(int y = Math.max(t, Math.max(0, -dy)); y < Math.min(u, Math.min(h, h - dy)); y++) {
            for(int x = Math.max(l, Math.max(0, -dx)); x < Math.min(r, Math.min(w, w - dx)); x++) {
                s += a[(y + dy) * w + x + dx] & 0xff;
                n++;
            }
        }
        return n == 0 ? 0 : s / (double)n;
    }

    /** The picture, NV21. @param brighten Whether to lift it if it is dark. */
    public byte[] finish(boolean brighten) {
        final byte[] out = new byte[w * h * 3 / 2];
        final int[] counts = new int[256];
        for(int y = 0; y < h; y++) {
            for(int x = 0; x < w; x++) {
                int k = weights[y / BLOCK * bw + x / BLOCK], v = ((sumY[y * w + x] & 0xffff) + k / 2) / k;
                out[y * w + x] = (byte)v;
                counts[v]++;
            }
        }
        final int[] tone = new int[256], colour = new int[256];
        float[] t = {0.0f, 1.0f, 0.0f};
        if( brighten ) {
            t = ElsToneAdapter.targetsFor(share(counts, 0.01), share(counts, 0.5), share(counts, 0.995));
            t[1] = Math.min(1.0f, t[1]);
        }
        for(int v = 0; v < 256; v++) {
            double c = Math.max(0, Math.min(1, (v / 255.0 - t[0]) / (1 - t[0]) * (1 + t[2])));
            c = Math.pow(c, t[1]);
            if( brighten && t[1] < 1.0f )
                c += 0.3 * (c * c * (3 - 2 * c) - c); // lifting makes it flat: a little contrast back
            tone[v] = (int)Math.round(255 * c);
            // colours grow with the brightness, or a lifted picture looks grey; not as much, as noise grows too
            colour[v] = (int)Math.round(256 * Math.max(1, Math.min(2.5, Math.pow(tone[v] / (double)Math.max(6, v), 0.75))));
        }
        IntStream.range(0, h / 2).parallel().forEach(y -> {
            for(int x = 0; x < w; x += 2) {
                int k = colour[out[2 * y * w + x] & 0xff];
                for(int i = 0; i < 2; i++)
                    out[w * h + y * w + x + i] = (byte)Math.max(0, Math.min(255, 128 + (((colourAt(x + i, y) - 128 * 16) * k) >> 12)));
            }
        });
        IntStream.range(0, h).parallel().forEach(y -> {
            for(int i = y * w; i < (y + 1) * w; i++)
                out[i] = (byte)tone[out[i] & 0xff];
        });
        return out;
    }

    /** Times 16, evened out over 3x3: the eye doesn't miss that in colours, and their noise is the ugliest. */
    private int colourAt(int x, int y) {
        int s = 0, n = 0;
        for(int j = Math.max(0, y - 1); j <= Math.min(h / 2 - 1, y + 1); j++) {
            for(int i = x - 2; i <= x + 2; i += 2) {
                if( i < 0 || i >= w )
                    continue;
                s += (sumC[j * w + i] & 0xffff) * 16 / weights[Math.min(bh - 1, 2 * j / BLOCK) * bw + i / BLOCK];
                n++;
            }
        }
        return s / n;
    }

    private float share(int[] counts, double part) {
        long want = Math.max(1, Math.round((double)w * h * part)), s = 0;
        for(int i = 0; i < 256; i++) {
            s += counts[i];
            if( s >= want )
                return i / 255.0f;
        }
        return 1.0f;
    }

    /** For the log. */
    public String describe() {
        return String.format(java.util.Locale.US, "%d pictures, noise %.1f, %.0f%% of the others used", frames, noise, possible > 0 ? 100.0 * mixed / possible : 0.0);
    }

    /** Puts how the picture is turned, and when it was taken, into a JPEG that has no such data.
     *  @param exif See Turn.exif(). @param date "yyyy:MM:dd HH:mm:ss" */
    public static byte[] withTurn(byte[] jpeg, int exif, String date) {
        if( jpeg.length < 2 || (jpeg[0] & 0xff) != 0xff || (jpeg[1] & 0xff) != 0xd8 || date.length() != 19 )
            return jpeg;
        java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream(jpeg.length + 200);
        java.nio.ByteBuffer t = java.nio.ByteBuffer.allocate(8 + 2 + 3 * 12 + 4 + 20 + 2 + 12 + 4 + 20);
        int dates = 8 + 2 + 3 * 12 + 4, sub = dates + 20, taken = sub + 2 + 12 + 4;
        t.put((byte)'M').put((byte)'M').putShort((short)42).putInt(8);
        t.putShort((short)3);
        t.putShort((short)0x0112).putShort((short)3).putInt(1).putShort((short)exif).putShort((short)0);
        t.putShort((short)0x0132).putShort((short)2).putInt(20).putInt(dates);
        t.putShort((short)0x8769).putShort((short)4).putInt(1).putInt(sub);
        t.putInt(0);
        byte[] d = date.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        t.put(d).put((byte)0);
        t.putShort((short)1);
        t.putShort((short)0x9003).putShort((short)2).putInt(20).putInt(taken);
        t.putInt(0);
        t.put(d).put((byte)0);
        int length = 2 + 6 + t.position();
        o.write(0xff);
        o.write(0xd8);
        o.write(0xff);
        o.write(0xe1);
        o.write(length >> 8);
        o.write(length);
        o.write(new byte[]{'E', 'x', 'i', 'f', 0, 0}, 0, 6);
        o.write(t.array(), 0, t.position());
        o.write(jpeg, 2, jpeg.length - 2);
        return o.toByteArray();
    }
}
