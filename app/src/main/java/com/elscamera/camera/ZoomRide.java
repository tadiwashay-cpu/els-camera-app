package com.elscamera.camera;

import java.util.Locale;

/** Moves the zoom like a camera operator would: it sets off, travels and arrives along a curve.
 *  A ride goes to a place in a given time; following (for pinching) stays just behind the
 *  fingers and takes the jerks out. All in steps of equal ratio: from 1x to 2x looks as fast as
 *  from 2x to 4x. No Android classes. Times are milliseconds. */
public final class ZoomRide {
    /** The curve: how far along the way (0 to 1) at each part of the time (0 to 1), a Bezier
     *  curve from 0,0 to 1,1 with two handles. */
    public static final class Curve {
        public static final Curve SMOOTH = new Curve(0.65f, 0.0f, 0.35f, 1.0f), SOFT_START = new Curve(0.6f, 0.0f, 0.75f, 0.75f),
                SOFT_END = new Curve(0.25f, 0.25f, 0.4f, 1.0f), EVEN = new Curve(0.33f, 0.33f, 0.67f, 0.67f);
        public final float x1, y1, x2, y2;

        public Curve(float x1, float y1, float x2, float y2) {
            this.x1 = part(x1);
            this.y1 = part(y1);
            this.x2 = part(x2);
            this.y2 = part(y2);
        }

        private static float part(float v) {
            return v >= 0 && v <= 1 ? v : v > 1 ? 1 : 0; // not a number: 0
        }

        private static double bezier(double a, double b, double s) {
            return 3 * (1 - s) * (1 - s) * s * a + 3 * (1 - s) * s * s * b + s * s * s;
        }

        /** @param t 0 to 1. */
        public double at(double t) {
            if( t <= 0 )
                return 0;
            if( t >= 1 )
                return 1;
            // x only ever grows with s, so halving finds it
            double lo = 0, hi = 1;
            for(int i = 0; i < 24; i++) {
                double s = (lo + hi) / 2;
                if( bezier(x1, x2, s) < t )
                    lo = s;
                else
                    hi = s;
            }
            return bezier(y1, y2, (lo + hi) / 2);
        }

        public String write() {
            return String.format(Locale.US, "%.3f,%.3f,%.3f,%.3f", x1, y1, x2, y2);
        }

        /** SMOOTH if that isn't a curve. */
        public static Curve read(String s) {
            String[] v = s == null ? new String[0] : s.split(",");
            if( v.length != 4 )
                return SMOOTH;
            try {
                return new Curve(Float.parseFloat(v[0]), Float.parseFloat(v[1]), Float.parseFloat(v[2]), Float.parseFloat(v[3]));
            }
            catch(NumberFormatException e) {
                return SMOOTH;
            }
        }

        public boolean same(Curve c) {
            return Math.abs(x1 - c.x1) + Math.abs(y1 - c.y1) + Math.abs(x2 - c.x2) + Math.abs(y2 - c.y2) < 0.01f;
        }
    }

    /** How long following takes to close most of the gap. */
    private static final double FOLLOW_MS = 110;

    private double now, from, to, speed; // logarithms; speed per ms
    private long start, length, last;
    private Curve curve = Curve.EVEN;
    private boolean riding, following;

    public ZoomRide(float zoom) {
        jump(zoom);
    }

    public void jump(float zoom) {
        now = to = Math.log(zoom);
        speed = 0;
        riding = following = false;
    }

    /** @param msForDouble How long it takes to double (or halve) the zoom. */
    public void ride(float zoom, long msForDouble, Curve curve, long time) {
        at(time);
        from = now;
        to = Math.log(zoom);
        double far = Math.abs(to - from) / Math.log(2);
        // a short way takes less time, but not so little that it jerks
        length = Math.max(1, Math.round(msForDouble * (far < 1 ? 0.35 + 0.65 * far : Math.sqrt(far))));
        start = time;
        this.curve = curve;
        speed = 0;
        following = false;
        riding = far > 1e-4;
        if( !riding )
            now = to;
    }

    public void follow(float zoom, long time) {
        if( !following ) {
            at(time);
            last = time;
            speed = 0;
        }
        riding = false;
        following = true;
        to = Math.log(zoom);
    }

    /** The zoom at this time. */
    public float at(long time) {
        if( riding ) {
            double t = (time - start) / (double)length;
            now = from + (to - from) * curve.at(t);
            if( t >= 1 )
                riding = false;
        }
        else if( following ) {
            double dt = Math.max(0, Math.min(200, time - last)), w = 2 / FOLLOW_MS;
            last = time;
            // a spring that never swings past, worked out exactly for this time
            double gap = now - to, c = speed + w * gap, k = Math.exp(-w * dt);
            now = to + (gap + c * dt) * k;
            speed = (speed - w * c * dt) * k;
            if( Math.abs(now - to) < 0.0005 && Math.abs(speed) < 0.00001 ) {
                now = to;
                following = false;
            }
        }
        return (float)Math.exp(now);
    }

    public boolean isMoving() {
        return riding || following;
    }

    /** Where it ends up. */
    public float target() {
        return (float)Math.exp(to);
    }
}
