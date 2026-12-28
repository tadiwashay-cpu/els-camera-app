package com.elscamera.engine;

/** ELS: finds out how long the sensor takes to read a frame, from the video itself.
 *
 *  The rows of a frame are read one after another, so while the camera turns the lower part of the
 *  picture is seen a little later than the upper part (see ElsWarp). Points tracked from one
 *  frame to the next then don't quite move as one turn of the camera says they should: how far
 *  they are off grows with their row and with how the turning speeds up and slows down. How much
 *  of that pattern is in the errors that are left after the turn is taken out is the readout time.
 *  A hand's shake over a few seconds is enough, and phones that don't tell (many cheap ones) are
 *  no different from those that do.
 *
 *  Plain Java so it can be unit tested on a PC.
 */
public class ElsShutterMeter {
    /** The answer is worked out in this many parts of the video, to see whether they agree. */
    private static final int PARTS = 6;
    private static final double LEAST_WEIGHT = 1500.0; // squared pixels of pattern seen (640 wide)
    private static final double MOST_ERROR = 0.12;

    private final double focal, cx, cy, height;
    private final double[] found = new double[PARTS], weight = new double[PARTS];
    private int frames;
    // the frame before: its points, what was left of them, and its turn and the one before that
    private double[] points; // px, py, qx, qy
    private int count;
    private double[] turn, turnBefore;

    public ElsShutterMeter(int width, int height, double focalNorm) {
        focal = focalNorm * width;
        cx = 0.5 * (width - 1);
        cy = 0.5 * (height - 1);
        this.height = height;
    }

    /** Tracking was lost: the turns before and after don't belong together. */
    public void gap() {
        points = null;
        turn = turnBefore = null;
    }

    /**
     * Adds a frame.
     * @param motion The turn found (previous camera rays to this frame's).
     * @param p      Points that agree with it: where they were and are (px, py, qx, qy), n of them.
     */
    public void add(double[] motion, double[] p, int n) {
        double[] now = ElsMath.toRotationVector(motion);
        if( points != null && turnBefore != null && count >= 30 )
            measure(now);
        turnBefore = turn;
        turn = now;
        points = p;
        count = n;
        frames++;
    }

    /** Looks at the frame before, now that the turn after it is known too. */
    private void measure(double[] next) {
        // the speed of turning in the middle of the two frames the points were tracked between
        double[] from = new double[3], to = new double[3];
        for(int i = 0; i < 3; i++) {
            from[i] = 0.5 * (turnBefore[i] + turn[i]);
            to[i] = 0.5 * (turn[i] + next[i]);
        }
        double[] m = ElsMath.toMatrix(ElsMath.fromRotationVector(turn[0], turn[1], turn[2]));
        // for each point: the pattern a readout of one whole frame would leave, and the three
        // patterns of a turn, which the fit of the turn has taken up already
        double[] normal = new double[9], right = new double[3];
        double[][] rows = new double[2 * count][];
        for(int k = 0; k < count; k++) {
            double x = (points[4 * k] - cx) / focal, y = (points[4 * k + 1] - cy) / focal;
            double X = m[0] * x + m[1] * y + m[2], Y = m[3] * x + m[4] * y + m[5], Z = m[6] * x + m[7] * y + m[8];
            if( Z < 0.1 )
                return;
            X /= Z;
            Y /= Z;
            double errorX = points[4 * k + 2] - cx - focal * X, errorY = points[4 * k + 3] - cy - focal * Y;
            // how the picture moves for a small turn about each axis
            double[] jx = {-focal * X * Y, focal * (1.0 + X * X), -focal * Y}, jy = {-focal * (1.0 + Y * Y), focal * X * Y, focal * X};
            double a1 = (points[4 * k + 1] + 0.5) / height - 0.5, a2 = (points[4 * k + 3] + 0.5) / height - 0.5;
            double px = 0.0, py = 0.0;
            for(int i = 0; i < 3; i++) {
                double w = a2 * to[i] - a1 * from[i];
                px += jx[i] * w;
                py += jy[i] * w;
            }
            rows[2 * k] = new double[]{jx[0], jx[1], jx[2], px, errorX};
            rows[2 * k + 1] = new double[]{jy[0], jy[1], jy[2], py, errorY};
        }
        for(double[] r : rows) {
            for(int i = 0; i < 3; i++) {
                for(int j = 0; j < 3; j++)
                    normal[3 * i + j] += r[i] * r[j];
                right[i] += r[i] * r[3];
            }
        }
        double[] turned = ElsMath.solve3(normal, right);
        if( turned == null )
            return;
        double sum = 0.0, all = 0.0;
        for(double[] r : rows) {
            double pattern = r[3] - turned[0] * r[0] - turned[1] * r[1] - turned[2] * r[2];
            sum += pattern * r[4];
            all += pattern * pattern;
        }
        int part = frames / 15 % PARTS; // half a second each, turn by turn
        found[part] += sum;
        weight[part] += all;
    }

    /** The readout time as a share of the time between frames, or NaN if it can't be told. */
    public double getReadout() {
        double sum = 0.0, all = 0.0;
        for(int i = 0; i < PARTS; i++) {
            sum += found[i];
            all += weight[i];
        }
        if( all < LEAST_WEIGHT )
            return Double.NaN;
        double answer = sum / all;
        return getError() > MOST_ERROR || answer < -0.05 || answer > 1.1 ? Double.NaN : Math.max(0.0, Math.min(1.0, answer));
    }

    /** How far the parts of the video disagree, as the likely error of the answer. */
    public double getError() {
        double sum = 0.0, all = 0.0, spread = 0.0;
        for(int i = 0; i < PARTS; i++) {
            sum += found[i];
            all += weight[i];
        }
        if( all <= 0.0 )
            return 1.0;
        for(int i = 0; i < PARTS; i++) {
            double d = found[i] - sum / all * weight[i];
            spread += d * d;
        }
        return Math.sqrt(spread * PARTS / (PARTS - 1.0)) / all;
    }

    public String report() {
        double sum = 0.0, all = 0.0;
        for(int i = 0; i < PARTS; i++) {
            sum += found[i];
            all += weight[i];
        }
        return String.format(java.util.Locale.US, "readout %.2f of a frame +- %.2f (seen %.0f)", all > 0.0 ? sum / all : 0.0, getError(), all);
    }
}
