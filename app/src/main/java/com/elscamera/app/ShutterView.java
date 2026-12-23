package com.elscamera.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.view.View;

/** The shutter: a white ring with a white (photo) or red (video) middle, which becomes a small
 *  square while filming. */
class ShutterView extends View {
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private boolean video, filming;
    private float square; // 0 round, 1 square

    ShutterView(Context context) {
        super(context);
        setClickable(true);
        setFocusable(true);
    }

    void show(boolean video, boolean filming) {
        this.video = video;
        this.filming = filming;
        invalidate();
    }

    @Override
    protected void drawableStateChanged() {
        super.drawableStateChanged();
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        float dp = getResources().getDisplayMetrics().density, half = getWidth() / 2f;
        paint.setStyle(Paint.Style.STROKE);
        paint.setStrokeWidth(4 * dp);
        paint.setColor(isEnabled() ? 0xffffffff : 0x80ffffff);
        c.drawCircle(half, half, half - 2 * dp, paint);
        paint.setStyle(Paint.Style.FILL);
        paint.setColor(video ? 0xffe5483b : 0xffffffff);
        if( !isEnabled() )
            paint.setAlpha(120);
        float to = filming ? 1 : 0;
        if( Math.abs(to - square) > 0.01f ) {
            square += (to - square) * 0.3f;
            postInvalidateOnAnimation();
        }
        else {
            square = to;
        }
        float round = half - 9 * dp, small = half * 0.38f;
        float size = round + (small - round) * square;
        if( isPressed() )
            size *= 0.92f;
        float corner = size + (6 * dp - size) * square;
        c.drawRoundRect(half - size, half - size, half + size, half + size, corner, corner, paint);
    }
}
