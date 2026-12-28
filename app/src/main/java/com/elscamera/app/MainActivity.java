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
import com.elscamera.camera.ElsPath;
import com.elscamera.camera.FileNames;
import com.elscamera.camera.MediaFiles;
import com.elscamera.camera.PhotoSaver;
import com.elscamera.camera.Plan;
import com.elscamera.camera.Sizes;
import com.elscamera.camera.Turn;
import com.elscamera.camera.VideoPath;
import com.elscamera.camera.VideoRecorder;
import com.elscamera.camera.Zoom;
import com.elscamera.engine.ElsFrameMemory;
import com.elscamera.engine.ElsPhoneCheck;
import com.elscamera.engine.ElsRenderer;
import com.elscamera.engine.ElsStabilizeMode;
import com.elscamera.engine.ElsWarmUp;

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
    private static final int FPS = 30;
    private int fps = FPS; // fewer in the dark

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
    private TextView els, sharpText, finishText;
    private ImageView sharp;
    private android.widget.SeekBar sharpBar;
    private android.widget.ProgressBar finishBar;
    private View sharpPanel, finishPanel;
    private ElsPhoneCheckDialog phoneCheck;
    private TextView message, label, timer, raw, videoName, photoName, panelText, panelButton;
    private ImageView flash, more, gallery, flip;
    private LinearLayout zoomRow;
    private ShutterView shutter;

    private int accent;
    private GalleryFrame galleryFrame;
    private ImageView motionButton;
    private TextView finishPercent, finishAbout;
    private boolean resumed, loading, asked, ready, destroyed;
    private Dim surfaceSize; // the surface's size, or null while there is none
    private CameraController.Setup setup;
    private CameraInfo camera;
    private Dim previewSize, videoSize;
    private boolean video, front;
    /** What kind of video, if video. */
    private static final int NORMAL = 0, SLOW = 1, LAPSE = 2;
    private int kind = NORMAL;
    /** How much faster a time-lapse plays. */
    private static final int[] FASTER = {2, 4, 8, 15, 30, 60, 120, 300};
    private TextView slowName, lapseName;
    private ImageView byHand, nightButton;
    private ManualPanel manualPanel;
    private PreviewWatcher watcher;
    private int device, display; // how the phone and the screen are turned (see Turn)
    private int flashMode;
    private boolean torch;
    private float zoom = 1.0f, shownZoom = 1.0f; // where it goes, and where it is now
    private boolean photoBusy;
    private VideoRecorder recorder;
    private boolean stopping, quiet;
    private String newestUri, newestType;

    // ---------------------------------------------------------------- life

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = Prefs.of(this);
        accent = Prefs.accent(this);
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
        if( accent != Prefs.accent(this) ) {
            recreate(); // all in the new colour
            return;
        }
        resumed = true;
        ElsDiagnostics.event("camera screen on");
        if( turning.canDetectOrientation() )
            turning.enable();
        begin();
        handler.removeCallbacks(finishingTick);
        finishingTick.run();
    }

    @Override
    protected void onPause() {
        super.onPause();
        resumed = false;
        ElsDiagnostics.event("camera screen off" + (recorder != null ? " while filming" : ""));
        turning.disable();
        handler.removeCallbacks(finishingTick);
        if( phoneCheck != null )
            phoneCheck.dismiss();
        sharpPanel.setVisibility(View.GONE);
        manualPanel.setVisibility(View.GONE);
        watcher.stop();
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
        watcher.release();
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
        if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !prefs.getBoolean(Prefs.ASKED_NOTIFICATIONS, false) ) {
            // for the progress of videos being finished; without it that isn't shown outside the app
            prefs.edit().putBoolean(Prefs.ASKED_NOTIFICATIONS, true).apply();
            if( !may(Manifest.permission.POST_NOTIFICATIONS) ) {
                requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 2);
                return;
            }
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
        ElsFinishService.resumePending(this);
        ElsMotionPhoto.recover(this);
        askAboutCrash();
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
            zoom = shownZoom = 1.0f;
            buildZoom();
        }
        manualPanel.use(camera, video ? 1000000000L / FPS : 0);
        controller.setManual(manualPanel.get());
        watcher.set(prefs.getBoolean(Prefs.HISTOGRAM, false), prefs.getBoolean(Prefs.ZEBRA, false), prefs.getBoolean(Prefs.PEAKING, false), accent);
        overlay.setGrid(prefs.getBoolean(Prefs.GRID, true));
        overlay.setTall(video && (prefs.getBoolean(ElsFinisher.PREF_TALL, false) || ElsFinishService.wantsCopies(this)));
        List<Dim> sizes = camera.videoSizes(Prefs.failedSizes(this, camera.id));
        videoSize = Sizes.pickVideo(sizes, Dim.parse(prefs.getString(Prefs.VIDEO_SIZE, null)));
        if( video && !prefs.getBoolean(ElsPhoneCheck.PREF_DONE, false) ) {
            checkPhone(sizes); // before the camera is opened, or it would slow the test down
            return;
        }
        if( video && elsOn() )
            ElsWarmUp.start();
        if( video )
            ElsFrameMemory.warnIfLow(this);
        double ratio = video && videoSize != null ? videoSize.ratio() : Sizes.photo(camera.photoSizes()).ratio();
        int shortSide = Math.min(getResources().getDisplayMetrics().widthPixels, getResources().getDisplayMetrics().heightPixels);
        Dim size = Sizes.preview(camera.previewSizes(), ratio, shortSide);
        setup = new CameraController.Setup(camera, video, size, prefs.getBoolean(Prefs.RAW, false), motionSize(ratio), prefs.getBoolean(Prefs.NIGHT, false) ? (ElsPhoneCheck.isWeak(this) ? 6 : 8) : 0, FPS);
        controller.setFlash(flashMode);
        controller.setTorch(torch && video);
        // 60 fps is made from 30
        controller.setDarkAllowed(kind == NORMAL && prefs.getBoolean(ElsRenderer.PREF_NIGHT, true) && !prefs.getBoolean(com.elscamera.engine.ElsMotionBlend.PREF_60, false));
        controller.setPlainPicture(sharpness() < ElsRenderer.SHARPNESS_MAX);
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

    /** After a crash, once: the report is only sent if the user shares it. */
    private void askAboutCrash() {
        if( !prefs.getBoolean(ElsDiagnostics.PREF_CRASHED, false) )
            return;
        prefs.edit().remove(ElsDiagnostics.PREF_CRASHED).apply();
        new android.app.AlertDialog.Builder(this).setTitle(R.string.cam_crashed).setMessage(R.string.cam_crashed_desc)
                .setPositiveButton(R.string.cam_crashed_show, (d, w) -> startActivity(new Intent(this, ElsDiagnosticsActivity.class)))
                .setNegativeButton(R.string.cam_not_now, null).show();
    }

    /** The size of motion photos' videos, or null if they are off. */
    private Dim motionSize(double ratio) {
        if( !prefs.getBoolean(Prefs.MOTION, false) )
            return null;
        return Sizes.preview(camera.previewSizes(), ratio, ElsPhoneCheck.isWeak(this) ? 720 : 1080);
    }

    private void switchMotion() {
        photoKind(Prefs.MOTION, !motionOn());
    }

    /** Motion, raw and night photos: one at a time. */
    private void photoKind(String key, boolean on) {
        if( busy() || camera == null )
            return;
        SharedPreferences.Editor e = prefs.edit();
        for(String k : new String[]{Prefs.MOTION, Prefs.RAW, Prefs.NIGHT}) {
            if( on )
                e.putBoolean(k, k.equals(key));
        }
        e.putBoolean(key, on).apply();
        ElsDiagnostics.event(key + " " + (on ? "on" : "off"));
        apply();
    }

    private boolean nightOn() {
        return prefs.getBoolean(Prefs.NIGHT, false) && camera != null && camera.canNight();
    }

    private boolean motionOn() {
        return prefs.getBoolean(Prefs.MOTION, false) && !nightOn() && !(camera != null && camera.raw && prefs.getBoolean(Prefs.RAW, false));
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
        watch();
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
    public void frameRate(int fps) {
        if( recorder != null || this.fps == fps )
            return;
        this.fps = fps;
        show();
    }

    @Override
    public void nightFailed() {
        say(getString(R.string.cam_night_failed));
    }

    @Override
    public void motionFailed() {
        say(getString(R.string.cam_motion_failed));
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
        message.setVisibility(View.GONE);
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
        if( nightOn() && com.elscamera.camera.PhotoSaver.nightBusy() ) {
            say(getString(R.string.cam_night_busy));
            return;
        }
        photoBusy = true;
        if( nightOn() )
            tell(getString(R.string.cam_hold_still));
        show();
        controller.takePhoto(names.photo(new Date()), pictureTurn());
    }

    /** Less often while filming: that comes first. */
    private void watch() {
        watcher.stop();
        watcher.start(recorder != null ? 400 : 100);
    }

    private int faster() {
        int f = prefs.getInt(Prefs.LAPSE, 30);
        for(int v : FASTER) {
            if( v == f )
                return f;
        }
        return 30;
    }

    private int pictureTurn() {
        return Turn.picture(camera.sensorTurn, device, camera.front);
    }

    private void startRecording() {
        if( !ready || videoSize == null )
            return;
        boolean sound = kind != LAPSE && may(Manifest.permission.RECORD_AUDIO);
        if( !sound && kind != LAPSE )
            say(getString(R.string.cam_no_sound));
        stopping = quiet = false;
        sharpPanel.setVisibility(View.GONE);
        ElsStabilizeMode mode = ElsStabilizeMode.get(ElsStabilizeMode.fromPref(prefs.getString(ElsStabilizeMode.PREF, ElsStabilizeMode.PREF_DEFAULT)));
        Plan plan = plan(mode);
        recorder = new VideoRecorder(this, names.video(new Date()), videoSize, fps, pictureTurn(), sound, plan,
                plan.way == Plan.Way.LIVE ? ElsPath.maker(getApplicationContext(), plan, camera, mode) : VideoPath.PLAIN, this);
        recorder.setCamera(controller);
        long every = kind == LAPSE ? faster() * 1000L / FPS : 0;
        recorder.setLapse(every);
        recorder.setLevel(kind != LAPSE && prefs.getBoolean(ElsRenderer.PREF_HORIZON, ElsRenderer.PREF_HORIZON_DEFAULT) ? camera : null);
        controller.setLapse(every);
        recorder.setLessWind(prefs.getBoolean(Prefs.WIND, false));
        recorder.setVoice(prefs.getBoolean(Prefs.VOICE, false));
        controller.setFaceSink((prefs.getBoolean(ElsFinisher.PREF_TALL, false) || ElsFinishService.wantsCopies(this)) && kind != LAPSE ? recorder : null);
        recorder.start();
        overlay.setKeep(true);
        if( plan.way == Plan.Way.LIVE && videoSize.pixels() >= prefs.getLong(ElsPhoneCheck.PREF_LIVE_SLOW_PIXELS, Long.MAX_VALUE) )
            say(getString(R.string.cam_live_slow));
        show();
    }

    private boolean elsOn() {
        return prefs.getBoolean(ElsRenderer.PREF_STABILIZE, ElsRenderer.PREF_STABILIZE_DEFAULT);
    }

    private int sharpness() {
        return ElsRenderer.sharpnessFromPrefs(prefs);
    }

    /** How a recording started now would be stabilized. */
    private Plan plan(ElsStabilizeMode mode) {
        double focal = camera.focal(zoom, videoSize.ratio());
        String gimbal = mode.id == ElsStabilizeMode.GIMBAL && elsOn() ? Plan.GIMBAL : "";
        if( kind == SLOW )
            return Plan.special(videoSize, elsOn(), focal, sharpness(), Plan.SLOW + gimbal);
        if( kind == LAPSE )
            return elsOn() ? Plan.special(videoSize, true, focal, sharpness(), Plan.LAPSE + Plan.GIMBAL) : new Plan(Plan.Way.OFF, videoSize, 1.0, focal, sharpness());
        if( !gimbal.isEmpty() )
            return Plan.special(videoSize, true, focal, sharpness(), gimbal);
        Plan.Phone phone = new Plan.Phone();
        phone.weak = ElsPhoneCheck.isWeak(this);
        phone.frameMemory = ElsFrameMemory.budget(this);
        phone.frames = Math.max(2, (int)Math.round(fps * mode.lookaheadSeconds)) + ElsFrameMemory.TRANSIT_SLOTS;
        phone.slowCapturePixels = prefs.getLong(ElsRenderer.PREF_SLOW_CAPTURE_PIXELS, Long.MAX_VALUE);
        return Plan.choose(elsOn(), ElsPhoneCheck.after(this, videoSize.pixels()), videoSize, camera.fullRateSizes(), phone, mode.cropZoom, mode.cropZoomSameSize,
                focal, sharpness());
    }

    private void switchEls() {
        if( busy() || !video )
            return;
        boolean on = !elsOn();
        prefs.edit().putBoolean(ElsRenderer.PREF_STABILIZE, on).apply();
        ElsDiagnostics.event("ELS " + (on ? "on" : "off"));
        if( on )
            ElsWarmUp.start();
        show();
    }

    private void switchSharpness() {
        if( recorder != null )
            return;
        sharpPanel.setVisibility(sharpPanel.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
        manualPanel.setVisibility(View.GONE);
        show();
    }

    private void switchManual() {
        manualPanel.setVisibility(manualPanel.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
        sharpPanel.setVisibility(View.GONE);
        show();
    }

    private void setSharpness(int level) {
        if( level != sharpness() )
            prefs.edit().putInt(ElsRenderer.PREF_SHARPNESS, level).apply();
        controller.setPlainPicture(level < ElsRenderer.SHARPNESS_MAX);
        showSharpness();
    }

    private void showSharpness() {
        int level = sharpness();
        String name = getString(level == 0 ? R.string.cam_sharp_none : level == 1 ? R.string.cam_sharp_soft : level == 2 ? R.string.cam_sharp_natural
                : level == 3 ? R.string.cam_sharp_very_soft : level >= ElsRenderer.SHARPNESS_MAX ? R.string.cam_sharp_max : R.string.cam_sharp_more);
        sharpText.setText(level + " \u00b7 " + (elsOn() || level >= ElsRenderer.SHARPNESS_MAX ? name : getString(R.string.cam_sharp_needs_els)));
    }

    /** The short speed test, once, before the first use of video. */
    private void checkPhone(final List<Dim> sizes) {
        if( phoneCheck != null )
            return;
        phoneCheck = new ElsPhoneCheckDialog(this, new ElsPhoneCheckDialog.Host() {
            private Dim best() {
                int[] b = ElsPhoneCheck.bestSize(MainActivity.this);
                return new Dim(b[0], b[1]);
            }

            @Override
            public String suggestion() {
                Dim b = best();
                return sizes.contains(b) && !b.equals(videoSize) ? Sizes.label(b, FPS) : null;
            }

            @Override
            public void useSuggestion() {
                prefs.edit().putString(Prefs.VIDEO_SIZE, best().toString()).apply();
            }

            @Override
            public void finished() {
                phoneCheck = null;
                ElsDiagnostics.event("phone check: " + ElsPhoneCheck.describe(MainActivity.this));
                apply();
            }
        });
        phoneCheck.setOnDismissListener(d -> {
            if( !resumed )
                phoneCheck = null; // cut off by leaving: again next time
        });
        phoneCheck.show();
    }

    /** Shows how far a video being finished is. */
    private final Runnable finishingTick = new Runnable() {
        private boolean was;

        @Override
        public void run() {
            handler.removeCallbacks(this);
            int percent = ElsFinishService.getPercent();
            boolean now = percent >= 0 && recorder == null;
            finishPanel.setVisibility(now ? View.VISIBLE : View.GONE);
            if( now ) {
                String text = percent + "%";
                if( !text.contentEquals(finishPercent.getText()) )
                    finishPercent.setText(text);
                int waiting = Math.max(1, ElsFinishService.getWaiting(MainActivity.this));
                String about = getResources().getQuantityString(R.plurals.cam_finishing_about, waiting, waiting);
                if( !about.contentEquals(finishAbout.getText()) )
                    finishAbout.setText(about);
                finishBar.setProgress(percent);
            }
            else if( was && percent < 0 && newestUri != null ) {
                newFile(Uri.parse(newestUri), newestType); // it looks a little different now
            }
            galleryFrame.setPercent(percent);
            was = percent >= 0;
            if( resumed )
                handler.postDelayed(this, 1000);
        }
    };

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
        controller.setFaceSink(null);
        overlay.setLoud(-1);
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
            controller.setFaceSink(null);
            overlay.setLoud(-1);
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
            overlay.setLoud(recorder.getLoud());
            handler.postDelayed(this, 100);
        }
    };

    // ---------------------------------------------------------------- the user's choices

    private boolean busy() {
        return recorder != null || photoBusy;
    }

    private void setMode(boolean on, int kind) {
        if( (on == video && kind == this.kind) || busy() )
            return;
        video = on;
        this.kind = kind;
        torch = false;
        prefs.edit().putBoolean(Prefs.VIDEO_MODE, on).apply();
        ElsDiagnostics.event("switch to " + (!on ? "photo" : kind == SLOW ? "slow motion" : kind == LAPSE ? "time-lapse" : "video"));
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
        if( kind == LAPSE ) {
            int i = 0;
            while( FASTER[i] != faster() )
                i++;
            prefs.edit().putInt(Prefs.LAPSE, FASTER[(i + 1) % FASTER.length]).apply();
            show();
            return;
        }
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
        photoKind(Prefs.RAW, nightOn() || !prefs.getBoolean(Prefs.RAW, false));
    }

    /** @param slower How many times slower than usual. */
    private void rideZoom(float z, int slower) {
        if( camera == null )
            return;
        zoom = Zoom.limit(z, camera.zoomMin, camera.zoomMax);
        controller.rideZoom(zoom, (long)prefs.getInt(Prefs.ZOOM_MS, Prefs.ZOOM_TIMES[1]) * slower, com.elscamera.camera.ZoomRide.Curve.read(prefs.getString(Prefs.ZOOM_CURVE, null)));
    }

    private void followZoom(float z) {
        if( camera == null )
            return;
        zoom = Zoom.limit(z, camera.zoomMin, camera.zoomMax);
        controller.followZoom(zoom);
    }

    @Override
    public void zoomed(float zoom) {
        if( camera == null )
            return;
        shownZoom = zoom;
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
        if( ElsMotionPhoto.whenShown(Uri.parse(newestUri), this::openGallery) ) {
            say(getString(R.string.els_motion_wait));
            return;
        }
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

    /** A copy for TikTok of the last video. */
    private boolean offerCopy() {
        if( recorder != null || newestUri == null || !MediaFiles.MP4.equals(newestType) )
            return false;
        final Uri uri = Uri.parse(newestUri);
        new android.app.AlertDialog.Builder(this).setTitle(R.string.cam_share_copy).setMessage(ElsFinishService.isQueued(this, newestUri) ? R.string.cam_share_wait : R.string.cam_share_ask)
                .setPositiveButton(android.R.string.ok, (d, w) -> {
                    if( !ElsFinishService.isQueued(this, uri.toString()) )
                        ElsFinishService.enqueueCopy(this, uri);
                }).setNegativeButton(android.R.string.cancel, null).show();
        return true;
    }

    /** Plays the last motion photo here: not every gallery can. */
    private boolean playMotion() {
        String[] last = ElsMotionPhoto.getLast(this);
        if( recorder != null || last == null || !last[0].equals(newestUri) )
            return false;
        try {
            new ElsMotionPlayer(this, Uri.parse(last[0]), Long.parseLong(last[1])).show();
        }
        catch(NumberFormatException e) {
            return false;
        }
        return true;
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

    /** A dark panel over the preview. */
    private LinearLayout box() {
        LinearLayout b = new LinearLayout(this);
        b.setOrientation(LinearLayout.VERTICAL);
        b.setPadding(px(16), px(12), px(16), px(10));
        b.setBackground(shape(0xa6000000, px(16)));
        b.setMinimumWidth(px(280));
        b.setClickable(true); // touches don't go through to the preview
        b.setVisibility(View.GONE);
        return b;
    }

    private TextView modeName(int name, boolean isVideo, int kind) {
        TextView v = text(13, Color.WHITE, true);
        v.setText(name);
        v.setLetterSpacing(0.06f);
        v.setPadding(px(12), 0, px(12), 0);
        v.setShadowLayer(px(3), 0, 0, 0x90000000);
        v.setOnClickListener(w -> setMode(isVideo, kind));
        return v;
    }

    private void build() {
        root = new CameraLayout(this);
        root.setBackgroundColor(Color.BLACK);
        preview = new SurfaceView(this);
        preview.getHolder().addCallback(surfaces);
        cover = new View(this);
        cover.setBackgroundColor(Color.BLACK);
        overlay = new PreviewOverlay(this, accent, touches);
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
        els = text(13, accent, true);
        els.setBackground(shape(0x26ffffff, px(18)));
        els.setPadding(px(16), 0, px(16), 0);
        els.setMinHeight(px(36));
        els.setOnClickListener(v -> switchEls());
        sharp = icon(R.drawable.ic_sharpness, R.string.cam_sharpness, 0x26ffffff, this::switchSharpness);
        LinearLayout right = new LinearLayout(this);
        byHand = icon(R.drawable.ic_manual, R.string.cam_by_hand, 0x26ffffff, this::switchManual);
        LinearLayout.LayoutParams first = new LinearLayout.LayoutParams(px(44), px(44));
        first.rightMargin = px(8);
        right.addView(byHand, first);
        right.addView(sharp, new LinearLayout.LayoutParams(px(44), px(44)));
        motionButton = icon(R.drawable.ic_motion, R.string.els_ui_motion_photo, 0x26ffffff, this::switchMotion);
        nightButton = icon(R.drawable.ic_night, R.string.cam_night_photo, 0x26ffffff, () -> photoKind(Prefs.NIGHT, !nightOn()));
        right.addView(nightButton, new LinearLayout.LayoutParams(first));
        right.addView(motionButton, new LinearLayout.LayoutParams(px(44), px(44)));
        LinearLayout.LayoutParams beside = new LinearLayout.LayoutParams(px(52), px(44));
        beside.leftMargin = px(8);
        right.addView(raw, beside);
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

        LinearLayout slider = box();
        LinearLayout top = new LinearLayout(this);
        TextView name = text(13, accent, true);
        name.setText(R.string.cam_sharpness);
        name.setGravity(Gravity.START);
        sharpText = text(12, 0xbfffffff, false);
        top.addView(name, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        top.addView(sharpText);
        sharpBar = new android.widget.SeekBar(this);
        sharpBar.setMax(ElsRenderer.SHARPNESS_MAX);
        sharpBar.setProgress(sharpness());
        sharpBar.setContentDescription(getString(R.string.cam_sharpness));
        sharpBar.setProgressTintList(android.content.res.ColorStateList.valueOf(accent));
        sharpBar.setThumbTintList(android.content.res.ColorStateList.valueOf(accent));
        sharpBar.setPadding(px(10), px(10), px(10), px(6));
        sharpBar.setOnSeekBarChangeListener(new android.widget.SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(android.widget.SeekBar bar, int level, boolean user) {
                if( user )
                    setSharpness(level);
            }

            @Override
            public void onStartTrackingTouch(android.widget.SeekBar bar) {
            }

            @Override
            public void onStopTrackingTouch(android.widget.SeekBar bar) {
                ElsDiagnostics.event("sharpness " + sharpness());
            }
        });
        slider.addView(top);
        slider.addView(sharpBar);
        LinearLayout ends = new LinearLayout(this);
        TextView none = text(11, 0x99ffffff, false), most = text(11, 0x99ffffff, false);
        none.setText(R.string.cam_sharp_least);
        none.setGravity(Gravity.START);
        most.setText(R.string.cam_sharp_most);
        ends.addView(none, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        ends.addView(most);
        slider.addView(ends);
        sharpPanel = slider;
        LinearLayout progress = box();
        LinearLayout finishTop = new LinearLayout(this);
        finishText = text(14, Color.WHITE, true);
        finishText.setText(R.string.els_finish_working);
        finishText.setGravity(Gravity.START);
        finishPercent = text(13, accent, true);
        finishPercent.setFontFeatureSettings("tnum");
        finishTop.addView(finishText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        finishTop.addView(finishPercent);
        finishAbout = text(12, 0xb8ffffff, false);
        finishAbout.setGravity(Gravity.START);
        finishBar = new android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        finishBar.setProgressTintList(android.content.res.ColorStateList.valueOf(accent));
        progress.addView(finishTop);
        progress.addView(finishBar);
        progress.addView(finishAbout);
        finishPanel = progress;

        ModeRow modes = new ModeRow(this);
        lapseName = modeName(R.string.cam_lapse, true, LAPSE);
        slowName = modeName(R.string.cam_slow, true, SLOW);
        videoName = modeName(R.string.cam_video, true, NORMAL);
        photoName = modeName(R.string.cam_photo, false, NORMAL);
        for(View v : new View[]{lapseName, slowName, videoName, photoName})
            modes.addView(v);
        manualPanel = new ManualPanel(this, accent, new ManualPanel.Host() {
            @Override
            public void changed(com.elscamera.camera.Manual m) {
                controller.setManual(m);
                byHand.setColorFilter(m.isAuto() ? Color.WHITE : accent);
            }

            @Override
            public long[] exposure() {
                return controller.getExposure();
            }
        });
        watcher = new PreviewWatcher(preview, overlay);

        gallery = new ImageView(this);
        gallery.setScaleType(ImageView.ScaleType.CENTER_CROP);
        GradientDrawable frame = shape(0xff3a3f46, px(12));
        gallery.setBackground(frame);
        galleryFrame = new GalleryFrame(px(12), px(1), accent);
        gallery.setForeground(galleryFrame);
        gallery.setOnLongClickListener(v -> playMotion() || offerCopy());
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
        panelButton.setBackground(shape(accent, px(23)));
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
        root.els = els;
        root.sharpness = sharpPanel;
        root.finishing = finishPanel;
        root.right = right;
        root.manual = manualPanel;
        root.modes = modes;
        root.gallery = gallery;
        root.shutter = shutter;
        root.flip = flip;
        root.label = label;
        root.zoom = zoomRow;
        root.panel = panel;
        for(View v : new View[]{preview, cover, overlay, message, flash, els, timer, right, modes, gallery, shutter, flip, label, zoomRow, finishPanel, sharpPanel, manualPanel, panel})
            root.addView(v);
    }

    private final PreviewOverlay.Host touches = new PreviewOverlay.Host() {
        @Override
        public void touched(float x, float y, boolean hold) {
            if( ready )
                controller.touch(x, y, Turn.preview(camera.sensorTurn, display, camera.front), hold);
            if( ready && recorder != null ) {
                float[] p = Turn.toSensor(x, y, Turn.preview(camera.sensorTurn, display, camera.front), camera.front);
                recorder.touch(p[0], p[1]);
            }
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
                followZoom(zoom * factor);
        }

        @Override
        public void swipe(int way) {
            // in the order of their names
            int now = !video ? 3 : kind == NORMAL ? 2 : kind == SLOW ? 1 : 0, next = Math.max(0, Math.min(3, now + way));
            setMode(next != 3, next == 0 ? LAPSE : next == 1 ? SLOW : NORMAL);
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
            b.setOnClickListener(v -> rideZoom(z, 1));
            b.setOnLongClickListener(v -> { // a long, slow one
                v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS);
                rideZoom(z, 3);
                return true;
            });
            zoomRow.addView(b, new LinearLayout.LayoutParams(px(40), px(40)));
        }
        showZoom();
        turnIcons(false);
    }

    private void showZoom() {
        List<Float> buttons = Zoom.buttons(camera.zoomMin, camera.zoomMax);
        int chosen = Zoom.chosen(buttons, shownZoom);
        for(int i = 0; i < zoomRow.getChildCount() && i < buttons.size(); i++) {
            TextView b = (TextView)zoomRow.getChildAt(i);
            String z = Zoom.label(i == chosen ? shownZoom : buttons.get(i));
            b.setText(i == chosen ? z : z.substring(0, z.length() - 1));
            b.setContentDescription(getString(R.string.cam_zoom, z));
            b.setTextColor(i == chosen ? accent : Color.WHITE);
            b.setBackground(i == chosen ? shape(0x24ffffff, px(20)) : null);
        }
    }

    /** Brings every part in line with what is going on. */
    private void show() {
        boolean filming = recorder != null, on = filming && !stopping;
        shutter.show(video, on);
        shutter.setEnabled(on || (ready && !photoBusy && !filming));
        shutter.setContentDescription(getString(!video ? R.string.cam_take : on ? R.string.cam_stop : R.string.cam_start));
        timer.setVisibility(on ? View.VISIBLE : View.INVISIBLE);
        els.setVisibility(video && !filming ? View.VISIBLE : View.INVISIBLE);
        boolean always = kind != NORMAL || ElsStabilizeMode.fromPref(prefs.getString(ElsStabilizeMode.PREF, ElsStabilizeMode.PREF_DEFAULT)) == ElsStabilizeMode.GIMBAL;
        String way = getString(!elsOn() ? R.string.cam_els_off : always || videoSize != null && ElsPhoneCheck.after(this, videoSize.pixels()) ? R.string.els_ui_when_after : R.string.els_ui_when_live);
        android.text.SpannableString words = new android.text.SpannableString(getString(R.string.cam_els) + "  " + way);
        words.setSpan(new android.text.style.ForegroundColorSpan(0xb3ffffff), getString(R.string.cam_els).length(), words.length(), 0);
        els.setText(words);
        els.setTextColor(elsOn() ? accent : 0xb3ffffff);
        sharp.setVisibility(!video ? View.GONE : filming ? View.INVISIBLE : View.VISIBLE);
        sharp.setColorFilter(sharpPanel.getVisibility() == View.VISIBLE ? accent : Color.WHITE);
        if( !video || filming )
            sharpPanel.setVisibility(View.GONE);
        showSharpness();
        if( !on )
            timer.setText(R.string.cam_zero);
        boolean hasFlash = camera != null && camera.flash;
        flash.setVisibility(hasFlash ? View.VISIBLE : View.INVISIBLE);
        int state = video ? (torch ? CameraController.FLASH_ON : CameraController.FLASH_OFF) : flashMode;
        flash.setImageResource(state == CameraController.FLASH_OFF ? R.drawable.ic_flash_off : state == CameraController.FLASH_AUTO ? R.drawable.ic_flash_auto : R.drawable.ic_flash_on);
        flash.setColorFilter(state == CameraController.FLASH_OFF ? Color.WHITE : accent);
        flash.setContentDescription(getString(R.string.cam_flash) + " " + getString(state == CameraController.FLASH_OFF ? R.string.cam_off
                : state == CameraController.FLASH_AUTO ? R.string.cam_auto : R.string.cam_on));
        boolean hasRaw = !video && camera != null && camera.raw, rawOn = prefs.getBoolean(Prefs.RAW, false);
        raw.setVisibility(hasRaw ? View.VISIBLE : View.GONE);
        motionButton.setVisibility(video ? View.GONE : View.VISIBLE);
        motionButton.setColorFilter(motionOn() ? accent : Color.WHITE);
        motionButton.setContentDescription(getString(R.string.els_ui_motion_photo) + " " + getString(motionOn() ? R.string.cam_on : R.string.cam_off));
        nightButton.setVisibility(!video && camera != null && camera.canNight() ? View.VISIBLE : View.GONE);
        nightButton.setColorFilter(nightOn() ? accent : Color.WHITE);
        nightButton.setContentDescription(getString(R.string.cam_night_photo) + " " + getString(nightOn() ? R.string.cam_on : R.string.cam_off));
        rawOn &= !nightOn();
        raw.setTextColor(rawOn ? accent : 0xb3ffffff);
        raw.setContentDescription(getString(R.string.cam_raw) + " " + getString(rawOn ? R.string.cam_on : R.string.cam_off));
        label.setVisibility(video && videoSize != null ? View.VISIBLE : View.GONE);
        if( videoSize != null )
            label.setText(kind == LAPSE ? faster() + "\u00d7 \u00b7 " + Sizes.label(videoSize, FPS) : kind == SLOW ? "\u00bd\u00d7 \u00b7 " + Sizes.label(videoSize, FPS) : Sizes.label(videoSize, fps));
        videoName.setTextColor(video && kind == NORMAL ? accent : 0xb3ffffff);
        slowName.setTextColor(video && kind == SLOW ? accent : 0xb3ffffff);
        lapseName.setTextColor(video && kind == LAPSE ? accent : 0xb3ffffff);
        byHand.setVisibility(ManualPanel.useful(camera) ? View.VISIBLE : View.GONE);
        byHand.setBackground(shape(manualPanel.getVisibility() == View.VISIBLE ? 0x59ffffff : 0x26ffffff, px(26)));
        byHand.setColorFilter(manualPanel.get().isAuto() ? Color.WHITE : accent);
        photoName.setTextColor(video ? 0xb3ffffff : accent);
        int others = filming ? View.INVISIBLE : View.VISIBLE;
        videoName.setVisibility(others);
        slowName.setVisibility(others);
        lapseName.setVisibility(others);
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
        views.add(sharp);
        views.add(motionButton);
        views.add(byHand);
        views.add(nightButton);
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
