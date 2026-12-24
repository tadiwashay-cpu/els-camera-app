package com.elscamera.camera;

import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

public class ZoomRideTest {
    @Test
    public void curves() {
        for(ZoomRide.Curve c : new ZoomRide.Curve[]{ZoomRide.Curve.SMOOTH, ZoomRide.Curve.SOFT_START, ZoomRide.Curve.SOFT_END, ZoomRide.Curve.EVEN, new ZoomRide.Curve(1, 0, 0, 1)}) {
            double last = 0;
            for(int i = 0; i <= 100; i++) {
                double v = c.at(i / 100.0);
                assertTrue("never backwards", v >= last - 1e-6);
                last = v;
            }
            assertEquals(0, c.at(0), 0);
            assertEquals(1, c.at(1), 0);
            assertTrue(ZoomRide.Curve.read(c.write()).same(c));
        }
        assertEquals(0.5, ZoomRide.Curve.SMOOTH.at(0.5), 0.001);
        assertEquals(0.3, ZoomRide.Curve.EVEN.at(0.3), 0.01);
        assertTrue(ZoomRide.Curve.SOFT_START.at(0.1) < 0.03);
        assertSame(ZoomRide.Curve.SMOOTH, ZoomRide.Curve.read("1,2"));
        assertSame(ZoomRide.Curve.SMOOTH, ZoomRide.Curve.read(null));
        assertSame(ZoomRide.Curve.SMOOTH, ZoomRide.Curve.read("a,b,c,d"));
    }

    @Test
    public void rideStartsAndEndsGently() {
        ZoomRide r = new ZoomRide(1);
        r.ride(2, 1500, ZoomRide.Curve.SMOOTH, 1000);
        float last = 1;
        double most = 0, first = 0, end = 0;
        for(int t = 1033; t <= 2500; t += 33) {
            float z = r.at(t);
            double step = Math.log(z / last);
            assertTrue(step >= -1e-6);
            if( t < 1070 )
                first = Math.max(first, step);
            if( t > 2430 )
                end = Math.max(end, step);
            most = Math.max(most, step);
            last = z;
        }
        assertTrue(first < 0.15 * most && end < 0.15 * most);
        assertEquals(2, r.at(2501), 1e-4);
        assertFalse(r.isMoving());
        // changed half way: goes on from where it is
        r.ride(1, 1500, ZoomRide.Curve.SMOOTH, 3000);
        float half = r.at(3750);
        r.ride(4, 1500, ZoomRide.Curve.SMOOTH, 3750);
        assertEquals(half, r.at(3751), 0.01);
        assertEquals(4, r.at(9000), 1e-3);
    }

    @Test
    public void followingTakesTheJerksOut() {
        ZoomRide r = new ZoomRide(1);
        float last = 1;
        double most = 0;
        for(int i = 0; i < 60; i++) {
            if( i % 6 == 0 && i < 30 )
                r.follow(1 + 0.2f * (i / 6 + 1), i * 33); // fingers move in jumps
            float z = r.at(i * 33);
            assertTrue("doesn't swing past", z <= 2.0001f && z >= last - 1e-4);
            most = Math.max(most, z / last);
            last = z;
        }
        assertEquals(2, last, 0.01);
        assertTrue("" + most, most < 1.09);
        assertFalse(r.isMoving());
    }
}
