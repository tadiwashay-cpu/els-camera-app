package com.elscamera.app;

import android.app.Dialog;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import com.elscamera.engine.ElsPhoneCheck;

/** ELS: "Checking your phone", shown once: runs the speed test, says how videos will be
 *  stabilized, and suggests a video size. Closing it before the end (e.g. leaving the app)
 *  leaves it for the next start; Skip doesn't. */
class ElsPhoneCheckDialog extends Dialog {
    private static final String TAG = "ElsPhoneCheckDialog";
    private final int accent;

    interface Host {
        /** The size to suggest, e.g. "1920 × 1080", or null if it is in use or not offered. */
        String suggestion();
        void useSuggestion();
        void finished();
    }

    private final Host host;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final float dp;
    private LinearLayout panel;
    private volatile boolean stopped = false;

    ElsPhoneCheckDialog(Context context, Host host) {
        super(context);
        accent = Prefs.accent(context);
        this.host = host;
        this.dp = context.getResources().getDisplayMetrics().density;
        setCanceledOnTouchOutside(false);
        setCancelable(false);
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        panel = new LinearLayout(getContext());
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setPadding(px(22), px(22), px(22), px(14));
        GradientDrawable back = new GradientDrawable();
        back.setColor(0xFF1C1C1E);
        back.setCornerRadius(px(22));
        panel.setBackground(back);
        setContentView(panel);
        if( getWindow() != null ) {
            getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
            int width = Math.min(px(340), getContext().getResources().getDisplayMetrics().widthPixels - px(40));
            getWindow().setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        text(R.string.els_check_title, 18, true, Color.WHITE);
        text(R.string.els_check_running, 14, false, 0xFFAEAEB2);
        final ProgressBar bar = new ProgressBar(getContext(), null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setProgressTintList(ColorStateList.valueOf(accent));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = px(16);
        lp.bottomMargin = px(8);
        panel.addView(bar, lp);
        button(R.string.els_check_skip, false, new Runnable() {
            @Override
            public void run() {
                ElsPhoneCheck.save(getContext(), null);
                dismiss();
                host.finished();
            }
        });

        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                ElsPhoneCheck.Result result = null;
                try {
                    result = ElsPhoneCheck.run(new ElsPhoneCheck.Progress() {
                        @Override
                        public boolean progress(final float fraction) {
                            handler.post(new Runnable() {
                                @Override
                                public void run() {
                                    bar.setProgress(Math.round(1000 * fraction));
                                }
                            });
                            return !stopped;
                        }
                    });
                }
                catch(RuntimeException | OutOfMemoryError e) {
                    Log.e(TAG, "speed test failed: " + e);
                }
                final ElsPhoneCheck.Result done = result;
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if( stopped )
                            return;
                        ElsPhoneCheck.save(getContext(), done);
                        showResult();
                    }
                });
            }
        }, "ElsPhoneCheck");
        thread.start();
    }

    private void showResult() {
        panel.removeAllViews();
        text(R.string.els_check_done, 18, true, Color.WHITE);
        text(ElsPhoneCheck.isWeak(getContext()) ? R.string.els_check_weak : R.string.els_check_strong, 14, false, 0xFFD1D1D6);
        final String size = host.suggestion();
        if( size != null ) {
            text(getContext().getString(R.string.els_check_suggest, size), 14, false, 0xFFD1D1D6);
            button(R.string.els_check_use, true, new Runnable() {
                @Override
                public void run() {
                    dismiss();
                    host.useSuggestion();
                    host.finished();
                }
            });
        }
        button(size != null ? R.string.els_check_keep : android.R.string.ok, size == null, new Runnable() {
            @Override
            public void run() {
                dismiss();
                host.finished();
            }
        });
    }

    @Override
    public void dismiss() {
        stopped = true;
        super.dismiss();
    }

    private int px(float v) {
        return (int)(v * dp + 0.5f);
    }

    private void text(int id, float sp, boolean bold, int colour) {
        text(getContext().getString(id), sp, bold, colour);
    }

    private void text(String s, float sp, boolean bold, int colour) {
        TextView t = new TextView(getContext());
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(colour);
        t.setLineSpacing(0, 1.15f);
        if( bold )
            t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setPadding(0, 0, 0, px(8));
        panel.addView(t);
    }

    private void button(int id, boolean main, final Runnable action) {
        TextView t = new TextView(getContext());
        t.setText(id);
        t.setGravity(Gravity.CENTER);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setTextColor(main ? Color.BLACK : accent);
        if( main ) {
            GradientDrawable d = new GradientDrawable();
            d.setColor(accent);
            d.setCornerRadius(px(23));
            t.setBackground(d);
        }
        t.setClickable(true);
        t.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                action.run();
            }
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, px(46));
        lp.topMargin = px(6);
        panel.addView(t, lp);
    }
}
