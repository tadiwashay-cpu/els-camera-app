package com.elscamera.camera;

import android.content.Context;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;
import android.view.Surface;

import com.elscamera.app.ElsDiagnostics;
import com.elscamera.engine.ElsFrameMemory;
import com.elscamera.engine.ElsGravity;
import com.elscamera.engine.ElsPhoneCheck;
import com.elscamera.engine.ElsRenderer;
import com.elscamera.engine.ElsStabilizeMode;

/** Live ELS: ElsRenderer between the camera and the encoder. What a recording teaches about the
 *  phone (too slow for a size, or only with lighter work) is kept for the next ones. */
@SuppressWarnings("deprecation") // PreferenceManager: the replacement is a library
public final class ElsPath implements VideoPath {
    /** Learned: live recordings from this many camera pixels on should start with lighter work. */
    private static final String PREF_LIGHTER_PIXELS = "els_start_lighter_pixels";

    private final ElsRenderer renderer;
    private final SharedPreferences prefs;
    private final Plan plan;
    private final Dim size;
    private final boolean lock;

    /** @param camera For its position; the renderer needs to know which way gravity pulls. */
    public static Maker maker(final Context app, final Plan plan, final CameraInfo camera, final ElsStabilizeMode mode) {
        return (encoder, size, fps) -> new ElsPath(app, plan, camera, mode, encoder, size, fps);
    }

    private ElsPath(Context app, Plan plan, CameraInfo camera, ElsStabilizeMode mode, Surface encoder, Dim size, int fps) {
        this.plan = plan;
        this.size = size;
        prefs = PreferenceManager.getDefaultSharedPreferences(app);
        lock = mode.id == ElsStabilizeMode.LOCK;
        long start = System.nanoTime();
        ElsRenderer.configureFrameMemory(app);
        boolean phoneSharpens = plan.sharpness >= ElsRenderer.SHARPNESS_MAX;
        float[] params = ElsRenderer.readParams(prefs, phoneSharpens ? ElsRenderer.MODE_OFF : ElsRenderer.MODE_DESHARPEN);
        if( !phoneSharpens )
            ElsRenderer.applySharpness(params, plan.sharpness, camera.canTurnOffSharpening());
        if( prefs.getBoolean(ElsRenderer.PREF_FLAT, false) )
            ElsRenderer.applyFlat(params);
        renderer = new ElsRenderer(encoder, params);
        boolean ok = false;
        try {
            if( !plan.capture.equals(size) )
                renderer.setInputSize(plan.capture.width, plan.capture.height);
            renderer.setExpectedFps(fps);
            if( plan.capture.pixels() >= prefs.getLong(PREF_LIGHTER_PIXELS, Long.MAX_VALUE) )
                renderer.startLighter();
            renderer.setBrightenDark(prefs.getBoolean(ElsRenderer.PREF_NIGHT, true));
            renderer.setGuardListener(this::learn);
            ElsGravity gravity = null;
            if( prefs.getBoolean(ElsRenderer.PREF_HORIZON, ElsRenderer.PREF_HORIZON_DEFAULT) ) {
                gravity = new ElsGravity(app, camera.sensorTurn, camera.front);
                if( !gravity.start() )
                    gravity = null; // no accelerometer
            }
            ok = renderer.startStabilization(plan.focal, plan.crop, fps, prefs.getBoolean(ElsRenderer.PREF_ROLLING_SHUTTER, ElsRenderer.PREF_ROLLING_SHUTTER_DEFAULT), gravity, mode);
            if( !ok )
                throw new RuntimeException("the stabilization didn't start");
            prefs.edit().putLong(ElsFrameMemory.LAST_NEED_PREF, renderer.getFrameMemoryWanted()).apply();
        }
        finally {
            if( !ok )
                renderer.release();
        }
        ElsDiagnostics.event("ELS live, " + mode.name() + ", ready in " + (System.nanoTime() - start) / 1000000 + " ms: " + renderer.getStoredFrames()
                + " stored frames (" + (renderer.getFrameMemoryUsed() >> 20) + " MB), looks " + renderer.getLookaheadFrames() + " ahead");
    }

    @Override
    public Surface input() {
        return renderer.getInputSurface();
    }

    @Override
    public void eachSecond(long readoutNs, int heat, float cameraFps) {
        renderer.setCameraFps(cameraFps);
        if( readoutNs > 0 )
            renderer.setReadoutSkew(readoutNs);
        if( heat >= 0 )
            renderer.setThermalStatus(heat);
    }

    @Override
    public void touch(float u, float v) {
        if( lock )
            renderer.lockTarget(u, v);
    }

    @Override
    public void end() {
        renderer.flush();
    }

    @Override
    public void release() {
        learn();
        renderer.release();
    }

    /** At once when the renderer finds something out: the app may not get to the end. */
    private void learn() {
        SharedPreferences.Editor e = prefs.edit();
        if( renderer.neededLighter() )
            lower(e, PREF_LIGHTER_PIXELS, plan.capture.pixels());
        if( renderer.captureTooSlow() )
            lower(e, ElsRenderer.PREF_SLOW_CAPTURE_PIXELS, plan.capture.pixels());
        if( renderer.recordingSizeTooBig() )
            lower(e, ElsPhoneCheck.PREF_LIVE_SLOW_PIXELS, size.pixels());
        e.apply();
    }

    private void lower(SharedPreferences.Editor e, String key, long pixels) {
        if( pixels >= prefs.getLong(key, Long.MAX_VALUE) )
            return;
        e.putLong(key, pixels);
        ElsDiagnostics.event("learned: " + key + " = " + pixels);
    }
}
