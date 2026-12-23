package com.elscamera.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.preference.PreferenceManager;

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
