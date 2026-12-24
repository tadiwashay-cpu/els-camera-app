package com.elscamera.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;

import com.elscamera.engine.ElsMotionRecorder;

import java.util.HashSet;
import java.util.Set;

/** The camera's settings. Their names start like those ElsDiagnostics puts in the log. */
@SuppressWarnings("deprecation") // the library that replaces it isn't needed for this
final class Prefs {
    static final String VIDEO_SIZE = "preference_video_size", RAW = "preference_photo_mode_raw", GRID = "preference_els_camera_grid";
    static final String VIDEO_MODE = "preference_els_camera_video", FRONT = "preference_els_camera_front", FLASH = "preference_els_camera_flash";
    /** Notifications were asked for: Android shows its question only twice anyway. */
    static final String ASKED_NOTIFICATIONS = "els_camera_asked_notifications";
    private static final String FAILED = "els_camera_failed_sizes", FAILED_VERSION = "els_camera_failed_version";

    static final String HISTOGRAM = "preference_els_camera_histogram", ZEBRA = "preference_els_camera_zebra", PEAKING = "preference_els_camera_peaking",
            WIND = "preference_els_camera_wind", LAPSE = "preference_els_camera_lapse", NIGHT = "preference_els_camera_night", VOICE = "preference_els_camera_voice",
            ZOOM_CURVE = "preference_els_camera_zoom_curve", ZOOM_MS = "preference_els_camera_zoom_ms";
    /** Milliseconds to double the zoom: fast, normal, slow, very slow. */
    static final int[] ZOOM_TIMES = {700, 1500, 3000, 6000};
    static final String ACCENT = "preference_els_camera_accent", MOTION = ElsMotionRecorder.PREF;
    /** The approved colours: gold, white, blue, green, orange, pink. */
    static final int[] ACCENTS = {0xffe6b84c, 0xfff2f2f2, 0xff5aa9f0, 0xff5cc27a, 0xfff08a3c, 0xffee7ba6};
    static final int[] ACCENT_NAMES = {R.string.cam_gold, R.string.cam_white, R.string.cam_blue, R.string.cam_green, R.string.cam_orange, R.string.cam_pink};

    /** Which of ACCENTS. */
    static int accentIndex(Context context) {
        int i = of(context).getInt(ACCENT, 0);
        return i >= 0 && i < ACCENTS.length ? i : 0;
    }

    static int accent(Context context) {
        return ACCENTS[accentIndex(context)];
    }

    private Prefs() {
    }

    static SharedPreferences of(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context);
    }

    private static int version(Context context) {
        try {
            return context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionCode;
        }
        catch(android.content.pm.PackageManager.NameNotFoundException e) {
            return 0;
        }
    }

    /** Video sizes the camera refused although it lists them. A new version tries them again. */
    static Set<String> failedSizes(Context context, String camera) {
        SharedPreferences p = of(context);
        HashSet<String> sizes = new HashSet<>();
        if( p.getInt(FAILED_VERSION, 0) != version(context) )
            return sizes;
        for(String s : p.getStringSet(FAILED, sizes)) {
            if( s.startsWith(camera + ":") )
                sizes.add(s.substring(camera.length() + 1));
        }
        return sizes;
    }

    static void addFailedSize(Context context, String camera, String size) {
        SharedPreferences p = of(context);
        HashSet<String> all = new HashSet<>();
        if( p.getInt(FAILED_VERSION, 0) == version(context) )
            all.addAll(p.getStringSet(FAILED, all));
        all.add(camera + ":" + size);
        p.edit().putStringSet(FAILED, all).putInt(FAILED_VERSION, version(context)).apply();
    }
}
