package com.elscamera.app;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/** A stand-in until the camera screen is written: starts the parts that work without a camera. */
public class MainActivity extends Activity {
    private ElsPhoneCheckDialog phoneCheck;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        int pad = Math.round(24 * getResources().getDisplayMetrics().density);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setPadding(pad, pad, pad, pad);
        root.setBackgroundColor(Color.BLACK);
        TextView title = new TextView(this);
        title.setText(R.string.app_name);
        title.setTextColor(Color.WHITE);
        title.setTextSize(24);
        root.addView(title);
        TextView note = new TextView(this);
        note.setText(R.string.start_note);
        note.setTextColor(0xFFAEAEB2);
        note.setGravity(Gravity.CENTER);
        note.setPadding(0, pad / 2, 0, pad);
        root.addView(note);
        addButton(root, R.string.els_ui_check_again, new Runnable() {
            @Override
            public void run() {
                checkPhone();
            }
        });
        addButton(root, R.string.els_capability_report, new Runnable() {
            @Override
            public void run() {
                startActivity(new Intent(MainActivity.this, ElsCapabilityActivity.class));
            }
        });
        addButton(root, R.string.els_diagnostics, new Runnable() {
            @Override
            public void run() {
                startActivity(new Intent(MainActivity.this, ElsDiagnosticsActivity.class));
            }
        });
        setContentView(root);
    }

    private void addButton(LinearLayout root, int text, final Runnable action) {
        Button button = new Button(this);
        button.setText(text);
        button.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                action.run();
            }
        });
        root.addView(button, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
    }

    private void checkPhone() {
        if( phoneCheck != null )
            return;
        phoneCheck = new ElsPhoneCheckDialog(this, new ElsPhoneCheckDialog.Host() {
            @Override
            public String suggestion() {
                return null; // no video sizes to choose from yet
            }

            @Override
            public void useSuggestion() {
            }

            @Override
            public void finished() {
                phoneCheck = null;
            }
        });
        phoneCheck.show();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if( phoneCheck != null ) {
            phoneCheck.dismiss();
            phoneCheck = null;
        }
    }
}
