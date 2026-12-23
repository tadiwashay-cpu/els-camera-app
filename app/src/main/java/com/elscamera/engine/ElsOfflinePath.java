package com.elscamera.engine;

/** ELS finish-after: plans the steady camera path for a whole saved video at once.
 *
 *  Unlike ElsPathSmoother (live, which only sees a fraction of a second ahead and must decide
 *  frame by frame), this sees every frame before drawing any, so:
 *  - the smoothing window can be much wider (about a second each side), giving a calm,
 *    "gimbal-like" path;
 *  - near the edge of the crop margin it eases to lighter smoothing well before it's needed
 *    and eases back after, looking both ways, so there's no sudden drop in steadiness;
 *  - only if even light smoothing doesn't fit is the correction scaled down, again eased
 *    both ways.
 *
 *  Three smoothing strengths are computed for each frame (strong, medium, light). For each
 *  frame the strongest blend that fits the margin is found, then the result is spread out in
 *  time (a frame never uses a stronger blend than its neighbours allow, within a ramp), so
 *  the strength changes gently.
 *
 *  Plain Java so it can be unit tested on a PC.
 */
public class ElsOfflinePath {
    /** Preference: stabilize after filming (record without the live stabilization). */
    public static final String PREF_FINISH = "preference_els_finish_after";
    public static final boolean PREF_FINISH_DEFAULT = false;

    // smoothing strengths, as Gaussian widths in seconds: strong, medium, light
    static final double[] LEVEL_SECONDS = {0.8, 0.35, 0.09};
    /** For the gimbal style: calmer, so it needs a bigger crop. */
    static final double[] CALM_SECONDS = {1.8, 0.8, 0.35, 0.09};
    private static final double LEVEL_RAMP_SECONDS = 0.5; // to move one level
    private static final double FRACTION_RAMP_SECONDS = 0.3; // to go from no correction to all

    private final ElsWarp warp;
    private final int n;
    private final double[][] orientation; // camera to world, per frame
    private final double[][] rate; // rotation per frame at each frame (rolling shutter)
    private final double[][] corrections;
    private final double[] strength; // 0 = strong ... 2 = light, after easing
    private final double[] fraction;

    /**
     * @param warp    The warp geometry (crop margin, focal length, rolling shutter).
     * @param motions motions[k] for k >= 1: rotation taking camera rays of frame k-1 to camera
     *                rays of frame k (as ElsMotionEstimator gives); motions[0] is ignored.
     *                A null entry means unknown (treated as no motion).
     * @param fps     Frame rate, for the smoothing widths.
     */
    public ElsOfflinePath(ElsWarp warp, double[][] motions, double fps) {
        this(warp, motions, fps, false);
    }

    /** @param calm The gimbal style: slow, even movements only. */
    public ElsOfflinePath(ElsWarp warp, double[][] motions, double fps, boolean calm) {
        double[] seconds = calm ? CALM_SECONDS : LEVEL_SECONDS;
        this.warp = warp;
        this.n = motions.length;
        if( fps <= 1.0 || fps > 240.0 )
            fps = 30.0;
        orientation = new double[n][];
        rate = new double[n][];
        corrections = new double[n][];
        strength = new double[n];
        fraction = new double[n];
        if( n == 0 )
            return;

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

        // the three strengths
        int levels = seconds.length;
        double[][][] level = new double[levels][][];
        for(int l = 0; l < levels; l++)
            level[l] = smoothed(seconds[l] * fps);

        // 1. the strongest blend that fits, per frame (0 = strong, levels - 1 = light)
        double[] need = new double[n];
        for(int k = 0; k < n; k++)
            need[k] = neededStrength(level, k);
        // 2. spread out in time: lighter where any frame within the ramp needs it
        spreadMax(need, strength, 1.0 / (LEVEL_RAMP_SECONDS * fps));
        double[] fit = new double[n];
        for(int k = 0; k < n; k++) {
            corrections[k] = blend(level, k, strength[k]);
            fit[k] = warp.fitFraction(corrections[k], rate[k]);
        }
        // 3. last resort: scale down, eased both ways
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

    /** How light the smoothing is at frame k: 0 = strong, 2 = light. */
    public double strength(int k) {
        return strength[clamp(k)];
    }

    /** The fraction of the correction used at frame k (1 = all). */
    public double fraction(int k) {
        return fraction[clamp(k)];
    }

    /** The share of frames that use the strong smoothing fully (for the log). */
    public double strongShare() {
        if( n == 0 )
            return 0.0;
        int c = 0;
        for(int k = 0; k < n; k++) {
            if( strength[k] < 0.01 && fraction[k] >= 0.999 )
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

    private int clamp(int k) {
        return Math.max(0, Math.min(n - 1, k));
    }

    /** The correction (smoothed orientation relative to each frame) for a Gaussian of width
     *  sigma frames, symmetric so a steady pan has no lag.
     */
    private double[][] smoothed(double sigma) {
        sigma = Math.max(0.5, sigma);
        int maxRadius = (int)Math.ceil(3.0 * sigma);
        double[] weight = new double[maxRadius + 1];
        for(int j = 0; j <= maxRadius; j++)
            weight[j] = Math.exp(-0.5 * j * j / (sigma * sigma));
        double[][] out = new double[n][];
        for(int m = 0; m < n; m++) {
            int radius = Math.min(maxRadius, Math.min(m, n - 1 - m));
            double[] qmInverse = ElsMath.conj(orientation[m]);
            double sx = 0.0, sy = 0.0, sz = 0.0, w = 1.0;
            for(int j = 1; j <= radius; j++) {
                double[] a = ElsMath.toRotationVector(ElsMath.mul(qmInverse, orientation[m - j]));
                double[] b = ElsMath.toRotationVector(ElsMath.mul(qmInverse, orientation[m + j]));
                double wj = weight[j];
                sx += wj * (a[0] + b[0]);
                sy += wj * (a[1] + b[1]);
                sz += wj * (a[2] + b[2]);
                w += 2.0 * wj;
            }
            out[m] = ElsMath.fromRotationVector(sx / w, sy / w, sz / w);
        }
        return out;
    }

    private double neededStrength(double[][][] level, int k) {
        int last = level.length - 1;
        if( warp.fits(level[0][k], rate[k]) )
            return 0.0;
        for(int l = 1; l <= last; l++) {
            double[] lighter = level[l][k];
            if( warp.fits(lighter, rate[k]) ) {
                // the largest share of the stronger level that still fits
                double[] stronger = level[l - 1][k];
                double lo = 0.0, hi = 1.0;
                for(int i = 0; i < 10; i++) {
                    double mid = 0.5 * (lo + hi);
                    if( warp.fits(slerp(lighter, stronger, mid), rate[k]) )
                        lo = mid;
                    else
                        hi = mid;
                }
                return l - lo;
            }
        }
        return last;
    }

    /** The correction at frame k for a strength s between 0 (strong) and levels - 1 (light). */
    private static double[] blend(double[][][] level, int k, double s) {
        int last = level.length - 1;
        if( s <= 0.0 )
            return level[0][k];
        if( s >= last )
            return level[last][k];
        int l = (int)Math.floor(s);
        double t = s - l; // 0 = level l, 1 = level l + 1
        return slerp(level[l][k], level[l + 1][k], t);
    }

    /** out[k] = max over j of (in[k + j] - |j| * ramp): a value that never rises or falls
     *  faster than ramp per frame and is never below in[k].
     */
    static void spreadMax(double[] in, double[] out, double ramp) {
        int n = in.length;
        if( n == 0 )
            return;
        out[0] = in[0];
        for(int k = 1; k < n; k++)
            out[k] = Math.max(in[k], out[k - 1] - ramp);
        for(int k = n - 2; k >= 0; k--)
            out[k] = Math.max(out[k], out[k + 1] - ramp);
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

    /** Rotation a turned a fraction t of the way to rotation b. */
    private static double[] slerp(double[] a, double[] b, double t) {
        if( t >= 1.0 )
            return b;
        if( t <= 0.0 )
            return a;
        return ElsMath.normalize(ElsMath.mul(a, ElsMath.scale(ElsMath.mul(ElsMath.conj(a), b), t)));
    }
}
