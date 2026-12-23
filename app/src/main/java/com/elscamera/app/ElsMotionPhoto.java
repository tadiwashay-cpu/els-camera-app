package com.elscamera.app;

import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.preference.PreferenceManager;
import android.util.Log;

import com.elscamera.engine.ElsMotionRecorder;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** ELS motion photos: matches clips to photos, and adds the clip once the photo is saved. The
 *  photo is saved as always first, so whatever goes wrong here, there is a photo. */
public class ElsMotionPhoto {
    private static final String TAG = "ElsMotionPhoto";
    private static final long MAX_PHOTO = 60L * 1024 * 1024;
    private static final Map<Date, ElsMotionRecorder.Clip> clips = new HashMap<>();
    private static final ExecutorService executor = Executors.newSingleThreadExecutor();

    /** Remembers the clip for the photo being saved with this date. */
    static synchronized void attach(Date date, ElsMotionRecorder.Clip clip) {
        if( clip == null )
            return;
        if( clips.size() > 8 )
            clips.clear(); // photos that failed to save
        clips.put(date, clip);
    }

    static synchronized ElsMotionRecorder.Clip take(Date date) {
        return clips.remove(date);
    }

    /** Photos kept hidden from galleries (pending) until their video is in, one a line: shown at
     *  the next start if ELS is closed before that. */
    private static final String PREF_HIDDEN = "els_motion_hidden";
    /** "photo|length of its video" for the last motion photo, to play it in ELS. */
    private static final String PREF_LAST = "els_motion_last";
    private static final Map<String, Runnable> waiting = new HashMap<>(); // on the photo being shown

    /** Call before a photo is left hidden for its video. */
    public static synchronized void setHidden(Context context, Uri uri, boolean hidden) {
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(context);
        StringBuilder sb = new StringBuilder();
        for(String line : prefs.getString(PREF_HIDDEN, "").split("\n")) {
            if( !line.isEmpty() && !line.equals(uri.toString()) )
                sb.append(line).append('\n');
        }
        if( hidden )
            sb.append(uri).append('\n');
        prefs.edit().putString(PREF_HIDDEN, sb.toString()).commit();
    }

    private static void show(Context context, Uri uri) {
        try {
            ContentValues values = new ContentValues();
            values.put("is_pending", 0);
            context.getContentResolver().update(uri, values, null, null);
        }
        catch(RuntimeException e) {
            Log.e(TAG, "couldn't show the photo: " + e); // e.g. deleted
        }
        setHidden(context, uri, false);
        Runnable then;
        synchronized( ElsMotionPhoto.class ) {
            then = waiting.remove(uri.toString());
        }
        if( then != null )
            new Handler(Looper.getMainLooper()).post(then);
    }

    /** Shows photos left hidden when ELS was closed. Call when the camera opens. */
    static void recover(Context activity) {
        final Context context = activity.getApplicationContext();
        if( PreferenceManager.getDefaultSharedPreferences(context).getString(PREF_HIDDEN, "").isEmpty() )
            return;
        // after any that are being worked on: those are off the list by then
        executor.execute(new Runnable() {
            @Override
            public void run() {
                for(String line : PreferenceManager.getDefaultSharedPreferences(context).getString(PREF_HIDDEN, "").split("\n")) {
                    if( !line.isEmpty() && !busy(line) ) {
                        show(context, Uri.parse(line));
                        ElsDiagnostics.event("motion photo: showed a photo that was left hidden");
                    }
                }
            }
        });
    }

    private static final java.util.Set<String> queued = new java.util.HashSet<>();

    private static synchronized boolean busy(String uri) {
        return queued.contains(uri);
    }

    /** If the photo is still waiting for its video, runs then once it is shown (on the main
     *  thread) and returns true. */
    static synchronized boolean whenShown(Uri uri, Runnable then) {
        if( uri == null || !queued.contains(uri.toString()) )
            return false;
        waiting.put(uri.toString(), then);
        return true;
    }

    /** The last motion photo and the length of its video, or null. */
    static String[] getLast(Context context) {
        String last = PreferenceManager.getDefaultSharedPreferences(context).getString(PREF_LAST, "");
        int split = last.lastIndexOf('|');
        return split > 0 ? new String[]{last.substring(0, split), last.substring(split + 1)} : null;
    }

    /** Adds the clip to a photo that has been saved. Returns at once. One of uri and file is null.
     *  @param hidden Whether the photo is hidden from galleries until this is done: a gallery that
     *                sees it before keeps it as a still (els.58 on the 12C). */
    public static void add(Context activity, final ElsMotionRecorder.Clip clip, final Uri uri, final File file, final boolean hidden) {
        if( hidden ) {
            synchronized( ElsMotionPhoto.class ) {
                queued.add(uri.toString());
            }
        }
        final Context context = activity.getApplicationContext();
        executor.execute(new Runnable() {
            @Override
            public void run() {
                File video = new File(context.getCacheDir(), "els_motion_" + SystemClock.elapsedRealtime() + ".mp4");
                try {
                    long at = clip.write(video);
                    if( at < 0 ) {
                        ElsDiagnostics.event("motion photo: no video for this photo, saved as a normal photo");
                        return;
                    }
                    byte[] jpeg = read(file != null ? new FileInputStream(file) : context.getContentResolver().openInputStream(uri), MAX_PHOTO);
                    byte[] start = ElsMotionPhotoFile.jpegPart(jpeg, video.length(), at);
                    try {
                        write(context, uri, file, start, video);
                    }
                    catch(IOException | RuntimeException e) {
                        write(context, uri, file, jpeg, null); // put the photo back
                        throw e;
                    }
                    if( file != null )
                        MediaScannerConnection.scanFile(context, new String[]{file.getAbsolutePath()}, null, null);
                    PreferenceManager.getDefaultSharedPreferences(context).edit()
                            .putString(PREF_LAST, (uri != null ? uri : Uri.fromFile(file)) + "|" + video.length()).apply();
                    ElsDiagnostics.event("motion photo: added " + (video.length() / 1024) + " KB of video, photo at "
                            + (at / 1000) + " ms");
                }
                catch(IOException | RuntimeException | OutOfMemoryError e) {
                    Log.e(TAG, "couldn't add the video: " + e);
                    ElsDiagnostics.event("motion photo: couldn't add the video (" + e.getMessage() + "), saved as a normal photo");
                }
                finally {
                    if( video.exists() && !video.delete() )
                        Log.e(TAG, "couldn't delete " + video);
                    if( hidden ) {
                        synchronized( ElsMotionPhoto.class ) {
                            queued.remove(uri.toString());
                        }
                        show(context, uri);
                    }
                }
            }
        });
    }

    private static byte[] read(InputStream in, long most) throws IOException {
        if( in == null )
            throw new IOException("can't read the photo");
        try( InputStream is = in ) {
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64 * 1024, is.available()));
            byte[] buffer = new byte[64 * 1024];
            int n;
            while( (n = is.read(buffer)) > 0 ) {
                out.write(buffer, 0, n);
                if( out.size() > most )
                    throw new IOException("photo too large");
            }
            return out.toByteArray();
        }
    }

    private static void write(Context context, Uri uri, File file, byte[] start, File video) throws IOException {
        OutputStream os = file != null ? new FileOutputStream(file) : context.getContentResolver().openOutputStream(uri, "wt");
        if( os == null )
            throw new IOException("can't write the photo");
        try( OutputStream out = os ) {
            out.write(start);
            if( video != null ) {
                try( InputStream in = new FileInputStream(video) ) {
                    byte[] buffer = new byte[64 * 1024];
                    int n;
                    while( (n = in.read(buffer)) > 0 )
                        out.write(buffer, 0, n);
                }
            }
        }
    }
}
