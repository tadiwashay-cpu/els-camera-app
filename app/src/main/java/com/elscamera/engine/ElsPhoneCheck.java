package com.elscamera.engine;

import android.content.Context;
import android.content.SharedPreferences;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.preference.PreferenceManager;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;

/** ELS: whether a video is stabilized while filming or after, for the phone.
 *
 *  Auto: live, except above 1080p on a phone that is too weak for that: there the video is
 *  filmed plain and stabilized after. A phone is weak if it has little memory, if the speed test
 *  (run once, see ElsPhoneCheckDialog) says so, or, for sizes from the one that failed, if a
 *  live recording couldn't keep up. The user can force either.
 *
 *  The limits come from the Redmi 12C (motion analysis 30-45 ms a frame, dropped 66 of about 900
 *  frames live at 1920x1440); the graphics limit is an estimate: no strong phone was measured yet.
 */
public class ElsPhoneCheck {
    /** When videos are stabilized: WHEN_AUTO, WHEN_LIVE or WHEN_AFTER. */
    public static final String PREF_WHEN = "preference_els_when";
    public static final String WHEN_AUTO = "auto", WHEN_LIVE = "live", WHEN_AFTER = "after";
    /** The speed test was done, or skipped. */
    public static final String PREF_DONE = "els_phone_check_v2"; // asked again since the measuring got faster
    private static final String PREF_ANALYSIS_MS = "els_phone_check_analysis_ms", PREF_GPU_MS = "els_phone_check_gpu_ms";
    /** Learned: recordings this many pixels or more couldn't keep up with live stabilization. */
    public static final String PREF_LIVE_SLOW_PIXELS = "els_live_slow_pixels";

    /** A frame at 30 fps is 33 ms: the motion analysis has its own thread, but shares the
     *  processor with the camera and the encoder. */
    static final float MAX_ANALYSIS_MS = 24.0f;
    /** The graphics also draw the preview, and slow down when the phone is warm. */
    static final float MAX_GPU_MS = 14.0f;

    private ElsPhoneCheck() {
    }

    /** What the test measured, milliseconds a frame (0: couldn't be measured). */
    public static class Result {
        public float analysisMs, gpuMs;
    }

    public interface Progress {
        /** Returns false to stop. */
        boolean progress(float fraction);
    }

    // ---------------------------------------------------------------- the choice (plain Java)

    public static boolean isWeak(long ramBytes, float analysisMs, float gpuMs) {
        return ElsFrameMemory.isLowRam(ramBytes) || analysisMs > MAX_ANALYSIS_MS || gpuMs > MAX_GPU_MS;
    }

    /** Whether to stabilize a recording of this many pixels after filming. */
    public static boolean after(String when, long pixels, boolean weak, long liveSlowPixels) {
        if( WHEN_AFTER.equals(when) )
            return true;
        if( WHEN_LIVE.equals(when) || pixels <= ElsRenderer.MAX_PIXELS_AT_30 )
            return false;
        return weak || pixels >= liveSlowPixels;
    }

    /** The width and height of the best 16:9 size to suggest: 1440p where it can be stabilized
     *  live with the full lookahead, else 1080p. */
    public static int [] bestSize(long ramBytes, boolean weak, long liveSlowPixels) {
        boolean big = !weak && ramBytes > 0 && liveSlowPixels > 2560L * 1440L
                && ElsFrameMemory.autoBudget(ramBytes) >= ElsFrameMemory.bestNeed(1440, 30);
        return big ? new int[]{2560, 1440} : new int[]{1920, 1080};
    }

    // ---------------------------------------------------------------- on the phone

    public static String when(SharedPreferences prefs) {
        String when = prefs.getString(PREF_WHEN, null);
        if( when != null )
            return when;
        // until els.59 this was a switch: keep it if it was turned on
        return prefs.getBoolean(ElsOfflinePath.PREF_FINISH, ElsOfflinePath.PREF_FINISH_DEFAULT) ? WHEN_AFTER : WHEN_AUTO;
    }

    public static boolean isWeak(Context context) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        return isWeak(ElsFrameMemory.totalRam(context), prefs.getFloat(PREF_ANALYSIS_MS, 0.0f), prefs.getFloat(PREF_GPU_MS, 0.0f));
    }

    public static boolean after(Context context, long pixels) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        String when = when(prefs);
        // a look that is only made while finishing is asked for: Auto has to finish then
        return WHEN_AUTO.equals(when) && looksOn(prefs) || after(when, pixels, isWeak(context), prefs.getLong(PREF_LIVE_SLOW_PIXELS, Long.MAX_VALUE));
    }

    /** Whether something is on that only the finishing after filming can do. */
    public static boolean looksOn(SharedPreferences prefs) {
        for(String key : new String[]{ElsRenderer.PREF_AFTER_COLOUR, ElsMotionBlend.PREF, ElsMotionBlend.PREF_60, com.elscamera.app.ElsFinisher.PREF_SLOW, com.elscamera.app.ElsFinisher.PREF_TALL}) {
            if( prefs.getBoolean(key, false) )
                return true;
        }
        return false;
    }

    public static int [] bestSize(Context context) {
        return bestSize(ElsFrameMemory.totalRam(context), isWeak(context),
                PreferenceManager.getDefaultSharedPreferences(context).getLong(PREF_LIVE_SLOW_PIXELS, Long.MAX_VALUE));
    }

    /** Saves the test's result; null if it was skipped (then memory and learning decide). */
    public static void save(Context context, Result result) {
        SharedPreferences.Editor editor = PreferenceManager.getDefaultSharedPreferences(context).edit().putBoolean(PREF_DONE, true)
                .remove(PREF_LIVE_SLOW_PIXELS); // learned with an older ELS, or to be learned again
        if( result != null )
            editor.putFloat(PREF_ANALYSIS_MS, result.analysisMs).putFloat(PREF_GPU_MS, result.gpuMs);
        editor.apply();
        com.elscamera.app.ElsDiagnostics.event(result == null ? "phone speed test: skipped"
                : String.format(java.util.Locale.US, "phone speed test: analysis %.1f ms (limit %.0f), graphics %.1f ms (limit %.0f), %s",
                result.analysisMs, MAX_ANALYSIS_MS, result.gpuMs, MAX_GPU_MS, isWeak(context) ? "above 1080p stabilized after filming" : "stabilized live"));
    }

    /** One line for the log: what is chosen and why. */
    public static String describe(Context context) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        long slow = prefs.getLong(PREF_LIVE_SLOW_PIXELS, Long.MAX_VALUE);
        return String.format(java.util.Locale.US, "%s%s, phone %s (analysis %.1f ms, graphics %.1f ms)%s", when(prefs), looksOn(prefs) ? " with looks made afterwards" : "", isWeak(context) ? "weak" : "strong",
                prefs.getFloat(PREF_ANALYSIS_MS, 0.0f), prefs.getFloat(PREF_GPU_MS, 0.0f), slow == Long.MAX_VALUE ? "" : ", live too slow from " + slow + " pixels");
    }

    /** Runs the test: a few seconds, not on the main thread. Returns null if it was stopped. */
    public static Result run(final Progress progress) {
        Result result = new Result();
        double analysis = ElsWarmUp.measure(50, 40, 9000000000L, new Progress() {
            @Override
            public boolean progress(float fraction) {
                return progress.progress(0.8f * fraction);
            }
        });
        if( analysis < 0 )
            return null;
        result.analysisMs = (float)analysis;
        try {
            result.gpuMs = measureGpu();
        }
        catch(RuntimeException e) {
            com.elscamera.app.ElsDiagnostics.event("phone speed test: no graphics result: " + e.getMessage());
        }
        return progress.progress(1.0f) ? result : null;
    }

    private static final String VERTEX = "attribute vec2 aPosition;\nvarying vec2 v;\nvoid main() {\n  v = 0.5 * aPosition + 0.5;\n  gl_Position = vec4(aPosition, 0.0, 1.0);\n}\n";
    /** About what live ELS does to a frame: the filter's nine reads around each pixel. */
    private static final String FRAGMENT = "precision highp float;\nvarying vec2 v;\nuniform sampler2D s;\nuniform vec2 t;\nvoid main() {\n"
            + "  vec3 c = texture2D(s, v).rgb;\n"
            + "  vec3 n = texture2D(s, v + vec2(t.x, 0.0)).rgb + texture2D(s, v - vec2(t.x, 0.0)).rgb + texture2D(s, v + vec2(0.0, t.y)).rgb + texture2D(s, v - vec2(0.0, t.y)).rgb;\n"
            + "  vec3 d = texture2D(s, v + t).rgb + texture2D(s, v - t).rgb + texture2D(s, v + vec2(t.x, -t.y)).rgb + texture2D(s, v + vec2(-t.x, t.y)).rgb;\n"
            + "  vec3 b = 0.25 * c + 0.125 * n + 0.0625 * d;\n"
            + "  gl_FragColor = vec4(mix(c, b, clamp(4.0 * length(c - b), 0.0, 1.0)), 1.0);\n}\n";

    /** Milliseconds to store and filter a 2560x1440 frame. */
    private static float measureGpu() {
        final int w = 2560, h = 1440, warm = 5, frames = 15;
        EGLDisplay display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        int [] version = new int[2];
        if( display == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(display, version, 0, version, 1) )
            throw new RuntimeException("no EGL display");
        EGLConfig [] configs = new EGLConfig[1];
        int [] count = new int[1];
        if( !EGL14.eglChooseConfig(display, new int[]{EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE}, 0, configs, 0, 1, count, 0) || count[0] < 1 )
            throw new RuntimeException("no EGL config");
        EGLContext context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE}, 0);
        if( context == null || context == EGL14.EGL_NO_CONTEXT )
            throw new RuntimeException("no EGL context");
        EGLSurface surface = EGL14.eglCreatePbufferSurface(display, configs[0], new int[]{EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE}, 0);
        try {
            if( !EGL14.eglMakeCurrent(display, surface, surface, context) )
                throw new RuntimeException("eglMakeCurrent failed");
            int program = GLES20.glCreateProgram();
            for(int i = 0; i < 2; i++) {
                int shader = GLES20.glCreateShader(i == 0 ? GLES20.GL_VERTEX_SHADER : GLES20.GL_FRAGMENT_SHADER);
                GLES20.glShaderSource(shader, i == 0 ? VERTEX : FRAGMENT);
                GLES20.glCompileShader(shader);
                GLES20.glAttachShader(program, shader);
            }
            GLES20.glBindAttribLocation(program, 0, "aPosition");
            GLES20.glLinkProgram(program);
            int [] status = new int[1];
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0);
            if( status[0] == 0 )
                throw new RuntimeException("test shader failed");
            GLES20.glUseProgram(program);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(program, "s"), 0);
            GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "t"), 1.0f / w, 1.0f / h);
            int [] textures = new int[2], buffers = new int[2];
            GLES20.glGenTextures(2, textures, 0);
            GLES20.glGenFramebuffers(2, buffers, 0);
            for(int i = 0; i < 2; i++) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[i]);
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, buffers[i]);
                GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, textures[i], 0);
                if( GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE )
                    throw new RuntimeException("test framebuffer incomplete");
                GLES20.glClearColor(0.3f, 0.5f, 0.4f, 1.0f);
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            }
            GLES20.glViewport(0, 0, w, h);
            java.nio.FloatBuffer quad = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer();
            quad.put(new float[]{-1, -1, 1, -1, -1, 1, 1, 1}).position(0);
            GLES20.glEnableVertexAttribArray(0);
            GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, quad);
            ByteBuffer pixel = ByteBuffer.allocateDirect(4);
            double [] ms = new double[frames];
            for(int i = 0; i < warm + frames; i++) {
                long start = System.nanoTime();
                for(int pass = 0; pass < 2; pass++) {
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, buffers[pass]);
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textures[1 - pass]);
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
                }
                // waits until it is really drawn
                GLES20.glReadPixels(0, 0, 1, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixel);
                if( i >= warm )
                    ms[i - warm] = (System.nanoTime() - start) / 1.0e6;
            }
            int error = GLES20.glGetError();
            if( error != GLES20.GL_NO_ERROR )
                throw new RuntimeException("GL error " + error);
            Arrays.sort(ms);
            return (float)ms[frames / 2];
        }
        finally {
            // frees everything made in it
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if( surface != null && surface != EGL14.EGL_NO_SURFACE )
                EGL14.eglDestroySurface(display, surface);
            EGL14.eglDestroyContext(display, context);
            EGL14.eglReleaseThread();
        }
    }
}
