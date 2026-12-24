package com.elscamera.app;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import com.elscamera.camera.Dim;
import com.elscamera.camera.Sizes;
import com.elscamera.camera.ZoomRide;
import com.elscamera.engine.ElsMotionBlend;
import com.elscamera.engine.ElsPhoneCheck;
import com.elscamera.engine.ElsRenderer;
import com.elscamera.engine.ElsStabilizeMode;

import java.util.ArrayList;

/** Settings, and the ways to the log and the capability report. The camera is closed while this
 *  is open and reads the settings again afterwards. */
public class SettingsActivity extends Activity {
    static final String SIZES = "sizes", SIZE = "size", HAS_RAW = "raw";

    private SharedPreferences prefs;
    private LinearLayout list, card;
    private ElsPhoneCheckDialog phoneCheck;
    private final ArrayList<TextView> marks = new ArrayList<>();

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = Prefs.of(this);
        list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(0xff0b0b0c);
        scroll.setFillViewport(true);
        scroll.addView(list);
        fitScreen(scroll);
        setContentView(scroll);

        TextView title = text(getString(R.string.cam_settings), 20, Color.WHITE);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        title.setGravity(Gravity.CENTER_VERTICAL);
        title.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_back, 0, 0, 0);
        title.setCompoundDrawablePadding(px(12));
        title.setMinHeight(px(56));
        title.setContentDescription(getString(R.string.cam_back));
        title.setOnClickListener(v -> finish());
        list.addView(title);

        ArrayList<String> sizes = getIntent().getStringArrayListExtra(SIZES);
        if( sizes != null && !sizes.isEmpty() ) {
            section(R.string.cam_video_size);
            final String now = getIntent().getStringExtra(SIZE);
            for(final String s : sizes) {
                Dim d = Dim.parse(s);
                if( d == null )
                    continue;
                final TextView mark = text(s.equals(now) ? "\u2713" : "", 17, Prefs.accent(this));
                marks.add(mark);
                row(Sizes.label(d, 30), s, mark, () -> {
                    prefs.edit().putString(Prefs.VIDEO_SIZE, s).apply();
                    ElsDiagnostics.event("video size " + s);
                    for(TextView m : marks)
                        m.setText(m == mark ? "\u2713" : "");
                });
            }
        }
        section(R.string.cam_stabilization);
        toggle(R.string.cam_els_title, R.string.cam_els_desc, ElsRenderer.PREF_STABILIZE, ElsRenderer.PREF_STABILIZE_DEFAULT);
        section(R.string.els_ui_when);
        choice(ElsPhoneCheck.PREF_WHEN, ElsPhoneCheck.when(prefs), new String[]{ElsPhoneCheck.WHEN_AUTO, ElsPhoneCheck.WHEN_LIVE, ElsPhoneCheck.WHEN_AFTER},
                new int[]{R.string.cam_when_auto, R.string.els_ui_when_live, R.string.els_ui_when_after},
                new int[]{ElsPhoneCheck.isWeak(this) ? R.string.els_ui_when_auto_weak_desc : R.string.els_ui_when_auto_strong_desc,
                        R.string.els_ui_when_live_desc, R.string.els_ui_finish_after_desc});
        section(R.string.cam_style);
        choice(ElsStabilizeMode.PREF, prefs.getString(ElsStabilizeMode.PREF, ElsStabilizeMode.PREF_DEFAULT),
                new String[]{"standard", "walk", "pan", "super_steady", "lock", "auto", "gimbal"},
                new int[]{R.string.cam_style_standard, R.string.cam_style_walk, R.string.cam_style_pan, R.string.cam_style_steady, R.string.cam_style_lock, R.string.cam_style_auto, R.string.cam_style_gimbal},
                new int[]{R.string.cam_style_standard_desc, R.string.cam_style_walk_desc, R.string.cam_style_pan_desc, R.string.cam_style_steady_desc,
                        R.string.cam_style_lock_desc, R.string.cam_style_auto_desc, R.string.cam_style_gimbal_desc});
        section(R.string.cam_horizon_heading);
        toggle(R.string.cam_horizon, R.string.cam_horizon_desc, ElsRenderer.PREF_HORIZON, ElsRenderer.PREF_HORIZON_DEFAULT);
        section(R.string.cam_light_heading);
        toggle(R.string.cam_night, R.string.cam_night_desc, ElsRenderer.PREF_NIGHT, true);
        section(R.string.cam_colour_sound);
        toggle(R.string.cam_flat, R.string.cam_flat_desc, ElsRenderer.PREF_FLAT, false);
        toggle(R.string.cam_voice, R.string.cam_voice_desc, Prefs.VOICE, false);
        toggle(R.string.cam_wind, R.string.cam_wind_desc, Prefs.WIND, false);
        section(R.string.cam_finishing);
        row(getString(R.string.cam_looks), getString(R.string.cam_looks_desc), null, null);
        toggle(R.string.els_ui_finish_colour, R.string.els_ui_finish_colour_desc, ElsRenderer.PREF_AFTER_COLOUR, false);
        toggle(R.string.els_ui_finish_60, R.string.els_ui_finish_60_desc, ElsMotionBlend.PREF_60, false);
        toggle(R.string.els_ui_finish_blend, R.string.els_ui_finish_blend_desc, ElsMotionBlend.PREF, false);
        toggle(R.string.els_ui_finish_slow, R.string.els_ui_finish_slow_desc, ElsFinisher.PREF_SLOW, false);
        toggle(R.string.cam_tall, R.string.cam_tall_desc, ElsFinisher.PREF_TALL, false);
        toggle(R.string.cam_share_copy, R.string.cam_share_desc, ElsFinishService.PREF_SHARE, false);
        toggle(R.string.cam_charging, R.string.cam_charging_desc, ElsFinishService.PREF_CHARGING, false);
        row(getString(R.string.cam_background), getString(R.string.cam_background_desc), text(getString(R.string.cam_set_up), 15, Prefs.accent(this)), this::backgroundHelp);
        section(R.string.cam_photo_heading);
        if( getIntent().getBooleanExtra(HAS_RAW, false) )
            toggle(R.string.cam_raw_title, R.string.cam_raw_desc, Prefs.RAW, false);
        else
            row(getString(R.string.cam_raw_title), getString(R.string.cam_raw_none), null, null);
        section(R.string.cam_zoom_heading);
        zoomSettings();
        section(R.string.cam_screen);
        accents();
        toggle(R.string.cam_grid, 0, Prefs.GRID, true);
        toggle(R.string.cam_histogram, R.string.cam_histogram_desc, Prefs.HISTOGRAM, false);
        toggle(R.string.cam_zebra, R.string.cam_zebra_desc, Prefs.ZEBRA, false);
        toggle(R.string.cam_peaking, R.string.cam_peaking_desc, Prefs.PEAKING, false);
        section(R.string.cam_help);
        row(getString(R.string.els_diagnostics), getString(R.string.cam_log_desc), null, () -> startActivity(new Intent(this, ElsDiagnosticsActivity.class)));
        row(getString(R.string.cam_privacy), getString(R.string.cam_privacy_desc), null, () ->
                new android.app.AlertDialog.Builder(this).setTitle(R.string.cam_privacy).setMessage(R.string.cam_privacy_text).setPositiveButton(android.R.string.ok, null).show());
        row(getString(R.string.els_capability_report), getString(R.string.cam_report_desc), null, () -> startActivity(new Intent(this, ElsCapabilityActivity.class)));
        row(getString(R.string.els_ui_check_again), getString(R.string.els_ui_check_again_desc), null, this::checkPhone);

        String version = "";
        try {
            version = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        }
        catch(android.content.pm.PackageManager.NameNotFoundException ignored) {
            // shown without
        }
        TextView about = text(getString(R.string.app_name) + " " + version, 12, 0x8cffffff);
        about.setPadding(px(12), px(20), px(12), px(8));
        list.addView(about);
    }

    /** Clear of the system's bars, which Android 15 and later draw over the app. */
    @SuppressWarnings("deprecation") // the newer calls need Android 11
    private void fitScreen(View v) {
        final int side = px(16);
        v.setPadding(side, 0, side, side);
        v.setOnApplyWindowInsetsListener((view, in) -> {
            if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ) {
                android.graphics.Insets i = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                view.setPadding(side + i.left, i.top, side + i.right, side + i.bottom);
            }
            else {
                view.setPadding(side + in.getSystemWindowInsetLeft(), in.getSystemWindowInsetTop(), side + in.getSystemWindowInsetRight(), side + in.getSystemWindowInsetBottom());
            }
            return in;
        });
    }

    private int px(float dp) {
        return Math.round(dp * getResources().getDisplayMetrics().density);
    }

    private TextView text(String s, float sp, int colour) {
        TextView v = new TextView(this);
        v.setText(s);
        v.setTextSize(sp);
        v.setTextColor(colour);
        return v;
    }

    private void section(int name) {
        TextView t = text(getString(name), 12, 0x99ffffff);
        t.setAllCaps(true);
        t.setLetterSpacing(0.06f);
        t.setPadding(px(12), px(16), px(12), px(8));
        list.addView(t);
        card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable d = new GradientDrawable();
        d.setColor(0xff1c1c1e);
        d.setCornerRadius(px(14));
        card.setBackground(d);
        list.addView(card, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private LinearLayout row(String name, String about, View end, Runnable action) {
        if( card.getChildCount() > 0 ) {
            View line = new View(this);
            line.setBackgroundColor(0x14ffffff);
            card.addView(line, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, px(1))));
        }
        LinearLayout r = new LinearLayout(this);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setMinimumHeight(px(48));
        r.setPadding(px(16), px(10), px(16), px(10));
        LinearLayout words = new LinearLayout(this);
        words.setOrientation(LinearLayout.VERTICAL);
        words.addView(text(name, 15, Color.WHITE));
        if( about != null )
            words.addView(text(about, 12, 0x99ffffff));
        r.addView(words, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        if( end != null )
            r.addView(end);
        if( action != null )
            r.setOnClickListener(v -> action.run());
        card.addView(r);
        return r;
    }

    /** The curve of the smooth zoom, some to choose from, and its speed. */
    private void zoomSettings() {
        ZoomRide.Curve now = ZoomRide.Curve.read(prefs.getString(Prefs.ZOOM_CURVE, null));
        final TextView[] names = new TextView[4];
        final ZoomRide.Curve[] ready = {ZoomRide.Curve.SMOOTH, ZoomRide.Curve.SOFT_START, ZoomRide.Curve.SOFT_END, ZoomRide.Curve.EVEN};
        final int[] titles = {R.string.cam_ease_smooth, R.string.cam_ease_start, R.string.cam_ease_end, R.string.cam_ease_even};
        final EaseGraph graph = new EaseGraph(this, Prefs.accent(this), now, c -> {
            prefs.edit().putString(Prefs.ZOOM_CURVE, c.write()).apply();
            ElsDiagnostics.event("zoom curve " + c.write());
            for(int i = 0; i < names.length; i++)
                names[i].setTextColor(c.same(ready[i]) ? Prefs.accent(this) : 0xb3ffffff);
        });
        row(getString(R.string.cam_ease), getString(R.string.cam_ease_desc), null, null);
        card.addView(graph);
        LinearLayout line = new LinearLayout(this);
        line.setPadding(px(6), 0, px(6), px(6));
        for(int i = 0; i < names.length; i++) {
            final int which = i;
            names[i] = text(getString(titles[i]), 13, now.same(ready[i]) ? Prefs.accent(this) : 0xb3ffffff);
            names[i].setGravity(Gravity.CENTER);
            names[i].setMinHeight(px(44));
            names[i].setOnClickListener(v -> {
                graph.set(ready[which]);
                prefs.edit().putString(Prefs.ZOOM_CURVE, ready[which].write()).apply();
                for(int k = 0; k < names.length; k++)
                    names[k].setTextColor(k == which ? Prefs.accent(this) : 0xb3ffffff);
            });
            line.addView(names[i], new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        }
        card.addView(line);
        final int[] speeds = {R.string.cam_zoom_fast, R.string.cam_zoom_normal, R.string.cam_zoom_slow, R.string.cam_zoom_very_slow};
        int ms = prefs.getInt(Prefs.ZOOM_MS, Prefs.ZOOM_TIMES[1]), at = 1;
        for(int i = 0; i < Prefs.ZOOM_TIMES.length; i++) {
            if( Prefs.ZOOM_TIMES[i] == ms )
                at = i;
        }
        graph.setRide(Prefs.ZOOM_TIMES[at]);
        final int[] chosen = {at};
        final TextView value = text(getString(speeds[at]), 15, Prefs.accent(this));
        row(getString(R.string.cam_zoom_speed), getString(R.string.cam_zoom_speed_desc), value, () -> {
            chosen[0] = (chosen[0] + 1) % speeds.length;
            prefs.edit().putInt(Prefs.ZOOM_MS, Prefs.ZOOM_TIMES[chosen[0]]).apply();
            value.setText(speeds[chosen[0]]);
            graph.setRide(Prefs.ZOOM_TIMES[chosen[0]]);
        });
    }

    private void accents() {
        int now = Prefs.accentIndex(this);
        row(getString(R.string.cam_accent), null, text(getString(Prefs.ACCENT_NAMES[now]), 13, 0xa6ffffff), null);
        LinearLayout colours = new LinearLayout(this);
        colours.setPadding(px(10), 0, px(10), px(12));
        for(int i = 0; i < Prefs.ACCENTS.length; i++) {
            final int index = i;
            GradientDrawable dot = new GradientDrawable();
            dot.setShape(GradientDrawable.OVAL);
            dot.setColor(Prefs.ACCENTS[i]);
            GradientDrawable ring = new GradientDrawable();
            ring.setShape(GradientDrawable.OVAL);
            ring.setStroke(px(2), i == now ? Color.WHITE : Color.TRANSPARENT);
            android.graphics.drawable.LayerDrawable both = new android.graphics.drawable.LayerDrawable(new android.graphics.drawable.Drawable[]{ring, dot});
            both.setLayerInset(1, px(6), px(6), px(6), px(6));
            View v = new View(this);
            v.setBackground(both);
            v.setContentDescription(getString(Prefs.ACCENT_NAMES[i]));
            v.setOnClickListener(w -> {
                prefs.edit().putInt(Prefs.ACCENT, index).apply();
                recreate();
            });
            LinearLayout cell = new LinearLayout(this);
            cell.setGravity(Gravity.CENTER);
            cell.addView(v, new LinearLayout.LayoutParams(px(44), px(44)));
            colours.addView(cell, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        }
        card.addView(colours);
    }

    /** What to change on this make of phone, so Android lets ELS finish videos. */
    private void backgroundHelp() {
        new android.app.AlertDialog.Builder(this).setTitle(R.string.cam_background).setMessage(getString(helpFor(android.os.Build.MANUFACTURER)) + "\n\n" + getString(R.string.cam_help_end))
                .setPositiveButton(R.string.cam_help_open, (d, w) -> openAppInfo()).setNegativeButton(android.R.string.cancel, null).show();
    }

    static int helpFor(String maker) {
        switch( String.valueOf(maker).toLowerCase(java.util.Locale.US) ) {
            case "xiaomi": case "redmi": case "poco": return R.string.cam_help_xiaomi;
            case "samsung": return R.string.cam_help_samsung;
            case "oppo": case "realme": case "oneplus": return R.string.cam_help_oppo;
            case "vivo": case "iqoo": return R.string.cam_help_vivo;
            case "huawei": case "honor": return R.string.cam_help_huawei;
            case "tecno": case "infinix": case "itel": case "tecno mobile limited": case "infinix mobility limited": return R.string.cam_help_tecno;
            default: return R.string.cam_help_other;
        }
    }

    /** Where phones like Xiaomi's let an app go on in the background. */
    private void openAppInfo() {
        try {
            startActivity(new Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, android.net.Uri.fromParts("package", getPackageName(), null)));
        }
        catch(android.content.ActivityNotFoundException e) {
            ElsDiagnostics.error("opening the app's settings", e);
        }
    }

    /** One of several, each with a line about it. */
    private void choice(final String key, String now, final String[] values, int[] names, int[] about) {
        final ArrayList<TextView> all = new ArrayList<>();
        for(int i = 0; i < values.length; i++) {
            final TextView mark = text(values[i].equals(now) ? "\u2713" : "", 17, Prefs.accent(this));
            final String value = values[i];
            all.add(mark);
            row(getString(names[i]), getString(about[i]), mark, () -> {
                prefs.edit().putString(key, value).apply();
                ElsDiagnostics.event("setting " + key + " " + value);
                for(TextView m : all)
                    m.setText(m == mark ? "\u2713" : "");
            });
        }
    }

    private void toggle(int name, int about, final String key, boolean otherwise) {
        final Switch s = new Switch(this);
        s.setChecked(prefs.getBoolean(key, otherwise));
        s.setClickable(false); // the whole row is
        int[][] states = {{android.R.attr.state_checked}, {}};
        int accent = Prefs.accent(this);
        s.setThumbTintList(new android.content.res.ColorStateList(states, new int[]{accent, 0xffb8b8bd}));
        s.setTrackTintList(new android.content.res.ColorStateList(states, new int[]{accent, 0xff8e8e93}));
        s.setFocusable(false);
        row(getString(name), about != 0 ? getString(about) : null, s, () -> {
            s.setChecked(!s.isChecked());
            prefs.edit().putBoolean(key, s.isChecked()).apply();
            if( key.equals(Prefs.RAW) && s.isChecked() )
                prefs.edit().putBoolean(Prefs.NIGHT, false).putBoolean(Prefs.MOTION, false).apply(); // one at a time
            ElsDiagnostics.event("setting " + key + " " + s.isChecked());
        });
    }

    private void checkPhone() {
        if( phoneCheck != null )
            return;
        phoneCheck = new ElsPhoneCheckDialog(this, new ElsPhoneCheckDialog.Host() {
            @Override
            public String suggestion() {
                return null; // the sizes are further up
            }

            @Override
            public void useSuggestion() {
            }

            @Override
            public void finished() {
                phoneCheck = null;
                ElsDiagnostics.event("phone check: " + com.elscamera.engine.ElsPhoneCheck.describe(SettingsActivity.this));
            }
        });
        phoneCheck.setOnDismissListener(d -> phoneCheck = null);
        phoneCheck.show();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if( phoneCheck != null )
            phoneCheck.dismiss();
    }
}
