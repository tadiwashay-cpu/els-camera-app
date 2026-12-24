package com.elscamera.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;

/** On top of the preview: the grid, the square where the user touched with a sun to make the
 *  picture lighter or darker, and the touches themselves. */
@SuppressLint("ViewConstructor")
class PreviewOverlay extends View {
    interface Host {
        /** Places are 0 to 1 from the top left. */
        void touched(float x, float y, boolean hold);

        /** -1 (darker) to 1 (lighter). */
        void exposure(float drag);

        /** The square has gone. */
        void untouched();

        void pinch(float factor);

        /** To the next mode on the right (1) or left (-1). */
        void swipe(int way);
    }

    private static final long SHOWN_MS = 5000;
    private final Host host;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final float dp = getResources().getDisplayMetrics().density;
    private final int accent;
    private final GestureDetector gestures;
    private final ScaleGestureDetector pinches;
    private boolean grid, ring, locked, known, sharp, exposing, pinched, swiped, keep;
    private float x, y, sun, startSun;
    private final Runnable hide = new Runnable() {
        @Override
        public void run() {
            clear();
            host.untouched();
        }
    };

    PreviewOverlay(Context context, int accent, final Host host) {
        super(context);
        this.accent = accent;
        this.host = host;
        pinches = new ScaleGestureDetector(context, new ScaleGestureDetector.SimpleOnScaleGestureListener() {
            @Override
            public boolean onScale(ScaleGestureDetector d) {
                pinched = true;
                host.pinch(d.getScaleFactor());
                return true;
            }
        });
        pinches.setQuickScaleEnabled(false);
        gestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                exposing = pinched = swiped = false;
                startSun = sun;
                return true;
            }

            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                if( !pinched )
                    touch(e, false);
                return true;
            }

            @Override
            public void onLongPress(MotionEvent e) {
                if( !pinched && !exposing )
                    touch(e, true);
            }

            @Override
            public boolean onScroll(MotionEvent from, MotionEvent to, float dx, float dy) {
                if( from == null || pinched || swiped || to.getPointerCount() > 1 )
                    return false;
                float right = to.getX() - from.getX(), up = from.getY() - to.getY();
                if( !exposing && Math.abs(right) > 48 * dp && Math.abs(right) > 2 * Math.abs(up) ) {
                    swiped = true;
                    host.swipe(right < 0 ? 1 : -1);
                    return true;
                }
                if( ring && (exposing || (Math.abs(up) > 12 * dp && Math.abs(up) > 2 * Math.abs(right))) ) {
                    exposing = true;
                    sun = Math.max(-1, Math.min(1, startSun + up / (220 * dp)));
                    host.exposure(sun);
                    later();
                    invalidate();
                }
                return true;
            }
        });
    }

    private float[] histogram;
    private android.graphics.Bitmap marks;
    private final android.graphics.Rect whole = new android.graphics.Rect();

    private float loud = -1;
    private boolean tall;

    /** How loud it is, 0 to 1, or -1 to show nothing. */
    void setLoud(float loud) {
        if( this.loud == loud )
            return;
        this.loud = loud;
        invalidate();
    }

    /** Whether to show the part of the preview a 9:16 video keeps. */
    void setTall(boolean tall) {
        this.tall = tall;
        invalidate();
    }

    private void drawLoud(Canvas c) {
        if( loud < 0 )
            return;
        // in steps of loudness as heard: from -48 dB
        float part = Math.max(0, Math.min(1, 1 + (float)(20 * Math.log10(Math.max(1e-5, loud))) / 48)), w = 96 * dp, l = 12 * dp, t = (histogram != null ? 68 : 14) * dp;
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0x80000000);
        c.drawRoundRect(l, t, l + w, t + 6 * dp, 3 * dp, 3 * dp, paint);
        paint.setColor(loud > 0.95f ? 0xffe5483b : 0xd9ffffff); // red: too loud
        c.drawRoundRect(l, t, l + w * part, t + 6 * dp, 3 * dp, 3 * dp, paint);
    }

    /** What PreviewWatcher found; null for nothing. */
    void setTools(float[] histogram, android.graphics.Bitmap marks) {
        if( histogram == null && marks == null && this.histogram == null && this.marks == null )
            return;
        this.histogram = histogram;
        this.marks = marks;
        invalidate();
    }

    private void drawTools(Canvas c) {
        if( marks != null ) {
            whole.set(0, 0, getWidth(), getHeight());
            c.drawBitmap(marks, null, whole, null);
        }
        if( histogram == null )
            return;
        float w = 96 * dp, h = 48 * dp, l = 12 * dp, t = 12 * dp;
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(0x80000000);
        c.drawRoundRect(l, t, l + w, t + h, 6 * dp, 6 * dp, paint);
        paint.setColor(0xd9ffffff);
        float inside = 4 * dp, each = (w - 2 * inside) / histogram.length;
        for(int i = 0; i < histogram.length; i++) {
            float x = l + inside + i * each;
            c.drawRect(x, t + h - inside - histogram[i] * (h - 2 * inside), x + each, t + h - inside, paint);
        }
    }

    private void touch(MotionEvent e, boolean hold) {
        if( getWidth() == 0 || getHeight() == 0 )
            return;
        x = Math.max(0, Math.min(1, e.getX() / getWidth()));
        y = Math.max(0, Math.min(1, e.getY() / getHeight()));
        ring = true;
        locked = hold;
        known = false;
        sun = 0;
        later();
        invalidate();
        if( hold )
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
        host.touched(x, y, hold);
    }

    private void later() {
        removeCallbacks(hide);
        if( !locked && !keep )
            postDelayed(hide, SHOWN_MS);
    }

    /** While filming the chosen focus and light stay until the user touches somewhere else. */
    void setKeep(boolean keep) {
        this.keep = keep;
        if( ring )
            later();
    }

    void clear() {
        removeCallbacks(hide);
        ring = locked = false;
        sun = 0;
        invalidate();
    }

    void focused(boolean sharp) {
        known = true;
        this.sharp = sharp;
        invalidate();
    }

    void setGrid(boolean grid) {
        this.grid = grid;
        invalidate();
    }

    @SuppressLint("ClickableViewAccessibility") // volume keys and the shutter do what matters
    @Override
    public boolean onTouchEvent(MotionEvent e) {
        pinches.onTouchEvent(e);
        gestures.onTouchEvent(e);
        return true;
    }

    @Override
    protected void onDraw(Canvas c) {
        float w = getWidth(), h = getHeight();
        drawTools(c);
        drawLoud(c);
        float side = Math.min(w, h * 9 / 16);
        if( tall && side < w - 2 * dp && h > w ) {
            paint.setStyle(Paint.Style.FILL);
            paint.setColor(0x59000000);
            c.drawRect(0, 0, (w - side) / 2, h, paint);
            c.drawRect((w + side) / 2, 0, w, h, paint);
        }
        if( grid ) {
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1, dp * 0.75f));
            paint.setColor(0x40ffffff);
            for(int i = 1; i < 3; i++) {
                c.drawLine(w * i / 3, 0, w * i / 3, h, paint);
                c.drawLine(0, h * i / 3, w, h * i / 3, paint);
            }
        }
        if( !ring )
            return;
        float half = 34 * dp, cx = x * w, cy = y * h;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(1.5f * dp);
        paint.setColor(!known ? 0xffffffff : sharp ? accent : 0xb0ffffff);
        c.drawRoundRect(cx - half, cy - half, cx + half, cy + half, 8 * dp, 8 * dp, paint);
        // the sun, on the side with room
        float sx = cx + half + 18 * dp < w - 8 * dp ? cx + half + 18 * dp : cx - half - 18 * dp, sy = cy - sun * half, r = 5 * dp;
        paint.setColor(accent);
        paint.setStyle(Paint.Style.FILL);
        c.drawCircle(sx, sy, r * 0.8f, paint);
        paint.setStyle(Paint.Style.STROKE);
        for(int i = 0; i < 8; i++) {
            double a = i * Math.PI / 4;
            float ax = (float)Math.cos(a), ay = (float)Math.sin(a);
            c.drawLine(sx + ax * r * 1.3f, sy + ay * r * 1.3f, sx + ax * r * 1.8f, sy + ay * r * 1.8f, paint);
        }
        if( locked ) {
            paint.setStyle(Paint.Style.FILL);
            paint.setTextSize(12 * dp);
            paint.setTextAlign(Paint.Align.CENTER);
            float ty = cy - half - 8 * dp;
            c.drawText(getResources().getString(R.string.cam_locked), Math.max(40 * dp, Math.min(w - 40 * dp, cx)), ty > 14 * dp ? ty : cy + half + 18 * dp, paint);
        }
    }
}
