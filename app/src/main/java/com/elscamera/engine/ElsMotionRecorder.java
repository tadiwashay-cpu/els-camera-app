package com.elscamera.engine;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.util.Log;
import android.view.Surface;

import com.elscamera.app.ElsDiagnostics;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;

/** ELS motion photos: while the camera is open in photo mode, keeps the last couple of seconds of
 *  video in memory (already compressed, about 3 MB), and when a photo is taken saves the part
 *  around it. No sound: that would need the microphone on all the time in photo mode.
 */
public class ElsMotionRecorder {
    private static final String TAG = "ElsMotionRecorder";
    public static final String PREF = "preference_els_motion_photo";
    private static final long BEFORE_US = 1500000, AFTER_US = 1500000;
    /** Kept so a clip can start on a key frame (one a second) at least BEFORE_US back. */
    private static final long KEEP_US = BEFORE_US + 1200000;
    private static final int FRAME_RATE = 30;

    private static class Packet {
        final byte[] data;
        final long ptsUs;
        final boolean key;

        Packet(byte[] data, long ptsUs, boolean key) {
            this.data = data;
            this.ptsUs = ptsUs;
            this.key = key;
        }
    }

    /** The video around one photo; still being filmed when it is made. */
    public static class Clip {
        private final long shutterUs;
        private final int rotation;
        private final ArrayList<Packet> packets = new ArrayList<>();
        private MediaFormat format;
        private boolean done;

        private Clip(long shutterUs, int rotation) {
            this.shutterUs = shutterUs;
            this.rotation = rotation;
        }

        private synchronized void finish(MediaFormat format) {
            if( done )
                return;
            this.format = format;
            done = true;
            notifyAll();
        }

        /** Waits for the clip and writes it as an MP4.
         *  @return When in the video the photo was taken, in microseconds, or -1 if there is no video. */
        public long write(File file) throws IOException {
            synchronized( this ) {
                long end = SystemClock.elapsedRealtime() + 6000;
                while( !done ) {
                    long left = end - SystemClock.elapsedRealtime();
                    if( left <= 0 )
                        break;
                    try {
                        wait(left);
                    }
                    catch(InterruptedException e) {
                        return -1;
                    }
                }
                if( !done || format == null || packets.size() < 5 )
                    return -1;
            }
            MediaMuxer muxer = new MediaMuxer(file.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            try {
                int track = muxer.addTrack(format);
                muxer.setOrientationHint(rotation);
                muxer.start();
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                long first = packets.get(0).ptsUs, last = -1;
                for(Packet p : packets) {
                    if( p.ptsUs - first <= last )
                        continue; // times must go up
                    last = p.ptsUs - first;
                    info.set(0, p.data.length, last, p.key ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0);
                    muxer.writeSampleData(track, ByteBuffer.wrap(p.data), info);
                }
                muxer.stop();
                return Math.max(0, Math.min(last, shutterUs - first));
            }
            catch(RuntimeException e) {
                throw new IOException("couldn't write the clip: " + e);
            }
            finally {
                muxer.release();
            }
        }
    }

    private final MediaCodec encoder;
    private final Surface surface;
    private final HandlerThread thread;
    private final ArrayDeque<Packet> ring = new ArrayDeque<>();
    private final ArrayList<Clip> open = new ArrayList<>();
    private MediaFormat format;
    private boolean released;

    /** @throws IOException or RuntimeException if there is no encoder for this size. */
    public ElsMotionRecorder(int width, int height) throws IOException {
        MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        f.setInteger(MediaFormat.KEY_BIT_RATE, (int)Math.min(12000000L, Math.max(2000000L, width * (long)height * FRAME_RATE / 5)));
        f.setInteger(MediaFormat.KEY_FRAME_RATE, FRAME_RATE);
        f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        thread = new HandlerThread("ElsMotionPhoto");
        thread.start();
        try {
            encoder.setCallback(new MediaCodec.Callback() {
                @Override
                public void onInputBufferAvailable(MediaCodec codec, int index) {
                }

                @Override
                public void onOutputBufferAvailable(MediaCodec codec, int index, MediaCodec.BufferInfo info) {
                    try {
                        ByteBuffer data = codec.getOutputBuffer(index);
                        if( data != null && info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 ) {
                            byte[] copy = new byte[info.size];
                            data.position(info.offset);
                            data.limit(info.offset + info.size);
                            data.get(copy);
                            add(new Packet(copy, info.presentationTimeUs, (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0));
                        }
                        codec.releaseOutputBuffer(index, false);
                    }
                    catch(IllegalStateException e) {
                        // being released
                    }
                }

                @Override
                public void onError(MediaCodec codec, MediaCodec.CodecException e) {
                    Log.e(TAG, "encoder error: " + e);
                    ElsDiagnostics.event("motion photo: video encoder error " + e.getDiagnosticInfo());
                    closeClips();
                }

                @Override
                public void onOutputFormatChanged(MediaCodec codec, MediaFormat f) {
                    synchronized( ElsMotionRecorder.this ) {
                        format = f;
                    }
                }
            }, new Handler(thread.getLooper()));
            encoder.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            surface = encoder.createInputSurface();
            encoder.start();
        }
        catch(RuntimeException e) {
            encoder.release();
            thread.quitSafely();
            throw e;
        }
    }

    /** Where the camera sends its frames. */
    public Surface getSurface() {
        return surface;
    }

    private synchronized void add(Packet p) {
        if( released )
            return;
        ring.addLast(p);
        // drop whole groups from the front: the ring always starts with a key frame
        while( true ) {
            long second = -1;
            boolean first = true;
            for(Packet q : ring) {
                if( !first && q.key ) {
                    second = q.ptsUs;
                    break;
                }
                first = false;
            }
            if( second < 0 || p.ptsUs - second < KEEP_US )
                break;
            do {
                ring.removeFirst();
            } while( !ring.isEmpty() && !ring.peekFirst().key );
        }
        for(int i = open.size() - 1; i >= 0; i--) {
            Clip clip = open.get(i);
            clip.packets.add(p);
            if( p.ptsUs >= clip.shutterUs + AFTER_US ) {
                clip.finish(format);
                open.remove(i);
            }
        }
    }

    /** Call as a photo is taken. @param rotation How the video is turned to be upright. */
    public synchronized Clip startClip(int rotation) {
        if( released || ring.isEmpty() || format == null )
            return null;
        // the camera stamps frames with one of Android's two clocks: whichever fits
        long newest = ring.peekLast().ptsUs;
        long now = newest;
        for(long clock : new long[]{System.nanoTime() / 1000, SystemClock.elapsedRealtimeNanos() / 1000}) {
            if( Math.abs(clock - newest) < 1000000 )
                now = clock;
        }
        Clip clip = new Clip(now, ((rotation % 360) + 360) % 360);
        // from the last key frame at least BEFORE_US back, or the oldest there is
        long from = Long.MIN_VALUE;
        for(Packet p : ring) {
            if( p.key && (from == Long.MIN_VALUE || p.ptsUs <= now - BEFORE_US) )
                from = p.ptsUs;
        }
        boolean on = false;
        for(Packet p : ring) {
            on |= p.key && p.ptsUs == from;
            if( on )
                clip.packets.add(p);
        }
        open.add(clip);
        return clip;
    }

    private synchronized void closeClips() {
        for(Clip clip : open)
            clip.finish(format);
        open.clear();
    }

    /** Clips still being filmed keep what they have. */
    public void release() {
        closeClips();
        synchronized( this ) {
            if( released )
                return;
            released = true;
            ring.clear();
        }
        try {
            encoder.stop();
        }
        catch(RuntimeException e) {
            Log.e(TAG, "encoder stop: " + e);
        }
        encoder.release();
        surface.release();
        thread.quitSafely();
    }
}
