package com.elscamera.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLES30;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.ParcelFileDescriptor;
import android.util.Log;
import android.view.Surface;

import com.elscamera.camera.Dim;
import com.elscamera.camera.FaceTrack;
import com.elscamera.engine.ElsBitrate;
import com.elscamera.engine.ElsGpuTracker;
import com.elscamera.engine.ElsFinishPost;
import com.elscamera.engine.ElsMath;
import com.elscamera.engine.ElsMotionEstimator;
import com.elscamera.engine.ElsOfflinePath;
import com.elscamera.engine.ElsShutterMeter;
import com.elscamera.engine.ElsRecordFile;
import com.elscamera.engine.ElsRenderer;
import com.elscamera.engine.ElsSharpen;
import com.elscamera.engine.ElsTemporalNr;
import com.elscamera.engine.ElsToneTrack;
import com.elscamera.engine.ElsWarp;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;
import java.util.ArrayList;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** ELS finish-after: stabilizes a saved video, in two passes over it.
 *
 *  Step 3: with OpenGL ES 3 the points are followed on the GPU (ElsGpuTracker), once the
 *  estimator has checked it agrees with the CPU. Step 4: in pass 2 each frame is cleaned of
 *  noise with its two neighbours (lined up by the measured rotation, faded out where they
 *  differ, so moving things don't ghost) and given even motion blur along the steady camera's
 *  own movement (several draws averaged), so pans look smooth instead of stepping.
 *
 *  Pass 1 decodes every frame to a GPU texture, makes the same small grey copy the live ELS
 *  makes, and measures the camera's rotation between frames (ElsMotionEstimator). The whole
 *  path is then planned at once (ElsOfflinePath). Pass 2 decodes again, draws each frame
 *  through the stabilization warp (with the rolling-shutter correction) into a video
 *  encoder, and copies the audio across unchanged.
 *
 *  Progress is kept as it goes: what pass 1 measured (measure.els) and the encoded frames
 *  (video.els) are added to files in the job's folder, so if Android closes ELS part way the
 *  next try carries on from there. The .mp4 is only put together at the end.
 *
 *  Nothing is held in memory per frame except its rotation, so length doesn't matter. The
 *  original isn't touched here: the result goes to a separate file (see ElsFinishService).
 *  Runs on the calling thread; GL is used on that thread only.
 */
public class ElsFinisher {
    private static final String TAG = "ElsFinisher";
    private static final int ANALYSIS_WIDTH = 640; // as the live ELS (ElsRenderer), a multiple of 4
    private static final long TIMEOUT_US = 10000;
    private static final int FRAME_WAIT_MS = 3000;
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;
    private static final int EGL_OPENGL_ES3_BIT = 0x40;
    /** Preferences: noise cleaning and motion blur in the after-pass. */
    public static final String PREF_NR = "preference_els_finish_nr";
    public static final String PREF_BLUR = "preference_els_finish_blur";
    private static final double SHUTTER = 0.2; // frames of motion blur, on top of the camera's own (more showed as ghosts)
    private static final int MAX_BLUR_SAMPLES = 8;
    private static final double BLUR_STEP_PX = 1.5; // one draw per this much blur

    public interface Progress {
        /** fraction 0 to 1 of the whole job. */
        void onProgress(float fraction);
        boolean isCancelled();
    }

    public static class CancelledException extends IOException {
        CancelledException() {
            super("cancelled");
        }
    }

    private final Context context;
    private final Uri input;
    private final double focalNorm;
    private double cropZoom;
    private boolean autoCrop = true;
    private com.elscamera.camera.LevelTrack level;
    private double shakeRemoved;
    private static final double USUAL_READOUT = 0.5;
    private double readout = Double.NaN; // the sensor's readout time as a share of a frame, NaN: couldn't be told
    private boolean rollingShutter;
    private boolean copy; // see setCopy()
    private final File output;
    private boolean noiseCleaning = true;
    private boolean motionBlur = true;
    private float soften, sharpen; // 0: as filmed
    private boolean motionBlend = false; // experimental optical-flow blur (ElsMotionBlend)
    private SharedPreferences colourPrefs; // set for the light and colour engine
    private boolean brightenDark, calm, flat;
    private FaceTrack faces; // for the 9:16 cut, or null for none
    private int outWidth, outHeight;
    private double viewScale = 1.0;
    private boolean cutAcross;
    private int[] cut; // where it begins in each frame
    private ElsToneTrack toneTrack; // measured in pass 1, with colour on
    private boolean sixty = false; // a new frame halfway between every two
    private double speed = 1.0;
    public static final String PREF_SLOW = "preference_els_finish_slow";
    public static final double SLOW = 0.995;
    private String postNote = "off";
    private final File jobDir;
    private File slowSound; // the slowed sound, or null for the original
    private String resumed = "";
    private String notes = "";

    // video
    private int videoTrackIndex = -1, audioTrackIndex = -1;
    private MediaFormat videoFormat, audioFormat;
    private int width, height;
    private int filmedBitrate; // bits a second, 0 if not known
    private int finishedBitrate;
    private int inputRotation = -1; // from the track format, -1 if it had none
    private String frameTurn; // how the decoder hands over frames, for the log
    private final StringBuilder glNotes = new StringBuilder(); // OpenGL errors seen, for the log

    /** Clears any OpenGL errors waiting and notes them with where they were found, so an
     *  error from one step isn't blamed on a later one. Returns the last error, or 0. */
    private int noteGlErrors(String where) {
        int last = 0;
        for(int i = 0; i < 8; i++) {
            int error = GLES20.glGetError();
            if( error == GLES20.GL_NO_ERROR )
                break;
            last = error;
            if( glNotes.length() < 300 )
                glNotes.append(glNotes.length() > 0 ? "; " : "").append(error).append(" after ").append(where);
        }
        return last;
    }
    private String summary = "";
    private final ArrayList<Long> times = new ArrayList<>(); // of the frames, from pass 1

    // GL
    private EGLDisplay eglDisplay = EGL14.EGL_NO_DISPLAY;
    private EGLContext eglContext = EGL14.EGL_NO_CONTEXT;
    private EGLConfig eglConfig;
    private boolean gles3;
    private String trackerReport = "not used";
    private long cpuAnalysisNs;
    private long blurDraws, nrFrames;
    private String frameStore = "not used";
    private EGLSurface pbuffer = EGL14.EGL_NO_SURFACE;
    private int oesTexture;
    private SurfaceTexture surfaceTexture;
    private Surface decoderSurface;
    private HandlerThread frameThread;
    private final Object frameLock = new Object();
    private boolean frameAvailable;
    private final float[] texMatrix = new float[16];

    private static final String VERTEX_SHADER =
            "uniform mat4 uTexMatrix;\n" +
            "attribute vec4 aPosition;\n" +
            "attribute vec4 aTexCoord;\n" +
            "varying vec2 vTex;\n" +
            "void main() {\n" +
            "    gl_Position = aPosition;\n" +
            "    vTex = (uTexMatrix * aTexCoord).xy;\n" +
            "}\n";

    /** The same grey copy as the live ELS (ElsRenderer's analysis shader): 4 grey pixels per
     *  RGBA pixel, each the average of 4 taps. */
    private static final String ANALYSIS_FRAGMENT_SHADER =
            "#extension GL_OES_EGL_image_external : require\n" +
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" +
            "precision highp float;\n" +
            "#else\n" +
            "precision mediump float;\n" +
            "#endif\n" +
            "varying vec2 vTex;\n" +
            "uniform samplerExternalOES sTex;\n" +
            "uniform mat4 uFrameMatrix;\n" +
            "uniform vec2 uSize;\n" +
            "uniform vec2 uTap;\n" +
            "float grey(vec2 p) {\n" +
            "    vec3 c = texture2D(sTex, (uFrameMatrix * vec4(p + vec2(-uTap.x, -uTap.y), 0.0, 1.0)).xy).rgb\n" +
            "           + texture2D(sTex, (uFrameMatrix * vec4(p + vec2( uTap.x, -uTap.y), 0.0, 1.0)).xy).rgb\n" +
            "           + texture2D(sTex, (uFrameMatrix * vec4(p + vec2(-uTap.x,  uTap.y), 0.0, 1.0)).xy).rgb\n" +
            "           + texture2D(sTex, (uFrameMatrix * vec4(p + vec2( uTap.x,  uTap.y), 0.0, 1.0)).xy).rgb;\n" +
            "    return dot(c, vec3(0.299, 0.587, 0.114)) * 0.25;\n" +
            "}\n" +
            "void main() {\n" +
            "    float x = floor(gl_FragCoord.x) * 4.0;\n" +
            "    float y = gl_FragCoord.y / uSize.y;\n" +
            "    gl_FragColor = vec4(grey(vec2((x + 0.5) / uSize.x, y)), grey(vec2((x + 1.5) / uSize.x, y)),\n" +
            "                        grey(vec2((x + 2.5) / uSize.x, y)), grey(vec2((x + 3.5) / uSize.x, y)));\n" +
            "}\n";

    /** Picture positions need full precision: "mediump" is 16 bits on many phones (Mali), too
     *  coarse for a frame 1920 pixels wide. */
    private static final String PRECISE =
            "#ifdef GL_FRAGMENT_PRECISION_HIGH\n" +
            "precision highp float;\n" +
            "#else\n" +
            "precision mediump float;\n" +
            "#endif\n";

    private static final float[] IDENTITY = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
    private static final float[] QUAD_POSITIONS = {-1, -1, 1, -1, -1, 1, 1, 1};
    private static final float[] QUAD_TEXCOORDS = {0, 0, 1, 0, 0, 1, 1, 1};

    /**
     * @param focalNorm      Focal length / frame width when it was filmed (about 0.65 to 0.8).
     * @param cropZoom       How much the stabilized view is cropped (e.g. 1.15).
     * @param rollingShutter Whether to correct the rolling shutter's wobble.
     * @param jobDir         A folder for this video's progress, kept until it is finished.
     * @param output         Where the stabilized video is written.
     */
    public ElsFinisher(Context context, Uri input, double focalNorm, double cropZoom, boolean rollingShutter, File jobDir, File output) {
        this.context = context.getApplicationContext();
        this.input = input;
        this.focalNorm = Double.isNaN(focalNorm) || focalNorm < 0.3 || focalNorm > 3.0 ? 0.65 : focalNorm;
        this.cropZoom = Math.max(1.05, Math.min(1.4, cropZoom));
        this.rollingShutter = rollingShutter;
        this.output = output;
        this.jobDir = jobDir;
    }

    public void setNoiseCleaning(boolean on) {
        noiseCleaning = on;
    }

    /** The sharpness slider's level when it was filmed (the camera didn't sharpen, below its
     *  maximum). */
    public void setSharpness(int level) {
        float[] amounts = ElsRenderer.afterSharpness(level);
        soften = amounts[0];
        sharpen = amounts[1];
    }

    public void setMotionBlur(boolean on) {
        motionBlur = on;
    }

    /** The experimental optical-flow motion blend, instead of the plain motion blur. */
    public void setMotionBlend(boolean on) {
        motionBlend = on;
    }

    /** Makes 60 frames a second of a 30 (or less) frames a second video. */
    public void setSixty(boolean on) {
        sixty = on;
    }

    public double getSpeed() {
        return speed;
    }

    void setHalfSpeedOff() {
        speed = 1.0;
    }

    /** Half speed: with setSixty(true) the video keeps its frame rate. */
    public void setHalfSpeed() {
        speed = 0.5;
    }

    /** Whether the crop may be changed to suit the video (on by default). */
    public void setAutoCrop(boolean on) {
        autoCrop = on;
    }

    /** Which way was down while it was filmed, to level the horizon with; null for not doing that. */
    public void setLevel(com.elscamera.camera.LevelTrack track) {
        level = track;
    }

    /** How much of the shake was taken out, 0 to 1. */
    public double getShakeRemoved() {
        return shakeRemoved;
    }

    /** The crop used. */
    public double getCrop() {
        return cropZoom;
    }

    /** The calmest path (see ElsOfflinePath). */
    public void setCalm(boolean on) {
        calm = on;
    }

    /** Low contrast and colour, for colouring the video elsewhere. */
    public void setFlat(boolean on) {
        flat = on;
    }

    /** Preference: cut a 9:16 picture from wider videos. */
    public static final String PREF_TALL = "preference_els_finish_tall";

    /** Cuts out a 9:16 picture that follows these faces. */
    public void setTall(FaceTrack faces) {
        this.faces = faces;
    }

    /** Only makes a copy for sharing: 9:16, at most 1080 by 1920, not stabilized again. */
    public void setCopy(FaceTrack faces) {
        copy = true;
        this.faces = faces;
        noiseCleaning = motionBlur = motionBlend = sixty = false;
        cropZoom = 1.0;
        rollingShutter = false;
    }

    /** The frames' times without decoding anything. */
    private void readTimes(ArrayList<double[]> motions) throws IOException {
        MediaExtractor extractor = newExtractor();
        try {
            extractor.selectTrack(videoTrackIndex);
            long t;
            while( (t = extractor.getSampleTime()) >= 0 ) {
                times.add(t);
                motions.add(null); // no movement
                if( !extractor.advance() )
                    break;
            }
        }
        finally {
            extractor.release();
        }
        java.util.Collections.sort(times);
    }

    /** Sets up the cut, if there is anything to cut. */
    private void planCut() {
        outWidth = width;
        outHeight = height;
        cut = null;
        viewScale = 1.0;
        Dim d = faces != null ? FaceTrack.tall(width, height, Math.max(0, inputRotation)) : null;
        if( copy ) {
            Dim from = d != null ? d : new Dim(width, height), to = FaceTrack.shared(from);
            viewScale = to.width / (double)from.width;
            outWidth = to.width;
            outHeight = to.height;
            notes += ", copy for sharing " + to;
        }
        if( d == null )
            return;
        if( !copy ) {
            outWidth = d.width;
            outHeight = d.height;
        }
        boolean across = d.width < width;
        cutAcross = across;
        cut = faces.follow(times, across, across ? width : height, across ? d.width : d.height, cropZoom);
        notes += ", cut to " + d + " (" + faces.size() + " places of faces)";
    }

    /** Where the whole picture goes so the part wanted lands on the smaller output: {x, y, width,
     *  height}, as OpenGL counts. */
    private int[] view(int index) {
        int w = (int)Math.round(width * viewScale), h = (int)Math.round(height * viewScale);
        if( cut == null )
            return new int[]{0, 0, w, h};
        int from = (int)Math.round(cut[Math.max(0, Math.min(cut.length - 1, index))] * viewScale);
        return cutAcross ? new int[]{-from, 0, w, h} : new int[]{0, -(h - outHeight - from), w, h};
    }

    /** Slows the video and its sound to 99.5%, with the pitch dropping as on a tape. */
    public void setSlow(boolean on) {
        speed = on ? SLOW : 1.0;
    }

    /** Brightens dark scenes, where there are any. The Signature look does that itself. */
    public void setBrightenDark(boolean on) {
        brightenDark = on;
    }

    /** Applies the Signature look and the light engine, with the settings in prefs. */
    public void setColour(SharedPreferences prefs) {
        colourPrefs = prefs;
    }

    /** A line for the log about how it went. */
    public String getSummary() {
        return summary;
    }

    public void run(Progress progress) throws IOException {
        long start = System.currentTimeMillis();
        try {
            readTracks();
            setupGl();
            if( colourPrefs != null )
                toneTrack = new ElsToneTrack(colourPrefs.getBoolean(ElsRenderer.PREF_ADAPTIVE_LIGHT, ElsRenderer.PREF_ADAPTIVE_LIGHT_DEFAULT),
                        colourPrefs.getBoolean(ElsRenderer.PREF_LOCAL_TONE, ElsRenderer.PREF_LOCAL_TONE_DEFAULT));
            else if( brightenDark )
                toneTrack = ElsToneTrack.forDark();
            if( flat && toneTrack == null )
                toneTrack = new ElsToneTrack(false, false); // changes nothing, but the colours are made there
            // pass 1: measure
            ArrayList<double[]> motions = new ArrayList<>();
            int lost = 0;
            if( copy )
                readTimes(motions);
            else
                lost = analyse(motions, times, progress);
            int n = motions.size();
            if( n < 2 )
                throw new IOException("video too short");
            double fps = 30.0;
            long span = times.get(n - 1) - times.get(0);
            if( span > 0 )
                fps = (n - 1) * 1.0e6 / span;
            if( videoFormat.containsKey(MediaFormat.KEY_FRAME_RATE) ) {
                try {
                    int f = videoFormat.getInteger(MediaFormat.KEY_FRAME_RATE);
                    if( f > 1 && f <= 240 && Math.abs(f - fps) < 0.25 * f )
                        fps = f;
                }
                catch(ClassCastException e) {
                    // some report it as a float
                }
            }
            if( toneTrack != null )
                toneTrack.finish(fps);
            if( toneTrack != null && colourPrefs == null ) {
                if( toneTrack.isNeutral() ) {
                    if( !flat )
                        toneTrack = null; // nothing dark in it
                }
                else {
                    float[] s = toneTrack.strongest();
                    notes += String.format(Locale.US, ", dark scenes brightened (gamma down to %.2f, lift up to %.2f)", s[0], s[1]);
                }
            }
            long analysed = System.currentTimeMillis();
            if( sixty && fps > 45.0 ) {
                sixty = false; // it already is
                notes += ", already " + Math.round(fps) + " fps";
            }
            if( speed != 1.0 && audioTrackIndex >= 0 )
                slowSound(progress);

            // plan the path
            if( Double.isNaN(readout) )
                readout = USUAL_READOUT;
            else if( !copy )
                notes += String.format(Locale.US, ", readout measured %.2f of a frame", readout);
            double[][] m = motions.toArray(new double[0][]);
            double filmedFor = cropZoom;
            if( !copy && autoCrop )
                cropZoom = ElsOfflinePath.chooseCrop(width, height, focalNorm, rollingShutter ? readout : 0.0, m, fps, calm, cropZoom);
            if( cropZoom != filmedFor )
                notes += String.format(Locale.US, ", crop changed from %.2f to %.2f to suit the video", filmedFor, cropZoom);
            planCut();
            ElsWarp warp = new ElsWarp(width, height, focalNorm, cropZoom);
            if( rollingShutter )
                warp.setReadoutFraction(readout);
            boolean levelling = level != null && level.size() > 0 && !copy;
            ElsOfflinePath path = new ElsOfflinePath(warp, m, fps, calm, levelling ? level.at(times) : null);
            shakeRemoved = copy ? 0.0 : path.shakeRemoved();
            notes += String.format(Locale.US, ", worst jolts %.1f px, %.0f%% less shake, horizon %s", path.roughness(), 100.0 * shakeRemoved, levelling ? "levelled (" + level.size() + " readings)" : "not levelled");

            // pass 2: draw and encode
            try {
                render(warp, path, fps, progress);
            }
            catch(EncoderChangedException e) {
                // the frames kept from before can't be joined to this encoder's: draw all again
                resumed += ", drawn again from the start";
                new File(jobDir, VIDEO_FILE).delete();
                render(warp, path, fps, progress);
            }
            checkOutput();
            long total = System.currentTimeMillis() - start;
            summary = String.format(Locale.US,
                    "finished %d x %d, %d frames at %.1f fps, focal %.2f, crop %.2f, tracking lost on %d frames,"
                            + " strong smoothing on %.0f%% of frames, measure %.1f s (analysis %.1f ms a frame), draw %.1f s,"
                            + " GPU tracking: %s, noise cleaning %s, soften %.2f, sharpen %.2f, motion blur %s (%.1f draws a frame), OpenGL ES %d,"
                            + " playback rotation %d, filmed at %.0f Mbps and finished at %.0f, decoded frames %s, frame store %s, motion blend and colour: %s, OpenGL errors: %s%s",
                    width, height, n, fps, focalNorm, cropZoom, lost, 100.0 * path.strongShare(),
                    (analysed - start) / 1000.0, cpuAnalysisNs / 1.0e6 / n, (total - (analysed - start)) / 1000.0,
                    trackerReport, noiseCleaning ? "on (" + nrFrames + " frames)" : "off", soften, sharpen, motionBlur ? "on" : "off",
                    blurDraws / (double)n, gles3 ? 3 : 2, Math.max(0, inputRotation), filmedBitrate / 1.0e6, finishedBitrate / 1.0e6, frameTurn,
                    frameStore, postNote, glNotes.length() > 0 ? glNotes.toString() : "none",
                    (sixty ? ", made 60 fps" : "") + (speed != 1.0 ? ", slowed to " + speed : "") + notes + resumed);
            Log.d(TAG, summary);
        }
        finally {
            releaseGl();
        }
    }

    // ------------------------------------------------------------------ tracks

    private MediaExtractor newExtractor() throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        if( "file".equals(input.getScheme()) ) {
            extractor.setDataSource(input.getPath());
        }
        else {
            try( ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(input, "r") ) {
                if( pfd == null )
                    throw new IOException("can't open the video");
                extractor.setDataSource(pfd.getFileDescriptor());
            }
        }
        return extractor;
    }

    private void readTracks() throws IOException {
        MediaExtractor extractor = newExtractor();
        try {
            for(int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if( mime == null )
                    continue;
                if( mime.startsWith("video/") && videoTrackIndex < 0 ) {
                    videoTrackIndex = i;
                    videoFormat = format;
                }
                else if( mime.startsWith("audio/") && audioTrackIndex < 0 ) {
                    audioTrackIndex = i;
                    audioFormat = format;
                }
            }
        }
        finally {
            extractor.release();
        }
        if( videoFormat == null )
            throw new IOException("no video track");
        width = videoFormat.getInteger(MediaFormat.KEY_WIDTH);
        height = videoFormat.getInteger(MediaFormat.KEY_HEIGHT);
        // The decoder must hand over the frames as stored, not turned for playback: given the
        // rotation, Android turns each frame on the output surface, so a portrait video came
        // out squashed into the landscape frame and then turned again by the copied rotation
        // tag (found on the 12C, els.53). The rotation is kept here for the output's tag.
        if( videoFormat.containsKey(MediaFormat.KEY_ROTATION) ) {
            inputRotation = videoFormat.getInteger(MediaFormat.KEY_ROTATION);
            videoFormat.setInteger(MediaFormat.KEY_ROTATION, 0);
        }
        // many files don't say their bitrate: work it out from the size and length
        if( videoFormat.containsKey(MediaFormat.KEY_BIT_RATE) )
            filmedBitrate = videoFormat.getInteger(MediaFormat.KEY_BIT_RATE);
        long durationUs = videoFormat.containsKey(MediaFormat.KEY_DURATION) ? videoFormat.getLong(MediaFormat.KEY_DURATION) : 0;
        filmedBitrate = Math.max(filmedBitrate, ElsBitrate.averageBitrate(inputSize(), durationUs));
        if( width < ANALYSIS_WIDTH || height < 64 )
            throw new IOException("video too small: " + width + " x " + height);
    }

    private long inputSize() {
        if( "file".equals(input.getScheme()) )
            return new File(input.getPath()).length();
        try( ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(input, "r") ) {
            return pfd != null ? pfd.getStatSize() : 0;
        }
        catch(IOException | RuntimeException e) {
            return 0;
        }
    }

    /** Reads the finished file back before it may replace the original. */
    private void checkOutput() throws IOException {
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(output.getAbsolutePath());
            long video = -1;
            boolean audio = false;
            for(int i = 0; i < extractor.getTrackCount(); i++) {
                MediaFormat format = extractor.getTrackFormat(i);
                String mime = format.getString(MediaFormat.KEY_MIME);
                if( mime != null && mime.startsWith("video/") )
                    video = format.containsKey(MediaFormat.KEY_DURATION) ? format.getLong(MediaFormat.KEY_DURATION) : 0;
                else if( mime != null && mime.startsWith("audio/") )
                    audio = true;
            }
            long original = videoFormat.containsKey(MediaFormat.KEY_DURATION) ? videoFormat.getLong(MediaFormat.KEY_DURATION) : 0;
            if( !ElsBitrate.isWhole(video, original) )
                throw new IOException("the finished video is incomplete (" + video / 1000 + " of " + original / 1000 + " ms)");
            if( audioTrackIndex >= 0 && !audio )
                throw new IOException("the finished video has no sound");
        }
        finally {
            extractor.release();
        }
    }

    // ------------------------------------------------------------------ GL

    private void setupGl() {
        eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
        if( eglDisplay == EGL14.EGL_NO_DISPLAY )
            throw new RuntimeException("no EGL display");
        int[] version = new int[2];
        if( !EGL14.eglInitialize(eglDisplay, version, 0, version, 1) )
            throw new RuntimeException("EGL init failed");
        // OpenGL ES 3 if there is one (for the GPU tracking), else 2
        for(int es = 3; es >= 2 && eglContext == EGL14.EGL_NO_CONTEXT; es--) {
            int[] attribs = {
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, es == 3 ? EGL_OPENGL_ES3_BIT : EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT | EGL14.EGL_PBUFFER_BIT,
                    EGL_RECORDABLE_ANDROID, 1,
                    EGL14.EGL_NONE};
            EGLConfig[] configs = new EGLConfig[1];
            int[] count = new int[1];
            if( !EGL14.eglChooseConfig(eglDisplay, attribs, 0, configs, 0, 1, count, 0) || count[0] < 1 )
                continue;
            EGLContext context = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT,
                    new int[]{EGL14.EGL_CONTEXT_CLIENT_VERSION, es, EGL14.EGL_NONE}, 0);
            if( context != null && context != EGL14.EGL_NO_CONTEXT ) {
                eglContext = context;
                eglConfig = configs[0];
                gles3 = es == 3;
            }
        }
        if( eglContext == EGL14.EGL_NO_CONTEXT )
            throw new RuntimeException("no EGL context");
        pbuffer = EGL14.eglCreatePbufferSurface(eglDisplay, eglConfig, new int[]{EGL14.EGL_WIDTH, 16, EGL14.EGL_HEIGHT, 16, EGL14.EGL_NONE}, 0);
        if( !EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext) )
            throw new RuntimeException("eglMakeCurrent failed");

        int[] tex = new int[1];
        GLES20.glGenTextures(1, tex, 0);
        oesTexture = tex[0];
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);

        frameThread = new HandlerThread("ElsFinishFrames");
        frameThread.start();
        surfaceTexture = new SurfaceTexture(oesTexture);
        surfaceTexture.setOnFrameAvailableListener(new SurfaceTexture.OnFrameAvailableListener() {
            @Override
            public void onFrameAvailable(SurfaceTexture st) {
                synchronized( frameLock ) {
                    frameAvailable = true;
                    frameLock.notifyAll();
                }
            }
        }, new Handler(frameThread.getLooper()));
        decoderSurface = new Surface(surfaceTexture);
    }

    private void releaseGl() {
        if( decoderSurface != null ) {
            decoderSurface.release();
            decoderSurface = null;
        }
        if( surfaceTexture != null ) {
            surfaceTexture.release();
            surfaceTexture = null;
        }
        if( frameThread != null ) {
            frameThread.quitSafely();
            frameThread = null;
        }
        if( eglDisplay != EGL14.EGL_NO_DISPLAY ) {
            EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
            if( pbuffer != EGL14.EGL_NO_SURFACE )
                EGL14.eglDestroySurface(eglDisplay, pbuffer);
            if( eglContext != EGL14.EGL_NO_CONTEXT )
                EGL14.eglDestroyContext(eglDisplay, eglContext);
            EGL14.eglReleaseThread();
            EGL14.eglTerminate(eglDisplay);
        }
        pbuffer = EGL14.EGL_NO_SURFACE;
        eglContext = EGL14.EGL_NO_CONTEXT;
        eglDisplay = EGL14.EGL_NO_DISPLAY;
    }

    private static int buildProgram(String vertexSource, String fragmentSource) {
        int vs = compile(GLES20.GL_VERTEX_SHADER, vertexSource);
        int fs = compile(GLES20.GL_FRAGMENT_SHADER, fragmentSource);
        int program = GLES20.glCreateProgram();
        GLES20.glAttachShader(program, vs);
        GLES20.glAttachShader(program, fs);
        GLES20.glLinkProgram(program);
        int[] status = new int[1];
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0);
        if( status[0] == 0 ) {
            String log = GLES20.glGetProgramInfoLog(program);
            GLES20.glDeleteProgram(program);
            throw new RuntimeException("link failed: " + log);
        }
        return program;
    }

    private static int compile(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] status = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0);
        if( status[0] == 0 ) {
            String log = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new RuntimeException("shader compile failed: " + log);
        }
        return shader;
    }

    private static FloatBuffer floats(float[] values) {
        FloatBuffer b = ByteBuffer.allocateDirect(values.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
        b.put(values).position(0);
        return b;
    }

    // ------------------------------------------------------------------ decoding

    private interface FrameSink {
        void frame(long ptsUs, int index) throws IOException;
    }

    /** Decodes every frame of the video to the texture, calling sink for each. */
    private int decodeAll(FrameSink sink, Progress progress, float from, float to) throws IOException {
        return decodeFrom(-1, sink, progress, from, to);
    }

    /** From the last whole picture (key frame) at or before startUs, or the start if it is
     *  negative. The index given to sink is then the frame's place in `times`. */
    private int decodeFrom(long startUs, FrameSink sink, Progress progress, float from, float to) throws IOException {
        MediaExtractor extractor = newExtractor();
        MediaCodec decoder = null;
        int index = 0;
        try {
            extractor.selectTrack(videoTrackIndex);
            if( startUs >= 0 )
                extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            boolean place = startUs >= 0;
            String mime = videoFormat.getString(MediaFormat.KEY_MIME);
            decoder = MediaCodec.createDecoderByType(mime);
            decoder.configure(videoFormat, decoderSurface, null, 0);
            decoder.start();
            long durationUs = videoFormat.containsKey(MediaFormat.KEY_DURATION) ? videoFormat.getLong(MediaFormat.KEY_DURATION) : 0;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            boolean inputDone = false, outputDone = false;
            int idle = 0;
            while( !outputDone ) {
                if( progress.isCancelled() )
                    throw new CancelledException();
                boolean busy = false;
                if( !inputDone ) {
                    int in = decoder.dequeueInputBuffer(TIMEOUT_US);
                    if( in >= 0 ) {
                        busy = true;
                        ByteBuffer buffer = decoder.getInputBuffer(in);
                        int size = buffer != null ? extractor.readSampleData(buffer, 0) : -1;
                        if( size < 0 ) {
                            decoder.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        }
                        else {
                            decoder.queueInputBuffer(in, 0, size, extractor.getSampleTime(), 0);
                            extractor.advance();
                        }
                    }
                }
                int out = decoder.dequeueOutputBuffer(info, TIMEOUT_US);
                if( out >= 0 ) {
                    busy = true;
                    boolean end = (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    boolean render = info.size > 0;
                    synchronized( frameLock ) {
                        frameAvailable = false;
                    }
                    decoder.releaseOutputBuffer(out, render);
                    if( render ) {
                        awaitFrame();
                        surfaceTexture.updateTexImage();
                        surfaceTexture.getTransformMatrix(texMatrix);
                        if( frameTurn == null ) {
                            // a quarter turn shows as the x axis feeding y: say so in the log
                            boolean quarter = Math.abs(texMatrix[0]) < 0.5f && Math.abs(texMatrix[1]) > 0.5f;
                            boolean half = !quarter && texMatrix[0] < -0.5f && texMatrix[5] > 0.5f;
                            frameTurn = quarter ? "turned a quarter (wrong)" : half ? "turned upside down (wrong)" : "as stored";
                        }
                        if( place ) {
                            index = nearest(info.presentationTimeUs);
                            place = false;
                        }
                        sink.frame(info.presentationTimeUs, index);
                        index++;
                        if( durationUs > 0 )
                            progress.onProgress(from + (to - from) * Math.min(1.0f, info.presentationTimeUs / (float)durationUs));
                    }
                    if( end )
                        outputDone = true;
                }
                idle = busy ? 0 : idle + 1;
                if( idle > 500 ) // about 10 s with nothing happening
                    throw new IOException("decoder stopped responding");
            }
        }
        finally {
            if( decoder != null ) {
                try {
                    decoder.stop();
                }
                catch(RuntimeException e) {
                    Log.e(TAG, "decoder stop: " + e);
                }
                decoder.release();
            }
            extractor.release();
        }
        return index;
    }

    /** The frame in `times` closest to a time. */
    private int nearest(long us) {
        int low = 0, high = times.size() - 1;
        while( low < high ) {
            int mid = (low + high) / 2;
            if( times.get(mid) < us )
                low = mid + 1;
            else
                high = mid;
        }
        return low > 0 && us - times.get(low - 1) < times.get(low) - us ? low - 1 : low;
    }

    private void awaitFrame() throws IOException {
        synchronized( frameLock ) {
            long end = System.currentTimeMillis() + FRAME_WAIT_MS;
            while( !frameAvailable ) {
                long left = end - System.currentTimeMillis();
                if( left <= 0 )
                    throw new IOException("frame never arrived");
                try {
                    frameLock.wait(left);
                }
                catch(InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new CancelledException();
                }
            }
            frameAvailable = false;
        }
    }

    // ------------------------------------------------------------------ pass 1

    private static final String MEASURE_FILE = "measure.els";
    static final String VIDEO_FILE = "video.els";
    private static final int MEASURE_FRAME = 1, MEASURE_END = 2;

    /** Reads what an earlier try measured. Returns whether it had measured everything. */
    private boolean readMeasured(final ElsRecordFile file, final ArrayList<double[]> motions, final int[] lost) throws IOException {
        final boolean[] all = {false};
        file.scan(new ElsRecordFile.Visitor() {
            @Override
            public void record(int type, long at, int length) throws IOException {
                if( type == MEASURE_END ) {
                    all[0] = true;
                    readout = new DataInputStream(new ByteArrayInputStream(file.read(at, length))).readDouble();
                }
                if( type != MEASURE_FRAME )
                    return;
                DataInputStream in = new DataInputStream(new ByteArrayInputStream(file.read(at, length)));
                times.add(in.readLong());
                if( in.readBoolean() )
                    lost[0]++;
                double[] m = null;
                if( in.readBoolean() )
                    m = new double[]{in.readDouble(), in.readDouble(), in.readDouble(), in.readDouble()};
                motions.add(m);
                if( toneTrack != null ) {
                    float[] v = {in.readFloat(), in.readFloat(), in.readFloat()};
                    byte[] grid = new byte[in.readInt()];
                    in.readFully(grid);
                    toneTrack.restore(v, grid.length > 0 ? grid : null);
                }
            }
        });
        return all[0];
    }

    private void saveMeasured(ElsRecordFile file, long ptsUs, boolean wasLost, double[] motion) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeLong(ptsUs);
        out.writeBoolean(wasLost);
        out.writeBoolean(motion != null);
        if( motion != null ) {
            for(double v : motion)
                out.writeDouble(v);
        }
        if( toneTrack != null ) {
            for(float v : toneTrack.lastValues())
                out.writeFloat(v);
            byte[] grid = toneTrack.lastGrid();
            out.writeInt(grid != null ? grid.length : 0);
            if( grid != null )
                out.write(grid);
        }
        file.add(MEASURE_FRAME, ByteBuffer.wrap(bytes.toByteArray()));
    }

    private String inputKey() {
        return "4|" + input + "|" + inputSize() + "|" + width + "x" + height;
    }

    private int analyse(ArrayList<double[]> motions, ArrayList<Long> times, Progress progress) throws IOException {
        String key = inputKey() + "|" + focalNorm + "|" + (toneTrack == null ? "-" : colourPrefs == null ? "dark" + brightenDark
                : colourPrefs.getBoolean(ElsRenderer.PREF_ADAPTIVE_LIGHT, ElsRenderer.PREF_ADAPTIVE_LIGHT_DEFAULT)
                + "," + colourPrefs.getBoolean(ElsRenderer.PREF_LOCAL_TONE, ElsRenderer.PREF_LOCAL_TONE_DEFAULT));
        try( ElsRecordFile file = new ElsRecordFile(new File(jobDir, MEASURE_FILE), key) ) {
            int[] lost = {0};
            boolean all = readMeasured(file, motions, lost);
            if( !motions.isEmpty() )
                resumed += ", carried on from an earlier try (" + (all ? "all" : String.valueOf(motions.size())) + " frames measured";
            if( !all ) {
                measure(motions, times, lost, file, progress);
                ByteBuffer told = ByteBuffer.allocate(8);
                told.putDouble(0, readout);
                file.add(MEASURE_END, told);
            }
            if( !resumed.isEmpty() )
                resumed += ")";
            return lost[0];
        }
    }

    private void measure(final ArrayList<double[]> motions, final ArrayList<Long> times, final int[] lost, final ElsRecordFile file, Progress progress) throws IOException {
        // carrying on: the last frame measured is seen again, to measure the next one from
        final long before = times.isEmpty() ? Long.MIN_VALUE : times.get(times.size() - 1);
        measureFrames(motions, times, lost, file, before, progress);
    }

    private void measureFrames(final ArrayList<double[]> motions, final ArrayList<Long> times, final int[] lost, final ElsRecordFile file, final long before, Progress progress) throws IOException {
        final int aw = Math.min(ANALYSIS_WIDTH, (int)Math.round(Math.sqrt(ANALYSIS_WIDTH * 360.0 * width / height)) & ~3);
        final int ah = Math.max(64, (int)Math.round(aw * (double)height / width) & ~1);
        final int program = buildProgram(VERTEX_SHADER, ANALYSIS_FRAGMENT_SHADER);
        final int posLoc = GLES20.glGetAttribLocation(program, "aPosition");
        final int texLoc = GLES20.glGetAttribLocation(program, "aTexCoord");
        final int texMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix");
        final int frameMatrixLoc = GLES20.glGetUniformLocation(program, "uFrameMatrix");
        final int sizeLoc = GLES20.glGetUniformLocation(program, "uSize");
        final int tapLoc = GLES20.glGetUniformLocation(program, "uTap");
        final int samplerLoc = GLES20.glGetUniformLocation(program, "sTex");
        int[] ids = new int[1];
        GLES20.glGenTextures(1, ids, 0);
        final int target = ids[0];
        GLES20.glGenFramebuffers(1, ids, 0);
        final int framebuffer = ids[0];
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, target);
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, aw / 4, ah, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST);
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST);
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer);
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, target, 0);
        if( GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE )
            throw new RuntimeException("analysis framebuffer incomplete");
        final FloatBuffer quadPos = floats(QUAD_POSITIONS);
        final FloatBuffer quadTex = floats(QUAD_TEXCOORDS);
        final ByteBuffer pixels = ByteBuffer.allocateDirect(aw * ah).order(ByteOrder.nativeOrder());
        final byte[] luma = new byte[aw * ah];
        final ElsMotionEstimator estimator = new ElsMotionEstimator(aw, ah, focalNorm);
        final ElsShutterMeter shutter = new ElsShutterMeter(aw, ah, focalNorm);
        estimator.setShutterMeter(shutter);
        final ElsGpuTracker[] gpu = {null};
        if( gles3 ) {
            try {
                gpu[0] = new ElsGpuTracker(aw, ah);
                estimator.setPointTracker(gpu[0]);
            }
            catch(RuntimeException e) {
                Log.e(TAG, "GPU tracker unavailable: " + e);
                trackerReport = "couldn't start (" + e.getMessage() + ")";
                gpu[0] = null;
            }
        }
        else {
            trackerReport = "not available (no OpenGL ES 3)";
        }
        try {
            decodeFrom(times.isEmpty() ? -1 : before, new FrameSink() {
                @Override
                public void frame(long ptsUs, int index) throws IOException {
                    boolean seen = ptsUs <= before;
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer);
                    GLES20.glViewport(0, 0, aw / 4, ah);
                    GLES20.glUseProgram(program);
                    GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture);
                    GLES20.glUniform1i(samplerLoc, 0);
                    GLES20.glUniformMatrix4fv(texMatrixLoc, 1, false, IDENTITY, 0);
                    GLES20.glUniformMatrix4fv(frameMatrixLoc, 1, false, texMatrix, 0);
                    GLES20.glUniform2f(sizeLoc, aw, ah);
                    GLES20.glUniform2f(tapLoc, 0.25f / aw, 0.25f / ah);
                    GLES20.glEnableVertexAttribArray(posLoc);
                    GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 0, quadPos);
                    // the analysis shader doesn't use its texture coordinates, so the driver may
                    // drop them (-1); using -1 left OpenGL error 1281 behind on every frame
                    if( texLoc >= 0 ) {
                        GLES20.glEnableVertexAttribArray(texLoc);
                        GLES20.glVertexAttribPointer(texLoc, 2, GLES20.GL_FLOAT, false, 0, quadTex);
                    }
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
                    pixels.position(0);
                    GLES20.glReadPixels(0, 0, aw / 4, ah, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels);
                    for(int row = 0; row < ah; row++) {
                        pixels.position(row * aw);
                        pixels.get(luma, (ah - 1 - row) * aw, aw);
                    }
                    noteGlErrors("analysis copy");
                    if( toneTrack != null && seen )
                        toneTrack.warm(luma, aw, ah);
                    else if( toneTrack != null )
                        toneTrack.add(luma, aw, ah);
                    if( gpu[0] != null && estimator.getTrackerState() == ElsMotionEstimator.TRACKER_REJECTED ) {
                        // turned down: stop making its pyramids
                        gpu[0].release();
                        gpu[0] = null;
                    }
                    if( gpu[0] != null ) {
                        try {
                            gpu[0].newFrame(oesTexture, texMatrix);
                            noteGlErrors("GPU pyramid");
                        }
                        catch(RuntimeException e) {
                            Log.e(TAG, "GPU pyramid failed: " + e);
                            estimator.setPointTracker(null);
                            trackerReport = "failed (" + e.getMessage() + ")";
                            gpu[0].release();
                            gpu[0] = null;
                        }
                    }
                    ElsMotionEstimator.Result result;
                    try {
                        result = estimator.estimate(luma);
                        cpuAnalysisNs += result.timeNs;
                    }
                    catch(RuntimeException e) {
                        Log.e(TAG, "motion analysis failed: " + e);
                        estimator.reset();
                        result = null;
                    }
                    if( gpu[0] != null )
                        gpu[0].endFrame();
                    if( seen )
                        return;
                    boolean wasLost = result == null || result.status == ElsMotionEstimator.STATUS_LOST;
                    if( wasLost )
                        lost[0]++;
                    double[] motion = wasLost ? null : result.rotation; // the plan fills it in from the frames around it
                    motions.add(motion);
                    times.add(ptsUs);
                    saveMeasured(file, ptsUs, wasLost, motion);
                }
            }, progress, 0.0f, 0.45f);
            readout = shutter.getReadout();
        }
        finally {
            if( estimator.getTrackerState() != ElsMotionEstimator.TRACKER_NONE )
                trackerReport = estimator.getTrackerReport()
                        + (gpu[0] != null ? String.format(Locale.US, ", %.2f ms a frame", gpu[0].getAverageTrackMs()) : "");
            if( gpu[0] != null )
                gpu[0].release();
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            GLES20.glDeleteFramebuffers(1, new int[]{framebuffer}, 0);
            GLES20.glDeleteTextures(1, new int[]{target}, 0);
            GLES20.glDeleteProgram(program);
        }
    }

    /** Makes the slowed sound, once: it is kept with the progress. */
    private void slowSound(Progress progress) throws IOException {
        File made = new File(jobDir, "sound.m4a");
        if( !made.exists() ) {
            File part = new File(jobDir, "sound.part");
            MediaExtractor extractor = newExtractor();
            try {
                extractor.selectTrack(audioTrackIndex);
                ElsSlowAudio.make(extractor, audioFormat, speed, part, progress);
                if( !part.renameTo(made) )
                    throw new IOException("can't rename the sound");
            }
            catch(CancelledException e) {
                throw e;
            }
            catch(IOException | RuntimeException e) {
                // slowing only the picture would put the sound out of step
                Log.e(TAG, "couldn't slow the sound: " + e);
                notes += ", not slowed (sound: " + e.getMessage() + ")";
                if( speed == 0.5 )
                    audioTrackIndex = -1; // slow motion without sound is still slow motion
                else
                    speed = 1.0;
                return;
            }
            finally {
                extractor.release();
            }
        }
        slowSound = made;
    }

    // ------------------------------------------------------------------ pass 2

    private static final int VIDEO_OPTIONS = 1, VIDEO_FORMAT = 2, VIDEO_FRAME = 3, VIDEO_END = 4;

    private static class EncoderChangedException extends IOException {
        EncoderChangedException() {
            super("the encoder's settings changed");
        }
    }

    /** Where the encoded frames are kept until the end, and what is in there already. */
    private static class Kept {
        ElsRecordFile file;
        byte[] options;
        MediaFormat format; // of the frames in the file, or null
        boolean all;
        long lastKeyAt = -1, lastKeyUs; // the last key frame
        int frames;
    }

    private Kept openKept() throws IOException {
        SharedPreferences p = colourPrefs;
        String key = inputKey() + "|" + focalNorm + "|" + cropZoom + "|" + (float)readout + "|" + rollingShutter + noiseCleaning + motionBlur + motionBlend + sixty + speed + calm + (level != null ? level.size() : 0) + (cut != null) + copy + "|" + soften + "|" + sharpen;
        if( p != null ) {
            StringBuilder look = new StringBuilder();
            for(float v : ElsRenderer.afterLookValues(p))
                look.append('|').append(v);
            key += look;
        }
        else if( toneTrack != null ) {
            key += "|dark" + flat;
        }
        final Kept kept = new Kept();
        kept.file = new ElsRecordFile(new File(jobDir, VIDEO_FILE), key);
        kept.file.scan(new ElsRecordFile.Visitor() {
            @Override
            public void record(int type, long at, int length) throws IOException {
                if( type == VIDEO_OPTIONS ) {
                    kept.options = kept.file.read(at, length);
                }
                else if( type == VIDEO_FORMAT ) {
                    kept.format = readFormat(kept.file.read(at, length));
                }
                else if( type == VIDEO_FRAME ) {
                    kept.frames++;
                    ByteBuffer head = ByteBuffer.wrap(kept.file.read(at, 12));
                    if( (head.getInt(8) & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0 ) {
                        kept.lastKeyAt = at;
                        kept.lastKeyUs = head.getLong(0);
                    }
                }
                else if( type == VIDEO_END ) {
                    kept.all = true;
                }
            }
        });
        return kept;
    }

    private static final String[] FORMAT_NUMBERS = {MediaFormat.KEY_WIDTH, MediaFormat.KEY_HEIGHT, "color-standard", "color-range", "color-transfer"};

    /** What the .mp4 needs to know about the frames. */
    private static byte[] writeFormat(MediaFormat format) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        DataOutputStream out = new DataOutputStream(bytes);
        out.writeUTF(format.getString(MediaFormat.KEY_MIME));
        for(String key : FORMAT_NUMBERS) {
            out.writeBoolean(format.containsKey(key));
            if( format.containsKey(key) )
                out.writeInt(format.getInteger(key));
        }
        for(int i = 0; i < 3; i++) {
            ByteBuffer csd = format.getByteBuffer("csd-" + i);
            byte[] data = new byte[csd != null ? csd.remaining() : 0];
            if( csd != null )
                csd.duplicate().get(data);
            out.writeInt(data.length);
            out.write(data);
        }
        return bytes.toByteArray();
    }

    private static MediaFormat readFormat(byte[] data) throws IOException {
        DataInputStream in = new DataInputStream(new ByteArrayInputStream(data));
        MediaFormat format = new MediaFormat();
        format.setString(MediaFormat.KEY_MIME, in.readUTF());
        for(String key : FORMAT_NUMBERS) {
            if( in.readBoolean() )
                format.setInteger(key, in.readInt());
        }
        for(int i = 0; i < 3; i++) {
            byte[] csd = new byte[in.readInt()];
            in.readFully(csd);
            if( csd.length > 0 )
                format.setByteBuffer("csd-" + i, ByteBuffer.wrap(csd));
        }
        return format;
    }

    private Kept kept;
    private int skipTo; // the first output frame that still has to be encoded

    /** The time of output frame j: with 60 fps, every second one is halfway between two. */
    private long outTime(int j) {
        long t;
        if( !sixty )
            t = times.get(j);
        else if( j % 2 == 0 )
            t = times.get(j / 2);
        else
            t = (times.get(j / 2) + times.get(j / 2 + 1)) / 2;
        return speed == 1.0 ? t : Math.round(t / speed);
    }

    private void render(ElsWarp warp, ElsOfflinePath path, double fps, Progress progress) throws IOException {
        kept = openKept();
        try {
            if( !kept.all )
                draw(warp, path, fps, progress);
            join(progress);
            progress.onProgress(1.0f);
        }
        finally {
            kept.file.close();
        }
    }

    /** Draws and encodes the frames that aren't in the file yet. */
    private void draw(ElsWarp warp, ElsOfflinePath path, double fps, final Progress progress) throws IOException {
        MediaCodec encoder = null;
        Surface encoderSurface = null;
        EGLSurface window = EGL14.EGL_NO_SURFACE;
        Drawer made = null;
        try {
            final Drawer drawer = new Drawer(warp, path);
            made = drawer;
            makePost();
            // what this phone managed this time (e.g. no memory for the blend): the frames must match
            byte[] options = (motionBlend + "," + sixty + "," + (toneTrack != null) + "," + drawer.hasStore()).getBytes("UTF-8");
            final int n = times.size();
            int outputs = sixty ? 2 * n - 1 : n;
            skipTo = 0;
            if( kept.format != null && kept.lastKeyAt >= 0 && java.util.Arrays.equals(options, kept.options) ) {
                // the frames after the last key frame may be incomplete: from there again
                int low = 0, high = outputs - 1;
                while( low < high ) {
                    int mid = (low + high) / 2;
                    if( outTime(mid) < kept.lastKeyUs - 1000 )
                        low = mid + 1;
                    else
                        high = mid;
                }
                skipTo = low;
            }
            if( skipTo > 0 ) {
                kept.file.cutBefore(kept.lastKeyAt);
                resumed += ", " + skipTo + " of " + outputs + " frames were already drawn";
            }
            else {
                kept.file.clear();
                kept.format = null;
                kept.file.add(VIDEO_OPTIONS, ByteBuffer.wrap(options));
            }

            double outFps = fps * (sixty ? 2 : 1) * speed;
            String inMime = videoFormat.getString(MediaFormat.KEY_MIME);
            String[] mimes = MediaFormat.MIMETYPE_VIDEO_HEVC.equals(inMime) ?
                    new String[]{MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC} : new String[]{MediaFormat.MIMETYPE_VIDEO_AVC};
            if( kept.format != null )
                mimes = new String[]{kept.format.getString(MediaFormat.KEY_MIME)};
            RuntimeException last = null;
            for(String mime : mimes) {
                // some encoders turn down 60 at this size, though here they needn't keep up:
                // ask for the filmed rate then (the times say what it really is)
                for(int t = 0; t < (sixty ? 2 : 1) && encoder == null; t++) {
                    try {
                        MediaCodec codec = MediaCodec.createEncoderByType(mime);
                        try {
                            codec.configure(encoderFormat(mime, codec, outFps, t == 0 ? outFps : fps), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                        }
                        catch(RuntimeException e) {
                            codec.release();
                            throw e;
                        }
                        encoder = codec;
                    }
                    catch(IOException | RuntimeException e) {
                        Log.e(TAG, "encoder " + mime + " failed: " + e);
                        last = e instanceof RuntimeException ? (RuntimeException)e : new RuntimeException(e);
                    }
                }
                if( encoder != null )
                    break;
            }
            if( encoder == null )
                throw new IOException("no video encoder for " + width + " x " + height + (last != null ? ": " + last.getMessage() : ""));
            encoderSurface = encoder.createInputSurface();
            encoder.start();
            window = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, encoderSurface, new int[]{EGL14.EGL_NONE}, 0);
            if( window == EGL14.EGL_NO_SURFACE || !EGL14.eglMakeCurrent(eglDisplay, window, window, eglContext) )
                throw new RuntimeException("can't draw into the encoder");

            final EGLSurface target = window;
            final MediaCodec enc = encoder;
            final int first = sixty ? skipTo / 2 : skipTo; // the first frame needed
            final int[] lastIndex = {-1};
            decodeFrom(first > 1 ? times.get(first - 1) : -1, new FrameSink() {
                @Override
                public void frame(long ptsUs, int index) throws IOException {
                    if( index >= n || index < first - 1 )
                        return;
                    // keep a copy of each frame, so a frame can be drawn with both its
                    // neighbours (noise cleaning): frame index - 1 is drawn now
                    if( !drawer.hasStore() ) {
                        if( index >= first )
                            present(drawer, index, false, target, enc);
                        return;
                    }
                    drawer.store(index);
                    if( index - 1 >= first )
                        present(drawer, index - 1, true, target, enc);
                    lastIndex[0] = index;
                }
            }, progress, 0.45f, 0.97f);
            if( lastIndex[0] >= first )
                present(drawer, lastIndex[0], false, target, encoder);
            if( post != null && (motionBlend || sixty) && postIndex >= 0 )
                finish(postIndex, false, target, encoder);
            encoder.signalEndOfInputStream();
            drainEncoder(encoder, true);
            if( kept.format == null )
                throw new IOException("the encoder produced nothing");
            kept.file.add(VIDEO_END);
        }
        finally {
            if( made != null )
                made.release();
            if( eglDisplay != EGL14.EGL_NO_DISPLAY )
                EGL14.eglMakeCurrent(eglDisplay, pbuffer, pbuffer, eglContext);
            if( window != EGL14.EGL_NO_SURFACE )
                EGL14.eglDestroySurface(eglDisplay, window);
            if( encoder != null ) {
                try {
                    encoder.stop();
                }
                catch(RuntimeException e) {
                    Log.e(TAG, "encoder stop: " + e);
                }
                encoder.release();
            }
            if( encoderSurface != null )
                encoderSurface.release();
        }
    }

    /** Puts the encoded frames and the sound together as an .mp4. */
    private void join(final Progress progress) throws IOException {
        final Muxing mux = new Muxing();
        try {
            mux.muxer = new MediaMuxer(output.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            readMetadata(mux.muxer);
            MediaFormat sound = null;
            if( slowSound != null ) {
                mux.audio = new MediaExtractor();
                mux.audio.setDataSource(slowSound.getAbsolutePath());
                mux.audio.selectTrack(0);
                sound = mux.audio.getTrackFormat(0);
            }
            else if( audioTrackIndex >= 0 ) {
                mux.audio = newExtractor();
                mux.audio.selectTrack(audioTrackIndex);
                sound = audioFormat;
            }
            mux.videoTrack = mux.muxer.addTrack(kept.format);
            if( sound != null ) {
                int max = sound.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE) ? sound.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) : 0;
                mux.audioBuffer = ByteBuffer.allocateDirect(Math.max(max, 256 * 1024));
                mux.audioTrack = mux.muxer.addTrack(sound);
            }
            mux.muxer.start();
            mux.started = true;
            final MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            final ByteBuffer[] data = {ByteBuffer.allocateDirect(1024 * 1024)};
            kept.file.scan(new ElsRecordFile.Visitor() {
                @Override
                public void record(int type, long at, int length) throws IOException {
                    if( type != VIDEO_FRAME )
                        return;
                    if( progress.isCancelled() )
                        throw new CancelledException();
                    if( data[0].capacity() < length )
                        data[0] = ByteBuffer.allocateDirect(length * 3 / 2);
                    kept.file.read(at, length, data[0]);
                    info.set(12, length - 12, data[0].getLong(0), data[0].getInt(8));
                    mux.muxer.writeSampleData(mux.videoTrack, data[0], info);
                    copyAudio(mux, info.presentationTimeUs); // keep the two interleaved
                }
            });
            copyAudio(mux, Long.MAX_VALUE);
            // this writes the file's index: if it fails (e.g. storage full) the file can't be played
            mux.started = false;
            try {
                mux.muxer.stop();
            }
            catch(RuntimeException e) {
                throw new IOException("couldn't complete the file: " + e.getMessage());
            }
        }
        finally {
            if( mux.audio != null )
                mux.audio.release();
            if( mux.muxer != null ) {
                try {
                    if( mux.started )
                        mux.muxer.stop();
                }
                catch(RuntimeException e) {
                    Log.e(TAG, "muxer stop: " + e);
                }
                mux.muxer.release();
            }
        }
    }

    private void present(Drawer drawer, int index, boolean haveNext, EGLSurface target, MediaCodec encoder) throws IOException {
        drawer.draw(index, haveNext, post != null ? post.getTarget(index) : 0);
        if( post == null ) {
            encode(index, target, encoder);
            return;
        }
        post.sceneDone(index);
        // the motion blend and the halfway frames need the next frame: they run one frame behind
        if( !motionBlend && !sixty )
            finish(index, false, target, encoder);
        else if( postIndex >= 0 )
            finish(postIndex, true, target, encoder);
        postIndex = index;
    }

    private ElsFinishPost post; // null if there is nothing to do after stabilizing
    private int postIndex = -1; // the last frame stabilized

    private void makePost() {
        post = null;
        postIndex = -1;
        if( !motionBlend && !sixty && toneTrack == null )
            return;
        // with less memory than hoped: first without the motion blend, then 60 fps, then without any
        while( motionBlend || sixty || toneTrack != null ) {
            try {
                post = new ElsFinishPost(width, height, motionBlend, sixty, toneTrack,
                        colourPrefs != null ? ElsRenderer.afterLookValues(colourPrefs) : flat ? ElsFinishPost.FLAT_LOOK : ElsFinishPost.NO_LOOK, cropZoom);
                postNote = (motionBlend ? "blend " : "") + (sixty ? "60 fps " : "") + (toneTrack == null ? "" : colourPrefs != null ? "colour" : "light");
                return;
            }
            catch(RuntimeException e) {
                Log.e(TAG, "no motion blend or colour: " + e);
                postNote = "couldn't start (" + e.getMessage() + ")";
                noteGlErrors("motion blend and colour");
                if( motionBlend )
                    motionBlend = false;
                else if( sixty )
                    sixty = false;
                else
                    toneTrack = null;
            }
        }
    }

    private void finish(int index, boolean haveNext, EGLSurface target, MediaCodec encoder) throws IOException {
        int[] v = view(index);
        post.setView(v[0], v[1], v[2], v[3]);
        post.draw(index, haveNext);
        encode(sixty ? 2 * index : index, target, encoder);
        if( sixty && haveNext ) {
            post.drawHalfway(index);
            encode(2 * index + 1, target, encoder);
        }
    }

    private void encode(int output, EGLSurface target, MediaCodec encoder) throws IOException {
        if( output < skipTo )
            return; // there from an earlier try
        EGLExt.eglPresentationTimeANDROID(eglDisplay, target, outTime(output) * 1000L);
        if( !EGL14.eglSwapBuffers(eglDisplay, target) )
            throw new IOException("eglSwapBuffers failed: " + EGL14.eglGetError());
        drainEncoder(encoder, false);
    }

    /** With OpenGL ES 3 the frames are kept as brightness at full size and colour at half
     *  size, as video is anyway: 1.5 bytes a pixel instead of 4. */
    private static final String LUMA_FRAGMENT = splitFragment("vec4(dot(c, vec3(0.299, 0.587, 0.114)), 0.0, 0.0, 1.0)");
    private static final String CHROMA_FRAGMENT = splitFragment(
            "vec4(dot(c, vec3(-0.168736, -0.331264, 0.5)) + 0.50196, dot(c, vec3(0.5, -0.418688, -0.081312)) + 0.50196, 0.0, 1.0)");

    private static String splitFragment(String value) {
        return "#extension GL_OES_EGL_image_external : require\n" +
                PRECISE +
                "varying vec2 vTex;\n" +
                "uniform samplerExternalOES sTex;\n" +
                "void main() {\n" +
                "    vec3 c = texture2D(sTex, vTex).rgb;\n" +
                "    gl_FragColor = " + value + ";\n" +
                "}\n";
    }

    /** Pass 2's drawing: keeps the last three frames as textures and draws a frame through
     *  the stabilization warp, cleaned with its neighbours and with motion blur. */
    private class Drawer {
        private static final String VERTEX =
                "attribute vec4 aPosition;\n" +
                "attribute vec2 aTex;\n" +
                "attribute vec2 aPrev;\n" +
                "attribute vec2 aNext;\n" +
                "varying vec2 vTex;\n" +
                "varying vec2 vPrev;\n" +
                "varying vec2 vNext;\n" +
                "void main() {\n" +
                "    gl_Position = aPosition;\n" +
                "    vTex = aTex;\n" +
                "    vPrev = aPrev;\n" +
                "    vNext = aNext;\n" +
                "}\n";
        // noise cleaning: each neighbour counts half as much as the frame itself where it
        // matches, and fades out where it differs by more than noise (movement, or parallax
        // the rotation can't line up), as ElsTemporalNr
        private String fragment(boolean compact) {
            return PRECISE +
                (compact ? "vec3 colour(float y, vec2 cc) {\n" +
                "    cc -= 0.50196;\n" +
                "    return vec3(y + 1.402 * cc.y, y - 0.344136 * cc.x - 0.714136 * cc.y, y + 1.772 * cc.x);\n" +
                "}\n" : "") +
                "varying vec2 vTex;\n" +
                "varying vec2 vPrev;\n" +
                "varying vec2 vNext;\n" +
                "uniform sampler2D sCur;\n" +
                "uniform sampler2D sPrev;\n" +
                "uniform sampler2D sNext;\n" +
                (compact ? "uniform sampler2D sCurC;\nuniform sampler2D sPrevC;\nuniform sampler2D sNextC;\n" : "") +
                "uniform float uPrevOn;\n" +
                "uniform float uNextOn;\n" +
                "uniform float uAlpha;\n" +
                "uniform vec2 uTexel;\n" +
                "uniform float uSoften;\n" +
                "uniform float uSharpen;\n" +
                ElsSharpen.FUNCTION +
                "// the average brightness of the pixels around: see ElsTemporalNr.patchWeight()\n" +
                "float patchCur() { return (" + patch("sCur", "vTex") + ") * 0.25; }\n" +
                "float patchPrev() { return (" + patch("sPrev", "vPrev") + ") * 0.25; }\n" +
                "float patchNext() { return (" + patch("sNext", "vNext") + ") * 0.25; }\n" +
                "float agree(vec3 c, vec3 o, float pc, float po) {\n" +
                "    vec3 e = abs(c - o);\n" +
                "    float k = mix(" + ElsTemporalNr.DARK_SHARE + ", 1.0, clamp(pc / " + ElsTemporalNr.FULL_FROM + ", 0.0, 1.0));\n" +
                "    return " + ElsTemporalNr.MAX_BLEND + " * (1.0 - smoothstep(" + ElsTemporalNr.PATCH_LOW + " * k, " + ElsTemporalNr.PATCH_HIGH + " * k, abs(pc - po)))\n" +
                "            * (1.0 - smoothstep(" + ElsTemporalNr.LOW + ", " + ElsTemporalNr.HIGH + ", max(e.r, max(e.g, e.b))));\n" +
                "}\n" +
                "void main() {\n" +
                "    vec3 c = " + read("sCur", "vTex") + ";\n" +
                "    vec3 sum = c;\n" +
                "    float w = 1.0;\n" +
                "    float pc = uPrevOn + uNextOn > 0.5 ? patchCur() : 0.0;\n" +
                "    if (uPrevOn > 0.5) {\n" +
                "        vec3 p = " + read("sPrev", "vPrev") + ";\n" +
                "        float a = agree(c, p, pc, patchPrev());\n" +
                "        sum += a * p; w += a;\n" +
                "    }\n" +
                "    if (uNextOn > 0.5) {\n" +
                "        vec3 n = " + read("sNext", "vNext") + ";\n" +
                "        float a = agree(c, n, pc, patchNext());\n" +
                "        sum += a * n; w += a;\n" +
                "    }\n" +
                "    c = sum / w;\n" +
                "    if (uSoften > 0.0 || uSharpen > 0.0) {\n" +
                "        // on the brightness of the frame itself, as while filming (ElsRenderer)\n" +
                "        float y = " + grey("vTex") + ";\n" +
                "        float l = " + grey("vTex - vec2(uTexel.x, 0.0)") + ";\n" +
                "        float r = " + grey("vTex + vec2(uTexel.x, 0.0)") + ";\n" +
                "        float u = " + grey("vTex - vec2(0.0, uTexel.y)") + ";\n" +
                "        float d = " + grey("vTex + vec2(0.0, uTexel.y)") + ";\n" +
                "        float avg = (l + r + u + d) * 0.25;\n" +
                "        c += uSoften * (avg - y) + uSharpen * elsSharpen(y, avg, min(min(l, r), min(u, d)), max(max(l, r), max(u, d)));\n" +
                "    }\n" +
                "    gl_FragColor = vec4(clamp(c, 0.0, 1.0), uAlpha);\n" +
                "}\n";
        }

        private String patch(String sampler, String at) {
            StringBuilder sb = new StringBuilder();
            for(String way : new String[]{"vec2(1.5, 0.5)", "vec2(-0.5, 1.5)", "vec2(-1.5, -0.5)", "vec2(0.5, -1.5)"}) {
                String read = "texture2D(" + sampler + ", " + at + " + uTexel * " + way + ")";
                sb.append(sb.length() > 0 ? " + " : "").append(compact ? read + ".r" : "dot(" + read + ".rgb, vec3(0.299, 0.587, 0.114))");
            }
            return sb.toString();
        }

        private String grey(String at) {
            return compact ? "texture2D(sCur, " + at + ").r" : "dot(texture2D(sCur, " + at + ").rgb, vec3(0.299, 0.587, 0.114))";
        }

        private String read(String sampler, String at) {
            return compact ? "colour(texture2D(" + sampler + ", " + at + ").r, texture2D(" + sampler + "C, " + at + ").rg)"
                    : "texture2D(" + sampler + ", " + at + ").rgb";
        }

        // without the frame store: straight from the decoder, no noise cleaning
        private static final String DIRECT_FRAGMENT =
                "#extension GL_OES_EGL_image_external : require\n" +
                PRECISE +
                "varying vec2 vTex;\n" +
                "uniform samplerExternalOES sTex;\n" +
                "uniform mat4 uFrameMatrix;\n" +
                "uniform float uAlpha;\n" +
                "void main() {\n" +
                "    gl_FragColor = vec4(texture2D(sTex, (uFrameMatrix * vec4(vTex, 0.0, 1.0)).xy).rgb, uAlpha);\n" +
                "}\n";
        private static final String COPY_FRAGMENT =
                "#extension GL_OES_EGL_image_external : require\n" +
                PRECISE +
                "varying vec2 vTex;\n" +
                "uniform samplerExternalOES sTex;\n" +
                "void main() {\n" +
                "    gl_FragColor = vec4(texture2D(sTex, vTex).rgb, 1.0);\n" +
                "}\n";

        private final boolean compact = gles3;
        private final int[] ringC = new int[3], ringCFbo = new int[3];
        private int chromaProgram;
        private final int curC, prevC, nextC;
        private final ElsWarp warp;
        private final ElsOfflinePath path;
        private final int frames;
        private final int[] ring = new int[3], ringFbo = new int[3];
        private final int[] ringIndex = {-1, -1, -1};
        private final int program, copyProgram, directProgram;
        private boolean hasStore;
        private final int posLoc, texLoc, prevLoc, nextLoc;
        private final int curSampler, prevSampler, nextSampler, prevOnLoc, nextOnLoc, alphaLoc;
        private final FloatBuffer meshPos, quadPos, quadTex;
        private final ShortBuffer meshIdx;
        private final int indexCount;
        private final float[] meshTex, meshPrev, meshNext;
        private final FloatBuffer meshTexBuffer, meshPrevBuffer, meshNextBuffer;
        private final double pixelsPerRadian;

        Drawer(ElsWarp warp, ElsOfflinePath path) {
            this.warp = warp;
            this.path = path;
            this.frames = path.getFrameCount();
            // the output is the crop scaled up to the full size
            this.pixelsPerRadian = warp.getFocal() * warp.getCropZoom();
            program = buildProgram(VERTEX, fragment(compact));
            curC = GLES20.glGetUniformLocation(program, "sCurC");
            prevC = GLES20.glGetUniformLocation(program, "sPrevC");
            nextC = GLES20.glGetUniformLocation(program, "sNextC");
            posLoc = GLES20.glGetAttribLocation(program, "aPosition");
            texLoc = GLES20.glGetAttribLocation(program, "aTex");
            prevLoc = GLES20.glGetAttribLocation(program, "aPrev");
            nextLoc = GLES20.glGetAttribLocation(program, "aNext");
            curSampler = GLES20.glGetUniformLocation(program, "sCur");
            prevSampler = GLES20.glGetUniformLocation(program, "sPrev");
            nextSampler = GLES20.glGetUniformLocation(program, "sNext");
            prevOnLoc = GLES20.glGetUniformLocation(program, "uPrevOn");
            nextOnLoc = GLES20.glGetUniformLocation(program, "uNextOn");
            alphaLoc = GLES20.glGetUniformLocation(program, "uAlpha");
            copyProgram = buildProgram(VERTEX_SHADER, compact ? LUMA_FRAGMENT : COPY_FRAGMENT);
            if( compact )
                chromaProgram = buildProgram(VERTEX_SHADER, CHROMA_FRAGMENT);
            meshPos = floats(ElsWarp.meshPositions());
            short[] indices = ElsWarp.meshIndices();
            meshIdx = ByteBuffer.allocateDirect(indices.length * 2).order(ByteOrder.nativeOrder()).asShortBuffer();
            meshIdx.put(indices).position(0);
            indexCount = indices.length;
            int n = ElsWarp.meshPositions().length;
            meshTex = new float[n];
            meshPrev = new float[n];
            meshNext = new float[n];
            meshTexBuffer = floats(meshTex);
            meshPrevBuffer = floats(meshPrev);
            meshNextBuffer = floats(meshNext);
            quadPos = floats(QUAD_POSITIONS);
            quadTex = floats(QUAD_TEXCOORDS);
            directProgram = buildProgram(VERTEX, DIRECT_FRAGMENT);
            noteGlErrors("before the frame store"); // not to be blamed on it
            boolean complete = true;
            GLES20.glGenTextures(3, ring, 0);
            GLES20.glGenFramebuffers(3, ringFbo, 0);
            if( compact ) {
                GLES20.glGenTextures(3, ringC, 0);
                GLES20.glGenFramebuffers(3, ringCFbo, 0);
            }
            for(int i = 0; i < 3; i++) {
                if( compact ) {
                    complete &= storeTexture(ring[i], ringFbo[i], GLES30.GL_R8, GLES30.GL_RED, width, height);
                    complete &= storeTexture(ringC[i], ringCFbo[i], GLES30.GL_RG8, GLES30.GL_RG, (width + 1) / 2, (height + 1) / 2);
                }
                else {
                    complete &= storeTexture(ring[i], ringFbo[i], GLES20.GL_RGBA, GLES20.GL_RGBA, width, height);
                }
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
            int error = noteGlErrors("frame store");
            if( error != GLES20.GL_NO_ERROR || !complete ) {
                // e.g. out of memory: finish without noise cleaning rather than not at all
                GLES20.glDeleteFramebuffers(3, ringFbo, 0);
                GLES20.glDeleteTextures(3, ring, 0);
                deleteChroma();
                hasStore = false;
                frameStore = "couldn't be made (" + (complete ? "OpenGL error " + error : "incomplete") + "), drawn without noise cleaning";
            }
            else {
                hasStore = true;
                frameStore = compact ? "3 frames, compact" : "3 frames";
            }
        }

        private boolean storeTexture(int texture, int framebuffer, int internalFormat, int format, int w, int h) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
            GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, internalFormat, w, h, 0, format, GLES20.GL_UNSIGNED_BYTE, null);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer);
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, texture, 0);
            return GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE;
        }

        private void deleteChroma() {
            if( compact ) {
                GLES20.glDeleteTextures(3, ringC, 0);
                GLES20.glDeleteFramebuffers(3, ringCFbo, 0);
            }
        }

        boolean hasStore() {
            return hasStore;
        }

        private void copy(int copyProgram, int framebuffer, int w, int h) {
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer);
            GLES20.glViewport(0, 0, w, h);
            GLES20.glUseProgram(copyProgram);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture);
            GLES20.glUniform1i(GLES20.glGetUniformLocation(copyProgram, "sTex"), 0);
            GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(copyProgram, "uTexMatrix"), 1, false, texMatrix, 0);
            int pos = GLES20.glGetAttribLocation(copyProgram, "aPosition");
            int tc = GLES20.glGetAttribLocation(copyProgram, "aTexCoord");
            GLES20.glEnableVertexAttribArray(pos);
            GLES20.glVertexAttribPointer(pos, 2, GLES20.GL_FLOAT, false, 0, quadPos);
            GLES20.glEnableVertexAttribArray(tc);
            GLES20.glVertexAttribPointer(tc, 2, GLES20.GL_FLOAT, false, 0, quadTex);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(pos);
            GLES20.glDisableVertexAttribArray(tc);
        }

        /** Copies the decoder's current frame (frame index) into the store. */
        void store(int index) {
            int slot = index % 3;
            copy(copyProgram, ringFbo[slot], width, height);
            if( compact )
                copy(chromaProgram, ringCFbo[slot], (width + 1) / 2, (height + 1) / 2);
            ringIndex[slot] = index;
        }

        /** Draws frame index into the framebuffer (0 is the current surface): from the store (which must hold it),
         *  or without one from the decoder's current frame. */
        void draw(int index, boolean haveNext, int framebuffer) {
            boolean direct = !hasStore;
            int cur = index % 3;
            int prev = (index + 2) % 3, next = (index + 1) % 3;
            boolean usePrev = !direct && noiseCleaning && index >= 1 && ringIndex[prev] == index - 1;
            boolean useNext = !direct && noiseCleaning && haveNext && ringIndex[next] == index + 1;
            if( usePrev || useNext )
                nrFrames++;
            int k = Math.min(index, frames - 1);
            double[] rate = rollingShutter ? path.rate(k) : null;
            int samples = 1;
            if( motionBlur && !motionBlend ) { // the motion blend does the camera's movement too
                double px = path.blurAngle(k, SHUTTER) * pixelsPerRadian;
                samples = Math.max(1, Math.min(MAX_BLUR_SAMPLES, (int)Math.ceil(px / BLUR_STEP_PX)));
            }
            double[][] corrections = path.blurCorrections(k, SHUTTER, samples);
            double[] toPrev = usePrev ? path.relative(k, k - 1) : null;
            double[] toNext = useNext ? path.relative(k, k + 1) : null;
            blurDraws += samples;

            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, framebuffer);
            int[] v = framebuffer == 0 ? view(index) : new int[]{0, 0, width, height};
            GLES20.glViewport(v[0], v[1], v[2], v[3]);
            int alpha;
            int posLoc, texLoc, prevLoc, nextLoc;
            if( direct ) {
                GLES20.glUseProgram(directProgram);
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexture);
                GLES20.glUniform1i(GLES20.glGetUniformLocation(directProgram, "sTex"), 0);
                GLES20.glUniformMatrix4fv(GLES20.glGetUniformLocation(directProgram, "uFrameMatrix"), 1, false, texMatrix, 0);
                alpha = GLES20.glGetUniformLocation(directProgram, "uAlpha");
                posLoc = GLES20.glGetAttribLocation(directProgram, "aPosition");
                texLoc = GLES20.glGetAttribLocation(directProgram, "aTex");
                prevLoc = -1;
                nextLoc = -1;
            }
            else {
                GLES20.glUseProgram(program);
                bind(0, ring[cur], curSampler);
                bind(1, ring[usePrev ? prev : cur], prevSampler);
                bind(2, ring[useNext ? next : cur], nextSampler);
                if( compact ) {
                    bind(3, ringC[cur], curC);
                    bind(4, ringC[usePrev ? prev : cur], prevC);
                    bind(5, ringC[useNext ? next : cur], nextC);
                }
                GLES20.glUniform1f(prevOnLoc, usePrev ? 1.0f : 0.0f);
                GLES20.glUniform1f(nextOnLoc, useNext ? 1.0f : 0.0f);
                GLES20.glUniform2f(GLES20.glGetUniformLocation(program, "uTexel"), 1.0f / width, 1.0f / height);
                GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uSoften"), soften);
                GLES20.glUniform1f(GLES20.glGetUniformLocation(program, "uSharpen"), sharpen);
                alpha = alphaLoc;
                posLoc = this.posLoc;
                texLoc = this.texLoc;
                prevLoc = this.prevLoc;
                nextLoc = this.nextLoc;
            }
            GLES20.glEnableVertexAttribArray(posLoc);
            GLES20.glVertexAttribPointer(posLoc, 2, GLES20.GL_FLOAT, false, 0, meshPos);
            for(int i = 0; i < samples; i++) {
                double[] c = corrections[i];
                warp.meshTexCoords(c, rate, meshTex);
                upload(meshTexBuffer, meshTex, texLoc);
                if( toPrev != null ) {
                    warp.meshTexCoords(ElsMath.mul(toPrev, c), rate, meshPrev);
                    upload(meshPrevBuffer, meshPrev, prevLoc);
                }
                else {
                    upload(meshTexBuffer, meshTex, prevLoc);
                }
                if( toNext != null ) {
                    warp.meshTexCoords(ElsMath.mul(toNext, c), rate, meshNext);
                    upload(meshNextBuffer, meshNext, nextLoc);
                }
                else {
                    upload(meshTexBuffer, meshTex, nextLoc);
                }
                // a running average of the draws: draw i counts 1 / (i + 1)
                if( i == 0 ) {
                    GLES20.glDisable(GLES20.GL_BLEND);
                }
                else {
                    GLES20.glEnable(GLES20.GL_BLEND);
                    GLES20.glBlendFunc(GLES20.GL_SRC_ALPHA, GLES20.GL_ONE_MINUS_SRC_ALPHA);
                }
                GLES20.glUniform1f(alpha, 1.0f / (i + 1));
                GLES20.glDrawElements(GLES20.GL_TRIANGLES, indexCount, GLES20.GL_UNSIGNED_SHORT, meshIdx);
            }
            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glDisableVertexAttribArray(posLoc);
            disable(texLoc);
            disable(prevLoc);
            disable(nextLoc);
        }

        private void bind(int unit, int texture, int sampler) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit);
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture);
            GLES20.glUniform1i(sampler, unit);
        }

        private void upload(FloatBuffer buffer, float[] values, int loc) {
            if( loc < 0 )
                return; // optimised away (e.g. noise cleaning off)
            buffer.position(0);
            buffer.put(values).position(0);
            GLES20.glEnableVertexAttribArray(loc);
            GLES20.glVertexAttribPointer(loc, 2, GLES20.GL_FLOAT, false, 0, buffer);
        }

        private void disable(int loc) {
            if( loc >= 0 )
                GLES20.glDisableVertexAttribArray(loc);
        }

        void release() {
            if( hasStore ) {
                GLES20.glDeleteTextures(3, ring, 0);
                GLES20.glDeleteFramebuffers(3, ringFbo, 0);
                deleteChroma();
                GLES20.glDeleteProgram(chromaProgram);
            }
            GLES20.glDeleteProgram(directProgram);
            GLES20.glDeleteProgram(program);
            GLES20.glDeleteProgram(copyProgram);
        }
    }

    private static class Muxing {
        MediaMuxer muxer;
        boolean started;
        int videoTrack = -1, audioTrack = -1;
        MediaExtractor audio;
        ByteBuffer audioBuffer;
        boolean audioDone;
        final MediaCodec.BufferInfo audioInfo = new MediaCodec.BufferInfo();
    }

    private MediaFormat encoderFormat(String mime, MediaCodec codec, double fps, double askFps) {
        MediaFormat format = MediaFormat.createVideoFormat(mime, outWidth, outHeight);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        // generous: re-encoding a video costs some quality; at least what it was filmed at,
        // plus a quarter, and never less than about 0.2 bits per pixel
        long target = Math.max((long)(filmedBitrate * (sixty ? 1.5 : 1.25)), (long)(width * (long)height * fps * (sixty ? 0.13 : 0.2)));
        target = Math.min(target, 100000000L);
        try {
            MediaCodecInfo.VideoCapabilities caps = codec.getCodecInfo().getCapabilitiesForType(mime).getVideoCapabilities();
            if( caps != null )
                target = Math.min(target, caps.getBitrateRange().getUpper());
        }
        catch(RuntimeException e) {
            Log.e(TAG, "no encoder capabilities: " + e);
        }
        if( copy ) // as much as makes a difference where it is squeezed again anyway
            target = Math.min(target, fps > 45.0 ? 24000000L : 16000000L);
        finishedBitrate = (int)target;
        format.setInteger(MediaFormat.KEY_BIT_RATE, (int)target);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, Math.max(1, (int)Math.round(askFps)));
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        return format;
    }

    private final ByteBuffer frameHead = ByteBuffer.allocate(12);

    /** Moves encoded frames to the file. */
    private void drainEncoder(MediaCodec encoder, boolean endOfStream) throws IOException {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        int waits = 0;
        while( true ) {
            int out = encoder.dequeueOutputBuffer(info, endOfStream ? TIMEOUT_US : 0);
            if( out == MediaCodec.INFO_TRY_AGAIN_LATER ) {
                if( !endOfStream )
                    return;
                if( ++waits > 300 ) // about 3 s
                    throw new IOException("encoder didn't finish");
                continue;
            }
            if( out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ) {
                byte[] format = writeFormat(encoder.getOutputFormat());
                if( kept.format == null ) {
                    kept.file.add(VIDEO_FORMAT, ByteBuffer.wrap(format));
                    kept.format = readFormat(format);
                }
                else if( !java.util.Arrays.equals(format, writeFormat(kept.format)) ) {
                    throw new EncoderChangedException();
                }
                continue;
            }
            if( out < 0 )
                continue;
            ByteBuffer data = encoder.getOutputBuffer(out);
            if( (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 )
                info.size = 0; // in the format already
            if( info.size > 0 && data != null ) {
                if( kept.format == null )
                    throw new IOException("encoder output before its format");
                data.position(info.offset);
                data.limit(info.offset + info.size);
                frameHead.clear();
                frameHead.putLong(info.presentationTimeUs).putInt(info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME).flip();
                kept.file.add(VIDEO_FRAME, frameHead, data);
            }
            encoder.releaseOutputBuffer(out, false);
            if( (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 )
                return;
        }
    }

    /** Copies the audio, unchanged, up to time untilUs. */
    private static void copyAudio(Muxing mux, long untilUs) {
        if( mux.audio == null || mux.audioDone || !mux.started || mux.audioTrack < 0 )
            return;
        while( true ) {
            long time = mux.audio.getSampleTime();
            if( time < 0 ) {
                mux.audioDone = true;
                return;
            }
            if( time > untilUs )
                return;
            mux.audioBuffer.clear();
            int size = mux.audio.readSampleData(mux.audioBuffer, 0);
            if( size < 0 ) {
                mux.audioDone = true;
                return;
            }
            int flags = (mux.audio.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0 ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
            mux.audioInfo.set(0, size, time, flags);
            mux.muxer.writeSampleData(mux.audioTrack, mux.audioBuffer, mux.audioInfo);
            mux.audio.advance();
        }
    }

    /** Keeps the rotation (how the video is turned for playback) and the location. */
    private void readMetadata(MediaMuxer muxer) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        ParcelFileDescriptor pfd = null;
        try {
            if( "file".equals(input.getScheme()) ) {
                retriever.setDataSource(input.getPath());
            }
            else {
                pfd = context.getContentResolver().openFileDescriptor(input, "r");
                if( pfd == null )
                    return;
                retriever.setDataSource(pfd.getFileDescriptor());
            }
            int rotation = 0;
            if( inputRotation >= 0 ) {
                rotation = inputRotation;
            }
            else {
                String r = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
                if( r != null )
                    rotation = Integer.parseInt(r.trim());
            }
            if( rotation == 90 || rotation == 180 || rotation == 270 )
                muxer.setOrientationHint(rotation);
            String location = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_LOCATION);
            if( location != null ) {
                Matcher matcher = Pattern.compile("([+-]\\d+(?:\\.\\d+)?)([+-]\\d+(?:\\.\\d+)?)").matcher(location);
                if( matcher.find() ) {
                    float lat = Float.parseFloat(matcher.group(1));
                    float lon = Float.parseFloat(matcher.group(2));
                    if( Math.abs(lat) <= 90.0f && Math.abs(lon) <= 180.0f )
                        muxer.setLocation(lat, lon);
                }
            }
        }
        catch(RuntimeException | IOException e) {
            Log.e(TAG, "couldn't read the video's metadata: " + e);
        }
        finally {
            try {
                retriever.release();
            }
            catch(RuntimeException | IOException e) {
                // ignore
            }
            if( pfd != null ) {
                try {
                    pfd.close();
                }
                catch(IOException e) {
                    // ignore
                }
            }
        }
    }
}
