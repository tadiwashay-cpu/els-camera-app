package com.elscamera.engine;

import android.content.Context;
import android.content.pm.PackageManager;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraMetadata;
import android.hardware.camera2.CaptureRequest;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.os.Build;
import android.util.Log;
import android.util.Range;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** ELS: what this phone's camera, encoders and system offer, written once per camera to the
 *  diagnostics log, so features are built on what a phone really allows (hidden vendor camera
 *  settings, RAW, manual exposure, face detection, HEVC, performance hints...). Only reads;
 *  changes nothing.
 */
public class ElsCapabilityReport {
    private static final String TAG = "ElsCapabilityReport";
    private static final int MAX_VENDOR_KEYS = 80;
    private static final Set<String> reported = new HashSet<>(); // camera ids, this run

    /** Writes the report for this camera, the first time it is opened in this run. Any thread;
     *  the work is done on a background thread. */
    public static void reportOnce(final Context context, final String cameraId, final CameraCharacteristics c) {
        if( context == null || cameraId == null || c == null )
            return;
        synchronized( reported ) {
            if( !reported.add(cameraId) )
                return;
        }
        final Context app = context.getApplicationContext();
        Thread t = new Thread(new Runnable() {
            @Override
            public void run() {
                String text;
                try {
                    text = build(app, cameraId, c);
                }
                catch(RuntimeException e) {
                    Log.e(TAG, "failed: " + e);
                    text = "capability report for camera " + cameraId + ": failed (" + e + ")";
                }
                com.elscamera.app.ElsDiagnostics.event(text);
            }
        }, "ElsCapabilityReport");
        t.setPriority(Thread.MIN_PRIORITY);
        t.start();
    }

    private static String build(Context app, String cameraId, CameraCharacteristics c) {
        StringBuilder sb = new StringBuilder();
        sb.append("capability report, camera ").append(cameraId).append(":\n");

        Integer level = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL);
        sb.append("  hardware level: ").append(levelName(level)).append("\n");

        int [] caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES);
        sb.append("  capabilities:");
        if( caps != null ) {
            for(int cap : caps)
                sb.append(" ").append(capabilityName(cap));
        }
        sb.append("\n");

        sb.append("  photo sizes: ").append(photoSizes(c)).append("\n");
        android.util.Size pixels = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE);
        android.graphics.Rect active = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
        sb.append("  sensor as Android sees it: ").append(pixels).append(", used ").append(active == null ? "unknown" : active.width() + "x" + active.height()).append("\n");
        sb.append("  sharpening modes: ").append(list(c.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES), new String[]{"off", "fast", "high_quality", "zsl"})).append("\n");
        sb.append("  noise reduction modes: ").append(list(c.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES),
                new String[]{"off", "fast", "high_quality", "minimal", "zsl"})).append("\n");
        sb.append("  camera video stabilization: ").append(list(c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES),
                new String[]{"off", "on", "preview_stabilization"})).append(", OIS: ")
                .append(list(c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION), new String[]{"off", "on"})).append("\n");
        sb.append("  tone curve modes: ").append(list(c.get(CameraCharacteristics.TONEMAP_AVAILABLE_TONE_MAP_MODES),
                new String[]{"contrast_curve", "fast", "high_quality", "gamma_value", "preset_curve"}));
        Integer points = c.get(CameraCharacteristics.TONEMAP_MAX_CURVE_POINTS);
        if( points != null )
            sb.append(", up to ").append(points).append(" curve points");
        sb.append("\n");

        int [] faces = c.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES);
        Integer max_faces = c.get(CameraCharacteristics.STATISTICS_INFO_MAX_FACE_COUNT);
        sb.append("  face detection: ").append(list(faces, new String[]{"off", "simple", "full"}))
                .append(max_faces != null ? ", up to " + max_faces + " faces" : "").append("\n");

        Range<Long> exposure = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE);
        Range<Integer> iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE);
        sb.append("  manual exposure: ").append(exposure == null ? "no range" : String.format(Locale.US, "1/%.0f s to %.3f s",
                1.0e9 / exposure.getLower(), exposure.getUpper() / 1.0e9))
                .append(", ISO ").append(iso == null ? "no range" : iso.getLower() + "-" + iso.getUpper()).append("\n");

        // keys only the camera's maker defines (e.g. com.mediatek.*, com.xiaomi.*): hidden features
        StringBuilder vendor = new StringBuilder();
        int vendor_count = 0;
        try {
            List<CameraCharacteristics.Key<?>> keys = c.getKeys();
            for(CameraCharacteristics.Key<?> k : keys) {
                if( k.getName().startsWith("android.") )
                    continue;
                if( vendor_count < MAX_VENDOR_KEYS )
                    vendor.append("\n    ").append(k.getName());
                vendor_count++;
            }
        }
        catch(RuntimeException e) {
            vendor.append(" (couldn't read: ").append(e).append(")");
        }
        sb.append("  vendor camera keys: ").append(vendor_count).append(vendor_count > MAX_VENDOR_KEYS ? " (first " + MAX_VENDOR_KEYS + ")" : "").append(vendor).append("\n");
        StringBuilder vendor_req = new StringBuilder();
        int vendor_req_count = 0;
        try {
            List<CaptureRequest.Key<?>> keys = c.getAvailableCaptureRequestKeys();
            for(CaptureRequest.Key<?> k : keys) {
                if( k.getName().startsWith("android.") )
                    continue;
                if( vendor_req_count < MAX_VENDOR_KEYS )
                    vendor_req.append("\n    ").append(k.getName());
                vendor_req_count++;
            }
        }
        catch(RuntimeException e) {
            vendor_req.append(" (couldn't read: ").append(e).append(")");
        }
        sb.append("  vendor settings apps may set: ").append(vendor_req_count).append(vendor_req).append("\n");

        sb.append("  video encoders:").append(encoders()).append("\n");

        // the system side
        PackageManager pm = app.getPackageManager();
        sb.append("  system: Android ").append(Build.VERSION.RELEASE).append(" (API ").append(Build.VERSION.SDK_INT).append(")")
                .append(", Vulkan ").append(pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL) ? "yes" : "no")
                .append(", performance hints ").append(performanceHints(app))
                .append(", sustained performance mode ").append(sustainedPerformance(app));
        return sb.toString();
    }

    /** The photo sizes other apps may use, largest first, and whether the full sensor (e.g. 50 MP,
     *  normally joined four pixels to one) is among them. */
    private static String photoSizes(CameraCharacteristics c) {
        StringBuilder sb = new StringBuilder();
        try {
            android.hardware.camera2.params.StreamConfigurationMap map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
            if( map == null )
                return "none";
            append(sb, "normal", map.getOutputSizes(android.graphics.ImageFormat.JPEG));
            append(sb, "slow full sensor", map.getHighResolutionOutputSizes(android.graphics.ImageFormat.JPEG));
            append(sb, "RAW", map.getOutputSizes(android.graphics.ImageFormat.RAW_SENSOR));
            if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ) {
                android.hardware.camera2.params.StreamConfigurationMap max = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION);
                append(sb, "maximum resolution mode", max == null ? null : max.getOutputSizes(android.graphics.ImageFormat.JPEG));
            }
        }
        catch(RuntimeException e) {
            sb.append(" couldn't read (").append(e).append(")");
        }
        return sb.toString();
    }

    private static void append(StringBuilder sb, String name, android.util.Size [] sizes) {
        if( sb.length() > 0 )
            sb.append("; ");
        sb.append(name).append(": ");
        if( sizes == null || sizes.length == 0 ) {
            sb.append("none");
            return;
        }
        android.util.Size [] sorted = sizes.clone();
        java.util.Arrays.sort(sorted, new java.util.Comparator<android.util.Size>() {
            @Override
            public int compare(android.util.Size a, android.util.Size b) {
                return Long.compare(b.getWidth() * (long)b.getHeight(), a.getWidth() * (long)a.getHeight());
            }
        });
        for(int i = 0; i < sorted.length && i < 8; i++)
            sb.append(i > 0 ? " " : "").append(sorted[i]);
    }

    private static String encoders() {
        StringBuilder sb = new StringBuilder();
        try {
            MediaCodecInfo [] infos = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
            for(MediaCodecInfo info : infos) {
                if( !info.isEncoder() )
                    continue;
                for(String type : info.getSupportedTypes()) {
                    if( !type.startsWith("video/") )
                        continue;
                    sb.append("\n    ").append(info.getName()).append(" ").append(type);
                    if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q )
                        sb.append(info.isHardwareAccelerated() ? " (hardware)" : " (software)");
                    try {
                        MediaCodecInfo.VideoCapabilities v = info.getCapabilitiesForType(type).getVideoCapabilities();
                        if( v != null ) {
                            sb.append(", up to ").append(v.getSupportedWidths().getUpper()).append("x").append(v.getSupportedHeights().getUpper());
                            sb.append(", 1920x1440 at 30: ").append(v.areSizeAndRateSupported(1920, 1440, 30) ? "yes" : "no");
                            sb.append(", 2560x1440 at 30: ").append(v.areSizeAndRateSupported(2560, 1440, 30) ? "yes" : "no");
                            sb.append(", bitrate up to ").append(v.getBitrateRange().getUpper() / 1000000).append(" Mbps");
                        }
                    }
                    catch(RuntimeException ignored) {
                    }
                }
            }
        }
        catch(RuntimeException e) {
            sb.append(" couldn't list (").append(e).append(")");
        }
        return sb.toString();
    }

    private static String performanceHints(Context app) {
        if( Build.VERSION.SDK_INT < Build.VERSION_CODES.S )
            return "no (Android too old)";
        try {
            android.os.PerformanceHintManager m = (android.os.PerformanceHintManager)app.getSystemService(Context.PERFORMANCE_HINT_SERVICE);
            if( m == null )
                return "no";
            long rate = m.getPreferredUpdateRateNanos();
            return rate < 0 ? "no (not supported by this phone)" : "yes";
        }
        catch(RuntimeException e) {
            return "unknown";
        }
    }

    private static String sustainedPerformance(Context app) {
        try {
            if( Build.VERSION.SDK_INT < Build.VERSION_CODES.N )
                return "no (Android too old)";
            android.os.PowerManager pm = (android.os.PowerManager)app.getSystemService(Context.POWER_SERVICE);
            return pm != null && pm.isSustainedPerformanceModeSupported() ? "yes" : "no";
        }
        catch(RuntimeException e) {
            return "unknown";
        }
    }

    private static String list(int [] values, String [] names) {
        if( values == null )
            return "not listed";
        if( values.length == 0 )
            return "none";
        StringBuilder sb = new StringBuilder();
        for(int v : values) {
            if( sb.length() > 0 )
                sb.append(" ");
            sb.append(v >= 0 && v < names.length ? names[v] : String.valueOf(v));
        }
        return sb.toString();
    }

    private static String levelName(Integer level) {
        if( level == null )
            return "unknown";
        switch( level ) {
            case CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY: return "legacy";
            case CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED: return "limited";
            case CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL: return "full";
            case CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3: return "level 3";
            case CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL: return "external";
            default: return String.valueOf(level);
        }
    }

    private static String capabilityName(int cap) {
        switch( cap ) {
            case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE: return "basic";
            case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR: return "manual_sensor";
            case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING: return "manual_post_processing";
            case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW: return "RAW";
            case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_PRIVATE_REPROCESSING: return "private_reprocessing";
            case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_READ_SENSOR_SETTINGS: return "read_sensor_settings";
            case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BURST_CAPTURE: return "burst";
            case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING: return "yuv_reprocessing";
            case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DEPTH_OUTPUT: return "depth";
            case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO: return "high_speed_video";
            case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MOTION_TRACKING: return "motion_tracking";
            case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA: return "logical_multi_camera";
            case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MONOCHROME: return "monochrome";
            case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_SECURE_IMAGE_DATA: return "secure_image_data";
            case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_SYSTEM_CAMERA: return "system_camera";
            case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_OFFLINE_PROCESSING: return "offline_processing";
            case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR: return "ultra_high_resolution";
            case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_REMOSAIC_REPROCESSING: return "remosaic";
            case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT: return "10-bit";
            case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_STREAM_USE_CASE: return "stream_use_case";
            case CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_COLOR_SPACE_PROFILES: return "color_space_profiles";
            default: return String.valueOf(cap);
        }
    }

    private ElsCapabilityReport() {
    }
}
