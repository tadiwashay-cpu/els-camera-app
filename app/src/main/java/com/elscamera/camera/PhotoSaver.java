package com.elscamera.camera;

import android.content.Context;
import android.hardware.camera2.DngCreator;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import com.elscamera.app.ElsDiagnostics;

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

    private static void save(Context context, String name, String type, Content content, Done done) {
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
            uri = MediaFiles.publish(context, item);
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

    static void jpeg(final Context app, final String name, final byte[] data, final Done done) {
        run(() -> save(app, name, MediaFiles.JPEG, out -> out.write(data), done));
    }

    static void raw(final Context app, final CameraController.Raw raw, final Done done) {
        run(() -> {
            try {
                save(app, raw.name, MediaFiles.DNG, out -> {
                    try( DngCreator dng = new DngCreator(raw.camera.characteristics, raw.result) ) {
                        dng.setOrientation(Turn.exif(raw.turn));
                        dng.writeImage(out, raw.image);
                    }
                }, done);
            }
            finally {
                raw.release();
            }
        });
    }
}
