package com.elscamera.engine;

/** ELS finish-after: plans the steady camera path for a whole saved video at once.
 *
 *  Unlike ElsPathSmoother (live, which only sees a fraction of a second ahead and must decide
 *  frame by frame), this sees every frame before drawing any, so it can solve for the calmest
 *  path of all: the one that turns with the least change of speed, stays near the camera's own
 *  slow movement, and never needs more than the crop margin. Where the margin is tight the path
 *  bends early and gently instead of losing its smoothing, and the first and last frames are as
 *  steady as the rest.
 *
 *  How: the turns are written as three curves (pitch, yaw, roll) along a smooth reference path,
 *  so ordinary sums can be used. Without the margin it is a smoothing spline, one banded set of
 *  equations per curve. The margin is a limit on every frame; the two are brought together by
 *  going back and forth between them (the alternating direction method of multipliers).
 *
 *  Plain Java so it can be unit tested on a PC.
 */
public class ElsOfflinePath {
    /** Preference: stabilize after filming (record without the live stabilization). */
    public static final String PREF_FINISH = "preference_els_finish_after";
    public static final boolean PREF_FINISH_DEFAULT = false;

    /** How slow a movement has to be to be kept, in seconds (as the width of a Gaussian that
     *  keeps about as much). */
    static final double KEEP_SECONDS = 0.9;
    /** For the gimbal style: calmer, so it uses more of its bigger crop. */
    static final double CALM_KEEP_SECONDS = 1.9;
    private static final double REFERENCE_SECONDS = 0.5; // of the reference path
    private static final double FRACTION_RAMP_SECONDS = 0.3; // to go from no correction to all
    private static final double FADE_SECONDS = 0.3;
    private static final int ROUNDS = 5, STEPS = 60;
    private static final double RHO = 3000.0; // how hard the margin pulls, against 1 for the camera's movement
    private static final double RELAX = 1.6;
    private static final double SPARE = 0.985; // the share of the margin planned with

    private final ElsWarp warp;
    private final int n;
    private final double[][] orientation; // camera to world, per frame
    private final double[][] rate; // rotation per frame at each frame (rolling shutter)
    private final double[][] corrections;
    private final boolean[] atEdge; // the margin holds the path back here
    private final double[] fraction;

    /**
     * @param warp    The warp geometry (crop margin, focal length, rolling shutter).
     * @param motions motions[k] for k >= 1: rotation taking camera rays of frame k-1 to camera
     *                rays of frame k (as ElsMotionEstimator gives); motions[0] is ignored.
     *                A null entry means unknown: worked out from the frames around it (see fillGaps()).
     * @param fps     Frame rate, for the smoothing widths.
     */
    public ElsOfflinePath(ElsWarp warp, double[][] motions, double fps) {
        this(warp, motions, fps, false);
    }

    /** @param calm The gimbal style: slow, even movements only. */
    public ElsOfflinePath(ElsWarp warp, double[][] motions, double fps, boolean calm) {
        this(warp, motions, fps, calm, null);
    }

    /** @param down For each frame which way gravity pulled, in its camera's coordinates (null where
     *              that isn't known), to level the horizon with; null for not doing that. */
    public ElsOfflinePath(ElsWarp warp, double[][] motions, double fps, boolean calm, double[][] down) {
        this.warp = warp;
        this.n = motions.length;
        if( fps <= 1.0 || fps > 240.0 )
            fps = 30.0;
        orientation = new double[n][];
        rate = new double[n][];
        corrections = new double[n][];
        atEdge = new boolean[n];
        fraction = new double[n];
        if( n == 0 )
            return;

        motions = fillGaps(motions, fps);
        orientation[0] = ElsMath.identity();
        for(int k = 1; k < n; k++) {
            double[] m = motions[k] != null ? motions[k] : ElsMath.identity();
            orientation[k] = ElsMath.normalize(ElsMath.mul(orientation[k - 1], ElsMath.conj(m)));
        }
        for(int k = 0; k < n; k++) {
            int a = Math.max(k - 1, 0), b = Math.min(k + 1, n - 1);
            if( b <= a ) {
                rate[k] = new double[]{0.0, 0.0, 0.0};
                continue;
            }
            double[] r = ElsMath.toRotationVector(ElsMath.mul(ElsMath.conj(orientation[b]), orientation[a]));
            double steps = b - a;
            rate[k] = new double[]{r[0] / steps, r[1] / steps, r[2] / steps};
        }

        double[] level = levelRoll(down, fps);
        plan(fps, calm ? CALM_KEEP_SECONDS : KEEP_SECONDS, level);
        double[] fit = new double[n];
        for(int k = 0; k < n; k++)
            fit[k] = warp.fitFraction(corrections[k], rate[k]);
        // last resort (a violent shake): scale down, eased both ways
        spreadMin(fit, fraction, 1.0 / (FRACTION_RAMP_SECONDS * fps));
        for(int k = 0; k < n; k++) {
            double f = Math.max(0.0, Math.min(1.0, fraction[k]));
            fraction[k] = f;
            if( f < 1.0 )
                corrections[k] = ElsMath.scale(corrections[k], f);
        }
    }

    public int getFrameCount() {
        return n;
    }

    /** The correction for frame k (virtual camera rays to real camera rays), for ElsWarp. */
    public double[] correction(int k) {
        return corrections[clamp(k)];
    }

    /** The camera's rotation per frame at frame k, for the rolling-shutter correction. */
    public double[] rate(int k) {
        return rate[clamp(k)];
    }

    /** Whether the edge of the margin holds the path back at frame k. */
    public boolean atEdge(int k) {
        return atEdge[clamp(k)];
    }

    /** The fraction of the correction used at frame k (1 = all). */
    public double fraction(int k) {
        return fraction[clamp(k)];
    }

    /** The share of frames that are as calm as wanted, not held back by the margin (for the log). */
    public double strongShare() {
        if( n == 0 )
            return 0.0;
        int c = 0;
        for(int k = 0; k < n; k++) {
            if( !atEdge[k] && fraction[k] >= 0.999 )
                c++;
        }
        return c / (double)n;
    }

    /** The rotation taking camera rays of frame from to camera rays of frame to (as
     *  ElsPathSmoother.relative()), for lining up neighbouring frames (noise cleaning). */
    public double[] relative(int from, int to) {
        from = clamp(from);
        to = clamp(to);
        return ElsMath.normalize(ElsMath.mul(ElsMath.conj(orientation[to]), orientation[from]));
    }

    /** The steady (virtual) camera's turn from frame k to frame k + step (step = -1 or 1),
     *  in its own coordinates. */
    private double[] virtualStep(int k, int step) {
        return virtualStep(corrections, k, step);
    }

    private double[] virtualStep(double[][] corrections, int k, int step) {
        int j = clamp(k + step);
        double[] vk = ElsMath.mul(orientation[k], corrections[k]);
        double[] vj = ElsMath.mul(orientation[j], corrections[j]);
        return ElsMath.normalize(ElsMath.mul(ElsMath.conj(vk), vj));
    }

    /** How far the steady picture moves during an exposure of `shutter` frames centred on
     *  frame k, in radians: the length of the motion blur to add. */
    public double blurAngle(int k, double shutter) {
        k = clamp(k);
        if( n < 2 )
            return 0.0;
        return 0.5 * shutter * (ElsMath.angle(virtualStep(k, -1)) + ElsMath.angle(virtualStep(k, 1)));
    }

    /**
     * Even motion blur: corrections for `samples` moments spread over an exposure of `shutter`
     * frames (0.5 = a 180 degree shutter) centred on frame k, following the steady camera's own
     * movement. Drawing frame k once with each and averaging blurs it the way a real camera
     * moving along the steady path would, so pans look smooth instead of stepping. With no
     * steady movement every sample is the frame's own correction.
     */
    public double[][] blurCorrections(int k, double shutter, int samples) {
        k = clamp(k);
        samples = Math.max(1, samples);
        double[][] out = new double[samples][];
        double[] c = corrections[k];
        if( samples == 1 || n < 2 ) {
            for(int i = 0; i < samples; i++)
                out[i] = c;
            return out;
        }
        double[] back = virtualStep(k, -1), ahead = virtualStep(k, 1);
        for(int i = 0; i < samples; i++) {
            double t = shutter * ((i + 0.5) / samples - 0.5); // -shutter/2 .. shutter/2 frames
            double[] step = t < 0.0 ? ElsMath.scale(back, -t) : ElsMath.scale(ahead, t);
            out[i] = ElsMath.normalize(ElsMath.mul(c, step));
        }
        return out;
    }

    /** The worst jolts left: the change of speed of the picture that only one frame in twenty goes
     *  over, in pixels per frame of a picture 1920 wide. */
    public double roughness() {
        return roughness(corrections);
    }

    /** How much of the shake is gone, 0 to 1: roughness() against the same view as it was filmed. */
    public double shakeRemoved() {
        double[][] none = new double[n][];
        java.util.Arrays.fill(none, ElsMath.identity());
        double filmed = roughness(none);
        return filmed < 0.3 ? 0.0 : Math.max(0.0, 1.0 - roughness() / filmed);
    }

    private double roughness(double[][] c) {
        if( n < 3 )
            return 0.0;
        double[] a = new double[n - 2];
        double pixels = 1920.0 * warp.focalOfView();
        for(int k = 1; k < n - 1; k++) {
            double[] back = ElsMath.toRotationVector(virtualStep(c, k, -1)), ahead = ElsMath.toRotationVector(virtualStep(c, k, 1));
            a[k - 1] = Math.hypot(back[0] + ahead[0], back[1] + ahead[1]) * pixels;
        }
        java.util.Arrays.sort(a);
        return a[(int)(0.95 * (a.length - 1))];
    }

    /** What the crop of a video may be changed by: a calm one needs less, a rough one more. */
    private static final double[] CROP_STEPS = {0.05, 0.10};
    private static final double LEAST_CROP = 1.08, MOST_CROP = 1.35;
    /** Below this nobody sees it; and a bigger crop has to help this much to be worth it. */
    private static final double SMOOTH_ENOUGH = 1.5;
    private static final double[] WORTH = {0.85, 0.75};

    /**
     * The crop that suits a video. Every bit of crop costs picture and sharpness, so a video that is
     * as smooth with less gets less; one that stays rough gets more, if that helps clearly.
     * @param crop What was meant for it when it was filmed.
     */
    public static double chooseCrop(int width, int height, double focalNorm, double readout, double[][] motions, double fps, boolean calm, double crop) {
        double best = crop, now = roughness(width, height, focalNorm, readout, motions, fps, calm, crop);
        if( now <= SMOOTH_ENOUGH ) {
            for(double step : CROP_STEPS) {
                double less = crop - step;
                if( less < LEAST_CROP || roughness(width, height, focalNorm, readout, motions, fps, calm, less) > Math.min(SMOOTH_ENOUGH, 1.1 * now + 0.1) )
                    break;
                best = less;
            }
            return best;
        }
        for(int i = 0; i < CROP_STEPS.length; i++) {
            double more = crop + CROP_STEPS[i];
            if( more <= MOST_CROP && roughness(width, height, focalNorm, readout, motions, fps, calm, more) <= WORTH[i] * now )
                best = more;
        }
        return best;
    }

    private static double roughness(int width, int height, double focalNorm, double readout, double[][] motions, double fps, boolean calm, double crop) {
        ElsWarp warp = new ElsWarp(width, height, focalNorm, crop);
        warp.setReadoutFraction(readout);
        return new ElsOfflinePath(warp, motions, fps, calm).roughness();
    }

    private int clamp(int k) {
        return Math.max(0, Math.min(n - 1, k));
    }

    /** Frames the tracking lost: a hand that turned one way before and after turned that way in
     *  between, so the motion goes evenly from the last known to the next. Over a long gap nobody
     *  knows: it fades out and in again within FADE_SECONDS. */
    public static double[][] fillGaps(double[][] motions, double fps) {
        double fade = Math.max(1.0, FADE_SECONDS * fps);
        double[][] out = motions.clone();
        int n = motions.length;
        for(int k = 1; k < n; k++) {
            if( motions[k] != null )
                continue;
            int end = k;
            while( end < n && motions[end] == null )
                end++;
            double[] a = k > 1 ? ElsMath.toRotationVector(motions[k - 1]) : null;
            double[] b = end < n ? ElsMath.toRotationVector(motions[end]) : null;
            for(int j = k; j < end; j++) {
                int after = j - k + 1, until = end - j;
                double wa = a == null ? 0.0 : Math.max(0.0, 1.0 - after / fade), wb = b == null ? 0.0 : Math.max(0.0, 1.0 - until / fade);
                if( a != null && b != null ) {
                    double t = after / (double)(after + until);
                    wa *= 1.0 - t;
                    wb *= t;
                    // a short gap is crossed at full speed, a long one isn't
                    double whole = Math.max(0.0, 1.0 - (after + until) / (2.0 * fade));
                    wa += whole * (1.0 - t - wa);
                    wb += whole * (t - wb);
                }
                double[] v = new double[3];
                for(int i = 0; i < 3; i++)
                    v[i] = (a == null ? 0.0 : wa * a[i]) + (b == null ? 0.0 : wb * b[i]);
                out[j] = ElsMath.fromRotationVector(v[0], v[1], v[2]);
            }
            k = end;
        }
        return out;
    }

    /** Fills corrections[] with the calmest path that stays inside the margin. */
    private void plan(double fps, double keepSeconds, double[] level) {
        double[][] reference = reference(REFERENCE_SECONDS * fps);
        double[][] along = new double[n][3]; // the reference path, as three curves
        for(int k = 1; k < n; k++) {
            double[] step = ElsMath.toRotationVector(ElsMath.mul(ElsMath.conj(reference[k - 1]), reference[k]));
            for(int i = 0; i < 3; i++)
                along[k][i] = along[k - 1][i] + step[i];
        }
        double[][] real = new double[n][3]; // the camera
        for(int k = 0; k < n; k++) {
            double[] u = ElsMath.toRotationVector(ElsMath.mul(ElsMath.conj(reference[k]), orientation[k]));
            for(int i = 0; i < 3; i++)
                real[k][i] = along[k][i] + u[i];
        }
        // movements slower than this pass: a smoothing spline halves those of 1 / cutoff
        double cutoff = 0.83 / Math.max(1.0, keepSeconds * fps);
        double bend = 1.0 / (cutoff * cutoff * cutoff * cutoff);
        Band free = new Band(n, bend, 1.0), held = new Band(n, bend, 1.0 + RHO);
        double[][] path = new double[n][3];
        double[][] wish = wish(real, level);
        for(int i = 0; i < 3; i++)
            free.solve(wish, path, i);
        double[][] near = new double[n][3], push = new double[n][3], right = new double[n][3];
        double[] c = new double[3], share = new double[n];
        java.util.Arrays.fill(share, SPARE);
        for(int k = 0; k < n; k++)
            near[k] = path[k].clone();
        for(int round = 0; round < ROUNDS; round++) {
            // turns don't quite add up like numbers: say again where the camera is, as seen
            // from the path found so far
            for(int k = 0; k < n; k++) {
                corrections[k] = correctionFor(k, reference[k], along[k], path[k]);
                double[] v = ElsMath.toRotationVector(corrections[k]);
                for(int i = 0; i < 3; i++)
                    real[k][i] = path[k][i] - v[i];
                // limit() is only nearly right: where the view still sticks out, plan with less
                if( round > 0 )
                    share[k] *= Math.max(0.5, warp.fitFraction(corrections[k], rate[k]));
            }
            wish = wish(real, level);
            boolean inside = true;
            for(int step = 0; step < STEPS; step++) {
                for(int k = 0; k < n; k++) {
                    for(int i = 0; i < 3; i++) {
                        double relaxed = RELAX * path[k][i] + (1.0 - RELAX) * near[k][i];
                        c[i] = relaxed + push[k][i] - real[k][i];
                        push[k][i] += relaxed;
                    }
                    atEdge[k] = warp.limit(c, rate[k], share[k]);
                    inside &= !atEdge[k];
                    for(int i = 0; i < 3; i++) {
                        near[k][i] = real[k][i] + c[i];
                        push[k][i] -= near[k][i];
                        right[k][i] = (wish[k][i] + RHO * (near[k][i] - push[k][i])) / (1.0 + RHO);
                    }
                }
                if( inside && step == 0 ) {
                    // nothing is in the way: the spline itself is the answer
                    for(int i = 0; i < 3; i++)
                        free.solve(wish, path, i);
                    break;
                }
                for(int i = 0; i < 3; i++)
                    held.solve(right, path, i);
            }
        }
        for(int k = 0; k < n; k++)
            corrections[k] = correctionFor(k, reference[k], along[k], path[k]);
    }

    /** Where the path is drawn to: the camera, turned level. */
    private static double[][] wish(double[][] real, double[] level) {
        if( level == null )
            return real;
        double[][] out = new double[real.length][];
        for(int k = 0; k < out.length; k++)
            out[k] = new double[]{real[k][0], real[k][1], real[k][2] + level[k]};
        return out;
    }

    /** How far each frame has to be rolled for a level horizon, as ElsPathSmoother does live: the
     *  tracking gives the quick changes, and gravity, averaged over a second either way, stops the
     *  slow drift. At most half of what the margin allows. Null if there is nothing to do. */
    private double[] levelRoll(double[][] down, double fps) {
        if( down == null || down.length != n )
            return null;
        double[][] sum = new double[n + 1][4]; // running sums of gravity in world coordinates
        for(int k = 0; k < n; k++) {
            double[] g = down[k] != null ? ElsMath.apply(ElsMath.toMatrix(orientation[k]), down[k]) : new double[3];
            for(int i = 0; i < 3; i++)
                sum[k + 1][i] = sum[k][i] + g[i];
            sum[k + 1][3] = sum[k][3] + (down[k] != null ? 1.0 : 0.0);
        }
        if( sum[n][3] < Math.max(5.0, 0.3 * n) )
            return null; // too little is known
        int reach = (int)Math.round(fps);
        double[] roll = new double[n], weight = new double[n];
        double[][] seen = new double[n][];
        double[] votes = new double[4];
        for(int k = 0; k < n; k++) {
            int a = Math.max(0, k - reach), b = Math.min(n, k + reach + 1);
            double x = sum[b][0] - sum[a][0], y = sum[b][1] - sum[a][1], z = sum[b][2] - sum[a][2], len = Math.sqrt(x * x + y * y + z * z);
            if( sum[b][3] - sum[a][3] < 3.0 || len < 1.0e-6 )
                continue;
            seen[k] = ElsMath.apply(ElsMath.toMatrix(ElsMath.conj(orientation[k])), new double[]{x / len, y / len, z / len});
            for(int i = 0; i < 4; i++)
                votes[i] += ElsPathSmoother.DOWN_X[i] * seen[k][0] + ElsPathSmoother.DOWN_Y[i] * seen[k][1];
        }
        int side = 0; // which side of the picture is down (portrait videos are stored lying)
        for(int i = 1; i < 4; i++)
            side = votes[i] > votes[side] ? i : side;
        double tx = ElsPathSmoother.DOWN_X[side], ty = ElsPathSmoother.DOWN_Y[side], most = 0.5 * warp.maxRoll();
        for(int k = 0; k < n; k++) {
            if( seen[k] == null ) {
                roll[k] = k > 0 ? roll[k - 1] : 0.0;
                continue;
            }
            double across = Math.hypot(seen[k][0], seen[k][1]);
            weight[k] = Math.max(0.0, Math.min(1.0, (across - ElsPathSmoother.MIN_HORIZONTAL) / 0.3)); // looking up or down: no horizon
            double r = Math.atan2(tx * seen[k][1] - ty * seen[k][0], tx * seen[k][0] + ty * seen[k][1]);
            roll[k] = weight[k] * ElsPathSmoother.softLimit(r, most);
        }
        return roll;
    }

    private double[] correctionFor(int k, double[] reference, double[] along, double[] path) {
        double[] steady = ElsMath.mul(reference, ElsMath.fromRotationVector(path[0] - along[0], path[1] - along[1], path[2] - along[2]));
        return ElsMath.normalize(ElsMath.mul(ElsMath.conj(orientation[k]), steady));
    }

    /** A plain smooth path to count from: each frame averaged with those around it. */
    private double[][] reference(double sigma) {
        sigma = Math.max(1.0, sigma);
        int radius = (int)Math.ceil(3.0 * sigma);
        double[] weight = new double[radius + 1];
        for(int j = 0; j <= radius; j++)
            weight[j] = Math.exp(-0.5 * j * j / (sigma * sigma));
        double[][] out = new double[n][];
        for(int m = 0; m < n; m++) {
            double[] inverse = ElsMath.conj(orientation[m]);
            double sx = 0.0, sy = 0.0, sz = 0.0, w = 0.0;
            for(int j = Math.max(-radius, -m); j <= radius && m + j < n; j++) {
                double wj = weight[Math.abs(j)];
                w += wj;
                if( j == 0 )
                    continue;
                double[] a = ElsMath.toRotationVector(ElsMath.mul(inverse, orientation[m + j]));
                sx += wj * a[0];
                sy += wj * a[1];
                sz += wj * a[2];
            }
            out[m] = ElsMath.normalize(ElsMath.mul(orientation[m], ElsMath.fromRotationVector(sx / w, sy / w, sz / w)));
        }
        return out;
    }

    /** Solves (hold + bend D'D) x = hold y for a curve, D taking second differences: the smoothest
     *  curve near y. The matrix has five diagonals; it is split into L D L' once. */
    static final class Band {
        private final int n;
        private final double hold;
        private final double[] d, l1, l2, x;

        Band(int n, double bend, double hold) {
            this.n = n;
            this.hold = hold;
            d = new double[n];
            l1 = new double[n]; // below the diagonal, by one
            l2 = new double[n]; // by two
            x = new double[n];
            double[] a = new double[n], b = new double[n], c = new double[n];
            for(int k = 0; k < n; k++)
                a[k] = hold;
            for(int k = 0; k + 2 < n; k++) {
                a[k] += bend;
                a[k + 1] += 4.0 * bend;
                a[k + 2] += bend;
                b[k + 1] -= 2.0 * bend;
                b[k + 2] -= 2.0 * bend;
                c[k + 2] += bend;
            }
            for(int k = 0; k < n; k++) {
                double e2 = k >= 2 ? c[k] : 0.0;
                double e1 = k >= 1 ? b[k] - (k >= 2 ? e2 * l1[k - 1] : 0.0) : 0.0;
                l2[k] = k >= 2 ? e2 / d[k - 2] : 0.0;
                l1[k] = k >= 1 ? e1 / d[k - 1] : 0.0;
                d[k] = a[k] - l1[k] * e1 - l2[k] * e2;
            }
        }

        void solve(double[][] y, double[][] out, int axis) {
            for(int k = 0; k < n; k++)
                x[k] = hold * y[k][axis] - (k >= 1 ? l1[k] * x[k - 1] : 0.0) - (k >= 2 ? l2[k] * x[k - 2] : 0.0);
            for(int k = n - 1; k >= 0; k--)
                x[k] = x[k] / d[k] - (k + 1 < n ? l1[k + 1] * x[k + 1] : 0.0) - (k + 2 < n ? l2[k + 2] * x[k + 2] : 0.0);
            for(int k = 0; k < n; k++)
                out[k][axis] = x[k];
        }
    }

    /** out[k] = min over j of (in[k + j] + |j| * ramp). */
    static void spreadMin(double[] in, double[] out, double ramp) {
        int n = in.length;
        if( n == 0 )
            return;
        out[0] = in[0];
        for(int k = 1; k < n; k++)
            out[k] = Math.min(in[k], out[k - 1] + ramp);
        for(int k = n - 2; k >= 0; k--)
            out[k] = Math.min(out[k], out[k + 1] + ramp);
    }
}
