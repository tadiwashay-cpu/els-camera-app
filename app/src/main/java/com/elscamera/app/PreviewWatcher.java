package com.elscamera.app;

import android.graphics.Bitmap;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.PixelCopy;
import android.view.SurfaceView;

import com.elscamera.camera.PictureTools;

/** Looks at the preview a few times a second for the histogram, the zebras and the focus
 *  peaking. Only runs while one of them is on. */
class PreviewWatcher {
    private static final int WIDTH = 270;
    private final SurfaceView preview;
    private final PreviewOverlay overlay;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final PictureTools tools = new PictureTools();
    private HandlerThread thread;
    private Handler worker;
    private Bitmap copy;
    private int[] pixels;
    private boolean histogram, zebra, peaking, busy, on;
    private int colour, failures;
    private long pause;

    PreviewWatcher(SurfaceView preview, PreviewOverlay overlay) {
        this.preview = preview;
        this.overlay = overlay;
    }

    void set(boolean histogram, boolean zebra, boolean peaking, int colour) {
        this.histogram = histogram;
        this.zebra = zebra;
        this.peaking = peaking;
        this.colour = colour;
    }

    /** @param pauseMs Between two looks. */
    void start(long pauseMs) {
        pause = pauseMs;
        if( !(histogram || zebra || peaking) ) {
            stop();
            return;
        }
        if( on )
            return;
        on = true;
        if( thread == null ) {
            thread = new HandlerThread("ElsPreviewWatcher", android.os.Process.THREAD_PRIORITY_BACKGROUND);
            thread.start();
            worker = new Handler(thread.getLooper());
        }
        main.removeCallbacks(look);
        main.post(look);
    }

    void stop() {
        on = false;
        main.removeCallbacks(look);
        overlay.setTools(null, null);
    }

    void release() {
        stop();
        if( thread != null )
            thread.quitSafely();
        thread = null;
    }

    private final Runnable look = new Runnable() {
        @Override
        public void run() {
            if( !on || busy || thread == null )
                return;
            int w = preview.getWidth(), h = preview.getHeight();
            if( w <= 0 || h <= 0 || !preview.getHolder().getSurface().isValid() ) {
                main.postDelayed(this, 300);
                return;
            }
            int height = Math.max(1, Math.round(WIDTH * h / (float)w));
            if( copy == null || copy.getHeight() != height ) {
                copy = Bitmap.createBitmap(WIDTH, height, Bitmap.Config.ARGB_8888);
                pixels = new int[WIDTH * height];
            }
            busy = true;
            try {
                PixelCopy.request(preview, copy, result -> done(result == PixelCopy.SUCCESS, "result " + result), worker);
            }
            catch(IllegalArgumentException e) {
                busy = false;
                failed("" + e);
            }
        }
    };

    /** Worker thread. */
    private void done(boolean good, String why) {
        Bitmap show = null;
        float[] bars = null;
        if( good ) {
            int w = copy.getWidth(), h = copy.getHeight();
            copy.getPixels(pixels, 0, w, 0, 0, w, h);
            tools.look(pixels, w, h, zebra, peaking, colour);
            if( histogram )
                bars = tools.histogram.clone();
            if( zebra || peaking )
                show = Bitmap.createBitmap(tools.marks, w, h, Bitmap.Config.ARGB_8888); // a new one: the screen may still draw the last
        }
        final Bitmap picture = show;
        final float[] values = bars;
        main.post(() -> {
            busy = false;
            if( !on )
                return;
            if( good ) {
                failures = 0;
                overlay.setTools(values, picture);
                main.postDelayed(look, pause);
            }
            else {
                failed(why);
            }
        });
    }

    private void failed(String why) {
        if( failures++ == 0 )
            ElsDiagnostics.event("looking at the preview failed: " + why);
        // while the camera starts there is nothing to look at yet
        if( on && failures < 40 )
            main.postDelayed(look, 500);
    }
}
