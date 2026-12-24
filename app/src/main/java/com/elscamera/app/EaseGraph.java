package com.elscamera.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;

import com.elscamera.camera.ZoomRide;

/** The curve the zoom follows, to look at and to shape: time goes to the right, zoom goes up. Two
 *  handles bend it, and a dot shows the ride over and over. */
@SuppressLint("ViewConstructor")
class EaseGraph extends View {
    interface Changed {
        void curve(ZoomRide.Curve c);
    }

    private static final long REST_MS = 500;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final float dp = getResources().getDisplayMetrics().density;
    private final int accent;
    private final Changed changed;
    private ZoomRide.Curve curve;
    private long rideMs = 1500, start = SystemClock.uptimeMillis();
    private int held; // the handle: 1, 2 or 0

    EaseGraph(Context context, int accent, ZoomRide.Curve curve, Changed changed) {
        super(context);
        this.accent = accent;
        this.curve = curve;
        this.changed = changed;
        setContentDescription(context.getString(R.string.cam_ease_graph));
    }

    void set(ZoomRide.Curve curve) {
        this.curve = curve;
        start = SystemClock.uptimeMillis();
        invalidate();
    }

    void setRide(long ms) {
        rideMs = ms;
        start = SystemClock.uptimeMillis();
        invalidate();
    }

    @Override
    protected void onMeasure(int w, int h) {
        int width = MeasureSpec.getSize(w);
        setMeasuredDimension(width, Math.round(Math.min(width * 0.6f, 220 * dp)));
    }

    private float left() {
        return 22 * dp;
    }

    private float top() {
        return 18 * dp;
    }

    private float x(double v) {
        return (float)(left() + v * (getWidth() - 2 * left()));
    }

    private float y(double v) {
        return (float)(getHeight() - top() - v * (getHeight() - 2 * top()));
    }

    @SuppressLint("ClickableViewAccessibility") // the ready-made curves do the same
    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch( e.getActionMasked() ) {
            case MotionEvent.ACTION_DOWN: {
                double a = Math.hypot(e.getX() - x(curve.x1), e.getY() - y(curve.y1)), b = Math.hypot(e.getX() - x(curve.x2), e.getY() - y(curve.y2));
                held = Math.min(a, b) > 44 * dp ? 0 : a <= b ? 1 : 2;
                if( held == 0 )
                    return false; // the list may scroll
                getParent().requestDisallowInterceptTouchEvent(true);
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                float u = (e.getX() - left()) / (getWidth() - 2 * left()), v = (getHeight() - top() - e.getY()) / (getHeight() - 2 * top());
                curve = held == 1 ? new ZoomRide.Curve(u, v, curve.x2, curve.y2) : new ZoomRide.Curve(curve.x1, curve.y1, u, v);
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_UP:
                changed.curve(curve);
                start = SystemClock.uptimeMillis();
                return true;
            default:
                return true;
        }
    }

    @Override
    protected void onDraw(Canvas c) {
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(dp);
        paint.setColor(0x26ffffff);
        for(int i = 0; i <= 4; i++) {
            c.drawLine(x(i / 4.0), y(0), x(i / 4.0), y(1), paint);
            c.drawLine(x(0), y(i / 4.0), x(1), y(i / 4.0), paint);
        }
        paint.setStrokeWidth(1.5f * dp);
        paint.setColor(0x80ffffff);
        c.drawLine(x(0), y(0), x(curve.x1), y(curve.y1), paint);
        c.drawLine(x(1), y(1), x(curve.x2), y(curve.y2), paint);
        path.reset();
        path.moveTo(x(0), y(0));
        path.cubicTo(x(curve.x1), y(curve.y1), x(curve.x2), y(curve.y2), x(1), y(1));
        paint.setStrokeWidth(3 * dp);
        paint.setColor(accent);
        c.drawPath(path, paint);
        paint.setStyle(Paint.Style.FILL);
        for(int i = 1; i <= 2; i++) {
            paint.setColor(0xffffffff);
            c.drawCircle(i == 1 ? x(curve.x1) : x(curve.x2), i == 1 ? y(curve.y1) : y(curve.y2), (held == i ? 11 : 9) * dp, paint);
        }
        double t = Math.min(1, (SystemClock.uptimeMillis() - start) % (rideMs + REST_MS) / (double)rideMs), v = curve.at(t);
        paint.setColor(accent);
        c.drawCircle(x(t), y(v), 6 * dp, paint);
        c.drawRoundRect(getWidth() - 12 * dp, y(v), getWidth() - 7 * dp, y(0), 2 * dp, 2 * dp, paint);
        if( isShown() )
            postInvalidateOnAnimation();
    }
}
