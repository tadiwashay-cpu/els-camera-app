package com.elscamera.app;

import android.Manifest;
import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraManager;
import android.hardware.display.DisplayManager;
import android.media.AudioManager;
import android.media.MediaActionSound;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.OrientationEventListener;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewOutlineProvider;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

import com.elscamera.camera.CameraController;
import com.elscamera.camera.CameraInfo;
import com.elscamera.camera.Dim;
import com.elscamera.camera.FileNames;
import com.elscamera.camera.MediaFiles;
import com.elscamera.camera.PhotoSaver;
import com.elscamera.camera.Sizes;
import com.elscamera.camera.Turn;
import com.elscamera.camera.VideoPath;
import com.elscamera.camera.VideoRecorder;
import com.elscamera.camera.Zoom;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/** The camera screen. Lays out the parts, turns touches into work for CameraController and
 *  VideoRecorder, and shows how that went. Main thread.
 *
 *  The camera is started by apply(): it works out what is wanted, gives the preview's surface
 *  that size, and openIfReady() hands both to the controller once the surface has it. */
public class MainActivity extends Activity implements CameraController.Listener, VideoRecorder.Listener {
    static final int GOLD = 0xffe6b84c;
    private static final int FPS = 30;

    /** Doesn't change while the app runs. */
    private static List<CameraInfo> cameras;
    private static boolean recovered;
    private static final FileNames names = new FileNames();

    private final Handler handler = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private CameraController controller;
    private OrientationEventListener turning;
    private MediaActionSound clicks;

    private CameraLayout root;
    private SurfaceView preview;
    private PreviewOverlay overlay;
    private View cover, panel;
    private TextView message, label, timer, raw, videoName, photoName, panelText, panelButton;
    private ImageView flash, more, gallery, flip;
    private LinearLayout zoomRow;
    private ShutterView shutter;

    private boolean resumed, loading, asked, ready, destroyed;
    private Dim surfaceSize; // the surface's size, or null while there is none
    private CameraController.Setup setup;
    private CameraInfo camera;
    private Dim previewSize, videoSize;
    private boolean video, front;
    private int device, display; // how the phone and the screen are turned (see Turn)
    private int flashMode;
    private boolean torch;
    private float zoom = 1.0f;
    private boolean photoBusy;
    private VideoRecorder recorder;
    private boolean stopping, quiet;
    private String newestUri, newestType;

    // ---------------------------------------------------------------- life

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = Prefs.of(this);
        video = prefs.getBoolean(Prefs.VIDEO_MODE, true);
        front = prefs.getBoolean(Prefs.FRONT, false);
        flashMode = prefs.getInt(Prefs.FLASH, CameraController.FLASH_OFF);
        controller = new CameraController(this, this);
        clicks = new MediaActionSound();
        clicks.load(MediaActionSound.SHUTTER_CLICK);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        build();
        setContentView(root);
        wholeScreen();
        display = displayTurn();
        device = Turn.deviceFromDisplay(display);
        turning = new OrientationEventListener(this) {
            @Override
            public void onOrientationChanged(int raw) {
                int now = Turn.snap(raw, device);
                if( now != device ) {
                    device = now;
                    turnIcons(true);
                }
            }
        };
        ((DisplayManager)getSystemService(Context.DISPLAY_SERVICE)).registerDisplayListener(displays, handler);
        show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        ElsDiagnostics.event("camera screen on");
        if( turning.canDetectOrientation() )
            turning.enable();
        begin();
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        ElsDiagnostics.event("camera screen off" + (recorder != null ? " while filming" : ""));
        turning.disable();
        closeCamera("the app was left"); // the surface goes next, and other apps may want the camera
        ready = false;
        cover();
        overlay.clear();
        show();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        destroyed = true;
        ((DisplayManager)getSystemService(Context.DISPLAY_SERVICE)).unregisterDisplayListener(displays);
        handler.removeCallbacksAndMessages(null);
        controller.destroy();
        clicks.release();
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        ElsDiagnostics.event("Android asks for memory back, level " + level);
    }

    private final DisplayManager.DisplayListener displays = new DisplayManager.DisplayListener() {
        @Override
        public void onDisplayAdded(int id) {
        }

        @Override
        public void onDisplayRemoved(int id) {
        }

        @Override
        public void onDisplayChanged(int id) {
            screenTurned();
        }
    };

    @Override
    public void onConfigurationChanged(android.content.res.Configuration c) {
        super.onConfigurationChanged(c);
        screenTurned();
    }

    private void screenTurned() {
        int now = displayTurn();
        if( now == display )
            return;
        ElsDiagnostics.event("screen turned from " + display + " to " + now);
        display = now;
        if( !turning.canDetectOrientation() )
            device = Turn.deviceFromDisplay(display);
        shapePreview();
        turnIcons(false);
    }

    @SuppressWarnings("deprecation") // the newer way needs Android 11
    private int displayTurn() {
        switch( getWindowManager().getDefaultDisplay().getRotation() ) {
            case Surface.ROTATION_90: return 90;
            case Surface.ROTATION_180: return 180;
            case Surface.ROTATION_270: return 270;
            default: return 0;
        }
    }

    // ---------------------------------------------------------------- permissions, starting

    private boolean may(String permission) {
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void begin() {
        boolean storage = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q || may(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        if( !may(Manifest.permission.CAMERA) || !storage ) {
            panelText.setText(may(Manifest.permission.CAMERA) ? R.string.cam_need_storage : R.string.cam_need_camera);
            panel.setVisibility(View.VISIBLE);
            if( !asked )
                ask();
            return;
        }
        panel.setVisibility(View.GONE);
        if( !may(Manifest.permission.RECORD_AUDIO) && !asked ) {
            ask();
            return;
        }
        final Context app = getApplicationContext();
        final boolean first = !recovered;
        recovered = true;
        PhotoSaver.run(() -> {
            if( first && VideoRecorder.recoverAll(app) != null )
                handler.post(() -> say(getString(R.string.cam_recovered)));
            String[] newest = MediaFiles.newest(app); // the last one may have been deleted meanwhile
            showNewest(newest != null ? Uri.parse(newest[0]) : null, newest != null ? newest[1] : null);
        });
        if( cameras != null )
            apply();
        else
            load();
    }

    private void ask() {
        asked = true;
        ArrayList<String> list = new ArrayList<>();
        list.add(Manifest.permission.CAMERA);
        list.add(Manifest.permission.RECORD_AUDIO);
        if( Build.VERSION.SDK_INT < Build.VERSION_CODES.Q )
            list.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        requestPermissions(list.toArray(new String[0]), 1);
    }

    @Override
    public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        for(int i = 0; i < permissions.length && i < results.length; i++)
            ElsDiagnostics.event("permission " + permissions[i] + (results[i] == PackageManager.PERMISSION_GRANTED ? " given" : " refused"));
        if( resumed )
            begin(); // otherwise onResume() does it
    }

    /** From the panel: asks again, or opens the phone's settings if Android won't ask any more. */
    private void askAgain() {
        boolean can = shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
                || (may(Manifest.permission.CAMERA) && shouldShowRequestPermissionRationale(Manifest.permission.WRITE_EXTERNAL_STORAGE));
        if( can ) {
            ask();
            return;
        }
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", getPackageName(), null)));
        }
        catch(ActivityNotFoundException e) {
            ask();
        }
    }

    private void load() {
        if( loading )
            return;
        loading = true;
        final CameraManager manager = (CameraManager)getSystemService(Context.CAMERA_SERVICE);
        new Thread(() -> {
            List<CameraInfo> found = null;
            try {
                found = CameraInfo.load(manager);
            }
            catch(CameraAccessException | RuntimeException e) {
                ElsDiagnostics.error("listing the cameras", e);
            }
            final List<CameraInfo> list = found;
            handler.post(() -> {
                loading = false;
                if( list != null && !list.isEmpty() )
                    cameras = list;
                else
                    tell(getString(R.string.cam_none));
                if( resumed )
                    apply();
            });
        }, "ElsCameraList").start();
    }

    // ---------------------------------------------------------------- what the camera should do

    /** Works out what is wanted and starts it. Safe to call at any time. */
    private void apply() {
        if( !resumed || cameras == null || cameras.isEmpty() || recorder != null )
            return;
        CameraInfo now = cameras.get(0);
        for(CameraInfo c : cameras) {
            if( c.front == front )
                now = c;
        }
        if( now != camera ) {
            camera = now;
            zoom = 1.0f;
            buildZoom();
        }
        overlay.setGrid(prefs.getBoolean(Prefs.GRID, true));
        List<Dim> sizes = camera.videoSizes(Prefs.failedSizes(this, camera.id));
        videoSize = Sizes.pickVideo(sizes, Dim.parse(prefs.getString(Prefs.VIDEO_SIZE, null)));
        double ratio = video && videoSize != null ? videoSize.ratio() : Sizes.photo(camera.photoSizes()).ratio();
        int shortSide = Math.min(getResources().getDisplayMetrics().widthPixels, getResources().getDisplayMetrics().heightPixels);
        Dim size = Sizes.preview(camera.previewSizes(), ratio, shortSide);
        setup = new CameraController.Setup(camera, video, size, prefs.getBoolean(Prefs.RAW, false), FPS);
        controller.setFlash(flashMode);
        controller.setTorch(torch && video);
        overlay.clear();
        ready = false;
        cover();
        if( !size.equals(previewSize) ) {
            previewSize = size;
            controller.suspend();
        }
        shapePreview();
        preview.getHolder().setFixedSize(size.width, size.height);
        openIfReady();
        show();
    }

    private void shapePreview() {
        if( camera == null || previewSize == null )
            return;
        double r = previewSize.width / (double)previewSize.height;
        root.setAspect(Turn.sideways(Turn.preview(camera.sensorTurn, display, camera.front)) ? 1.0 / r : r);
    }

    private void openIfReady() {
        if( !resumed || setup == null || surfaceSize == null || !surfaceSize.equals(previewSize) || recorder != null )
            return;
        Surface s = preview.getHolder().getSurface();
        if( s == null || !s.isValid() )
            return;
        controller.configure(setup, s);
        controller.setZoom(zoom);
    }

    private final SurfaceHolder.Callback surfaces = new SurfaceHolder.Callback() {
        @Override
        public void surfaceCreated(SurfaceHolder holder) {
        }

        @Override
        public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
            Dim now = new Dim(width, height);
            if( !now.equals(surfaceSize) )
                ElsDiagnostics.event("preview surface is " + now);
            boolean same = now.equals(surfaceSize);
            surfaceSize = now;
            if( !same || !ready )
                openIfReady();
        }

        @Override
        public void surfaceDestroyed(SurfaceHolder holder) {
            surfaceSize = null;
            if( resumed ) { // otherwise onPause() has stopped the camera
                ElsDiagnostics.event("preview surface gone while in use");
                closeCamera("the preview was closed");
                ready = false;
                cover();
                show();
            }
        }
    };

    // ---------------------------------------------------------------- from the camera

    @Override
    public void cameraReady() {
        if( !resumed )
            return;
        ready = true;
        message.setVisibility(View.GONE);
        cover.animate().alpha(0.0f).setDuration(120).start();
        show();
    }

    @Override
    public void cameraLost(String why) {
        ready = false;
        stopRecording("the camera was lost");
        if( resumed ) {
            cover();
            tell(getString(R.string.cam_lost));
        }
        show();
    }

    @Override
    public void rawFailed() {
        say(getString(R.string.cam_raw_failed));
    }

    @Override
    public void videoFailed(boolean refused) {
        if( refused && videoSize != null ) {
            Prefs.addFailedSize(this, camera.id, videoSize.toString());
            List<Dim> left = camera.videoSizes(Prefs.failedSizes(this, camera.id));
            Dim next = Sizes.pickVideo(left, null);
            say(next == null ? getString(R.string.cam_video_failed) : getString(R.string.cam_size_failed, Sizes.label(videoSize, FPS), Sizes.label(next, FPS)));
        }
        else {
            say(getString(R.string.cam_video_failed));
        }
        quiet = true; // said already
        stopRecording("the camera can't film");
    }

    @Override
    public void photoExposed() {
        if( !resumed )
            return;
        cover.animate().cancel();
        cover.setAlpha(0.7f);
        cover.animate().alpha(0.0f).setDuration(150).start();
        AudioManager audio = (AudioManager)getSystemService(Context.AUDIO_SERVICE);
        if( audio.getRingerMode() == AudioManager.RINGER_MODE_NORMAL )
            clicks.play(MediaActionSound.SHUTTER_CLICK);
    }

    @Override
    public void photoOver(String problem) {
        photoBusy = false;
        if( problem != null )
            say(getString(R.string.cam_photo_failed));
        show();
    }

    @Override
    public void photoSaved(Uri uri, String type) {
        if( uri == null )
            say(getString(type.equals(MediaFiles.DNG) ? R.string.cam_raw_save_failed : R.string.cam_save_failed));
        else if( type.equals(MediaFiles.JPEG) )
            newFile(uri, type);
    }

    @Override
    public void focused(boolean sharp) {
        overlay.focused(sharp);
    }

    // ---------------------------------------------------------------- filming

    private void press() {
        if( video ) {
            if( recorder != null )
                stopRecording("the button");
            else
                startRecording();
            return;
        }
        if( !ready || photoBusy )
            return;
        photoBusy = true;
        show();
        controller.takePhoto(names.photo(new Date()), pictureTurn());
    }

    private int pictureTurn() {
        return Turn.picture(camera.sensorTurn, device, camera.front);
    }

    private void startRecording() {
        if( !ready || videoSize == null )
            return;
        boolean sound = may(Manifest.permission.RECORD_AUDIO);
        if( !sound )
            say(getString(R.string.cam_no_sound));
        stopping = quiet = false;
        recorder = new VideoRecorder(this, names.video(new Date()), videoSize, FPS, pictureTurn(), sound, VideoPath.PLAIN, this);
        recorder.setCamera(controller);
        recorder.start();
        overlay.setKeep(true);
        show();
    }

    private void stopRecording(String why) {
        if( recorder == null || stopping )
            return;
        recorder.stop(why);
        letGo();
    }

    /** Closes the camera at once. A video being filmed ends and is finished by the recorder,
     *  which doesn't need this screen. */
    private void closeCamera(String why) {
        VideoRecorder r = recorder;
        if( r != null )
            r.stop(why);
        controller.stop();
        if( r != null )
            r.cameraDone();
        recorder = null;
        stopping = false;
        overlay.setKeep(false);
    }

    private void letGo() {
        stopping = true;
        controller.stopVideo(recorder::cameraDone);
        show();
    }

    @Override
    public void surfaceReady(VideoRecorder r, Surface surface) {
        if( r == recorder && !stopping )
            controller.startVideo(surface);
        else
            r.cameraDone();
    }

    @Override
    public void filming(VideoRecorder r) {
        if( r == recorder )
            tick.run();
    }

    @Override
    public void ending(VideoRecorder r) {
        if( r == recorder && !stopping )
            letGo();
    }

    @Override
    public void over(VideoRecorder r, Uri uri, String problem) {
        if( r == recorder ) {
            recorder = null;
            stopping = false;
            overlay.setKeep(false);
            if( resumed && Prefs.failedSizes(this, camera.id).contains(String.valueOf(videoSize)) )
                apply();
            else if( resumed && !ready )
                openIfReady();
        }
        if( problem != null && !quiet )
            say(problem);
        quiet = false;
        if( uri != null )
            newFile(uri, MediaFiles.MP4);
        show();
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            handler.removeCallbacks(this);
            if( recorder == null || stopping )
                return;
            long s = recorder.elapsedMs() / 1000;
            String now = s >= 3600 ? String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60) : String.format(Locale.US, "%02d:%02d", s / 60, s % 60);
            if( !now.contentEquals(timer.getText()) )
                timer.setText(now);
            handler.postDelayed(this, 250);
        }
    };

    // ---------------------------------------------------------------- the user's choices

    private boolean busy() {
        return recorder != null || photoBusy;
    }

    private void setVideo(boolean on) {
        if( on == video || busy() )
            return;
        video = on;
        torch = false;
        prefs.edit().putBoolean(Prefs.VIDEO_MODE, on).apply();
        ElsDiagnostics.event("switch to " + (on ? "video" : "photo"));
        apply();
        show();
    }

    private void switchCamera() {
        if( busy() || cameras == null || cameras.size() < 2 )
            return;
        front = !front;
        torch = false;
        prefs.edit().putBoolean(Prefs.FRONT, front).apply();
        ElsDiagnostics.event("switch to the " + (front ? "front" : "back"));
        apply();
    }

    private void nextFlash() {
        if( camera == null || !camera.flash )
            return;
        if( video ) {
            torch = !torch;
            controller.setTorch(torch);
        }
        else {
            flashMode = (flashMode + 1) % 3;
            prefs.edit().putInt(Prefs.FLASH, flashMode).apply();
            controller.setFlash(flashMode);
        }
        show();
    }

    private void nextSize() {
        if( busy() || !video || camera == null || videoSize == null )
            return;
        List<Dim> sizes = camera.videoSizes(Prefs.failedSizes(this, camera.id));
        if( sizes.size() < 2 )
            return;
        Dim next = sizes.get((sizes.indexOf(videoSize) + 1) % sizes.size());
        prefs.edit().putString(Prefs.VIDEO_SIZE, next.toString()).apply();
        ElsDiagnostics.event("video size " + next);
        apply();
    }

    private void switchRaw() {
        if( busy() || camera == null || !camera.raw )
            return;
        boolean on = !prefs.getBoolean(Prefs.RAW, false);
        prefs.edit().putBoolean(Prefs.RAW, on).apply();
        ElsDiagnostics.event("raw " + (on ? "on" : "off"));
        apply();
    }

    private void setZoom(float z) {
        if( camera == null )
            return;
        zoom = Zoom.limit(z, camera.zoomMin, camera.zoomMax);
        controller.setZoom(zoom);
        showZoom();
    }

    private void openSettings() {
        if( busy() )
            return;
        Intent i = new Intent(this, SettingsActivity.class);
        if( camera != null ) {
            ArrayList<String> sizes = new ArrayList<>();
            for(Dim d : camera.videoSizes(Prefs.failedSizes(this, camera.id)))
                sizes.add(d.toString());
            i.putStringArrayListExtra(SettingsActivity.SIZES, sizes);
            i.putExtra(SettingsActivity.SIZE, String.valueOf(videoSize));
            i.putExtra(SettingsActivity.HAS_RAW, camera.raw);
        }
        startActivity(i);
    }

    private void openGallery() {
        if( recorder != null || newestUri == null )
            return;
        Intent i = new Intent(Intent.ACTION_VIEW);
        i.setDataAndType(Uri.parse(newestUri), newestType);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivity(i);
        }
        catch(ActivityNotFoundException | SecurityException e) {
            ElsDiagnostics.error("opening the gallery", e);
            say(getString(R.string.cam_no_gallery));
        }
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if( code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_CAMERA ) {
            if( e.getRepeatCount() == 0 && panel.getVisibility() != View.VISIBLE )
                press();
            return true;
        }
        return super.onKeyDown(code, e);
    }

    @Override
    public boolean onKeyUp(int code, KeyEvent e) {
        // without this Android changes the volume when the key is let go
        return code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN || super.onKeyUp(code, e);
    }

    // ---------------------------------------------------------------- the picture of the last photo

    private void newFile(final Uri uri, final String type) {
        if( Uri.EMPTY.equals(uri) || destroyed )
            return;
        PhotoSaver.run(() -> showNewest(uri, type));
    }

    /** Any thread but the main one. */
    private void showNewest(final Uri uri, final String type) {
        final Bitmap small = MediaFiles.thumbnail(getApplicationContext(), uri, type);
        handler.post(() -> {
            if( destroyed )
                return;
            newestUri = uri != null ? uri.toString() : null;
            newestType = type;
            gallery.setImageBitmap(small);
        });
    }

    // ---------------------------------------------------------------- the screen

    private int px(float dp) {
        return Math.round(dp * getResources().getDisplayMetrics().density);
    }

    private static GradientDrawable shape(int colour, float corner) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(colour);
        d.setCornerRadius(corner);
        return d;
    }

    private ImageView icon(int drawable, int text, int background, Runnable action) {
        ImageView v = new ImageView(this);
        v.setImageResource(drawable);
        v.setScaleType(ImageView.ScaleType.CENTER);
        v.setBackground(shape(background, px(26)));
        v.setContentDescription(getString(text));
        v.setOnClickListener(w -> action.run());
        return v;
    }

    private TextView text(float sp, int colour, boolean bold) {
        TextView v = new TextView(this);
        v.setTextSize(sp);
        v.setTextColor(colour);
        v.setGravity(Gravity.CENTER);
        v.setTypeface(Typeface.create("sans-serif-medium", bold ? Typeface.BOLD : Typeface.NORMAL));
        return v;
    }

    private TextView modeName(int name, boolean isVideo) {
        TextView v = text(13, Color.WHITE, true);
        v.setText(name);
        v.setLetterSpacing(0.06f);
        v.setPadding(px(12), 0, px(12), 0);
        v.setShadowLayer(px(3), 0, 0, 0x90000000);
        v.setOnClickListener(w -> setVideo(isVideo));
        return v;
    }

    private void build() {
        root = new CameraLayout(this);
        root.setBackgroundColor(Color.BLACK);
        preview = new SurfaceView(this);
        preview.getHolder().addCallback(surfaces);
        cover = new View(this);
        cover.setBackgroundColor(Color.BLACK);
        overlay = new PreviewOverlay(this, GOLD, touches);
        message = text(14, 0xffd1d1d6, false);
        message.setPadding(px(24), px(12), px(24), px(12));
        message.setVisibility(View.GONE);

        flash = icon(R.drawable.ic_flash_off, R.string.cam_flash, 0x26ffffff, this::nextFlash);
        flash.setMinimumWidth(px(44));
        flash.setMinimumHeight(px(44));
        timer = text(14, Color.WHITE, true);
        timer.setPadding(px(12), px(6), px(12), px(6));
        timer.setBackground(shape(0xffe5483b, px(16)));
        timer.setFontFeatureSettings("tnum");
        raw = text(12, Color.WHITE, true);
        raw.setText(R.string.cam_raw);
        raw.setBackground(shape(0x26ffffff, px(22)));
        raw.setOnClickListener(v -> switchRaw());
        more = icon(R.drawable.ic_more, R.string.cam_settings, 0x26ffffff, this::openSettings);
        LinearLayout right = new LinearLayout(this);
        right.addView(raw, new LinearLayout.LayoutParams(px(52), px(44)));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(px(44), px(44));
        lp.leftMargin = px(8);
        right.addView(more, lp);

        label = text(12, 0xd9ffffff, false);
        label.setPadding(px(10), px(5), px(10), px(5));
        label.setBackground(shape(0x73000000, px(6)));
        label.setOnClickListener(v -> nextSize());
        zoomRow = new LinearLayout(this);
        zoomRow.setPadding(px(4), px(4), px(4), px(4));
        zoomRow.setBackground(shape(0x73000000, px(24)));

        LinearLayout modes = new LinearLayout(this);
        modes.setGravity(Gravity.CENTER);
        videoName = modeName(R.string.cam_video, true);
        photoName = modeName(R.string.cam_photo, false);
        modes.addView(videoName, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));
        modes.addView(photoName, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT));

        gallery = new ImageView(this);
        gallery.setScaleType(ImageView.ScaleType.CENTER_CROP);
        GradientDrawable frame = shape(0xff3a3f46, px(12));
        gallery.setBackground(frame);
        GradientDrawable edge = shape(0, px(12));
        edge.setStroke(px(2), 0xd9ffffff);
        gallery.setForeground(edge);
        gallery.setClipToOutline(true);
        gallery.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View v, Outline o) {
                o.setRoundRect(0, 0, v.getWidth(), v.getHeight(), px(12));
            }
        });
        gallery.setContentDescription(getString(R.string.cam_gallery));
        gallery.setOnClickListener(v -> openGallery());
        shutter = new ShutterView(this);
        shutter.setOnClickListener(v -> press());
        flip = icon(R.drawable.ic_flip, R.string.cam_flip, 0x33ffffff, this::switchCamera);

        LinearLayout ask = new LinearLayout(this);
        ask.setOrientation(LinearLayout.VERTICAL);
        ask.setGravity(Gravity.CENTER);
        ask.setBackgroundColor(Color.BLACK);
        ask.setPadding(px(32), px(32), px(32), px(32));
        ask.setClickable(true);
        ask.setVisibility(View.GONE);
        panelText = text(16, Color.WHITE, false);
        panelText.setPadding(0, 0, 0, px(20));
        panelButton = text(15, Color.BLACK, true);
        panelButton.setText(R.string.cam_allow);
        panelButton.setBackground(shape(GOLD, px(23)));
        panelButton.setOnClickListener(v -> askAgain());
        ask.addView(panelText);
        ask.addView(panelButton, new LinearLayout.LayoutParams(px(220), px(46)));
        panel = ask;

        root.preview = preview;
        root.cover = cover;
        root.overlay = overlay;
        root.message = message;
        root.flash = flash;
        root.timer = timer;
        root.right = right;
        root.modes = modes;
        root.gallery = gallery;
        root.shutter = shutter;
        root.flip = flip;
        root.label = label;
        root.zoom = zoomRow;
        root.panel = panel;
        for(View v : new View[]{preview, cover, overlay, message, flash, timer, right, modes, gallery, shutter, flip, label, zoomRow, panel})
            root.addView(v);
    }

    private final PreviewOverlay.Host touches = new PreviewOverlay.Host() {
        @Override
        public void touched(float x, float y, boolean hold) {
            if( ready )
                controller.touch(x, y, Turn.preview(camera.sensorTurn, display, camera.front), hold);
        }

        @Override
        public void exposure(float drag) {
            if( ready )
                controller.setExposure(Zoom.exposure(drag, camera.evMin, camera.evMax, camera.evStep));
        }

        @Override
        public void untouched() {
            controller.clearTouch();
        }

        @Override
        public void pinch(float factor) {
            if( ready )
                setZoom(zoom * factor);
        }

        @Override
        public void swipe(int way) {
            setVideo(way < 0);
        }
    };

    /** Draws behind the system's bars and keeps the parts clear of them. */
    @SuppressWarnings("deprecation") // the newer calls need Android 11
    private void wholeScreen() {
        if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.P ) {
            WindowManager.LayoutParams p = getWindow().getAttributes();
            p.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(p);
        }
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.R )
            getWindow().setDecorFitsSystemWindows(false);
        else
            root.setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
        root.setOnApplyWindowInsetsListener((v, in) -> {
            if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ) {
                android.graphics.Insets i = in.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                v.setPadding(i.left, i.top, i.right, i.bottom);
            }
            else {
                v.setPadding(in.getSystemWindowInsetLeft(), in.getSystemWindowInsetTop(), in.getSystemWindowInsetRight(), in.getSystemWindowInsetBottom());
            }
            return in;
        });
    }

    private void cover() {
        cover.animate().cancel();
        cover.setAlpha(1.0f);
    }

    private void tell(String text) {
        message.setText(text);
        message.setVisibility(View.VISIBLE);
    }

    private void say(String text) {
        if( !destroyed )
            Toast.makeText(getApplicationContext(), text, Toast.LENGTH_LONG).show();
    }

    private void buildZoom() {
        zoomRow.removeAllViews();
        List<Float> buttons = Zoom.buttons(camera.zoomMin, camera.zoomMax);
        for(final float z : buttons) {
            TextView b = text(12, Color.WHITE, true);
            b.setOnClickListener(v -> setZoom(z));
            zoomRow.addView(b, new LinearLayout.LayoutParams(px(40), px(40)));
        }
        showZoom();
    }

    private void showZoom() {
        List<Float> buttons = Zoom.buttons(camera.zoomMin, camera.zoomMax);
        int chosen = Zoom.chosen(buttons, zoom);
        for(int i = 0; i < zoomRow.getChildCount() && i < buttons.size(); i++) {
            TextView b = (TextView)zoomRow.getChildAt(i);
            String z = Zoom.label(i == chosen ? zoom : buttons.get(i));
            b.setText(i == chosen ? z : z.substring(0, z.length() - 1));
            b.setContentDescription(getString(R.string.cam_zoom, z));
            b.setTextColor(i == chosen ? GOLD : Color.WHITE);
            b.setBackground(i == chosen ? shape(0x24ffffff, px(20)) : null);
        }
        turnIcons(false);
    }

    /** Brings every part in line with what is going on. */
    private void show() {
        boolean filming = recorder != null, on = filming && !stopping;
        shutter.show(video, on);
        shutter.setEnabled(on || (ready && !photoBusy && !filming));
        shutter.setContentDescription(getString(!video ? R.string.cam_take : on ? R.string.cam_stop : R.string.cam_start));
        timer.setVisibility(on ? View.VISIBLE : View.INVISIBLE);
        if( !on )
            timer.setText(R.string.cam_zero);
        boolean hasFlash = camera != null && camera.flash;
        flash.setVisibility(hasFlash ? View.VISIBLE : View.INVISIBLE);
        int state = video ? (torch ? CameraController.FLASH_ON : CameraController.FLASH_OFF) : flashMode;
        flash.setImageResource(state == CameraController.FLASH_OFF ? R.drawable.ic_flash_off : state == CameraController.FLASH_AUTO ? R.drawable.ic_flash_auto : R.drawable.ic_flash_on);
        flash.setColorFilter(state == CameraController.FLASH_OFF ? Color.WHITE : GOLD);
        flash.setContentDescription(getString(R.string.cam_flash) + " " + getString(state == CameraController.FLASH_OFF ? R.string.cam_off
                : state == CameraController.FLASH_AUTO ? R.string.cam_auto : R.string.cam_on));
        boolean hasRaw = !video && camera != null && camera.raw, rawOn = prefs.getBoolean(Prefs.RAW, false);
        raw.setVisibility(hasRaw ? View.VISIBLE : View.GONE);
        raw.setTextColor(rawOn ? GOLD : 0xb3ffffff);
        raw.setContentDescription(getString(R.string.cam_raw) + " " + getString(rawOn ? R.string.cam_on : R.string.cam_off));
        label.setVisibility(video && videoSize != null ? View.VISIBLE : View.GONE);
        if( videoSize != null )
            label.setText(Sizes.label(videoSize, FPS));
        videoName.setTextColor(video ? GOLD : 0xb3ffffff);
        photoName.setTextColor(video ? 0xb3ffffff : GOLD);
        int others = filming ? View.INVISIBLE : View.VISIBLE;
        videoName.setVisibility(others);
        photoName.setVisibility(others);
        gallery.setVisibility(others);
        more.setVisibility(others);
        flip.setVisibility(cameras != null && cameras.size() < 2 ? View.INVISIBLE : others);
        zoomRow.setVisibility(camera != null ? View.VISIBLE : View.INVISIBLE);
    }

    private void turnIcons(boolean slowly) {
        int angle = Turn.icons(device, display);
        ArrayList<View> views = new ArrayList<>();
        views.add(flash);
        views.add(raw);
        views.add(more);
        views.add(gallery);
        views.add(flip);
        for(int i = 0; i < zoomRow.getChildCount(); i++)
            views.add(zoomRow.getChildAt(i));
        for(View v : views) {
            v.animate().cancel();
            if( !slowly ) {
                v.setRotation(angle);
                continue;
            }
            float from = v.getRotation(), way = angle - from;
            way -= 360 * Math.round(way / 360); // the short way round
            v.animate().rotation(from + way).setDuration(200).start();
        }
    }
}
