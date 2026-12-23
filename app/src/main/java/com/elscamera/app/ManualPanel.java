package com.elscamera.app;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraMetadata;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import com.elscamera.camera.CameraInfo;
import com.elscamera.camera.Manual;

/** ISO, shutter speed, focus and white balance by hand: a name each, and one slider for the
 *  chosen one. All the way to the left the camera decides again. */
@SuppressLint("ViewConstructor")
class ManualPanel extends LinearLayout {
    interface Host {
        void changed(Manual m);

        /** The camera's own {ISO, nanoseconds} now, or null. */
        long[] exposure();
    }

    static final int ISO = 0, TIME = 1, FOCUS = 2, WHITE = 3;
    /** Longer ones would need a tripod and make the preview stand still. */
    private static final long LONGEST_PHOTO_NS = 4000000000L;
    private static final int STEPS = 1000, FOCUS_STEPS = 100;

    private final Host host;
    private final int accent;
    private final float dp = getResources().getDisplayMetrics().density;
    private final TextView[] names = new TextView[4];
    private final SeekBar bar;
    private CameraInfo camera;
    private Manual manual = Manual.AUTO;
    private int chosen = ISO;
    private int[] isos = {100}, whites = {0};
    private long[] times = {10000000L};

    ManualPanel(Context context, int accent, Host host) {
        super(context);
        this.accent = accent;
        this.host = host;
        setOrientation(VERTICAL);
        setPadding(px(10), px(10), px(10), px(8));
        GradientDrawable back = new GradientDrawable();
        back.setColor(0xa6000000);
        back.setCornerRadius(px(16));
        setBackground(back);
        setMinimumWidth(px(300));
        setClickable(true); // touches don't go through to the preview
        LinearLayout row = new LinearLayout(context);
        for(int i = 0; i < 4; i++) {
            final int which = i;
            TextView v = new TextView(context);
            v.setGravity(Gravity.CENTER);
            v.setTextSize(12);
            v.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            v.setMinHeight(px(44));
            v.setOnClickListener(w -> choose(which));
            names[i] = v;
            row.addView(v, new LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        }
        addView(row, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        bar = new SeekBar(context);
        bar.setMax(STEPS);
        bar.setProgressTintList(ColorStateList.valueOf(accent));
        bar.setThumbTintList(ColorStateList.valueOf(accent));
        bar.setPadding(px(14), px(10), px(14), px(10));
        bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar b, int at, boolean user) {
                if( user )
                    moved(at);
            }

            @Override
            public void onStartTrackingTouch(SeekBar b) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar b) {
                ElsDiagnostics.event("by hand: " + manual);
                place();
            }
        });
        addView(bar, new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        setVisibility(GONE);
    }

    private int px(float v) {
        return Math.round(v * dp);
    }

    /** Whether there is anything to set with this camera. */
    static boolean useful(CameraInfo c) {
        return c != null && (c.canExpose || c.canFocus || c.whiteModes().length > 1);
    }

    /** For another camera, or another mode. @param frameNs The longest exposure when filming, 0 for photos. */
    void use(CameraInfo c, long frameNs) {
        boolean other = c != camera;
        camera = c;
        if( other )
            manual = Manual.AUTO;
        isos = Manual.isos(c.isoMin, c.isoMax);
        times = Manual.times(c.timeMin, Math.min(c.timeMax, frameNs > 0 ? frameNs : LONGEST_PHOTO_NS));
        whites = c.whiteModes();
        if( manual.isExposed() && manual.exposureNs > times[times.length - 1] ) {
            manual = manual.exposed(manual.iso, times[times.length - 1]);
            host.changed(manual);
        }
        if( !can(chosen) ) {
            for(int i = 3; i >= 0; i--) {
                if( can(i) )
                    chosen = i;
            }
        }
        for(int i = 0; i < 4; i++)
            names[i].setVisibility(can(i) ? VISIBLE : GONE);
        place();
    }

    Manual get() {
        return manual;
    }

    private boolean can(int which) {
        return which == FOCUS ? camera.canFocus : which == WHITE ? whites.length > 1 : camera.canExpose;
    }

    void choose(int which) {
        chosen = which;
        place();
    }

    /** The slider: 0 is automatic, the rest is spread over the values. */
    void moved(int at) {
        int n = chosen == ISO ? isos.length : chosen == TIME ? times.length : chosen == FOCUS ? FOCUS_STEPS + 1 : whites.length - 1;
        int from = STEPS / 14; // a little room to find automatic
        boolean auto = at < from;
        int i = Manual.index((at - from) / (double)(STEPS - from), n);
        if( chosen == ISO || chosen == TIME ) {
            if( auto ) {
                manual = manual.autoExposed();
            }
            else {
                // the other one stays as the camera had it
                long[] now = manual.isExposed() ? new long[]{manual.iso, manual.exposureNs} : host.exposure();
                int iso = chosen == ISO ? isos[i] : now != null ? isos[Manual.nearest(isos, (int)now[0])] : isos[isos.length / 2];
                long time = chosen == TIME ? times[i] : now != null ? times[Manual.nearest(times, now[1])] : times[times.length - 1];
                manual = manual.exposed(iso, time);
            }
        }
        else if( chosen == FOCUS ) {
            // far away on the right, as on a lens; finer steps there
            float t = 1 - i / (float)FOCUS_STEPS;
            manual = manual.focused(auto ? null : (Float)(camera.nearest * t * t));
        }
        else {
            manual = manual.whited(auto ? 0 : whites[i + 1]);
        }
        host.changed(manual);
        label();
    }

    private void place() {
        int from = STEPS / 14;
        double p = -1;
        if( chosen == ISO && manual.isExposed() )
            p = Manual.nearest(isos, manual.iso) / (double)Math.max(1, isos.length - 1);
        else if( chosen == TIME && manual.isExposed() )
            p = Manual.nearest(times, manual.exposureNs) / (double)Math.max(1, times.length - 1);
        else if( chosen == FOCUS && manual.focus != null )
            p = 1 - Math.sqrt(manual.focus / camera.nearest);
        else if( chosen == WHITE && manual.white != 0 ) {
            for(int i = 1; i < whites.length; i++) {
                if( whites[i] == manual.white )
                    p = (i - 1) / (double)Math.max(1, whites.length - 2);
            }
        }
        bar.setProgress(p < 0 ? 0 : (int)Math.round(from + p * (STEPS - from)));
        label();
    }

    private void label() {
        String auto = getContext().getString(R.string.cam_when_auto);
        String[] values = {manual.isExposed() ? String.valueOf(manual.iso) : auto, manual.isExposed() ? Manual.timeLabel(manual.exposureNs) : auto,
                manual.focus != null ? Manual.focusLabel(manual.focus) : auto, manual.white == 0 ? auto : getContext().getString(whiteName(manual.white))};
        int[] titles = {R.string.cam_iso, R.string.cam_shutter, R.string.cam_focus, R.string.cam_white_balance};
        for(int i = 0; i < 4; i++) {
            names[i].setText(getContext().getString(titles[i]) + "\n" + values[i]);
            names[i].setTextColor(i == chosen ? accent : Color.WHITE);
        }
        bar.setContentDescription(names[chosen].getText());
    }

    private static int whiteName(int mode) {
        switch( mode ) {
            case CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT: return R.string.cam_white_bulb;
            case CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT: return R.string.cam_white_tube;
            case CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT: return R.string.cam_white_sun;
            default: return R.string.cam_white_cloud;
        }
    }
}
