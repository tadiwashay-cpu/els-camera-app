package com.elscamera.app;

import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathMeasure;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;

/** The frame of the gallery button; while a video is being finished it fills up like a clock. */
class GalleryFrame extends Drawable {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path whole = new Path(), part = new Path();
    private final PathMeasure measure = new PathMeasure();
    private final float corner, line;
    private final int accent;
    private int percent = -1;

    GalleryFrame(float corner, float line, int accent) {
        this.corner = corner;
        this.line = line;
        this.accent = accent;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeCap(Paint.Cap.ROUND);
    }

    /** -1 for just the frame. */
    void setPercent(int percent) {
        if( this.percent == percent )
            return;
        this.percent = percent;
        invalidateSelf();
    }

    @Override
    public void draw(Canvas c) {
        float l = getBounds().left + line, t = getBounds().top + line, r = getBounds().right - line, b = getBounds().bottom - line;
        // from the middle of the top, clockwise
        whole.reset();
        float m = (l + r) / 2, d = 2 * (corner - line);
        whole.moveTo(m, t);
        whole.arcTo(r - d, t, r, t + d, 270, 90, false);
        whole.arcTo(r - d, b - d, r, b, 0, 90, false);
        whole.arcTo(l, b - d, l + d, b, 90, 90, false);
        whole.arcTo(l, t, l + d, t + d, 180, 90, false);
        whole.close();
        paint.setStrokeWidth(2 * line);
        paint.setColor(percent < 0 ? 0xd9ffffff : 0x40ffffff);
        c.drawPath(whole, paint);
        if( percent <= 0 )
            return;
        measure.setPath(whole, false);
        part.reset();
        measure.getSegment(0, measure.getLength() * Math.min(100, percent) / 100, part, true);
        paint.setColor(accent);
        c.drawPath(part, paint);
    }

    @Override
    public void setAlpha(int alpha) {
    }

    @Override
    public void setColorFilter(ColorFilter filter) {
    }

    @SuppressWarnings("deprecation") // still has to be there for older Android versions
    @Override
    public int getOpacity() {
        return PixelFormat.TRANSLUCENT;
    }
}
