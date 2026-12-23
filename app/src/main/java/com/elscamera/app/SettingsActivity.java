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
                final TextView mark = text(s.equals(now) ? "\u2713" : "", 17, MainActivity.GOLD);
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
                new String[]{"standard", "walk", "pan", "super_steady", "lock", "auto"},
                new int[]{R.string.cam_style_standard, R.string.cam_style_walk, R.string.cam_style_pan, R.string.cam_style_steady, R.string.cam_style_lock, R.string.cam_style_auto},
                new int[]{R.string.cam_style_standard_desc, R.string.cam_style_walk_desc, R.string.cam_style_pan_desc, R.string.cam_style_steady_desc,
                        R.string.cam_style_lock_desc, R.string.cam_style_auto_desc});
        section(R.string.cam_horizon_heading);
        toggle(R.string.cam_horizon, R.string.cam_horizon_desc, ElsRenderer.PREF_HORIZON, ElsRenderer.PREF_HORIZON_DEFAULT);
        section(R.string.cam_photo_heading);
        if( getIntent().getBooleanExtra(HAS_RAW, false) )
            toggle(R.string.cam_raw_title, R.string.cam_raw_desc, Prefs.RAW, false);
        else
            row(getString(R.string.cam_raw_title), getString(R.string.cam_raw_none), null, null);
        section(R.string.cam_screen);
        toggle(R.string.cam_grid, 0, Prefs.GRID, true);
        section(R.string.cam_help);
        row(getString(R.string.els_diagnostics), getString(R.string.cam_log_desc), null, () -> startActivity(new Intent(this, ElsDiagnosticsActivity.class)));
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

    /** One of several, each with a line about it. */
    private void choice(final String key, String now, final String[] values, int[] names, int[] about) {
        final ArrayList<TextView> all = new ArrayList<>();
        for(int i = 0; i < values.length; i++) {
            final TextView mark = text(values[i].equals(now) ? "\u2713" : "", 17, MainActivity.GOLD);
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
        s.setFocusable(false);
        row(getString(name), about != 0 ? getString(about) : null, s, () -> {
            s.setChecked(!s.isChecked());
            prefs.edit().putBoolean(key, s.isChecked()).apply();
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
