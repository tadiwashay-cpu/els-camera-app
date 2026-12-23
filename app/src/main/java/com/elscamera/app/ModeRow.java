package com.elscamera.app;

import android.content.Context;
import android.view.View;
import android.view.ViewGroup;

/** The names of the modes, side by side, or in two rows where there isn't room. */
class ModeRow extends ViewGroup {
    ModeRow(Context context) {
        super(context);
    }

    @Override
    protected void onMeasure(int w, int h) {
        for(int i = 0; i < getChildCount(); i++)
            getChildAt(i).measure(MeasureSpec.UNSPECIFIED, MeasureSpec.UNSPECIFIED);
        setMeasuredDimension(MeasureSpec.getSize(w), MeasureSpec.getSize(h));
    }

    @Override
    protected void onLayout(boolean changed, int l, int t, int r, int b) {
        int n = getChildCount(), all = 0;
        for(int i = 0; i < n; i++)
            all += getChildAt(i).getMeasuredWidth();
        int rows = all <= r - l ? 1 : 2, each = (n + rows - 1) / rows, high = (b - t) / rows;
        for(int row = 0; row < rows; row++) {
            int from = row * each, to = Math.min(n, from + each), width = 0;
            for(int i = from; i < to; i++)
                width += getChildAt(i).getMeasuredWidth();
            int x = (r - l - width) / 2;
            for(int i = from; i < to; i++) {
                View v = getChildAt(i);
                int w = v.getMeasuredWidth();
                // the whole height can be touched
                v.measure(MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(high, MeasureSpec.EXACTLY));
                v.layout(x, row * high, x + w, (row + 1) * high);
                x += w;
            }
        }
    }

    @Override
    public boolean shouldDelayChildPressedState() {
        return false;
    }
}
