package com.elscamera;

import com.elscamera.engine.ElsMath;
import com.elscamera.engine.ElsShutterMeter;

import org.junit.Test;

import java.util.Random;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

public class ElsShutterMeterTest {
    private static final int W = 640, H = 360;
    private static final double FOCAL = 0.7;

    /** Where a point of the scene is seen: the row it lands on decides when, and so from where. */
    private static double[] seen(double[] ray, double[] camera, double[] rate, double readout) {
        double[] p = {0.0, 0.5 * H};
        for(int round = 0; round < 4; round++) {
            double a = ((p[1] + 0.5) / H - 0.5) * readout;
            double[] v = ElsMath.apply(ElsMath.toMatrix(ElsMath.mul(ElsMath.fromRotationVector(a * rate[0], a * rate[1], a * rate[2]), ElsMath.conj(camera))), ray);
            p = new double[]{0.5 * (W - 1) + FOCAL * W * v[0] / v[2], 0.5 * (H - 1) + FOCAL * W * v[1] / v[2]};
        }
        return p;
    }

    private static ElsShutterMeter film(double readout, double shake, int frames) {
        Random random = new Random(3);
        double[][] camera = new double[frames + 1][];
        double[][] motion = new double[frames + 1][];
        double[] speed = new double[3];
        camera[0] = ElsMath.identity();
        for(int k = 1; k <= frames; k++) {
            for(int i = 0; i < 3; i++)
                speed[i] = 0.6 * speed[i] + shake * random.nextGaussian();
            motion[k] = ElsMath.fromRotationVector(speed[0], speed[1], speed[2]);
            camera[k] = ElsMath.mul(camera[k - 1], ElsMath.conj(motion[k]));
        }
        ElsShutterMeter meter = new ElsShutterMeter(W, H, FOCAL);
        for(int k = 2; k < frames; k++) {
            double[] before = middle(motion[k - 1], motion[k]), now = middle(motion[k], motion[k + 1]);
            double[] p = new double[4 * 100];
            for(int i = 0; i < 100; i++) {
                double[] ray = ElsMath.apply(ElsMath.toMatrix(camera[k]), new double[]{random.nextDouble() - 0.5, 0.5 * (random.nextDouble() - 0.5), 1.0});
                double[] a = seen(ray, camera[k - 1], before, readout), b = seen(ray, camera[k], now, readout);
                p[4 * i] = a[0];
                p[4 * i + 1] = a[1];
                p[4 * i + 2] = b[0] + 0.15 * random.nextGaussian();
                p[4 * i + 3] = b[1] + 0.15 * random.nextGaussian();
            }
            meter.add(motion[k], p, 100);
        }
        return meter;
    }

    private static double[] middle(double[] a, double[] b) {
        double[] u = ElsMath.toRotationVector(a), v = ElsMath.toRotationVector(b);
        return new double[]{0.5 * (u[0] + v[0]), 0.5 * (u[1] + v[1]), 0.5 * (u[2] + v[2])};
    }

    @Test
    public void findsTheReadoutTime() {
        for(double readout : new double[]{0.0, 0.3, 0.6, 0.9}) {
            ElsShutterMeter meter = film(readout, 0.006, 240);
            System.out.println("readout " + readout + ": " + meter.report());
            assertEquals(readout, meter.getReadout(), 0.06);
        }
    }

    @Test
    public void saysSoWhenItCantTell() {
        assertTrue(Double.isNaN(film(0.6, 0.0001, 240).getReadout())); // hardly any shake
        assertTrue(Double.isNaN(new ElsShutterMeter(W, H, FOCAL).getReadout()));
    }
}
