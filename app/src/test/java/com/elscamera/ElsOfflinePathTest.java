package com.elscamera;

import com.elscamera.engine.ElsMath;
import com.elscamera.engine.ElsOfflinePath;
import com.elscamera.engine.ElsWarp;

import com.elscamera.camera.LevelTrack;

import org.junit.Test;

import java.util.Random;

import static org.junit.Assert.assertTrue;

/** Tests ELS finish-after's path planning (the whole video at once). */
public class ElsOfflinePathTest {
    private static final double FPS = 30.0;

    private static ElsWarp warp() {
        ElsWarp warp = new ElsWarp(1920, 1440, 0.78, 1.15);
        warp.setReadoutFraction(0.5);
        return warp;
    }

    /** Motions from true camera orientations (rotation vectors per frame). */
    private static double[][] motions(double[][] rv) {
        double[][] m = new double[rv.length][];
        for(int k = 1; k < rv.length; k++) {
            double[] a = ElsMath.fromRotationVector(rv[k - 1][0], rv[k - 1][1], rv[k - 1][2]);
            double[] b = ElsMath.fromRotationVector(rv[k][0], rv[k][1], rv[k][2]);
            m[k] = ElsMath.normalize(ElsMath.mul(ElsMath.conj(b), a));
        }
        return m;
    }

    /** Sum of the second differences of the orientations (the shake left), in radians. */
    private static double shake(double[][] q, int from, int to) {
        double sum = 0.0;
        for(int k = from + 1; k < to - 1; k++) {
            double[] d1 = ElsMath.toRotationVector(ElsMath.mul(ElsMath.conj(q[k - 1]), q[k]));
            double[] d2 = ElsMath.toRotationVector(ElsMath.mul(ElsMath.conj(q[k]), q[k + 1]));
            double dx = d2[0] - d1[0], dy = d2[1] - d1[1], dz = d2[2] - d1[2];
            sum += Math.sqrt(dx * dx + dy * dy + dz * dz);
        }
        return sum;
    }

    /** Real orientations (camera to world) chained the same way as the planner does. */
    private static double[][] chain(double[][] motions) {
        double[][] q = new double[motions.length][];
        q[0] = ElsMath.identity();
        for(int k = 1; k < motions.length; k++)
            q[k] = ElsMath.normalize(ElsMath.mul(q[k - 1], ElsMath.conj(motions[k])));
        return q;
    }

    private static double[][] virtual(double[][] real, ElsOfflinePath path) {
        double[][] v = new double[real.length][];
        for(int k = 0; k < real.length; k++)
            v[k] = ElsMath.normalize(ElsMath.mul(real[k], path.correction(k)));
        return v;
    }

    private static double[][] handheld(int n, double amp, double panPerFrame, long seed) {
        Random random = new Random(seed);
        double[][] rv = new double[n][3];
        double px = 0, py = 0, pz = 0, vx = 0, vy = 0, vz = 0;
        for(int k = 0; k < n; k++) {
            // a wobbly hand: random accelerations, pulled back to the centre
            vx = 0.8 * vx + amp * random.nextGaussian() - 0.05 * px;
            vy = 0.8 * vy + amp * random.nextGaussian() - 0.05 * py;
            vz = 0.8 * vz + 0.5 * amp * random.nextGaussian() - 0.05 * pz;
            px += vx;
            py += vy;
            pz += vz;
            rv[k][0] = px;
            rv[k][1] = py + panPerFrame * k;
            rv[k][2] = pz;
        }
        return rv;
    }

    @Test
    public void steadyPanIsKept() {
        int n = 300;
        double[][] rv = new double[n][3];
        for(int k = 0; k < n; k++)
            rv[k][1] = 0.004 * k; // about 7 degrees a second
        ElsOfflinePath path = new ElsOfflinePath(warp(), motions(rv), FPS);
        for(int k = 40; k < n - 40; k++) {
            double angle = ElsMath.angle(path.correction(k));
            assertTrue("frame " + k + " correction " + angle, angle < 1.0e-3);
        }
    }

    @Test
    public void shakeIsRemovedAndFits() {
        int n = 600;
        double[][] m = motions(handheld(n, 0.0008, 0.002, 1));
        ElsWarp warp = warp();
        ElsOfflinePath path = new ElsOfflinePath(warp, m, FPS);
        double[][] real = chain(m);
        double before = shake(real, 30, n - 30);
        double after = shake(virtual(real, path), 30, n - 30);
        assertTrue("shake before " + before + " after " + after, after < 0.2 * before);
        for(int k = 0; k < n; k++)
            assertTrue("frame " + k + " doesn't fit", warp.fitFraction(path.correction(k), path.rate(k)) > 0.98);
        assertTrue("strong share " + path.strongShare(), path.strongShare() > 0.5);
    }

    @Test
    public void gimbalIsCalmerAndFits() {
        int n = 600;
        double[][] rv = handheld(n, 0.0008, 0.0, 1);
        for(int k = 0; k < n; k++)
            rv[k][1] += 0.02 * Math.sin(2 * Math.PI * k / 90.0); // a slow sway, once in 3 seconds
        double[][] m = motions(rv);
        ElsWarp warp = new ElsWarp(1920, 1080, 0.8, 1.33);
        double[] left = new double[2];
        for(int calm = 0; calm < 2; calm++) {
            ElsOfflinePath path = new ElsOfflinePath(warp, m, FPS, calm == 1);
            double[][] steady = virtual(chain(m), path);
            for(int k = 200; k < 400; k++)
                left[calm] = Math.max(left[calm], ElsMath.angle(ElsMath.mul(ElsMath.conj(steady[300]), steady[k])));
            for(int k = 0; k < n; k++)
                assertTrue("frame " + k + " doesn't fit", warp.fitFraction(path.correction(k), path.rate(k)) > 0.98);
        }
        System.out.println("sway left: normal " + left[0] + ", gimbal " + left[1]);
        // of a sway of 0.02 either way
        assertTrue("sway left: normal " + left[0] + ", gimbal " + left[1], left[0] < 0.004 && left[1] < 0.0015);
    }

    @Test
    public void bigShakeEasesAndStillFits() {
        int n = 600;
        double[][] m = motions(handheld(n, 0.004, 0.0, 2));
        ElsWarp warp = warp();
        ElsOfflinePath path = new ElsOfflinePath(warp, m, FPS);
        for(int k = 0; k < n; k++) {
            assertTrue("frame " + k + " doesn't fit", warp.fitFraction(path.correction(k), path.rate(k)) > 0.98);
            if( k > 0 ) {
                double fstep = Math.abs(path.fraction(k) - path.fraction(k - 1));
                assertTrue("frame " + k + " fraction jumps by " + fstep, fstep <= 1.0 / (0.3 * FPS) + 1.0e-9);
            }
        }
        // still steadier than the raw camera
        double[][] real = chain(m);
        assertTrue(shake(virtual(real, path), 30, n - 30) < 0.6 * shake(real, 30, n - 30));
    }

    /** The first and last frames used to be left as filmed. */
    @Test
    public void startAndEndAreSteady() {
        int n = 300;
        double[][] m = motions(handheld(n, 0.0008, 0.0, 5));
        double[][] real = chain(m), steady = virtual(real, new ElsOfflinePath(warp(), m, FPS));
        assertTrue(shake(steady, 0, 25) < 0.1 * shake(real, 0, 25));
        assertTrue(shake(steady, n - 25, n) < 0.1 * shake(real, n - 25, n));
    }

    @Test
    public void lostFramesInAPanAreFilledIn() {
        int n = 200;
        double[][] rv = new double[n][3];
        for(int k = 0; k < n; k++)
            rv[k][1] = 0.006 * k;
        double[][] m = motions(rv), real = chain(m);
        for(int k = 80; k < 84; k++)
            m[k] = null;
        ElsOfflinePath path = new ElsOfflinePath(warp(), m, FPS);
        double off = ElsMath.angle(ElsMath.mul(ElsMath.conj(path.relative(120, 60)), ElsMath.mul(ElsMath.conj(real[60]), real[120])));
        assertTrue("off by " + off, off < 0.006); // of 0.024 lost
        // one at each end, and nothing known at all
        m[1] = m[n - 1] = null;
        for(double[] v : ElsOfflinePath.fillGaps(m, FPS))
            assertTrue(v == null || ElsMath.angle(v) < 0.0061);
    }

    /** Filmed 2 degrees askew, upright and with the phone on its side: gravity puts it right. */
    @Test
    public void horizonIsLevelled() {
        int n = 300;
        double tilt = Math.toRadians(2.0);
        for(int side = 0; side < 2; side++) {
            double[][] m = motions(handheld(n, 0.0004, 0.0, 8)), real = chain(m), g = new double[n][];
            Random random = new Random(9);
            // down in the first frame, and so in the world
            double a = tilt + (side == 0 ? 0.0 : Math.PI / 2);
            double[] world = {Math.sin(a), Math.cos(a), 0.0};
            for(int k = 0; k < n; k++) {
                g[k] = ElsMath.apply(ElsMath.toMatrix(ElsMath.conj(real[k])), world);
                for(int i = 0; i < 3; i++)
                    g[k][i] += 0.05 * random.nextGaussian(); // a hand shakes the sensor too
                if( k % 7 == 0 )
                    g[k] = null;
            }
            ElsWarp warp = new ElsWarp(1920, 1080, 0.8, 1.2);
            ElsOfflinePath path = new ElsOfflinePath(warp, m, FPS, false, g);
            double[][] steady = virtual(real, path);
            double worst = 0.0;
            for(int k = 0; k < n; k++) {
                double[] v = ElsMath.apply(ElsMath.toMatrix(ElsMath.conj(steady[k])), world);
                double off = side == 0 ? Math.atan2(v[0], v[1]) : Math.atan2(-v[1], v[0]);
                worst = Math.max(worst, Math.abs(off));
                assertTrue(warp.fitFraction(path.correction(k), path.rate(k)) > 0.98);
            }
            System.out.println("levelled to within " + Math.toDegrees(worst) + " deg");
            assertTrue(worst < Math.toRadians(0.6));
        }
    }

    @Test
    public void cropSuitsTheVideo() {
        double[][] still = motions(handheld(300, 0.0001, 0.0, 6)), rough = motions(handheld(300, 0.005, 0.0, 7));
        double less = ElsOfflinePath.chooseCrop(1920, 1080, 0.8, 0.5, still, FPS, false, 1.15);
        double more = ElsOfflinePath.chooseCrop(1920, 1080, 0.8, 0.5, rough, FPS, false, 1.15);
        System.out.println("crop for a still video " + less + ", for a rough one " + more);
        assertTrue(less < 1.15 && less >= 1.08);
        assertTrue(more > 1.15 && more <= 1.35);
    }

    @Test
    public void levelIsKeptWithTheFaces() {
        LevelTrack t = new LevelTrack();
        t.add(0, new double[]{0.0, 1.0, 0.0});
        t.add(33000, new double[]{0.1, 0.99, -0.05});
        String text = "0 0.500 0.500 0.100\n" + t.write() + "g 66";
        LevelTrack back = LevelTrack.read(text);
        assertTrue(back.size() == 2 && com.elscamera.camera.FaceTrack.read(text).size() == 1);
        double[][] at = back.at(java.util.Arrays.asList(5000L, 38000L, 900000L));
        assertTrue(at[0][1] == 1.0 && Math.abs(at[1][0] - 0.1) < 1.0e-9 && at[2] == null);
    }

    @Test
    public void shortAndEmptyVideos() {
        ElsOfflinePath empty = new ElsOfflinePath(warp(), new double[0][], FPS);
        assertTrue(empty.getFrameCount() == 0);
        double[][] one = new double[1][];
        ElsOfflinePath single = new ElsOfflinePath(warp(), one, FPS);
        assertTrue(ElsMath.angle(single.correction(0)) < 1.0e-9);
        double[][] lost = new double[50][]; // tracking lost everywhere: nulls
        ElsOfflinePath none = new ElsOfflinePath(warp(), lost, FPS);
        for(int k = 0; k < 50; k++)
            assertTrue(ElsMath.angle(none.correction(k)) < 1.0e-9);
    }

    @Test
    public void motionBlurFollowsTheSteadyPan() {
        int n = 200;
        double rate = 0.004; // radians per frame
        double[][] rv = new double[n][3];
        for(int k = 0; k < n; k++)
            rv[k][1] = rate * k;
        ElsOfflinePath path = new ElsOfflinePath(warp(), motions(rv), FPS);
        int k = 100;
        assertTrue("blur " + path.blurAngle(k, 0.5), Math.abs(path.blurAngle(k, 0.5) - 0.5 * rate) < 1.0e-4);
        double[][] samples = path.blurCorrections(k, 0.5, 5);
        // the middle sample is the frame's own correction; the ends spread over 0.4 of a frame
        assertTrue(ElsMath.angle(ElsMath.mul(ElsMath.conj(samples[2]), path.correction(k))) < 1.0e-9);
        double spread = ElsMath.angle(ElsMath.mul(ElsMath.conj(samples[0]), samples[4]));
        assertTrue("spread " + spread, Math.abs(spread - 0.4 * rate) < 1.0e-4);
    }

    @Test
    public void noBlurWhenStill() {
        int n = 100;
        double[][] m = motions(handheld(n, 0.0004, 0.0, 3));
        ElsOfflinePath path = new ElsOfflinePath(warp(), m, FPS);
        // shake is removed, so the steady camera hardly moves and there's next to no blur
        for(int k = 30; k < n - 30; k++)
            assertTrue("frame " + k + " blur " + path.blurAngle(k, 0.5), path.blurAngle(k, 0.5) < 2.0e-4);
        double[][] one = path.blurCorrections(50, 0.5, 1);
        assertTrue(one.length == 1 && ElsMath.angle(ElsMath.mul(ElsMath.conj(one[0]), path.correction(50))) < 1.0e-12);
    }

    @Test
    public void relativeMatchesTheMotion() {
        double[][] m = motions(handheld(50, 0.002, 0.001, 4));
        ElsOfflinePath path = new ElsOfflinePath(warp(), m, FPS);
        for(int k = 1; k < 50; k++) {
            double d = ElsMath.angle(ElsMath.mul(ElsMath.conj(path.relative(k - 1, k)), m[k]));
            assertTrue("frame " + k + " off by " + d, d < 1.0e-9);
        }
    }
}
