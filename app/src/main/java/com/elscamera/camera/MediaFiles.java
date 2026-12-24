package com.elscamera.camera;

import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.MediaStore;
import android.util.Size;

import com.elscamera.app.ElsDiagnostics;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;

/** Photos and videos in the phone's gallery, in DCIM/ELS Camera. From Android 10 on a file is
 *  hidden from other apps (IS_PENDING) until it is whole; before that it is a plain file that
 *  is made known to the gallery once it is whole. Not on the main thread. */
public final class MediaFiles {
    private static final String FOLDER = "ELS Camera";
    public static final String JPEG = "image/jpeg", DNG = "image/x-adobe-dng", MP4 = "video/mp4";

    /** A file being made. */
    public static final class Item {
        final String name, type;
        final Uri uri; // Android 10 on
        final File file; // before

        private Item(String name, String type, Uri uri, File file) {
            this.name = name;
            this.type = type;
            this.uri = uri;
            this.file = file;
        }

        /** Enough to find it again (fromNote()). */
        String note() {
            return name + "\n" + type + "\n" + (uri != null ? uri : "") + "\n" + (file != null ? file.getPath() : "");
        }

        static Item fromNote(String note) {
            String[] p = note.split("\n", -1);
            if( p.length < 4 || (p[2].isEmpty() && p[3].isEmpty()) )
                return null;
            return new Item(p[0], p[1], p[2].isEmpty() ? null : Uri.parse(p[2]), p[3].isEmpty() ? null : new File(p[3]));
        }
    }

    private MediaFiles() {
    }

    private static boolean modern() {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q;
    }

    private static Uri collection(String type) {
        if( modern() )
            return type.equals(MP4) ? MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                    : MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        return type.equals(MP4) ? MediaStore.Video.Media.EXTERNAL_CONTENT_URI : MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
    }

    /** @param name Without extension. */
    static Item create(Context context, String name, String type) throws IOException {
        String full = name + (type.equals(MP4) ? ".mp4" : type.equals(DNG) ? ".dng" : ".jpg");
        if( !modern() ) {
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), FOLDER);
            if( !dir.isDirectory() && !dir.mkdirs() )
                throw new IOException("can't make the folder " + dir);
            return new Item(full, type, null, new File(dir, full));
        }
        ContentValues v = new ContentValues();
        v.put(MediaStore.MediaColumns.DISPLAY_NAME, full);
        v.put(MediaStore.MediaColumns.MIME_TYPE, type);
        v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/" + FOLDER);
        v.put(MediaStore.MediaColumns.IS_PENDING, 1);
        v.put(MediaStore.MediaColumns.DATE_TAKEN, System.currentTimeMillis());
        try {
            Uri uri = context.getContentResolver().insert(collection(type), v);
            if( uri == null )
                throw new IOException("the gallery refused " + full);
            return new Item(full, type, uri, null);
        }
        catch(RuntimeException e) {
            throw new IOException("the gallery refused " + full, e);
        }
    }

    static ParcelFileDescriptor open(Context context, Item item) throws IOException {
        if( item.file != null )
            return ParcelFileDescriptor.open(item.file, ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_CREATE);
        try {
            ParcelFileDescriptor fd = context.getContentResolver().openFileDescriptor(item.uri, "rw");
            if( fd == null )
                throw new FileNotFoundException("no file behind " + item.uri);
            return fd;
        }
        catch(SecurityException | IllegalStateException | IllegalArgumentException e) {
            throw new IOException("can't open " + item.uri, e);
        }
    }

    static OutputStream write(Context context, Item item) throws IOException {
        if( item.file != null )
            return new FileOutputStream(item.file);
        try {
            OutputStream out = context.getContentResolver().openOutputStream(item.uri);
            if( out == null )
                throw new FileNotFoundException("no file behind " + item.uri);
            return out;
        }
        catch(SecurityException | IllegalStateException | IllegalArgumentException e) {
            throw new IOException("can't open " + item.uri, e);
        }
    }

    /** The file is whole: shows it in the gallery. Returns its address there, or null if the
     *  gallery doesn't know it (the file itself is kept in any case). */
    static Uri publish(Context context, Item item) {
        try {
            ContentValues v = new ContentValues();
            if( item.uri != null ) {
                v.put(MediaStore.MediaColumns.IS_PENDING, 0);
                if( context.getContentResolver().update(item.uri, v, null, null) != 1 )
                    ElsDiagnostics.event("gallery: " + item.name + " could not be marked as whole");
                return item.uri;
            }
            v.put(MediaStore.MediaColumns.DISPLAY_NAME, item.name);
            v.put(MediaStore.MediaColumns.MIME_TYPE, item.type);
            v.put(MediaStore.MediaColumns.DATA, item.file.getPath());
            v.put(MediaStore.MediaColumns.SIZE, item.file.length());
            v.put("datetaken", System.currentTimeMillis());
            Uri uri = context.getContentResolver().insert(collection(item.type), v);
            MediaScannerConnection.scanFile(context, new String[]{item.file.getPath()}, new String[]{item.type}, null);
            return uri;
        }
        catch(RuntimeException e) {
            ElsDiagnostics.error("gallery: couldn't show " + item.name, e);
            if( item.file != null )
                MediaScannerConnection.scanFile(context, new String[]{item.file.getPath()}, new String[]{item.type}, null);
            return item.uri;
        }
    }

    /** Puts a finished video into the gallery as a new one. @param name Without extension. */
    public static Uri addVideo(Context context, File video, String name) throws IOException {
        Item item = create(context, name, MP4);
        boolean whole = false;
        try( java.io.InputStream in = new java.io.FileInputStream(video); OutputStream out = write(context, item) ) {
            byte[] buffer = new byte[256 * 1024];
            int n;
            while( (n = in.read(buffer)) > 0 )
                out.write(buffer, 0, n);
            whole = true;
        }
        finally {
            if( !whole )
                delete(context, item);
        }
        return publish(context, item);
    }

    /** A video's name without extension, or null. */
    public static String nameOf(Context context, Uri uri) {
        String name = null;
        if( "file".equals(uri.getScheme()) ) {
            name = uri.getLastPathSegment();
        }
        else {
            try( android.database.Cursor c = context.getContentResolver().query(uri, new String[]{MediaStore.MediaColumns.DISPLAY_NAME}, null, null, null) ) {
                if( c != null && c.moveToFirst() )
                    name = c.getString(0);
            }
            catch(RuntimeException e) {
                ElsDiagnostics.error("the name of " + uri, e);
            }
        }
        int dot = name != null ? name.lastIndexOf('.') : -1;
        return dot > 0 ? name.substring(0, dot) : name;
    }

    /** Only for files with nothing worth keeping in them. */
    static void delete(Context context, Item item) {
        try {
            if( item.uri != null )
                context.getContentResolver().delete(item.uri, null, null);
            else if( !item.file.delete() && item.file.exists() )
                ElsDiagnostics.event("couldn't delete " + item.file);
        }
        catch(RuntimeException e) {
            ElsDiagnostics.error("couldn't delete " + item.name, e);
        }
    }

    // ---------------------------------------------------------------- the button to the gallery

    /** The newest photo or video made with this app: {address, type}, or null. */
    public static String[] newest(Context context) {
        String[] best = null;
        long bestTime = Long.MIN_VALUE;
        for(String type : new String[]{JPEG, MP4}) {
            Uri from = collection(type);
            String where = modern() ? MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?" : MediaStore.MediaColumns.DATA + " LIKE ?";
            String like = modern() ? Environment.DIRECTORY_DCIM + "/" + FOLDER + "%" : "%/" + Environment.DIRECTORY_DCIM + "/" + FOLDER + "/%";
            try( Cursor c = context.getContentResolver().query(from, new String[]{MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DATE_ADDED},
                    where + " AND " + MediaStore.MediaColumns.MIME_TYPE + " = ?", new String[]{like, type}, MediaStore.MediaColumns.DATE_ADDED + " DESC") ) {
                if( c != null && c.moveToFirst() && c.getLong(1) > bestTime ) {
                    bestTime = c.getLong(1);
                    best = new String[]{ContentUris.withAppendedId(from, c.getLong(0)).toString(), type};
                }
            }
            catch(RuntimeException e) {
                ElsDiagnostics.event("gallery: couldn't look for earlier files: " + e);
            }
        }
        return best;
    }

    /** A small picture of a photo or video, or null. */
    @SuppressWarnings("deprecation")
    public static Bitmap thumbnail(Context context, Uri uri, String type) {
        if( uri == null )
            return null;
        ContentResolver r = context.getContentResolver();
        try {
            if( modern() )
                return r.loadThumbnail(uri, new Size(256, 256), null);
            long id = ContentUris.parseId(uri);
            return type.equals(MP4) ? MediaStore.Video.Thumbnails.getThumbnail(r, id, MediaStore.Video.Thumbnails.MINI_KIND, null)
                    : MediaStore.Images.Thumbnails.getThumbnail(r, id, MediaStore.Images.Thumbnails.MINI_KIND, null);
        }
        catch(IOException | RuntimeException e) {
            ElsDiagnostics.event("no small picture of " + uri + ": " + e);
            return null;
        }
    }
}
