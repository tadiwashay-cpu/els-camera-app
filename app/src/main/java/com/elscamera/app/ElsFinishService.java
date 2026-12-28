package com.elscamera.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.SystemClock;
import android.preference.PreferenceManager;
import android.util.Log;

import com.elscamera.camera.Plan;
import com.elscamera.engine.ElsMotionBlend;
import com.elscamera.engine.ElsRenderer;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.SyncFailedException;
import java.util.ArrayList;
import java.util.Locale;

/** ELS finish-after: a foreground service (with a notification) that stabilizes saved videos
 *  one at a time, in the background, then replaces each original with its stabilized version.
 *
 *  The queue is kept in the preferences, so videos aren't forgotten if Android stops the app:
 *  the queue resumes the next time the camera opens. A video is tried at most twice (if
 *  finishing it crashes the app, it isn't tried forever). The original is only overwritten
 *  once the stabilized file is complete and has been read back; if anything goes wrong before
 *  that it stays as filmed, and if the overwriting itself is cut short it is done again.
 */
public class ElsFinishService extends Service {
    private static final String TAG = "ElsFinishService";
    private static final String PREF_QUEUE = "els_finish_queue";
    public static final String PREF_ARMED = "els_finish_armed";
    public static final String PREF_FOCAL = "els_finish_focal";
    public static final String PREF_CROP = "els_finish_crop";
    private static final String CHANNEL = "els_finish";
    private static final int NOTIFICATION_ID = 7301;
    private static final int MAX_ATTEMPTS = 2;
    private static final int MAX_ATTEMPTS_CLOSED = 6; // when Android closed ELS rather than a crash
    /** While the original is being overwritten: "finished file|video". If that is cut short, the
     *  finished file is the only whole copy, so it is kept and copied again (see recover()). */
    private static final String PREF_REPLACING = "els_finish_replacing";
    /** "video|bytes": how much of a video was done when it was last tried. */
    private static final String PREF_PROGRESS = "els_finish_progress";
    private static final Object queueLock = new Object();
    private static final Object workLock = new Object(); // one worker at a time

    private static volatile boolean running;
    private Thread worker; // with workerDone and lastStartId: synchronized on queueLock
    private boolean workerDone;
    private int lastStartId;
    private volatile boolean stopping;

    /** Adds a saved video to the queue and starts the service. */
    public static void enqueue(Context context, Uri uri, double focalNorm, double cropZoom, int sharpness, String extra) {
        if( uri == null )
            return;
        String entry = String.format(Locale.US, "%s|%.4f|%.4f|0|%d|%s", uri.toString(), focalNorm, cropZoom, sharpness, extra);
        synchronized( queueLock ) {
            ArrayList<String> queue = readQueue(context);
            queue.add(entry);
            writeQueue(context, queue);
        }
        ElsDiagnostics.event("finish-after: queued a video (" + queueSize(context) + " waiting)");
        start(context);
    }

    /** Preference: make a copy for TikTok of every video. */
    public static final String PREF_SHARE = "preference_els_share_copy";
    /** In place of Plan.extra: only a copy for sharing. */
    private static final String COPY = "copy";

    /** Makes a 9:16 copy of a video in the gallery; the video itself stays as it is. */
    public static void enqueueCopy(Context context, Uri uri) {
        enqueue(context, uri, Double.NaN, 1.0, ElsRenderer.SHARPNESS_MAX, COPY);
    }

    /** Whether something is still to be done with this video. */
    public static boolean isQueued(Context context, String uri) {
        synchronized( queueLock ) {
            for(String entry : readQueue(context)) {
                if( entry.startsWith(uri + "|") )
                    return true;
            }
        }
        return false;
    }

    public static boolean wantsCopies(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context).getBoolean(PREF_SHARE, false);
    }

    private static boolean isCopy(String[] parts) {
        return parts.length > 5 && parts[5].equals(COPY);
    }

    /** Whether the copy of this video is still to come, after the video itself. */
    private boolean waitsForCopy(String entry) {
        String[] now = entry.split("\\|");
        if( isCopy(now) )
            return false;
        synchronized( queueLock ) {
            for(String other : readQueue(this)) {
                String[] p = other.split("\\|");
                if( isCopy(p) && p[0].equals(now[0]) )
                    return true;
            }
        }
        return false;
    }

    private int lessShake; // percent, of the last video finished

    private static File facesFile(Context context, String video) {
        return new File(new File(context.getFilesDir(), "els_faces"), Integer.toHexString(video.hashCode()) + ".txt");
    }

    /** Keeps where faces were in a video until it is finished. Before enqueue(). */
    public static void keepFaces(Context context, Uri uri, com.elscamera.camera.FaceTrack faces) {
        keepFaces(context, uri, faces, null);
    }

    /** @param level Which way was down, kept with them; or null. */
    public static void keepFaces(Context context, Uri uri, com.elscamera.camera.FaceTrack faces, com.elscamera.camera.LevelTrack level) {
        File file = facesFile(context, uri.toString()), dir = file.getParentFile();
        if( !dir.isDirectory() && !dir.mkdirs() )
            return;
        File[] old = dir.listFiles();
        if( old != null && old.length > 40 ) { // of videos that were never finished
            for(File f : old)
                f.delete();
        }
        try( java.io.FileOutputStream out = new java.io.FileOutputStream(file) ) {
            out.write((faces.write() + (level != null ? level.write() : "")).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        }
        catch(IOException e) {
            ElsDiagnostics.error("keeping the faces", e); // the cut stays in the middle
        }
    }

    private com.elscamera.camera.FaceTrack faces(String video) {
        return com.elscamera.camera.FaceTrack.read(kept(video));
    }

    /** What was kept with a video while it was filmed, or nothing. */
    private String kept(String video) {
        File file = facesFile(this, video);
        if( file.length() > 0 && file.length() < 20000000 ) {
            byte[] all = new byte[(int)file.length()];
            try( java.io.DataInputStream in = new java.io.DataInputStream(new java.io.FileInputStream(file)) ) {
                in.readFully(all);
                return new String(all, java.nio.charset.StandardCharsets.US_ASCII);
            }
            catch(IOException e) {
                ElsDiagnostics.error("reading the faces", e);
            }
        }
        return "";
    }

    /** Whether a video is being recorded now. Finishing at the same time needs a second video
     *  decoder, encoder and set of frames: on a 3 GB phone Android then closes ELS in the middle
     *  of the recording (seen twice on the 12C). */
    private static volatile boolean recording = false;
    private static final Object recordingLock = new Object();

    /** Call when a recording starts and when it has ended: finishing stops at once, gives its
     *  memory back, and starts that video again after the recording. */
    public static void setRecording(Context context, boolean now) {
        synchronized( recordingLock ) {
            if( recording == now )
                return;
            recording = now;
            recordingLock.notifyAll();
            if( now && finishing ) {
                // the recording starts only once finishing has given its memory back
                long start = SystemClock.elapsedRealtime(), left;
                while( finishing && (left = start + 2000 - SystemClock.elapsedRealtime()) > 0 ) {
                    try {
                        recordingLock.wait(left);
                    }
                    catch(InterruptedException e) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
                ElsDiagnostics.event("finish-after: " + (finishing ? "still busy after " : "made way for the recording in ")
                        + (SystemClock.elapsedRealtime() - start) + " ms, " + freeMemoryMb(context) + " MB of memory free");
            }
        }
        if( !now )
            resumePending(context);
    }

    private static boolean finishing; // a video is being worked on: synchronized on recordingLock
    private static volatile int percent = -1;

    private static void setFinishing(boolean now) {
        synchronized( recordingLock ) {
            finishing = now;
            recordingLock.notifyAll();
        }
        if( !now )
            percent = -1;
    }

    /** How far the video being finished is, 0 to 100, or -1 if none is. */
    public static int getPercent() {
        return percent;
    }

    private static long freeMemoryMb(Context context) {
        android.app.ActivityManager am = (android.app.ActivityManager)context.getSystemService(Context.ACTIVITY_SERVICE);
        android.app.ActivityManager.MemoryInfo info = new android.app.ActivityManager.MemoryInfo();
        if( am != null )
            am.getMemoryInfo(info);
        return info.availMem >> 20;
    }

    /** Waits for a recording to end. */
    private void awaitRecordingEnd() {
        synchronized( recordingLock ) {
            while( recording && !stopping ) {
                try {
                    recordingLock.wait(1000);
                }
                catch(InterruptedException e) {
                    return;
                }
            }
        }
    }

    /** Tries allowed: a video that makes ELS crash is given up after two, but being closed by
     *  Android (memory needed elsewhere, or the user closing the app) isn't the video's fault. */
    private int maxAttempts() {
        if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.R ) {
            try {
                android.app.ActivityManager am = (android.app.ActivityManager)getSystemService(Context.ACTIVITY_SERVICE);
                java.util.List<android.app.ApplicationExitInfo> exits = am != null ? am.getHistoricalProcessExitReasons(getPackageName(), 0, 1) : null;
                if( exits != null && !exits.isEmpty() ) {
                    int reason = exits.get(0).getReason();
                    if( reason == android.app.ApplicationExitInfo.REASON_LOW_MEMORY || reason == android.app.ApplicationExitInfo.REASON_USER_REQUESTED
                            || reason == android.app.ApplicationExitInfo.REASON_SIGNALED )
                        return MAX_ATTEMPTS_CLOSED;
                }
            }
            catch(RuntimeException e) {
                Log.e(TAG, "couldn't read why ELS last ended: " + e);
            }
        }
        return MAX_ATTEMPTS;
    }

    /** Starts the service if videos are waiting (e.g. when the camera opens). */
    public static void resumePending(Context context) {
        if( !running && (queueSize(context) > 0 || !replacing(context).isEmpty()) )
            start(context);
    }

    public static boolean isRunning() {
        return running;
    }

    /** Only finish videos while the phone is charging. */
    public static final String PREF_CHARGING = "preference_els_finish_charging";

    private static boolean mayRun(Context context) {
        if( !PreferenceManager.getDefaultSharedPreferences(context).getBoolean(PREF_CHARGING, false) || !replacing(context).isEmpty() )
            return true;
        android.os.BatteryManager battery = (android.os.BatteryManager)context.getSystemService(Context.BATTERY_SERVICE);
        return battery == null || battery.isCharging();
    }

    /** Videos waiting to be finished, the one being worked on included. */
    public static int getWaiting(Context context) {
        return queueSize(context);
    }

    private static void start(Context context) {
        if( !mayRun(context) ) {
            ElsDiagnostics.event("finish-after: waits until the phone is charging");
            return;
        }
        try {
            Intent intent = new Intent(context, ElsFinishService.class);
            if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.O )
                context.startForegroundService(intent);
            else
                context.startService(intent);
        }
        catch(RuntimeException e) {
            // e.g. Android 12+ doesn't let a background app start one: tried again when the
            // camera next opens
            Log.e(TAG, "couldn't start: " + e);
            ElsDiagnostics.event("finish-after: couldn't start now (" + e.getClass().getSimpleName() + "), will try when the camera opens");
        }
    }

    private static String replacing(Context context) {
        return PreferenceManager.getDefaultSharedPreferences(context).getString(PREF_REPLACING, "");
    }

    private static int queueSize(Context context) {
        synchronized( queueLock ) {
            return readQueue(context).size();
        }
    }

    private static ArrayList<String> readQueue(Context context) {
        String s = PreferenceManager.getDefaultSharedPreferences(context).getString(PREF_QUEUE, "");
        ArrayList<String> list = new ArrayList<>();
        for(String line : s.split("\n")) {
            if( !line.trim().isEmpty() )
                list.add(line.trim());
        }
        return list;
    }

    private static void writeQueue(Context context, ArrayList<String> queue) {
        StringBuilder sb = new StringBuilder();
        for(String line : queue)
            sb.append(line).append('\n');
        PreferenceManager.getDefaultSharedPreferences(context).edit().putString(PREF_QUEUE, sb.toString()).commit();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Notification notification = buildNotification(getString(R.string.els_finish_working), 0, true);
        try {
            if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM )
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING);
            else if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q )
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            else
                startForeground(NOTIFICATION_ID, notification);
        }
        catch(RuntimeException e) {
            Log.e(TAG, "startForeground failed: " + e);
            ElsDiagnostics.event("finish-after: couldn't run in the foreground (" + e.getClass().getSimpleName() + ")");
            stopSelf();
            return START_NOT_STICKY;
        }
        synchronized( queueLock ) {
            lastStartId = startId;
            // a worker that has just found the queue empty won't look again: start another
            if( worker == null || workerDone || !worker.isAlive() ) {
                running = true;
                stopping = false;
                workerDone = false;
                worker = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        synchronized( workLock ) {
                            work();
                        }
                    }
                }, "ElsFinish");
                worker.setPriority(Thread.NORM_PRIORITY - 1);
                worker.start();
            }
        }
        // if Android closes ELS part way, it starts the service again later
        return START_STICKY;
    }

    /** Android 15+ limits how long this kind of service may run: stop cleanly (the video in
     *  progress stays in the queue). */
    @Override
    public void onTimeout(int startId, int fgsType) {
        stopping = true;
        stopSelf();
    }

    @Override
    public void onDestroy() {
        stopping = true;
        running = false;
        super.onDestroy();
    }

    private boolean interrupted; // worker thread only

    private void work() {
        PowerManager.WakeLock wakeLock = null;
        try {
            PowerManager pm = (PowerManager)getSystemService(Context.POWER_SERVICE);
            if( pm != null ) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ElsCamera:finish");
                wakeLock.acquire(3 * 60 * 60 * 1000L); // a safety limit
            }
            int done = 0, failed = 0;
            recover();
            deleteLeftovers();
            final int max_attempts = maxAttempts();
            while( !stopping ) {
                awaitRecordingEnd();
                if( stopping || !replacing(this).isEmpty() ) // a video still has to be put right first
                    break;
                String entry;
                String before;
                synchronized( queueLock ) {
                    ArrayList<String> queue = readQueue(this);
                    if( queue.isEmpty() ) {
                        workerDone = true;
                        break;
                    }
                    // count the attempt before trying, so a crash isn't retried forever
                    String[] parts = queue.get(0).split("\\|");
                    int attempts = parts.length >= 4 ? parseInt(parts[3]) : 0;
                    if( attempts > 0 && gotFurther(parts[0]) )
                        attempts = 0; // each try carries on from the last, so it will get there
                    if( parts.length < 3 || attempts >= max_attempts ) {
                        queue.remove(0);
                        writeQueue(this, queue);
                        deleteAll(jobDir(parts[0]));
                        ElsDiagnostics.event("finish-after: gave up on a video after " + attempts + " tries, kept as filmed");
                        failed++;
                        continue;
                    }
                    before = queue.get(0);
                    entry = parts[0] + "|" + parts[1] + "|" + parts[2] + "|" + (attempts + 1) + (parts.length > 4 ? "|" + parts[4] : "") + (parts.length > 5 ? "|" + parts[5] : "");
                    queue.set(0, entry);
                    writeQueue(this, queue);
                }
                interrupted = false;
                boolean ok;
                setFinishing(true);
                try {
                    ok = finishOne(entry);
                }
                finally {
                    setFinishing(false);
                }
                if( !interrupted ) {
                    deleteAll(jobDir(entry.split("\\|")[0]));
                    if( !waitsForCopy(entry) )
                        facesFile(this, entry.split("\\|")[0]).delete();
                }
                if( !ok && interrupted ) {
                    // stopped for a recording (or by Android): not a try. It stays in the queue
                    synchronized( queueLock ) {
                        ArrayList<String> queue = readQueue(this);
                        if( !queue.isEmpty() && queue.get(0).equals(entry) ) {
                            queue.set(0, before);
                            writeQueue(this, queue);
                        }
                    }
                    if( !stopping )
                        ElsDiagnostics.event("finish-after: paused for a recording, will carry on after it");
                    continue;
                }
                if( ok )
                    done++;
                else
                    failed++;
                if( stopping )
                    break; // stopped part way (by Android): left in the queue for next time
                synchronized( queueLock ) {
                    ArrayList<String> queue = readQueue(this);
                    if( !queue.isEmpty() && queue.get(0).equals(entry) ) {
                        queue.remove(0);
                        writeQueue(this, queue);
                    }
                }
            }
            NotificationManager nm = (NotificationManager)getSystemService(Context.NOTIFICATION_SERVICE);
            if( nm != null && (done > 0 || failed > 0) ) {
                String text = failed == 0 ? done == 1 && lessShake >= 10 ? getString(R.string.els_finish_done_less, lessShake) : getString(R.string.els_finish_done)
                        : getString(R.string.els_finish_failed);
                nm.notify(NOTIFICATION_ID + 1, buildNotification(text, -1, false));
            }
        }
        catch(RuntimeException e) {
            Log.e(TAG, "finish worker failed: " + e);
            ElsDiagnostics.event("finish-after: stopped with an error: " + e);
        }
        finally {
            if( wakeLock != null && wakeLock.isHeld() )
                wakeLock.release();
            synchronized( queueLock ) {
                workerDone = true;
                if( worker == Thread.currentThread() ) { // else a newer one has taken over
                    running = false;
                    stopForeground(true);
                    stopSelf(lastStartId); // not if another video was queued meanwhile
                }
            }
        }
    }

    private File workDir() {
        // not the cache: Android may empty that when storage is short
        File dir = new File(getFilesDir(), "finish");
        if( !dir.isDirectory() && !dir.mkdirs() )
            Log.e(TAG, "couldn't make " + dir);
        return dir;
    }

    /** If ELS was closed while an original was being overwritten, that video is cut short: copies
     *  the finished file over it again. */
    private void recover() {
        String entry = replacing(this);
        if( entry.isEmpty() )
            return;
        int split = entry.indexOf('|');
        File finished = new File(split > 0 ? entry.substring(0, split) : "");
        String video = entry.substring(split + 1);
        if( split > 0 && finished.length() > 0 ) {
            try {
                replace(Uri.parse(video), finished);
                ElsDiagnostics.event("finish-after: replacing a video had been cut short, done again");
            }
            catch(FileNotFoundException | SecurityException e) {
                // the video has been deleted since
                ElsDiagnostics.event("finish-after: replacing a video had been cut short, and it is gone now (" + e.getMessage() + ")");
            }
            catch(IOException | RuntimeException e) {
                ElsDiagnostics.event("finish-after: couldn't replace a video again (" + e.getMessage() + "), kept for the next time");
                return;
            }
            synchronized( queueLock ) {
                // it is stabilized now: not again
                ArrayList<String> queue = readQueue(this);
                if( !queue.isEmpty() && queue.get(0).startsWith(video + "|") ) {
                    queue.remove(0);
                    writeQueue(this, queue);
                }
            }
        }
        setReplacing("");
    }

    private void setReplacing(String entry) {
        // commit: must be stored before the original is touched
        PreferenceManager.getDefaultSharedPreferences(this).edit().putString(PREF_REPLACING, entry).commit();
    }

    /** Where a video's progress is kept (see ElsFinisher). */
    private File jobDir(String video) {
        return new File(workDir(), "job_" + Integer.toHexString(video.hashCode()));
    }

    /** Whether the last try, though cut short, did more than the one before it. Remembers how
     *  much there is now. */
    private boolean gotFurther(String video) {
        long bytes = 0;
        File[] files = jobDir(video).listFiles();
        if( files != null ) {
            for(File file : files)
                bytes += file.length();
        }
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(this);
        String last = prefs.getString(PREF_PROGRESS, "");
        boolean known = last.startsWith(video + "|");
        long before = 0;
        try {
            if( known )
                before = Long.parseLong(last.substring(video.length() + 1));
        }
        catch(NumberFormatException e) {
            known = false;
        }
        prefs.edit().putString(PREF_PROGRESS, video + "|" + bytes).commit();
        // not known: last tried before progress was kept
        return !known || bytes > before + 20000;
    }

    private static void deleteAll(File dir) {
        File[] files = dir.listFiles();
        if( files != null ) {
            for(File file : files) {
                if( !file.delete() )
                    Log.e(TAG, "couldn't delete " + file);
            }
        }
        if( dir.exists() && !dir.delete() )
            Log.e(TAG, "couldn't delete " + dir);
    }

    /** Unfinished files from when ELS was closed part way (each can be hundreds of MB). */
    private void deleteLeftovers() {
        String keep = replacing(this);
        ArrayList<String> jobs = new ArrayList<>();
        synchronized( queueLock ) {
            for(String entry : readQueue(this))
                jobs.add(jobDir(entry.split("\\|")[0]).getName());
        }
        File[] all = workDir().listFiles();
        if( all != null ) {
            for(File dir : all) {
                if( dir.isDirectory() && !jobs.contains(dir.getName()) )
                    deleteAll(dir);
            }
        }
        for(File dir : new File[]{workDir(), getCacheDir()}) { // the cache: where els.57 and before put them
            File[] files = dir.listFiles();
            if( files == null )
                continue;
            for(File file : files) {
                if( file.getName().startsWith("els_finish_") && file.getName().endsWith(".mp4") && !keep.startsWith(file.getAbsolutePath() + "|") ) {
                    long mb = file.length() >> 20;
                    if( file.delete() )
                        ElsDiagnostics.event("finish-after: deleted an unfinished file (" + mb + " MB)");
                }
            }
        }
    }

    private static int parseInt(String s) {
        try {
            return Integer.parseInt(s.trim());
        }
        catch(NumberFormatException e) {
            return 0;
        }
    }

    private static double parseDouble(String s, double fallback) {
        try {
            return Double.parseDouble(s.trim());
        }
        catch(NumberFormatException e) {
            return fallback;
        }
    }

    /** Stabilizes one video and replaces the original. */
    private boolean finishOne(String entry) {
        String[] parts = entry.split("\\|");
        Uri uri = Uri.parse(parts[0]);
        double focal = parseDouble(parts[1], 0.65);
        double crop = parseDouble(parts[2], 1.15);
        SharedPreferences prefs = PreferenceManager.getDefaultSharedPreferences(this);
        boolean rollingShutter = prefs.getBoolean(ElsRenderer.PREF_ROLLING_SHUTTER, ElsRenderer.PREF_ROLLING_SHUTTER_DEFAULT);
        File out = new File(workDir(), "els_finish_" + System.currentTimeMillis() + ".mp4");
        long start = System.currentTimeMillis();
        try {
            long size = sizeOf(uri);
            String extra = parts.length > 5 ? parts[5] : ""; // see Plan.extra
            boolean slow = extra.contains(Plan.SLOW), lapse = extra.contains(Plan.LAPSE);
            boolean sixty = slow || (!lapse && prefs.getBoolean(ElsMotionBlend.PREF_60, false));
            File job = jobDir(parts[0]);
            if( !job.isDirectory() && !job.mkdirs() )
                throw new IOException("can't make " + job);
            // the encoded frames are kept until the finished file has been put together from them
            long done = new File(job, ElsFinisher.VIDEO_FILE).length();
            if( size > 0 && workDir().getUsableSpace() + done < size * (sixty ? 7 : 6) / 2 + 50L * 1024 * 1024 ) {
                ElsDiagnostics.event("finish-after: not enough free space to finish a " + (size >> 20) + " MB video, kept as filmed");
                return false;
            }
            ElsFinisher finisher = new ElsFinisher(this, uri, focal, crop, rollingShutter && !lapse, job, out); // a time-lapse's frames say nothing about how the phone moved during one
            finisher.setAutoCrop(crop > 1.0); // 1: ELS is off, and this is finished for something else
            boolean copy = isCopy(parts);
            finisher.setNoiseCleaning(!lapse && prefs.getBoolean(ElsFinisher.PREF_NR, true)); // a time-lapse's frames are too different
            if( !lapse && !copy && prefs.getBoolean(ElsRenderer.PREF_HORIZON, ElsRenderer.PREF_HORIZON_DEFAULT) )
                finisher.setLevel(com.elscamera.camera.LevelTrack.read(kept(parts[0])));
            finisher.setCalm(lapse || extra.contains(Plan.GIMBAL));
            if( prefs.getBoolean(ElsFinisher.PREF_TALL, false) )
                finisher.setTall(faces(parts[0]));
            finisher.setFlat(prefs.getBoolean(ElsRenderer.PREF_FLAT, false));
            if( parts.length > 4 )
                finisher.setSharpness(parseInt(parts[4]));
            finisher.setMotionBlur(!lapse && !slow && prefs.getBoolean(ElsFinisher.PREF_BLUR, true));
            finisher.setMotionBlend(!lapse && !slow && prefs.getBoolean(ElsMotionBlend.PREF, false));
            finisher.setSixty(sixty);
            if( slow )
                finisher.setHalfSpeed();
            else
                finisher.setSlow(!lapse && prefs.getBoolean(ElsFinisher.PREF_SLOW, false));
            // not on top of a look already in the video
            if( !ElsRenderer.COLOUR_LOOKS && prefs.getBoolean(ElsRenderer.PREF_AFTER_COLOUR, false) )
                finisher.setColour(prefs);
            finisher.setBrightenDark(prefs.getBoolean(ElsRenderer.PREF_NIGHT, true));
            if( copy ) {
                finisher.setHalfSpeedOff();
                finisher.setBrightenDark(false);
                finisher.setFlat(false);
                finisher.setColour(null);
                finisher.setCopy(faces(parts[0]));
            }
            final long[] lastUpdate = {0};
            finisher.run(new ElsFinisher.Progress() {
                @Override
                public void onProgress(float fraction) {
                    percent = Math.round(100 * fraction);
                    long now = System.currentTimeMillis();
                    if( now - lastUpdate[0] < 1000 && fraction < 1.0f )
                        return;
                    lastUpdate[0] = now;
                    NotificationManager nm = (NotificationManager)getSystemService(Context.NOTIFICATION_SERVICE);
                    if( nm != null )
                        nm.notify(NOTIFICATION_ID, buildNotification(getString(R.string.els_finish_working), Math.round(100 * fraction), true));
                }

                @Override
                public boolean isCancelled() {
                    return stopping || recording;
                }
            });
            if( !out.exists() || out.length() < 1024 )
                throw new IOException("stabilized file missing");
            if( copy ) {
                String name = com.elscamera.camera.MediaFiles.nameOf(this, uri);
                com.elscamera.camera.MediaFiles.addVideo(this, out, (name != null ? name : "VID_" + System.currentTimeMillis()) + "_TikTok");
                ElsDiagnostics.event("copy for sharing: " + finisher.getSummary() + ", total "
                        + String.format(Locale.US, "%.1f", (System.currentTimeMillis() - start) / 1000.0) + " s");
                return true;
            }
            setReplacing(out.getAbsolutePath() + "|" + uri);
            replace(uri, out);
            setReplacing("");
            lessShake = (int)Math.round(100.0 * finisher.getShakeRemoved());
            ElsDiagnostics.event("finish-after: " + finisher.getSummary() + ", total "
                    + String.format(Locale.US, "%.1f", (System.currentTimeMillis() - start) / 1000.0) + " s, original replaced");
            if( wantsCopies(this) ) {
                keepFaces(this, uri, faces(parts[0]).finished(finisher.getSpeed(), finisher.getCrop()));
                enqueueCopy(this, uri);
            }
            return true;
        }
        catch(ElsFinisher.CancelledException e) {
            interrupted = true;
            return false;
        }
        catch(IOException | RuntimeException e) {
            Log.e(TAG, "finish failed: " + e);
            boolean cut = !replacing(this).isEmpty();
            ElsDiagnostics.event("finish-after: failed (" + e.getMessage() + "), " + (cut ? "will replace the video again" : "video kept as filmed"));
            if( cut )
                recover();
            return false;
        }
        catch(OutOfMemoryError e) {
            ElsDiagnostics.event("finish-after: not enough memory for this video, kept as filmed");
            return false;
        }
        finally {
            if( replacing(this).isEmpty() && out.exists() && !out.delete() )
                Log.e(TAG, "couldn't delete " + out);
        }
    }

    private long sizeOf(Uri uri) {
        if( "file".equals(uri.getScheme()) )
            return new File(uri.getPath()).length();
        try( ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "r") ) {
            return pfd != null ? pfd.getStatSize() : -1;
        }
        catch(IOException | RuntimeException e) {
            return -1;
        }
    }

    /** Overwrites the original video with the stabilized one. */
    private void replace(Uri uri, File stabilized) throws IOException {
        if( "file".equals(uri.getScheme()) ) {
            File target = new File(uri.getPath());
            if( !target.exists() )
                throw new FileNotFoundException("the video has been deleted"); // don't bring it back
            try( InputStream in = new FileInputStream(stabilized); FileOutputStream os = new FileOutputStream(target, false) ) {
                copy(in, os);
                sync(os);
            }
            MediaScannerConnection.scanFile(this, new String[]{target.getAbsolutePath()}, null, null);
            return;
        }
        try( ParcelFileDescriptor pfd = getContentResolver().openFileDescriptor(uri, "wt") ) {
            if( pfd == null )
                throw new IOException("can't write the original");
            try( InputStream in = new FileInputStream(stabilized); FileOutputStream os = new FileOutputStream(pfd.getFileDescriptor()) ) {
                copy(in, os);
                sync(os);
            }
        }
    }

    private static void sync(FileOutputStream os) throws IOException {
        try {
            os.getFD().sync();
        }
        catch(SyncFailedException e) {
            Log.d(TAG, "this storage can't sync: " + e);
        }
    }

    private static void copy(InputStream in, OutputStream os) throws IOException {
        byte[] buffer = new byte[256 * 1024];
        int n;
        while( (n = in.read(buffer)) > 0 )
            os.write(buffer, 0, n);
        os.flush();
    }

    private Notification buildNotification(String text, int percent, boolean ongoing) {
        NotificationManager nm = (NotificationManager)getSystemService(Context.NOTIFICATION_SERVICE);
        if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && nm != null && nm.getNotificationChannel(CHANNEL) == null ) {
            NotificationChannel channel = new NotificationChannel(CHANNEL, getString(R.string.els_finish_channel), NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(channel);
        }
        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O ?
                new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        builder.setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(getString(R.string.els_finish_title))
                .setContentText(percent >= 0 ? text + " · " + percent + "%" : text)
                .setOngoing(ongoing)
                .setOnlyAlertOnce(true)
                .setAutoCancel(!ongoing);
        if( percent >= 0 )
            builder.setProgress(100, percent, false);
        Intent open = new Intent(this, MainActivity.class);
        builder.setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE));
        return builder.build();
    }
}
