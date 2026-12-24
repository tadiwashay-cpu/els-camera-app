package com.elscamera.camera;

import android.content.Context;
import android.hardware.camera2.DngCreator;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import com.elscamera.app.ElsDiagnostics;
import com.elscamera.app.ElsMotionPhoto;
import com.elscamera.engine.ElsMotionRecorder;

import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Writes photos to the gallery, one at a time, on a thread that outlives the camera screen. */
public final class PhotoSaver {
    public interface Done {
        /** On the main thread. @param uri Null if saving failed. */
        void saved(Uri uri, String type);
    }

    private static final ExecutorService worker = Executors.newSingleThreadExecutor(r -> new Thread(r, "ElsPhotoSaver"));
    private static final Handler main = new Handler(Looper.getMainLooper());

    private PhotoSaver() {
    }

    /** Runs other work with files on the same thread. */
    public static void run(final Runnable work) {
        worker.execute(() -> {
            try {
                work.run();
            }
            catch(RuntimeException | OutOfMemoryError e) {
                ElsDiagnostics.error("file work failed", e);
            }
        });
    }

    private interface Content {
        void write(OutputStream out) throws IOException;
    }

    private static void save(Context context, String name, String type, Content content, ElsMotionRecorder.Clip clip, Done done) {
        long start = System.nanoTime();
        MediaFiles.Item item = null;
        Uri uri = null;
        boolean whole = false;
        try {
            item = MediaFiles.create(context, name, type);
            try( OutputStream out = MediaFiles.write(context, item) ) {
                content.write(out);
            }
            whole = true;
            if( clip != null && item.uri != null ) {
                // hidden until its video is in: a gallery that sees it before keeps it as a still
                uri = item.uri;
                ElsMotionPhoto.setHidden(context, uri, true);
                ElsMotionPhoto.add(context, clip, uri, null, true);
            }
            else {
                uri = MediaFiles.publish(context, item);
                if( clip != null )
                    ElsMotionPhoto.add(context, clip, null, item.file, false);
            }
            ElsDiagnostics.event("saved " + item.name + " in " + (System.nanoTime() - start) / 1000000 + " ms" + (uri == null ? ", but the gallery didn't take it" : ""));
        }
        catch(IOException | RuntimeException | OutOfMemoryError e) {
            ElsDiagnostics.error("couldn't save " + name + " (" + type + ")", e);
            if( item != null && !whole )
                MediaFiles.delete(context, item);
        }
        final Uri result = uri;
        final boolean ok = whole;
        main.post(() -> done.saved(ok ? (result != null ? result : Uri.EMPTY) : null, type));
    }

    static void jpeg(final Context app, final String name, final byte[] data, final ElsMotionRecorder.Clip clip, final Done done) {
        run(() -> save(app, name, MediaFiles.JPEG, out -> out.write(data), clip, done));
    }

    private static final java.util.concurrent.atomic.AtomicInteger nights = new java.util.concurrent.atomic.AtomicInteger();

    /** Whether a night photo is still being made: its pictures take a lot of memory. */
    public static boolean nightBusy() {
        return nights.get() > 0;
    }

    /** Makes one photo of several. @param exif See Turn.exif(). */
    static void night(final Context app, final String name, final Dim size, final java.util.ArrayList<NightMerge.Frame> pictures, final int exif, final Done done) {
        final String date = new java.text.SimpleDateFormat("yyyy:MM:dd HH:mm:ss", java.util.Locale.US).format(new java.util.Date());
        nights.incrementAndGet();
        run(() -> {
            byte[] jpeg = null;
            try {
                long start = System.nanoTime();
                NightMerge.Frame first = pictures.remove(0);
                byte[] picture;
                try {
                    NightMerge m = new NightMerge(size.width, size.height, first);
                    while( !pictures.isEmpty() )
                        m.add(pictures.remove(0));
                    picture = m.finish(true);
                    ElsDiagnostics.event("night photo: " + m.describe() + ", " + (System.nanoTime() - start) / 1000000 + " ms");
                }
                catch(OutOfMemoryError e) {
                    ElsDiagnostics.error("night photo: only the first picture", e);
                    pictures.clear();
                    picture = first.nv21();
                }
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(size.width * size.height / 3);
                if( new android.graphics.YuvImage(picture, android.graphics.ImageFormat.NV21, size.width, size.height, null)
                        .compressToJpeg(new android.graphics.Rect(0, 0, size.width, size.height), 95, out) )
                    jpeg = NightMerge.withTurn(out.toByteArray(), exif, date);
                else
                    ElsDiagnostics.event("NIGHT PHOTO FAILED: no JPEG was made");
            }
            catch(RuntimeException | OutOfMemoryError e) {
                ElsDiagnostics.error("NIGHT PHOTO FAILED", e);
            }
            finally {
                nights.decrementAndGet();
            }
            if( jpeg == null ) {
                main.post(() -> done.saved(null, MediaFiles.JPEG));
                return;
            }
            final byte[] data = jpeg;
            save(app, name, MediaFiles.JPEG, out -> out.write(data), null, done);
        });
    }

    static void raw(final Context app, final CameraController.Raw raw, final Done done) {
        run(() -> {
            try {
                save(app, raw.name, MediaFiles.DNG, out -> {
                    try( DngCreator dng = new DngCreator(raw.camera.characteristics, raw.result) ) {
                        dng.setOrientation(Turn.exif(raw.turn));
                        dng.writeImage(out, raw.image);
                    }
                }, null, done);
            }
            finally {
                raw.release();
            }
        });
    }
}
