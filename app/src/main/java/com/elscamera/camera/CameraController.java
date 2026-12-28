package com.elscamera.camera;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.hardware.camera2.params.MeteringRectangle;
import android.media.Image;
import android.media.ImageReader;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Range;
import android.view.Surface;

import com.elscamera.app.ElsDiagnostics;
import com.elscamera.engine.ElsFrameMeter;
import com.elscamera.engine.ElsMotionRecorder;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Runs the camera. Written from Android's Camera2 documentation.
 *
 *  Everything happens on one thread of its own; the public methods only hand work to it, and
 *  the listener is called on the main thread. What is wanted (configure()) and what there is
 *  (device, session) are kept apart: whenever something changes or fails, ensure() works towards
 *  what is wanted. The numbers `opened` and `configured` go up with every camera opened and every
 *  session made, so answers that come late from an earlier one are recognised and ignored.
 */
public class CameraController {
    /** What the camera should be doing. */
    public static final class Setup {
        final CameraInfo camera;
        final boolean video, raw;
        final Dim preview;
        /** The size of motion photos' videos, or null for normal photos. */
        final Dim motion;
        final int fps;

        /** How many pictures make a night photo, or 0 for normal photos. */
        final int night;

        public Setup(CameraInfo camera, boolean video, Dim preview, boolean raw, Dim motion, int night, int fps) {
            this.camera = camera;
            this.video = video;
            this.preview = preview;
            this.night = video || !camera.canNight() ? 0 : night;
            this.raw = raw && camera.raw && !video && this.night == 0;
            this.motion = video || this.raw || this.night > 0 ? null : motion; // not with raw: too many pictures at once
            this.fps = fps;
        }

        boolean same(Setup s) {
            return s != null && s.camera == camera && s.video == video && s.raw == raw && s.night == night && s.fps == fps && java.util.Objects.equals(motion, s.motion) && preview.equals(s.preview);
        }

        @Override
        public String toString() {
            return "camera " + camera.id + (video ? ", video" : ", photo") + ", preview " + preview + (raw ? ", raw" : "") + (motion != null ? ", motion " + motion : "") + (night > 0 ? ", night" : "");
        }
    }

    /** Called on the main thread. */
    public interface Listener {
        /** The preview is running. */
        void cameraReady();

        /** The camera stopped (another app took it, or it failed). It is tried again by itself
         *  until stop(). A recording should end now. */
        void cameraLost(String why);

        /** RAW can't be used with this camera after all. */
        void rawFailed();

        /** Nor night photos: normal ones are taken. */
        void nightFailed();

        /** Nor motion photos. */
        void motionFailed();

        /** Filming didn't start. @param refused The camera refused this size; the preview goes on. */
        void videoFailed(boolean refused);

        /** This is the moment of the photo. */
        void photoExposed();

        /** The next photo can be taken. @param problem Null if this one was taken. */
        void photoOver(String problem);

        void photoSaved(android.net.Uri uri, String type);

        void focused(boolean sharp);

        /** The zoom is here now; called for every step of a smooth zoom. */
        void zoomed(float zoom);

        /** Videos are now filmed at this many frames a second (fewer in the dark). */
        void frameRate(int fps);
    }

    public static final int FLASH_OFF = 0, FLASH_AUTO = 1, FLASH_ON = 2;
    /** When the shutter takes longer than this something is broken. */
    private static final long PHOTO_MS = 9000;
    private static final long FOCUS_MS = 3000;

    /** A RAW picture on its way to the storage. */
    static final class Raw {
        final CameraInfo camera;
        final String name;
        final int turn;
        final Image image;
        final TotalCaptureResult result;
        private final Reader reader;

        private Raw(Shot shot, Reader reader) {
            this.camera = shot.camera;
            this.name = shot.name;
            this.turn = shot.turn;
            this.image = shot.rawImage;
            this.result = shot.result;
            this.reader = reader;
        }

        void release() {
            image.close();
            reader.release();
        }
    }

    /** An ImageReader that is closed only once its pictures have been written. */
    private static final class Reader {
        final ImageReader reader;
        final Dim size;
        private int held;
        private boolean closing;

        Reader(Dim size, int format) {
            this(size, format, 2);
        }

        Reader(Dim size, int format, int most) {
            this.size = size;
            reader = ImageReader.newInstance(size.width, size.height, format, most);
        }

        synchronized int held() {
            return held;
        }

        synchronized void hold() {
            held++;
        }

        synchronized void release() {
            if( --held == 0 && closing )
                reader.close();
        }

        synchronized void close() {
            if( !closing && held == 0 )
                reader.close();
            closing = true;
        }
    }

    /** A photo being taken. */
    private static final class Shot {
        final CameraInfo camera;
        final String name;
        final int turn;
        final boolean raw;
        final long start = SystemClock.elapsedRealtime();
        final ShutterSteps steps;
        boolean triggered, measured, jpeg, shooting;
        Image rawImage;
        TotalCaptureResult result;
        ElsMotionRecorder.Clip clip;
        final ArrayList<NightMerge.Frame> pictures = new ArrayList<>(); // of a night photo
        int pictureCount;

        Shot(CameraInfo camera, String name, int turn, boolean raw, ShutterSteps steps) {
            this.camera = camera;
            this.name = name;
            this.turn = turn;
            this.raw = raw;
            this.steps = steps;
        }
    }

    private final Context app;
    private final CameraManager manager;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final HandlerThread thread = new HandlerThread("ElsCamera");
    private final Handler handler;
    private final ElsFrameMeter meter = new ElsFrameMeter();

    // everything below: camera thread only
    private Setup wanted;
    private CameraInfo lastCamera;
    private Surface previewSurface;
    private CameraDevice device;
    private CameraCaptureSession session;
    private int opened, configured;
    private boolean opening, configuring;
    private String openingId;
    private int tries;
    private boolean ready;
    private Reader jpegReader, rawReader;
    private final ArrayList<Reader> oldReaders = new ArrayList<>();
    private int smaller; // how often the photo size had to be made smaller
    private boolean rawBroken, motionBroken, nightBroken;
    private ElsMotionRecorder motion;
    private final ArrayList<ElsMotionRecorder> oldMotions = new ArrayList<>();
    private Surface videoTarget;
    private Runnable videoReleased;
    private Shot shot;
    private Runnable afterShot; // a change that came while a photo was being taken
    private CountDownLatch stopAfterShot;
    // light, focus, zoom
    private int flash = FLASH_OFF;
    private boolean torch, plainPicture;
    private volatile long readoutNs;
    private float zoom = 1.0f;
    private int exposure;
    private MeteringRectangle[] focusArea, lightArea; // where the user touched, or null
    private boolean lockWhenSharp, locked;
    private long focusingSince = -1;
    private Integer afState, aeState;
    private long triggerFrame = -1, triggerTime; // the frame a focus or flash request was in

    public CameraController(Context context, Listener listener) {
        app = context.getApplicationContext();
        manager = (CameraManager)app.getSystemService(Context.CAMERA_SERVICE);
        this.listener = listener;
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    // ---------------------------------------------------------------- from the main thread

    /** Runs the camera like this, on a surface that has the preview's size. */
    public void configure(final Setup setup, final Surface surface) {
        handler.post(() -> change(setup, surface));
    }

    private void change(final Setup setup, final Surface surface) {
        if( shot != null ) { // the photo first, with the camera as it is
            afterShot = () -> change(setup, surface);
            return;
        }
        if( setup.same(wanted) && surface == previewSurface && videoTarget == null && (session != null || opening || configuring) ) {
            // running or on its way already
            if( session != null ) {
                forgetTouch();
                repeat();
                if( ready )
                    main.post(listener::cameraReady);
            }
            return;
        }
        if( setup.camera != lastCamera ) {
            lastCamera = setup.camera;
            zoom = 1.0f;
            ride.jump(1.0f);
            smaller = 0;
            rawBroken = motionBroken = nightBroken = false;
            manual = Manual.AUTO; // the other camera has other values
            lowLight.reset();
            main.post(() -> listener.frameRate(setup.fps));
        }
        wanted = setup;
        previewSurface = surface;
        tries = 0;
        forgetTouch();
        ensure();
    }

    /** Takes the preview surface out of use, before it changes its size. The camera stays open. */
    public void suspend() {
        final CountDownLatch done = new CountDownLatch(1);
        handler.post(() -> {
            afterShot = null;
            wanted = null;
            dropSession();
            done.countDown();
        });
        await(done, 1000, "suspend");
    }

    /** Closes the camera and waits until that is done (a photo being taken is finished first). */
    public void stop() {
        final CountDownLatch done = new CountDownLatch(1);
        handler.post(() -> {
            afterShot = null;
            stopAfterShot = done;
            if( shot == null )
                stopNow();
            else
                handler.postDelayed(this::stopNow, 1800);
        });
        await(done, 3500, "stop");
    }

    private void stopNow() {
        CountDownLatch done = stopAfterShot;
        if( done == null )
            return;
        stopAfterShot = null;
        wanted = null;
        handler.removeCallbacks(retry);
        closeDevice("stopped");
        done.countDown();
    }

    private static void await(CountDownLatch done, long ms, String what) {
        try {
            if( !done.await(ms, TimeUnit.MILLISECONDS) )
                ElsDiagnostics.event("camera: " + what + " took over " + ms + " ms, not waiting any longer");
        }
        catch(InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** After stop(): this object can't be used again. */
    public void destroy() {
        handler.post(() -> {
            wanted = null;
            closeDevice("destroyed");
            thread.quitSafely();
        });
    }

    public void setFlash(final int mode) {
        handler.post(() -> {
            flash = mode;
            repeat();
        });
    }

    public void setTorch(final boolean on) {
        handler.post(() -> {
            torch = on;
            repeat();
        });
    }

    /** Asks the camera not to sharpen videos: ELS does that, more gently. */
    public void setPlainPicture(final boolean on) {
        handler.post(() -> {
            if( plainPicture == on )
                return;
            plainPicture = on;
            repeat();
        });
    }

    private volatile VideoRecorder faceSink;
    private boolean findFaces;

    /** Tells this recorder where faces are, from now on. Null for none. */
    public void setFaceSink(final VideoRecorder r) {
        faceSink = r;
        handler.post(() -> {
            findFaces = r != null;
            // with the next request
        });
    }

    private void lookForFaces(TotalCaptureResult result, Long time) {
        VideoRecorder r = faceSink;
        android.hardware.camera2.params.Face[] found = r != null ? result.get(CaptureResult.STATISTICS_FACES) : null;
        if( found == null || found.length == 0 || time == null || wanted == null )
            return;
        Rect best = null;
        for(android.hardware.camera2.params.Face f : found) {
            Rect b = f.getBounds();
            if( b != null && (best == null || b.width() * b.height() > best.width() * best.height()) )
                best = b;
        }
        CameraInfo c = wanted.camera;
        if( best == null || c.sensorWidth <= 0 )
            return;
        // Android gives places on the sensor, or on what the zoom leaves of it
        int[] crop = Zoom.crop(c.sensorWidth, c.sensorHeight, c.zoomRatio ? 1.0f : zoom), shown = Zoom.shown(crop, wanted.preview.ratio());
        float w = shown[2] - shown[0], h = shown[3] - shown[1];
        r.face(time, (best.exactCenterX() - shown[0]) / w, (best.exactCenterY() - shown[1]) / h, best.width() / w);
    }

    private volatile Manual manual = Manual.AUTO;
    private volatile long autoTimeNs;
    private volatile int autoIso;
    private long lapseMs, lapseNext;
    private int lapseShots;
    private long previewSince = -1;

    public void setManual(final Manual m) {
        manual = m;
        handler.post(this::repeat);
    }

    /** The exposure in use now: {ISO, nanoseconds}, or null. Any thread. */
    public long[] getExposure() {
        return autoIso > 0 && autoTimeNs > 0 ? new long[]{autoIso, autoTimeNs} : null;
    }

    /** From the next startVideo() on, films only a frame every so many milliseconds. 0: all. */
    public void setLapse(final long everyMs) {
        handler.post(() -> lapseMs = everyMs);
    }

    private final Runnable lapse = new Runnable() {
        @Override
        public void run() {
            handler.removeCallbacks(this);
            if( session == null || videoTarget == null || lapseMs <= 0 )
                return;
            try {
                CaptureRequest.Builder b = previewRequest();
                b.addTarget(videoTarget);
                session.capture(b.build(), null, handler);
            }
            catch(CameraAccessException | RuntimeException e) {
                ElsDiagnostics.error("time-lapse frame", e); // the next one may work
            }
            // the first few at once: encoders hold back some frames before they give any
            long now = SystemClock.uptimeMillis();
            lapseNext = ++lapseShots <= 4 ? now + 120 : Math.max(now, lapseNext + lapseMs);
            handler.postAtTime(this, lapseNext);
        }
    };

    private volatile Object[] light;
    private final LowLight lowLight = new LowLight();
    private boolean darkAllowed;

    /** Whether videos may be filmed with fewer frames a second in the dark. */
    public void setDarkAllowed(final boolean on) {
        handler.post(() -> {
            if( darkAllowed == on )
                return;
            darkAllowed = on;
            lowLight.reset();
            rateChanged();
        });
    }

    /** The range for filming in the dark if it is dark now, else null. */
    private int[] darkRange() {
        return darkAllowed && wanted != null && wanted.video && lowLight.isDark() ? Sizes.darkRange(wanted.camera.fpsRanges) : null;
    }

    private void rateChanged() {
        if( wanted == null || !wanted.video )
            return;
        int[] r = darkRange();
        final int fps = r != null ? r[1] : wanted.fps;
        main.post(() -> listener.frameRate(fps));
        repeat();
    }

    /** Only between recordings: a video keeps its frame rate. */
    private void watchLight(CaptureResult result) {
        if( manual.isExposed() || !darkAllowed || wanted == null || !wanted.video || videoTarget != null || Sizes.darkRange(wanted.camera.fpsRanges) == null )
            return;
        if( lowLight.add(result.get(CaptureResult.SENSOR_EXPOSURE_TIME), result.get(CaptureResult.SENSOR_SENSITIVITY),
                result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST), SystemClock.elapsedRealtime()) ) {
            ElsDiagnostics.event("the light: " + (lowLight.isDark() ? "dark" : "enough") + ", exposure " + result.get(CaptureResult.SENSOR_EXPOSURE_TIME) / 1000 + " us, iso "
                    + result.get(CaptureResult.SENSOR_SENSITIVITY) + ", boost " + result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST));
            rateChanged();
        }
    }

    /** For the log: how the camera exposes now, so a dark video can be explained. Any thread. */
    public String getLight() {
        Object[] l = light;
        if( l == null )
            return "?";
        return (l[0] != null ? (Long)l[0] / 1000 + " us" : "?") + " iso " + l[1] + " boost " + l[2] + " state " + l[3] + " ev " + l[4];
    }

    /** How long the sensor takes from the first to the last row, or 0. Any thread. */
    public long getReadoutNs() {
        return readoutNs;
    }

    private final ZoomRide ride = new ZoomRide(1.0f);
    private static final long ZOOM_MS = 33; // a step for every frame
    private final Runnable zoomTick = new Runnable() {
        @Override
        public void run() {
            handler.removeCallbacks(this);
            long now = SystemClock.uptimeMillis();
            zoom = ride.at(now);
            repeat();
            final float at = zoom;
            main.post(() -> listener.zoomed(at));
            if( ride.isMoving() && session != null )
                handler.postAtTime(this, now + ZOOM_MS);
        }
    };

    /** At once. */
    public void setZoom(final float zoom) {
        handler.post(() -> {
            ride.jump(zoom);
            zoomTick.run();
        });
    }

    /** Along a curve, see ZoomRide.ride(). */
    public void rideZoom(final float zoom, final long msForDouble, final ZoomRide.Curve curve) {
        handler.post(() -> {
            ride.ride(zoom, msForDouble, curve, SystemClock.uptimeMillis());
            zoomTick.run();
        });
    }

    /** Close behind the fingers. */
    public void followZoom(final float zoom) {
        handler.post(() -> {
            boolean moving = ride.isMoving();
            ride.follow(zoom, SystemClock.uptimeMillis());
            if( !moving )
                zoomTick.run();
        });
    }

    private volatile int newExposure;
    private final Runnable applyExposure = new Runnable() {
        @Override
        public void run() {
            exposure = newExposure;
            repeat();
        }
    };

    /** In the camera's steps (Zoom.exposure()). */
    public void setExposure(int steps) {
        newExposure = steps;
        handler.removeCallbacks(applyExposure);
        handler.post(applyExposure);
    }

    /** Focuses and measures the light at a point.
     *  @param x,y  On the preview, 0 to 1 from its top left as the user sees it.
     *  @param turn How the camera's picture is turned on the screen (Turn.preview()).
     *  @param lock Keep the exposure too, until clearTouch(). */
    public void touch(final float x, final float y, final int turn, final boolean lock) {
        handler.post(() -> {
            if( session == null || wanted == null || shot != null )
                return;
            CameraInfo c = wanted.camera;
            forgetTouch();
            if( c.sensorWidth <= 0 )
                return;
            float[] p = Turn.toSensor(x, y, turn, c.front);
            int[] crop = Zoom.crop(c.sensorWidth, c.sensorHeight, c.zoomRatio ? 1.0f : zoom);
            int[] shown = Zoom.shown(crop, wanted.preview.ratio());
            if( c.lightAreas > 0 )
                lightArea = area(Zoom.area(shown, p[0], p[1], 0.18f));
            lockWhenSharp = lock && c.lockExposure;
            if( c.canFocusOnTouch() && manual.focus == null ) {
                focusArea = area(Zoom.area(shown, p[0], p[1], 0.12f));
                repeat();
                trigger(CameraMetadata.CONTROL_AF_TRIGGER_CANCEL, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE);
                focusingSince = SystemClock.elapsedRealtime();
                trigger(CameraMetadata.CONTROL_AF_TRIGGER_START, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE);
            }
            else {
                locked = false;
                repeat();
                focusOver(true, "light only: the focus is set by hand, or this camera has none");
            }
            ElsDiagnostics.event(String.format(java.util.Locale.US, "touch at %.2f, %.2f: sensor %.2f, %.2f%s", x, y, p[0], p[1], lock ? ", lock" : ""));
        });
    }

    /** Back to focusing and measuring by itself. */
    public void clearTouch() {
        handler.post(() -> {
            if( focusArea == null && lightArea == null && exposure == 0 && !locked )
                return;
            boolean focus = focusArea != null;
            forgetTouch();
            if( shot == null && focus )
                trigger(CameraMetadata.CONTROL_AF_TRIGGER_CANCEL, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE);
            repeat();
        });
    }

    /** @param turn How the photo has to be turned to be upright (Turn.picture()). */
    public void takePhoto(final String name, final int turn) {
        handler.post(() -> {
            boolean busy = shot != null || (rawReader != null && rawReader.held() > 1);
            if( session == null || !ready || wanted == null || wanted.video || busy || jpegReader == null ) {
                String why = busy ? "still busy with the last one" : "the camera isn't ready";
                ElsDiagnostics.event("photo refused: " + why);
                if( shot == null )
                    main.post(() -> listener.photoOver(why));
                return;
            }
            CameraInfo c = wanted.camera;
            int afMode = c.focusMode(false, focusArea != null);
            boolean focus = afMode != CameraMetadata.CONTROL_AF_MODE_OFF && focusArea == null && manual.focus == null;
            boolean night = wanted.night > 0 && !nightBroken;
            boolean measures = !night && !manual.isExposed() && c.flash && c.measuresForFlash();
            shot = new Shot(c, name, turn, rawReader != null, new ShutterSteps(focus, measures && flash == FLASH_ON, measures && flash == FLASH_AUTO));
            ElsDiagnostics.event("photo " + name + ": turn " + turn + ", " + jpegReader.size + (shot.raw ? " and raw" : "")
                    + ", flash " + flash + ", zoom " + zoom + ", focus state " + afState + ", light state " + aeState);
            handler.postDelayed(photoTooLate, PHOTO_MS);
            step(shot.steps.start(afState, aeState, SystemClock.elapsedRealtime()));
        });
    }

    /** Films onto this surface too. videoFailed() is called if that can't be done. */
    public void startVideo(final Surface target) {
        handler.post(() -> {
            if( device == null || wanted == null ) {
                ElsDiagnostics.event("camera: can't film, it isn't open");
                main.post(() -> listener.videoFailed(false));
                return;
            }
            videoTarget = target;
            startSession();
        });
    }

    /** Stops filming. @param released Called (on any thread) once the camera doesn't use the
     *  surface any more: only then may it be released. */
    public void stopVideo(final Runnable released) {
        boolean posted = handler.post(() -> {
            if( videoTarget == null ) {
                released.run();
                return;
            }
            videoTarget = null;
            videoReleased = released;
            if( device == null || wanted == null )
                videoGone();
            else
                startSession();
        });
        if( !posted )
            released.run(); // destroyed already
    }

    /** Frames a second the camera delivers. Any thread. */
    public float getFps() {
        return meter.getFps();
    }

    public long getDropped() {
        return meter.getDroppedFrames();
    }

    // ---------------------------------------------------------------- opening and closing

    private final Runnable retry = new Runnable() {
        @Override
        public void run() {
            ensure();
        }
    };

    private void ensure() {
        handler.removeCallbacks(retry);
        if( wanted == null || previewSurface == null )
            return;
        if( device != null && device.getId().equals(wanted.camera.id) ) {
            startSession();
            return;
        }
        if( opening && wanted.camera.id.equals(openingId) )
            return; // goes on from there once it is open
        closeDevice("another is wanted");
        open(wanted.camera.id);
    }

    @SuppressLint("MissingPermission") // asked for before the camera is configured
    private void open(final String id) {
        final int mine = ++opened;
        opening = true;
        openingId = id;
        final long start = SystemClock.elapsedRealtime();
        ElsDiagnostics.event("opening " + wanted);
        try {
            manager.openCamera(id, new CameraDevice.StateCallback() {
                @Override
                public void onOpened(CameraDevice d) {
                    if( mine != opened ) {
                        ElsDiagnostics.event("camera " + id + " opened, not wanted any more");
                        d.close();
                        return;
                    }
                    ElsDiagnostics.event("camera " + id + " open after " + (SystemClock.elapsedRealtime() - start) + " ms");
                    opening = false;
                    device = d;
                    ensure();
                }

                @Override
                public void onDisconnected(CameraDevice d) {
                    d.close();
                    if( mine == opened )
                        lost("another app took camera " + id);
                }

                @Override
                public void onError(CameraDevice d, int error) {
                    d.close();
                    if( mine == opened )
                        lost("camera " + id + " error " + errorName(error));
                }
            }, handler);
        }
        catch(CameraAccessException | RuntimeException e) {
            ElsDiagnostics.error("opening camera " + id, e);
            lost("camera " + id + " can't be opened");
        }
    }

    private static String errorName(int error) {
        switch( error ) {
            case CameraDevice.StateCallback.ERROR_CAMERA_IN_USE: return "in use by another app";
            case CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE: return "too many cameras in use";
            case CameraDevice.StateCallback.ERROR_CAMERA_DISABLED: return "disabled by the phone";
            case CameraDevice.StateCallback.ERROR_CAMERA_DEVICE: return "the camera failed";
            case CameraDevice.StateCallback.ERROR_CAMERA_SERVICE: return "Android's camera service failed";
            default: return String.valueOf(error);
        }
    }

    private void lost(final String why) {
        closeDevice(why);
        if( stopAfterShot != null ) { // closing anyway
            stopNow();
            return;
        }
        long wait = Math.min(5000, 300L << Math.min(tries++, 5));
        ElsDiagnostics.event("CAMERA LOST: " + why + (wanted != null ? ", trying again in " + wait + " ms" : ""));
        if( wanted != null ) {
            handler.removeCallbacks(retry);
            handler.postDelayed(retry, wait);
        }
        main.post(() -> listener.cameraLost(why));
    }

    private void closeDevice(String why) {
        opened++; // a camera that is still opening is closed when it answers
        boolean had = device != null || opening;
        opening = configuring = false;
        photoFailed("the camera was closed", false);
        session = null;
        configured++;
        ready = false;
        if( device != null ) {
            long start = SystemClock.elapsedRealtime();
            try {
                device.close();
            }
            catch(RuntimeException e) {
                ElsDiagnostics.error("closing the camera", e);
            }
            ElsDiagnostics.event("camera closed (" + why + ") in " + (SystemClock.elapsedRealtime() - start) + " ms");
        }
        else if( had ) {
            ElsDiagnostics.event("camera not opened any more (" + why + ")");
        }
        device = null;
        videoTarget = null;
        videoGone();
        retireReaders();
        closeOldReaders();
    }

    private void videoGone() {
        Runnable r = videoReleased;
        videoReleased = null;
        if( r != null )
            r.run();
    }

    // ---------------------------------------------------------------- the session

    private void dropSession() {
        photoFailed("the camera is switching", false);
        CameraCaptureSession s = session;
        session = null;
        configured++;
        configuring = false;
        ready = false;
        if( s != null ) {
            try {
                s.stopRepeating();
            }
            catch(CameraAccessException | RuntimeException e) {
                // closed or replaced already
            }
            s.close();
        }
        if( videoTarget == null )
            videoGone();
    }

    private void retireReaders() {
        if( jpegReader != null )
            oldReaders.add(jpegReader);
        if( rawReader != null )
            oldReaders.add(rawReader);
        jpegReader = rawReader = null;
        if( motion != null )
            oldMotions.add(motion);
        motion = null;
    }

    private void closeOldReaders() {
        for(Reader r : oldReaders)
            r.close();
        oldReaders.clear();
        for(ElsMotionRecorder m : oldMotions)
            m.release();
        oldMotions.clear();
    }

    /** The photo size: the largest, or smaller ones if the phone refused that. */
    private Dim photoSize(CameraInfo c) {
        Dim d = Sizes.photo(c.photos);
        for(int i = 0; i < smaller && d != null; i++) {
            Dim s = Sizes.photoUpTo(c.photos, i == 0 ? 8500000 : 2100000);
            if( s != null )
                d = s;
        }
        return d;
    }

    @SuppressWarnings("deprecation") // the newer call needs Android 9 and does the same
    private void startSession() {
        final Setup setup = wanted;
        final CameraDevice d = device;
        if( setup == null || d == null || previewSurface == null )
            return;
        session = null; // the camera ends the old one itself when it gets a new one
        ready = false;
        afState = aeState = null;
        focusingSince = -1;
        triggerFrame = -1;
        final int mine = ++configured;
        configuring = true;
        final long start = SystemClock.elapsedRealtime();
        List<Surface> targets = new ArrayList<>();
        targets.add(previewSurface);
        final boolean film = videoTarget != null;
        try {
            retireReaders();
            if( film ) {
                targets.add(videoTarget);
            }
            else if( setup.night > 0 && !nightBroken ) {
                jpegReader = new Reader(setup.camera.nightSize, ImageFormat.YUV_420_888, 3);
                jpegReader.reader.setOnImageAvailableListener(this::onNight, handler);
                targets.add(jpegReader.reader.getSurface());
            }
            else if( !setup.video ) {
                Dim size = photoSize(setup.camera);
                jpegReader = new Reader(size, ImageFormat.JPEG);
                jpegReader.reader.setOnImageAvailableListener(this::onJpeg, handler);
                targets.add(jpegReader.reader.getSurface());
                if( setup.raw && !rawBroken ) {
                    rawReader = new Reader(setup.camera.rawSize, ImageFormat.RAW_SENSOR);
                    rawReader.reader.setOnImageAvailableListener(this::onRaw, handler);
                    targets.add(rawReader.reader.getSurface());
                }
                if( setup.motion != null && !motionBroken ) {
                    try {
                        motion = new ElsMotionRecorder(setup.motion.width, setup.motion.height);
                        targets.add(motion.getSurface());
                    }
                    catch(java.io.IOException | RuntimeException e) {
                        ElsDiagnostics.error("motion photos: no video encoder, normal photos instead", e);
                        motionBroken = true;
                    }
                }
            }
            final String what = setup + (film ? ", filming" : "") + (jpegReader != null ? ", photos " + jpegReader.size : "");
            d.createCaptureSession(targets, new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                    if( mine != configured ) {
                        s.close(); // not wanted any more
                        return;
                    }
                    session = s;
                    configuring = false;
                    ElsDiagnostics.event("session after " + (SystemClock.elapsedRealtime() - start) + " ms: " + what);
                    closeOldReaders();
                    if( !film )
                        videoGone();
                    meter.reset();
                    repeat();
                    lapseShots = 0;
                    if( film && lapseMs > 0 )
                        lapse.run();
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession s) {
                    if( mine == configured )
                        sessionFailed(what, film, null);
                }
            }, handler);
        }
        catch(CameraAccessException | IllegalStateException e) {
            ElsDiagnostics.error("making a session", e);
            lost("the camera stopped answering");
        }
        catch(RuntimeException e) {
            sessionFailed(setup.toString(), film, e);
        }
    }

    /** Goes on with less: without filming, without RAW, or with smaller photos. */
    private void sessionFailed(String what, boolean film, RuntimeException e) {
        ElsDiagnostics.error("SESSION REFUSED: " + what, e);
        configuring = false;
        if( film ) {
            videoTarget = null;
            main.post(() -> listener.videoFailed(true));
            startSession();
        }
        else if( wanted.night > 0 && !nightBroken ) {
            nightBroken = true;
            main.post(listener::nightFailed);
            startSession();
        }
        else if( motion != null ) {
            motionBroken = true;
            main.post(listener::motionFailed);
            startSession();
        }
        else if( rawReader != null ) {
            rawBroken = true;
            main.post(listener::rawFailed);
            startSession();
        }
        else if( jpegReader != null && smaller < 2 ) {
            smaller++;
            startSession();
        }
        else {
            lost("the camera refused the preview");
        }
    }

    // ---------------------------------------------------------------- requests

    private CaptureRequest.Builder request(int template) throws CameraAccessException {
        CaptureRequest.Builder b = device.createCaptureRequest(template);
        CameraInfo c = wanted.camera;
        boolean still = template == CameraDevice.TEMPLATE_STILL_CAPTURE;
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO);
        int ae = CameraMetadata.CONTROL_AE_MODE_ON;
        if( c.flash && !wanted.video && flash == FLASH_AUTO )
            ae = CameraMetadata.CONTROL_AE_MODE_ON_AUTO_FLASH;
        else if( c.flash && !wanted.video && flash == FLASH_ON )
            ae = CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH;
        b.set(CaptureRequest.CONTROL_AE_MODE, ae);
        if( ae == CameraMetadata.CONTROL_AE_MODE_ON )
            b.set(CaptureRequest.FLASH_MODE, c.flash && wanted.video && torch ? CameraMetadata.FLASH_MODE_TORCH : CameraMetadata.FLASH_MODE_OFF);
        b.set(CaptureRequest.CONTROL_AF_MODE, c.focusMode(wanted.video, focusArea != null));
        if( focusArea != null )
            b.set(CaptureRequest.CONTROL_AF_REGIONS, focusArea);
        if( lightArea != null )
            b.set(CaptureRequest.CONTROL_AE_REGIONS, lightArea);
        if( exposure != 0 )
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, Math.max(c.evMin, Math.min(c.evMax, exposure)));
        if( locked )
            b.set(CaptureRequest.CONTROL_AE_LOCK, true);
        int[] fps = Sizes.fpsRange(c.fpsRanges, wanted.fps, wanted.video);
        int[] dark = darkRange();
        if( dark != null )
            fps = dark;
        if( fps != null && !still )
            b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(fps[0], fps[1]));
        if( wanted.video && c.canTurnOffStabilization() )
            b.set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF); // ELS does that
        // A lens that moves against the shake is left to do so, in photos and videos: it also takes
        // away blur, which nothing can afterwards. ELS measures the picture as it comes out, so
        // it only corrects what the lens has left. Only the phone's own electronic stabilization
        // (above) would work against ELS.
        if( c.steadyLens )
            b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON);
        if( wanted.video && plainPicture && c.canTurnOffSharpening() )
            b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF);
        if( findFaces && c.faceMode )
            b.set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE);
        byHand(b, c, still);
        float z = Zoom.limit(zoom, c.zoomMin, c.zoomMax);
        if( c.zoomRatio && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R ) {
            b.set(CaptureRequest.CONTROL_ZOOM_RATIO, z);
        }
        else if( c.sensorWidth > 0 ) {
            int[] r = Zoom.crop(c.sensorWidth, c.sensorHeight, z);
            b.set(CaptureRequest.SCALER_CROP_REGION, new Rect(r[0], r[1], r[2], r[3]));
        }
        return b;
    }

    /** What the user has set. */
    private void byHand(CaptureRequest.Builder b, CameraInfo c, boolean still) {
        Manual m = manual;
        if( m.isExposed() && c.canExpose ) {
            long frame = 1000000000L / Math.max(1, wanted.fps), time = Math.max(c.timeMin, Math.min(c.timeMax, m.exposureNs));
            if( wanted.video )
                time = Math.min(time, frame); // or the video would have fewer frames
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF);
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, time);
            b.set(CaptureRequest.SENSOR_SENSITIVITY, Math.max(c.isoMin, Math.min(c.isoMax, m.iso)));
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, Math.max(frame, time));
            if( still )
                b.set(CaptureRequest.FLASH_MODE, c.flash && flash == FLASH_ON ? CameraMetadata.FLASH_MODE_SINGLE : CameraMetadata.FLASH_MODE_OFF);
        }
        if( m.focus != null && c.canFocus ) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF);
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, Math.max(0.0f, Math.min(c.nearest, m.focus)));
        }
        if( m.white != 0 )
            b.set(CaptureRequest.CONTROL_AWB_MODE, m.white);
    }

    private CaptureRequest.Builder previewRequest() throws CameraAccessException {
        CaptureRequest.Builder b = request(wanted.video ? CameraDevice.TEMPLATE_RECORD : CameraDevice.TEMPLATE_PREVIEW);
        b.addTarget(previewSurface);
        if( videoTarget != null && lapseMs <= 0 )
            b.addTarget(videoTarget);
        if( motion != null )
            b.addTarget(motion.getSurface());
        return b;
    }

    private void repeat() {
        if( session == null || device == null || wanted == null )
            return;
        try {
            session.setRepeatingRequest(previewRequest().build(), results, handler);
        }
        catch(CameraAccessException | RuntimeException e) {
            // if the camera is gone its own callback says so
            ElsDiagnostics.error("preview request", e);
            if( !ready )
                lost("the preview didn't start");
        }
    }

    /** One frame that starts or cancels focusing, or lets the flash measure. */
    private void trigger(int af, int measure) {
        triggerFrame = Long.MAX_VALUE;
        triggerTime = SystemClock.elapsedRealtime();
        if( af == CameraMetadata.CONTROL_AF_TRIGGER_CANCEL )
            afState = null; // "locked" doesn't count any more
        if( session == null )
            return;
        try {
            CaptureRequest.Builder b = previewRequest();
            if( af != CameraMetadata.CONTROL_AF_TRIGGER_IDLE )
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, af);
            if( measure != CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE )
                b.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, measure);
            final Object tag = new Object();
            triggerTag = tag;
            b.setTag(tag);
            session.capture(b.build(), results, handler);
        }
        catch(CameraAccessException | RuntimeException e) {
            ElsDiagnostics.error("focus or flash request", e);
        }
    }

    private Object triggerTag;

    private static MeteringRectangle[] area(int[] r) {
        return new MeteringRectangle[]{new MeteringRectangle(r[0], r[1], r[2] - r[0], r[3] - r[1], MeteringRectangle.METERING_WEIGHT_MAX - 1)};
    }

    private void forgetTouch() {
        focusArea = lightArea = null;
        lockWhenSharp = locked = false;
        focusingSince = -1;
        exposure = newExposure = 0;
        handler.removeCallbacks(applyExposure);
        handler.removeCallbacks(lockNow);
    }

    /** The results of the preview's frames. */
    private final CameraCaptureSession.CaptureCallback results = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest request, TotalCaptureResult result) {
            if( s != session )
                return;
            afState = result.get(CaptureResult.CONTROL_AF_STATE);
            aeState = result.get(CaptureResult.CONTROL_AE_STATE);
            Long time = result.get(CaptureResult.SENSOR_TIMESTAMP);
            if( time != null )
                meter.onFrame(time, -1);
            if( result.getFrameNumber() % 10 == 0 || light == null )
                light = new Object[]{result.get(CaptureResult.SENSOR_EXPOSURE_TIME), result.get(CaptureResult.SENSOR_SENSITIVITY),
                        result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST), aeState, exposure};
            Long exposed = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
            Integer iso = result.get(CaptureResult.SENSOR_SENSITIVITY);
            autoTimeNs = exposed != null ? exposed : 0;
            autoIso = iso != null ? iso : 0;
            if( previewSince > 0 && SystemClock.elapsedRealtime() - previewSince > 1500 ) {
                previewSince = -1;
                ElsDiagnostics.event("light in the preview: " + getLight());
            }
            if( videoTarget != null )
                lookForFaces(result, time);
            watchLight(result);
            Long readout = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW);
            readoutNs = readout != null ? readout : 0;
            if( !ready ) {
                ready = true;
                tries = 0;
                previewSince = SystemClock.elapsedRealtime();
                Integer lens = result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE);
                ElsDiagnostics.event("preview is running" + (wanted.camera.steadyLens ? ", moving lens (OIS) " + (lens == null ? "not reported" : lens == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON ? "on" : "off") : "")
                        + (readoutNs > 0 ? String.format(java.util.Locale.US, ", readout %.1f ms", readoutNs / 1.0e6) : ", readout not reported"));
                main.post(listener::cameraReady);
            }
            if( request.getTag() != null && request.getTag() == triggerTag )
                triggerFrame = result.getFrameNumber();
            long now = SystemClock.elapsedRealtime();
            // states from before the request say nothing about it (if its answer got lost, go on)
            if( triggerFrame >= 0 && result.getFrameNumber() < triggerFrame && now - triggerTime < 1500 )
                return;
            if( shot != null && !shot.shooting )
                step(shot.steps.next(afState, aeState, now));
            if( focusingSince >= 0 ) {
                boolean sharp = afState != null && afState == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED;
                if( sharp || afState == null || afState == CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED )
                    focusOver(sharp, sharp ? "sharp" : "not sharp");
                else if( now - focusingSince > FOCUS_MS )
                    focusOver(false, "no answer, state " + afState);
            }
        }
    };

    private final Runnable lockNow = new Runnable() {
        @Override
        public void run() {
            if( !lockWhenSharp )
                return;
            lockWhenSharp = false;
            locked = true;
            repeat();
        }
    };

    private void focusOver(final boolean sharp, String how) {
        if( focusingSince >= 0 )
            how += " after " + (SystemClock.elapsedRealtime() - focusingSince) + " ms";
        focusingSince = -1;
        ElsDiagnostics.event("focus: " + how + (lockWhenSharp ? ", locked" : ""));
        if( lockWhenSharp )
            handler.postDelayed(lockNow, 700); // the light has to settle too
        main.post(() -> listener.focused(sharp));
    }

    // ---------------------------------------------------------------- photos

    private void step(ShutterSteps.Step step) {
        switch( step ) {
            case FOCUS:
                shot.triggered = true;
                trigger(CameraMetadata.CONTROL_AF_TRIGGER_START, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE);
                break;
            case METER:
                shot.measured = true;
                trigger(CameraMetadata.CONTROL_AF_TRIGGER_IDLE, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START);
                break;
            case SHOOT:
                shoot();
                break;
            default:
                break;
        }
    }

    /** Several pictures as fast as the camera can, each with more light than the preview has. */
    private void shootNight() {
        final Shot mine = shot;
        mine.shooting = true;
        mine.pictureCount = wanted.night;
        try {
            CaptureRequest.Builder b = request(CameraDevice.TEMPLATE_STILL_CAPTURE);
            b.addTarget(jpegReader.reader.getSurface());
            b.set(CaptureRequest.FLASH_MODE, CameraMetadata.FLASH_MODE_OFF);
            CameraInfo c = wanted.camera;
            if( !manual.isExposed() && c.canExpose && autoTimeNs > 0 && autoIso > 0 ) {
                long[] e = NightLight.exposure(autoTimeNs, autoIso, c.timeMin, c.timeMax, c.isoMin, c.isoMax);
                b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF);
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, e[0]);
                b.set(CaptureRequest.SENSOR_SENSITIVITY, (int)e[1]);
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, e[0]);
                ElsDiagnostics.event("night photo: " + autoTimeNs / 1000 + " us iso " + autoIso + " in the preview, " + e[0] / 1000 + " us iso " + e[1] + " for the photo");
            }
            else {
                b.set(CaptureRequest.CONTROL_AE_MODE, manual.isExposed() ? CameraMetadata.CONTROL_AE_MODE_OFF : CameraMetadata.CONTROL_AE_MODE_ON);
            }
            ArrayList<CaptureRequest> list = new ArrayList<>();
            for(int i = 0; i < mine.pictureCount; i++)
                list.add(b.build());
            session.captureBurst(list, new CameraCaptureSession.CaptureCallback() {
                private boolean begun;

                @Override
                public void onCaptureStarted(CameraCaptureSession s, CaptureRequest request, long timestamp, long frame) {
                    if( !begun )
                        main.post(listener::photoExposed);
                    begun = true;
                }

                @Override
                public void onCaptureSequenceCompleted(CameraCaptureSession s, int id, long frame) {
                    // the last pictures may still be on their way; some may have failed
                    handler.postDelayed(() -> nightOver(mine), 1500);
                }

                @Override
                public void onCaptureSequenceAborted(CameraCaptureSession s, int id) {
                    handler.post(() -> nightOver(mine));
                }
            }, handler);
        }
        catch(CameraAccessException | RuntimeException e) {
            ElsDiagnostics.error("night photo request", e);
            photoFailed("the camera refused", true);
        }
    }

    private void onNight(ImageReader r) {
        NightMerge.Frame f = null;
        try( Image image = r.acquireNextImage() ) {
            if( image == null )
                return;
            if( shot != null && shot.shooting && jpegReader != null && r == jpegReader.reader && shot.pictures.size() < shot.pictureCount )
                f = NightLight.copy(image);
        }
        catch(RuntimeException | OutOfMemoryError e) {
            ElsDiagnostics.error("reading a night picture", e);
            if( shot != null )
                shot.pictureCount = Math.max(1, shot.pictures.size()); // with those there are
        }
        if( shot == null )
            return;
        if( f != null )
            shot.pictures.add(f);
        if( shot.pictures.size() >= shot.pictureCount )
            nightOver(shot);
    }

    private void nightOver(Shot s) {
        if( s != shot || jpegReader == null )
            return;
        if( s.pictures.isEmpty() ) {
            photoFailed("no pictures came", true);
            return;
        }
        s.jpeg = true;
        ElsDiagnostics.event("night photo: " + s.pictures.size() + " of " + wanted.night + " pictures after " + (SystemClock.elapsedRealtime() - s.start) + " ms");
        PhotoSaver.night(app, s.name, jpegReader.size, new ArrayList<>(s.pictures), Turn.exif(s.turn), listener::photoSaved);
        s.pictures.clear();
        photoOver(null, true);
    }

    private void shoot() {
        if( wanted.night > 0 && !nightBroken ) {
            shootNight();
            return;
        }
        final Shot mine = shot;
        mine.shooting = true;
        try {
            CaptureRequest.Builder b = request(CameraDevice.TEMPLATE_STILL_CAPTURE);
            b.addTarget(jpegReader.reader.getSurface());
            if( mine.raw )
                b.addTarget(rawReader.reader.getSurface());
            b.set(CaptureRequest.JPEG_ORIENTATION, mine.turn);
            b.set(CaptureRequest.JPEG_QUALITY, (byte)96);
            session.capture(b.build(), new CameraCaptureSession.CaptureCallback() {
                @Override
                public void onCaptureStarted(CameraCaptureSession s, CaptureRequest request, long timestamp, long frame) {
                    if( shot == mine && motion != null )
                        mine.clip = motion.startClip(mine.turn);
                    main.post(listener::photoExposed);
                }

                @Override
                public void onCaptureCompleted(CameraCaptureSession s, CaptureRequest request, TotalCaptureResult result) {
                    Long exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME);
                    ElsDiagnostics.event("photo exposed after " + (SystemClock.elapsedRealtime() - mine.start) + " ms: "
                            + (exposure != null ? exposure / 1000 + " us" : "exposure not known") + ", iso " + result.get(CaptureResult.SENSOR_SENSITIVITY)
                            + ", flash state " + result.get(CaptureResult.FLASH_STATE) + ", focus state " + result.get(CaptureResult.CONTROL_AF_STATE));
                    if( shot != mine )
                        return;
                    mine.result = result;
                    checkPhoto();
                }

                @Override
                public void onCaptureFailed(CameraCaptureSession s, CaptureRequest request, CaptureFailure failure) {
                    if( shot == mine )
                        photoFailed("the camera failed (reason " + failure.getReason() + ")", true);
                }
            }, handler);
        }
        catch(CameraAccessException | RuntimeException e) {
            ElsDiagnostics.error("photo request", e);
            photoFailed("the camera refused", true);
        }
    }

    private void onJpeg(ImageReader r) {
        byte[] data = null;
        try( Image image = r.acquireNextImage() ) {
            if( image == null )
                return;
            ByteBuffer b = image.getPlanes()[0].getBuffer();
            data = new byte[b.remaining()];
            b.get(data);
        }
        catch(RuntimeException | OutOfMemoryError e) {
            ElsDiagnostics.error("reading the photo", e);
        }
        if( shot == null || jpegReader == null || r != jpegReader.reader ) {
            ElsDiagnostics.event("a photo came too late");
            if( data != null ) // still a photo the user wanted
                PhotoSaver.jpeg(app, "IMG_late_" + System.currentTimeMillis(), data, null, listener::photoSaved);
            return;
        }
        if( data == null || data.length == 0 ) {
            photoFailed("the photo couldn't be read", true);
            return;
        }
        shot.jpeg = true;
        PhotoSaver.jpeg(app, shot.name, data, shot.clip, listener::photoSaved);
        checkPhoto();
    }

    private void onRaw(ImageReader r) {
        Image image = null;
        try {
            image = r.acquireNextImage();
        }
        catch(RuntimeException e) {
            ElsDiagnostics.error("reading the raw photo", e);
        }
        if( image == null )
            return;
        if( shot == null || !shot.raw || shot.rawImage != null || rawReader == null || r != rawReader.reader ) {
            image.close();
            return;
        }
        shot.rawImage = image;
        checkPhoto();
    }

    private void checkPhoto() {
        Shot s = shot;
        if( !s.jpeg || s.result == null || (s.raw && s.rawImage == null) )
            return;
        if( s.raw ) {
            rawReader.hold();
            Raw raw = new Raw(s, rawReader);
            s.rawImage = null;
            Long time = s.result.get(CaptureResult.SENSOR_TIMESTAMP);
            if( time == null || time != raw.image.getTimestamp() )
                ElsDiagnostics.event("raw photo and its data don't have the same time: " + raw.image.getTimestamp() + ", " + time);
            PhotoSaver.raw(app, raw, listener::photoSaved);
        }
        ElsDiagnostics.event("photo done after " + (SystemClock.elapsedRealtime() - s.start) + " ms");
        photoOver(null, true);
    }

    private final Runnable photoTooLate = new Runnable() {
        @Override
        public void run() {
            Shot s = shot;
            if( s != null )
                photoFailed("no answer from the camera (jpeg " + s.jpeg + ", raw " + (s.rawImage != null) + ", data " + (s.result != null) + ")", true);
        }
    };

    private void photoFailed(String why, boolean goOn) {
        if( shot == null )
            return;
        ElsDiagnostics.event("PHOTO FAILED: " + shot.name + ": " + why);
        photoOver(shot.jpeg ? null : why, goOn); // without its raw file it is still a photo
    }

    private void photoOver(final String problem, boolean goOn) {
        Shot s = shot;
        shot = null;
        handler.removeCallbacks(photoTooLate);
        if( s.rawImage != null )
            s.rawImage.close();
        main.post(() -> listener.photoOver(problem));
        Runnable next = afterShot;
        afterShot = null;
        if( next != null )
            handler.post(next);
        if( !goOn )
            return;
        if( stopAfterShot != null ) {
            handler.post(this::stopNow);
            return;
        }
        // after a flash measurement without its photo the camera keeps the light locked
        int unlock = s.measured && !s.jpeg ? CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_CANCEL : CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE;
        boolean refocus = s.triggered && focusArea == null;
        if( refocus || unlock != CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE )
            trigger(refocus ? CameraMetadata.CONTROL_AF_TRIGGER_CANCEL : CameraMetadata.CONTROL_AF_TRIGGER_IDLE, unlock);
        repeat();
    }
}
