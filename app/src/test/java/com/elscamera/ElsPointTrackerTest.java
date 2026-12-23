package com.elscamera;

import com.elscamera.engine.ElsMotionEstimator;

import org.junit.Test;

import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/** Tests ELS step 3's hand-off of point tracking to another tracker (the GPU): it must be
 *  checked against the CPU's own tracking before it is trusted, and turned down if it's wrong. */
public class ElsPointTrackerTest {
    private static final int W = 320, H = 240, BW = 700, BH = 560;
    private final float[] scene = makeScene();
    private int prevOx, prevOy, curOx, curOy;

    private static float[] makeScene() {
        Random r = new Random(5);
        float[] big = new float[BW * BH];
        for(int i = 0; i < big.length; i++)
            big[i] = r.nextFloat() * 255;
        for(int pass = 0; pass < 3; pass++) {
            float[] t = big.clone();
            for(int y = 1; y < BH - 1; y++) {
                for(int x = 1; x < BW - 1; x++) {
                    int i = y * BW + x;
                    t[i] = (big[i] * 4 + big[i - 1] + big[i + 1] + big[i - BW] + big[i + BW]) / 8f;
                }
            }
            big = t;
        }
        return big;
    }

    private byte[] frame(int ox, int oy) {
        byte[] l = new byte[W * H];
        for(int y = 0; y < H; y++) {
            for(int x = 0; x < W; x++) {
                float v = (scene[(y + oy) * BW + x + ox] - 100) * 3 + 128;
                l[y * W + x] = (byte)Math.max(0, Math.min(255, Math.round(v)));
            }
        }
        return l;
    }

    /** A tracker that knows the true answer, optionally off by (biasX, 0). */
    private ElsMotionEstimator.PointTracker truth(final double biasX, final boolean[] called) {
        return new ElsMotionEstimator.PointTracker() {
            @Override
            public boolean track(int count, double[] px, double[] py, double[] gx, double[] gy, double[] qx, double[] qy, double[] err) {
                called[0] = true;
                for(int i = 0; i < count; i++) {
                    qx[i] = px[i] + prevOx - curOx + biasX;
                    qy[i] = py[i] + prevOy - curOy;
                    err[i] = 2.0;
                }
                return true;
            }
        };
    }

    private int run(ElsMotionEstimator estimator, int frames) {
        int good = 0;
        for(int f = 0; f < frames; f++) {
            prevOx = curOx;
            prevOy = curOy;
            curOx = 150 + (int)Math.round(25 * Math.sin(f * 0.15));
            curOy = 120 + (int)Math.round(18 * Math.cos(f * 0.11));
            ElsMotionEstimator.Result result = estimator.estimate(frame(curOx, curOy));
            if( result.status == ElsMotionEstimator.STATUS_GOOD )
                good++;
        }
        return good;
    }

    @Test
    public void rightTrackerIsTrusted() {
        ElsMotionEstimator estimator = new ElsMotionEstimator(W, H, 0.78);
        boolean[] called = {false};
        estimator.setPointTracker(truth(0.0, called));
        int good = run(estimator, 40);
        assertTrue(called[0]);
        assertEquals(estimator.getTrackerReport(), ElsMotionEstimator.TRACKER_TRUSTED, estimator.getTrackerState());
        assertTrue("good frames " + good, good >= 35);
    }

    @Test
    public void wrongTrackerIsTurnedDown() {
        ElsMotionEstimator estimator = new ElsMotionEstimator(W, H, 0.78);
        boolean[] called = {false};
        estimator.setPointTracker(truth(1.0, called)); // a pixel off everywhere
        int good = run(estimator, 40);
        assertEquals(estimator.getTrackerReport(), ElsMotionEstimator.TRACKER_REJECTED, estimator.getTrackerState());
        assertTrue("good frames " + good, good >= 35); // the CPU did the work all along
    }

    @Test
    public void failingTrackerIsTurnedDown() {
        ElsMotionEstimator estimator = new ElsMotionEstimator(W, H, 0.78);
        estimator.setPointTracker(new ElsMotionEstimator.PointTracker() {
            @Override
            public boolean track(int count, double[] px, double[] py, double[] gx, double[] gy, double[] qx, double[] qy, double[] err) {
                throw new RuntimeException("GPU gone");
            }
        });
        int good = run(estimator, 20);
        assertEquals(ElsMotionEstimator.TRACKER_REJECTED, estimator.getTrackerState());
        assertTrue("good frames " + good, good >= 15);
    }
}
