package com.elscamera.app;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;

import com.elscamera.camera.ScreenLayout;

/** Puts the camera screen's parts where ScreenLayout says. Its padding keeps them clear of the
 *  status bar, camera hole and navigation bar. */
class CameraLayout extends ViewGroup {
    View preview, cover, overlay, message; // on the preview
    View sharpness, finishing, manual; // over the preview's lower part
    View flash, els, timer, right, modes, gallery, shutter, flip, label, zoom, panel;
    /** The preview's width divided by its height, as seen on the screen. */
    private double aspect = 0.75;
    private String logged;

    CameraLayout(Context context) {
        super(context);
        setClipToPadding(false);
    }

    void setAspect(double aspect) {
        if( Math.abs(this.aspect - aspect) < 1e-6 )
            return;
        this.aspect = aspect;
        requestLayout();
    }

    ScreenLayout plan(int width, int height) {
        return ScreenLayout.of(Math.max(1, width - getPaddingLeft() - getPaddingRight()), Math.max(1, height - getPaddingTop() - getPaddingBottom()),
                getResources().getDisplayMetrics().density, aspect);
    }

    private static void exactly(View v, int width, int height) {
        v.measure(MeasureSpec.makeMeasureSpec(Math.max(0, width), MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(Math.max(0, height), MeasureSpec.EXACTLY));
    }

    private static void exactly(View v, int[] r) {
        exactly(v, r[2] - r[0], r[3] - r[1]);
    }

    private static void own(View v, int width, int height) {
        v.measure(MeasureSpec.makeMeasureSpec(Math.max(0, width), MeasureSpec.AT_MOST), MeasureSpec.makeMeasureSpec(Math.max(0, height), MeasureSpec.AT_MOST));
    }

    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int w = MeasureSpec.getSize(widthSpec), h = MeasureSpec.getSize(heightSpec);
        setMeasuredDimension(w, h);
        ScreenLayout p = plan(w, h);
        exactly(preview, p.preview);
        exactly(cover, p.preview);
        exactly(overlay, p.preview);
        int inside = p.preview[2] - p.preview[0];
        own(message, inside, h);
        own(flash, inside, h);
        own(timer, inside, h);
        own(els, inside, h);
        own(right, w, h);
        exactly(modes, p.modes);
        exactly(gallery, p.gallery);
        exactly(shutter, p.shutter);
        exactly(flip, p.flip);
        own(label, inside, h);
        own(zoom, inside, h);
        int box = Math.min(inside - Math.round(32 * getResources().getDisplayMetrics().density), Math.round(360 * getResources().getDisplayMetrics().density));
        own(sharpness, box, h);
        own(finishing, box, h);
        own(manual, box, h);
        exactly(panel, w, h);
    }

    private void put(View v, int[] r) {
        put(v, r[0], r[1]);
    }

    private void put(View v, int x, int y) {
        x += getPaddingLeft();
        y += getPaddingTop();
        v.layout(x, y, x + v.getMeasuredWidth(), y + v.getMeasuredHeight());
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        ScreenLayout p = plan(r - l, b - t);
        String now = "screen " + (r - l) + "x" + (b - t) + " at " + getResources().getDisplayMetrics().density + ", bars " + getPaddingLeft() + " " + getPaddingTop()
                + " " + getPaddingRight() + " " + getPaddingBottom() + ", preview " + java.util.Arrays.toString(p.preview);
        if( !now.equals(logged) )
            ElsDiagnostics.event(now);
        logged = now;
        put(preview, p.preview);
        put(cover, p.preview);
        put(overlay, p.preview);
        int x = (p.preview[0] + p.preview[2]) / 2;
        put(message, x - message.getMeasuredWidth() / 2, p.previewMiddle - message.getMeasuredHeight() / 2);
        int edge = Math.round((p.wide || p.top[2] < 380 * getResources().getDisplayMetrics().density ? 12 : 16) * getResources().getDisplayMetrics().density);
        int middle = (p.top[1] + p.top[3]) / 2 + edge / 4;
        put(flash, edge, middle - flash.getMeasuredHeight() / 2);
        put(timer, p.top[2] / 2 - timer.getMeasuredWidth() / 2, middle - timer.getMeasuredHeight() / 2);
        // in the middle, or beside the flash if the buttons on the right need the room
        int elsAt = p.top[2] / 2 - els.getMeasuredWidth() / 2, most = p.top[2] - edge - right.getMeasuredWidth() - edge / 2 - els.getMeasuredWidth();
        put(els, Math.max(edge + flash.getMeasuredWidth(), Math.min(elsAt, most)), middle - els.getMeasuredHeight() / 2);
        put(right, p.top[2] - edge - right.getMeasuredWidth(), middle - right.getMeasuredHeight() / 2);
        put(modes, p.modes);
        put(gallery, p.gallery);
        put(shutter, p.shutter);
        put(flip, p.flip);
        put(label, x - label.getMeasuredWidth() / 2, p.labelTop);
        int above = p.zoomBottom - zoom.getMeasuredHeight();
        put(zoom, x - zoom.getMeasuredWidth() / 2, above);
        above -= edge * 3 / 4;
        put(sharpness, x - sharpness.getMeasuredWidth() / 2, above - sharpness.getMeasuredHeight());
        put(manual, x - manual.getMeasuredWidth() / 2, above - manual.getMeasuredHeight());
        // the slider is only there for a moment: it may cover the progress
        put(finishing, x - finishing.getMeasuredWidth() / 2, above - finishing.getMeasuredHeight());
        panel.layout(0, 0, r - l, b - t);
    }

    @Override
    public boolean shouldDelayChildPressedState() {
        return false;
    }
}
