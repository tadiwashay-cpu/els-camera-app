package com.elscamera.camera;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;
import android.util.Range;
import android.util.Rational;
import android.util.Size;
import android.view.SurfaceHolder;

import com.elscamera.app.ElsDiagnostics;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Locale;

/** What one of the phone's cameras can do, as far as this app uses it. Made once at the start. */
public final class CameraInfo {
    public final String id;
    public final boolean front, flash, raw, zoomRatio, lockExposure;
    private final float focalMm;
    private final double sensorMm; // the active area's width
    public final int sensorTurn, sensorWidth, sensorHeight;
    public final int focusAreas, lightAreas;
    /** The lens can move against the shake (O.I.S.). */
    public final boolean steadyLens;
    public final int evMin, evMax;
    public final float evStep, zoomMin, zoomMax;
    public final CameraCharacteristics characteristics;
    final List<Dim> photos, previews;
    final Dim rawSize;
    /** For night photos: at most about 8 million pixels, as several are held at once. Or null. */
    final Dim nightSize;
    final int[][] fpsRanges;
    private final int[] focusModes, stabilizeModes, sharpenModes;
    private final StreamConfigurationMap map;
    private final List<Dim> videos;
    private final int level;
    public final int isoMin, isoMax;
    public final long timeMin, timeMax;
    /** The nearest focus, as one over metres; 0 if the lens doesn't move. */
    public final float nearest;
    public final boolean canExpose, canFocus;
    private final int[] whites;
    /** Whether the camera finds faces by itself. */
    final boolean faceMode;

    private CameraInfo(String id, CameraCharacteristics c) {
        this.id = id;
        characteristics = c;
        Integer facing = c.get(CameraCharacteristics.LENS_FACING);
        front = facing != null && facing == CameraMetadata.LENS_FACING_FRONT;
        flash = Boolean.TRUE.equals(c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE));
        lockExposure = Boolean.TRUE.equals(c.get(CameraCharacteristics.CONTROL_AE_LOCK_AVAILABLE));
        sensorTurn = or(c.get(CameraCharacteristics.SENSOR_ORIENTATION), 90);
        Rect active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        sensorWidth = active != null ? active.width() : 0;
        sensorHeight = active != null ? active.height() : 0;
        float[] lenses = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
        focalMm = lenses != null && lenses.length > 0 ? lenses[0] : 0.0f;
        android.util.SizeF mm = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE);
        Size whole = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        sensorMm = mm == null ? 0.0 : whole != null && whole.getWidth() > 0 && sensorWidth > 0 ? mm.getWidth() * (double)sensorWidth / whole.getWidth() : mm.getWidth();
        focusAreas = or(c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF), 0);
        lightAreas = or(c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE), 0);
        level = or(c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL), -1);
        Range<Integer> ev = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE);
        Rational step = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP);
        evMin = ev != null ? ev.getLower() : 0;
        evMax = ev != null ? ev.getUpper() : 0;
        evStep = step != null ? step.floatValue() : 0.0f;
        focusModes = or(c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES));
        sharpenModes = or(c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES));
        int[] lens = or(c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION));
        steadyLens = has(lens, CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON);
        stabilizeModes = or(c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES));

        Range<Integer> iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        Range<Long> time = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        isoMin = iso != null ? iso.getLower() : 0;
        isoMax = iso != null ? iso.getUpper() : 0;
        timeMin = time != null ? time.getLower() : 0;
        timeMax = time != null ? time.getUpper() : 0;
        canExpose = isoMax > isoMin && timeMax > timeMin && has(or(c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)), CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR);
        nearest = or(c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE));
        canFocus = nearest > 0 && has(focusModes, CameraMetadata.CONTROL_AF_MODE_OFF);
        whites = or(c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES));

        Range<Float> zoom = null;
        try {
            if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && c.getAvailableCaptureRequestKeys().contains(CaptureRequest.CONTROL_ZOOM_RATIO) )
                zoom = c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE);
        }
        catch(RuntimeException | AssertionError e) {
            ElsDiagnostics.event("camera " + id + " doesn't list its settings: " + e); // zoom by cropping then
        }
        zoomRatio = zoom != null;
        Float digital = c.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM);
        zoomMin = zoom != null ? zoom.getLower() : 1.0f;
        zoomMax = zoom != null ? zoom.getUpper() : digital != null && sensorWidth > 0 ? Math.max(1.0f, digital) : 1.0f;

        Range<Integer>[] ranges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES);
        fpsRanges = new int[ranges != null ? ranges.length : 0][];
        for(int i = 0; i < fpsRanges.length; i++)
            fpsRanges[i] = new int[]{ranges[i].getLower(), ranges[i].getUpper()};

        map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
        photos = dims(map != null ? map.getOutputSizes(ImageFormat.JPEG) : null);
        // the full size may be listed apart, if the camera can't take it many times a second (the
        // Redmi 12C's 4080x3072)
        if( map != null ) {
            for(Dim d : dims(map.getHighResolutionOutputSizes(ImageFormat.JPEG))) {
                if( !photos.contains(d) )
                    photos.add(d);
            }
        }
        previews = dims(map != null ? map.getOutputSizes(SurfaceHolder.class) : null);
        videos = dims(map != null ? map.getOutputSizes(MediaCodec.class) : null);
        if( videos.isEmpty() && map != null )
            videos.addAll(dims(map.getOutputSizes(SurfaceTexture.class)));
        Dim biggest = null;
        if( has(or(c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)), CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW) ) {
            for(Dim d : dims(map != null ? map.getOutputSizes(ImageFormat.RAW_SENSOR) : null)) {
                if( biggest == null || d.pixels() > biggest.pixels() )
                    biggest = d;
            }
        }
        rawSize = biggest;
        nightSize = Sizes.photoUpTo(dims(map != null ? map.getOutputSizes(ImageFormat.YUV_420_888) : null), 8500000);
        faceMode = c.get(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT) != null && c.get(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT) > 0
                && has(or(c.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)), CameraMetadata.STATISTICS_FACE_DETECT_MODE_SIMPLE);
        raw = biggest != null;
    }

    private static int or(Integer v, int otherwise) {
        return v != null ? v : otherwise;
    }

    private static float or(Float v) {
        return v != null ? v : 0.0f;
    }

    private static int[] or(int[] v) {
        return v != null ? v : new int[0];
    }

    private static boolean has(int[] list, int value) {
        for(int v : list) {
            if( v == value )
                return true;
        }
        return false;
    }

    private static List<Dim> dims(Size[] sizes) {
        ArrayList<Dim> list = new ArrayList<>();
        if( sizes != null ) {
            for(Size s : sizes)
                list.add(new Dim(s.getWidth(), s.getHeight()));
        }
        return list;
    }

    /** The first back and the first front camera (or whatever there is), back first. Android puts
     *  the main ones first; macro and depth cameras come after. Any thread, may take a moment. */
    public static List<CameraInfo> load(CameraManager manager) throws CameraAccessException {
        CameraInfo back = null, front = null;
        for(String id : manager.getCameraIdList()) {
            CameraInfo info;
            try {
                CameraCharacteristics c = manager.getCameraCharacteristics(id);
                info = new CameraInfo(id, c);
                boolean normal = has(or(c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)), CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE);
                ElsDiagnostics.event(info.describe() + (normal ? "" : ", NOT A NORMAL CAMERA"));
                if( !normal || info.photos.isEmpty() || info.previews.isEmpty() )
                    continue;
            }
            catch(CameraAccessException | RuntimeException | AssertionError e) {
                ElsDiagnostics.error("camera " + id + ": couldn't read what it can do", e);
                continue;
            }
            if( info.front && front == null )
                front = info;
            else if( !info.front && back == null )
                back = info;
        }
        ArrayList<CameraInfo> list = new ArrayList<>();
        if( back != null )
            list.add(back);
        if( front != null )
            list.add(front);
        return list;
    }

    /** The video sizes this camera and the phone's encoder can do. */
    public List<Dim> videoSizes(Collection<String> failed) {
        return Sizes.videos(new Sizes.VideoLimits() {
            @Override
            public double cameraFps(Dim size) {
                return CameraInfo.this.cameraFps(size);
            }

            @Override
            public boolean encoderCan(Dim size) {
                MediaCodecInfo.VideoCapabilities caps = encoder();
                return caps == null || caps.isSizeSupported(size.width, size.height);
            }
        }, failed);
    }

    /** Sizes the camera can film at the full 30 frames a second. */
    public List<Dim> fullRateSizes() {
        ArrayList<Dim> list = new ArrayList<>();
        for(Dim d : videos) {
            if( Plan.fullRate(cameraFps(d)) )
                list.add(d);
        }
        return list;
    }

    /** See Plan.focal(). */
    public double focal(float zoom, double ratio) {
        return Plan.focal(focalMm, sensorMm, sensorWidth, sensorHeight, zoom, ratio);
    }

    /** Whether the camera can be asked not to sharpen. */
    boolean canTurnOffSharpening() {
        return has(sharpenModes, CameraMetadata.EDGE_MODE_OFF);
    }

    private double cameraFps(Dim size) {
        if( !videos.contains(size) )
            return 0;
        long ns = 0;
        try {
            ns = map.getOutputMinFrameDuration(MediaCodec.class, new Size(size.width, size.height));
        }
        catch(IllegalArgumentException e) {
            // not listed for encoders: not known
        }
        return ns > 0 ? 1.0e9 / ns : 30.0;
    }

    int focusMode(boolean video, boolean touched) {
        int[] wanted = touched ? new int[]{CameraMetadata.CONTROL_AF_MODE_AUTO}
                : video ? new int[]{CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE, CameraMetadata.CONTROL_AF_MODE_AUTO}
                : new int[]{CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO, CameraMetadata.CONTROL_AF_MODE_AUTO};
        for(int m : wanted) {
            if( has(focusModes, m) )
                return m;
        }
        return CameraMetadata.CONTROL_AF_MODE_OFF;
    }

    boolean canFocusOnTouch() {
        return focusAreas > 0 && has(focusModes, CameraMetadata.CONTROL_AF_MODE_AUTO);
    }

    /** The oldest kind of camera measures for the flash by itself, during the photo. */
    boolean measuresForFlash() {
        return level != CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY;
    }

    public boolean canNight() {
        return nightSize != null && nightSize.pixels() >= 1500000;
    }

    /** The kinds of light the user can choose from, automatic (0) first. */
    public int[] whiteModes() {
        int n = 1;
        int[] list = new int[5];
        for(int m : new int[]{CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT, CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT, CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT,
                CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT}) {
            if( has(whites, m) )
                list[n++] = m;
        }
        return java.util.Arrays.copyOf(list, n);
    }

    boolean canTurnOffStabilization() {
        return has(stabilizeModes, CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF);
    }

    public List<Dim> photoSizes() {
        return photos;
    }

    public List<Dim> previewSizes() {
        return previews;
    }

    public String describe() {
        StringBuilder sb = new StringBuilder("camera ").append(id).append(": ").append(front ? "front" : "back");
        String[] levels = {"limited", "full", "legacy", "level 3", "external"};
        sb.append(", ").append(level >= 0 && level < levels.length ? levels[level] : "level " + level);
        sb.append(", turned ").append(sensorTurn).append(", sensor ").append(sensorWidth).append("x").append(sensorHeight);
        sb.append(", photo ").append(Sizes.photo(photos)).append(", raw ").append(raw ? rawSize.toString() : "no");
        sb.append(", flash ").append(flash ? "yes" : "no");
        sb.append(", focus modes ").append(java.util.Arrays.toString(focusModes)).append(" areas ").append(focusAreas).append("/").append(lightAreas);
        sb.append(String.format(Locale.US, ", zoom %.1f-%.1f %s", zoomMin, zoomMax, zoomRatio ? "ratio" : "crop"));
        sb.append(String.format(Locale.US, ", ev %d..%d x %.2f", evMin, evMax, evStep));
        sb.append(", fps ").append(java.util.Arrays.deepToString(fpsRanges));
        sb.append(String.format(Locale.US, ", lens %.2f mm on %.2f mm", focalMm, sensorMm)).append(", moving lens (OIS) ").append(steadyLens ? "yes" : "no").append(", sharpening off ").append(canTurnOffSharpening() ? "yes" : "no");
        sb.append(", iso ").append(isoMin).append("-").append(isoMax).append(", exposure ").append(timeMin / 1000).append("-").append(timeMax / 1000).append(" us, by hand ").append(canExpose ? "yes" : "no");
        sb.append(", nearest focus ").append(nearest).append(", white ").append(java.util.Arrays.toString(whites));
        try {
            sb.append(", high speed ").append(map != null ? java.util.Arrays.toString(map.getHighSpeedVideoSizes()) : "?").append(" ").append(map != null ? java.util.Arrays.toString(map.getHighSpeedVideoFpsRanges()) : "");
        }
        catch(RuntimeException e) {
            sb.append(", high speed not known");
        }
        sb.append(", night photos ").append(nightSize).append(", finds faces ").append(faceMode ? "yes" : "no");
        sb.append(", previews ").append(previews).append(", videos");
        for(Dim d : videos) {
            if( d.shortSide() >= 720 )
                sb.append(String.format(Locale.US, " %s@%.0f", d, cameraFps(d)));
        }
        return sb.toString();
    }

    // ---------------------------------------------------------------- the video encoder

    private static MediaCodecInfo.VideoCapabilities encoder;
    private static boolean encoderKnown;

    /** What the phone's own H.264 encoder can do, or null if that can't be told. */
    static synchronized MediaCodecInfo.VideoCapabilities encoder() {
        if( encoderKnown )
            return encoder;
        encoderKnown = true;
        try {
            for(MediaCodecInfo info : new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos()) {
                if( !info.isEncoder() )
                    continue;
                String name = info.getName().toLowerCase(Locale.US);
                boolean software = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ? !info.isHardwareAccelerated()
                        : name.startsWith("omx.google.") || name.startsWith("c2.android.");
                if( software )
                    continue;
                for(String type : info.getSupportedTypes()) {
                    if( type.equalsIgnoreCase(MediaFormat.MIMETYPE_VIDEO_AVC) ) {
                        encoder = info.getCapabilitiesForType(type).getVideoCapabilities();
                        return encoder;
                    }
                }
            }
        }
        catch(RuntimeException e) {
            ElsDiagnostics.error("couldn't read what the encoder can do", e);
        }
        return null;
    }
}
