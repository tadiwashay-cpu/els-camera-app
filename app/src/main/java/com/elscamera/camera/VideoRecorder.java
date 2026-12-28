package com.elscamera.camera;

import android.app.ActivityManager;
import android.content.Context;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.os.StatFs;
import android.os.SystemClock;
import android.view.Surface;

import com.elscamera.app.ElsDiagnostics;
import com.elscamera.app.ElsFinishService;
import com.elscamera.app.R;
import com.elscamera.engine.ElsBitrate;
import com.elscamera.engine.ElsFrameMeter;
import com.elscamera.engine.ElsGravity;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.util.ArrayDeque;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Records one video with sound. It doesn't need the camera screen: once stopped it finishes the
 *  file on its own threads.
 *
 *  camera --> VideoPath --> video encoder --\
 *                       microphone, encoder --> queue --> writer thread --> Mp4Writer --> file
 *
 *  Whatever goes wrong (encoder, microphone, storage, camera), what was filmed until then is
 *  kept, and if the app is closed in the middle the next start makes the file whole
 *  (recoverAll()).
 */
public final class VideoRecorder implements SoundRecorder.Sink {
    /** Called on the main thread. */
    public interface Listener {
        /** Let the camera send its frames here. */
        void surfaceReady(VideoRecorder r, Surface surface);

        /** The first frame is in. */
        void filming(VideoRecorder r);

        /** The recording is ending by itself. The camera has to stop using the surface
         *  (cameraDone()), as after stop(). */
        void ending(VideoRecorder r);

        /** @param uri     The video, or null if nothing could be kept.
         *  @param problem What went wrong, or null. */
        void over(VideoRecorder r, Uri uri, String problem);
    }

    /** Below this the recording stops, so the file can still be finished. */
    private static final long LEAST_SPACE = 150L << 20, SPACE_TO_START = 300L << 20;
    /** Frames waiting for a slow storage: beyond this the encoder has to wait. */
    private static final int MOST_QUEUED = 32 << 20;
    private static final long END_MS = 4000, FIRST_FRAME_MS = 6000;

    private static final class Packet {
        final int track, rate, channels; // rate and channels: only with settings
        final boolean settings, key;
        final byte[] data;
        final long us;

        Packet(int track, byte[] data, long us, boolean key) {
            this(track, data, us, key, false, 0, 0);
        }

        Packet(int track, byte[] data, long us, boolean key, boolean settings, int rate, int channels) {
            this.track = track;
            this.data = data;
            this.us = us;
            this.key = key;
            this.settings = settings;
            this.rate = rate;
            this.channels = channels;
        }
    }

    /** One recording at a time: the last one may still be finishing its file. */
    private static final Object turnLock = new Object();
    private static VideoRecorder current;
    /** Journals made by this run of the app: not cut off, so not to be recovered. */
    private static final java.util.HashSet<String> ownJournals = new java.util.HashSet<>();

    private final Context app;
    private final Dim size;
    private final int fps, turn;
    private final boolean withSound;
    private final String name;
    private final VideoPath.Maker maker;
    private Plan plan;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final HandlerThread thread = new HandlerThread("ElsRecorder");
    private final Handler handler;
    private final CountDownLatch cameraDone = new CountDownLatch(1);
    private final ElsFrameMeter meter = new ElsFrameMeter();
    private volatile CameraController camera; // only for the log
    private CameraInfo levelFor;
    private volatile ElsGravity gravity;
    private final double[] down = new double[3];
    private final LevelTrack level = new LevelTrack(); // written by one thread, read when that is over

    // recorder thread
    private MediaCodec encoder;
    private Surface encoderSurface;
    private volatile VideoPath path;
    private SoundRecorder sound;
    private final FrameClock clock = new FrameClock();
    private boolean settingsSent;
    private long lapseMs, lapseStart, lapseFrames;
    private boolean lessWind, voice;
    private final FaceTrack faces = new FaceTrack(); // synchronized on itself
    private volatile long firstUs = Long.MIN_VALUE; // the first frame, as the camera stamped it
    private boolean started;

    // writer thread
    private MediaFiles.Item item;
    private File journal;
    private ParcelFileDescriptor file;
    private Mp4Writer mp4;

    // synchronized on queue
    private final ArrayDeque<Packet> queue = new ArrayDeque<>();
    private long queued;
    private boolean videoOver, soundOver = true, deaf; // deaf: nothing more can be written
    private boolean stopping;
    private long stoppedAt, startedAt, firstFrameAt = -1;
    private int queueWaits;
    private String problem;
    private boolean soundLost;

    /** @param turn How the video has to be turned to be upright (Turn.picture()). */
    public VideoRecorder(Context context, String name, Dim size, int fps, int turn, boolean withSound, Plan plan, VideoPath.Maker maker, Listener listener) {
        this.plan = plan;
        app = context.getApplicationContext();
        this.name = name;
        this.size = size;
        this.fps = fps;
        this.turn = turn;
        this.withSound = withSound;
        this.maker = maker;
        this.listener = listener;
        thread.start();
        handler = new Handler(thread.getLooper());
    }

    /** Before start(): a time-lapse, with one frame every so many milliseconds. */
    public void setLapse(long everyMs) {
        lapseMs = everyMs;
    }

    /** Before start(). */
    public void setLessWind(boolean on) {
        lessWind = on;
    }

    /** Before start(): see VoiceFilter. */
    public void setVoice(boolean on) {
        voice = on;
    }

    /** How loud it is now, 0 to 1. Any thread. */
    public float getLoud() {
        SoundRecorder s = sound;
        return s != null ? s.getLoud() : 0.0f;
    }

    /** Where the camera saw a face, see FaceTrack. Any thread. */
    void face(long timeNs, float x, float y, float size) {
        long from = firstUs, us = timeNs / 1000 - from;
        if( from == Long.MIN_VALUE || us < 0 || us > 86400000000L )
            return;
        synchronized( faces ) {
            faces.add(us, x, y, size);
        }
    }

    /** Before start(): the camera's position, to note which way is down while filming a video that is
     *  stabilized afterwards; null for not doing that. */
    public void setLevel(CameraInfo info) {
        levelFor = info;
    }

    private void noteDown(long timeUs) {
        ElsGravity g = gravity;
        if( g != null && g.get(timeUs * 1000, down) )
            level.add(timeUs - firstUs, down);
    }

    /** For the log's camera frame rate. */
    public void setCamera(CameraController camera) {
        this.camera = camera;
    }

    public void start() {
        handler.post(this::open);
    }

    /** Ends the recording. Any thread, more than once is fine. */
    public void stop(final String why) {
        handler.post(() -> stopNow(why, null));
    }

    /** The camera doesn't use the surface any more. Any thread. */
    public void cameraDone() {
        cameraDone.countDown();
    }

    /** The user chose a point (see VideoPath.touch()). Any thread. */
    public void touch(float u, float v) {
        VideoPath p = path;
        if( p != null )
            p.touch(u, v);
    }

    /** Since the first frame, or 0. Any thread. */
    public long elapsedMs() {
        synchronized( queue ) {
            return firstFrameAt < 0 ? 0 : (stopping ? stoppedAt : SystemClock.elapsedRealtime()) - firstFrameAt;
        }
    }

    // ---------------------------------------------------------------- starting

    private void open() {
        synchronized( turnLock ) {
            long until = SystemClock.elapsedRealtime() + 10000;
            while( current != null ) {
                long left = until - SystemClock.elapsedRealtime();
                if( left <= 0 ) {
                    ElsDiagnostics.event("the last recording is still being finished after 10 s");
                    break;
                }
                try {
                    turnLock.wait(left);
                }
                catch(InterruptedException e) {
                    break;
                }
            }
            current = this;
        }
        long start = SystemClock.elapsedRealtime();
        // finishing another video would need the memory and the encoder
        ElsFinishService.setRecording(app, true);
        final IOException[] fileProblem = {null};
        Thread files = new Thread(() -> { // meanwhile: both take a moment
            try {
                openFile();
            }
            catch(IOException e) {
                fileProblem[0] = e;
            }
            catch(RuntimeException e) {
                fileProblem[0] = new IOException(app.getString(R.string.rec_storage), e);
            }
        }, "ElsOpenFile");
        try {
            long space = freeSpace();
            if( space < SPACE_TO_START )
                throw new IOException(app.getString(R.string.rec_no_space, space >> 20));
            files.start();
            try {
                openEncoder();
                openPath();
            }
            finally {
                join(files);
            }
            if( fileProblem[0] != null )
                throw fileProblem[0];
            ElsDiagnostics.setRecording(true);
            if( levelFor != null && plan.way == Plan.Way.AFTER && plan.crop > 1.0 ) {
                ElsGravity g = new ElsGravity(app, levelFor.sensorTurn, levelFor.front);
                if( g.start() )
                    gravity = g;
            }
            encoder.start();
        }
        catch(IOException | RuntimeException e) {
            ElsDiagnostics.error("RECORDING CAN'T START: " + size, e);
            synchronized( queue ) {
                problem = e instanceof IOException && e.getMessage() != null ? e.getMessage() : app.getString(R.string.rec_encoder_size);
                stopping = videoOver = true;
                stoppedAt = SystemClock.elapsedRealtime();
            }
            main.post(() -> listener.ending(this));
            close();
            return;
        }
        started = true;
        startedAt = SystemClock.elapsedRealtime();
        if( withSound ) {
            soundOver = false;
            sound = new SoundRecorder(this, lessWind, voice);
            sound.start();
        }
        new Thread(this::writeAll, "ElsWriter").start();
        ElsDiagnostics.event(plan.toString());
        ElsDiagnostics.event("recording " + name + ": " + size + " at " + fps + ", turn " + turn + ", sound " + withSound + ", ready after "
                + (startedAt - start) + " ms, " + (freeSpace() >> 20) + " MB free");
        ElsDiagnostics.encoderInfo(MediaRecorder.VideoEncoder.H264, size.width, size.height, fps);
        main.post(() -> listener.surfaceReady(this, path.input()));
    }

    private static void join(Thread t) {
        boolean interrupted = false;
        while( t.isAlive() ) {
            try {
                t.join();
            }
            catch(InterruptedException e) {
                interrupted = true;
            }
        }
        if( interrupted )
            Thread.currentThread().interrupt();
    }

    /** If ELS can't run live here, the video is filmed plain and stabilized afterwards. */
    private void openPath() {
        try {
            path = maker.open(encoderSurface, size, fps);
        }
        catch(RuntimeException e) {
            if( plan.way != Plan.Way.LIVE )
                throw e;
            ElsDiagnostics.error("ELS CAN'T RUN LIVE, this video is stabilized afterwards", e);
            synchronized( this ) {
                plan = plan.afterInstead(size);
            }
            path = VideoPath.PLAIN.open(encoderSurface, size, fps);
        }
    }

    private void openEncoder() throws IOException {
        long most = Long.MAX_VALUE;
        MediaCodecInfo.VideoCapabilities caps = CameraInfo.encoder();
        if( caps != null )
            most = caps.getBitrateRange().getUpper();
        ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
        ActivityManager am = (ActivityManager)app.getSystemService(Context.ACTIVITY_SERVICE);
        am.getMemoryInfo(memory);
        int rate = (int)ElsBitrate.defaultFor(size.width, size.height, fps, most, memory.totalMem, ElsBitrate.isRedmi12C(Build.DEVICE, Build.MODEL));
        // the best the encoder takes: High profile, then its own choice, then a low bitrate too
        for(int attempt = 0; ; attempt++) {
            MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height);
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            f.setInteger(MediaFormat.KEY_BIT_RATE, attempt < 2 ? rate : Math.min(rate, 12000000));
            f.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            f.setInteger(MediaFormat.KEY_PRIORITY, 0); // real time
            if( lapseMs > 0 && attempt == 0 )
                f.setFloat(MediaFormat.KEY_CAPTURE_RATE, 1000.0f / lapseMs); // so it doesn't spend minutes' worth of data on each frame
            if( attempt == 0 )
                f.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
            MediaCodec c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
            try {
                c.setCallback(callback, handler);
                c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                encoderSurface = c.createInputSurface();
                encoder = c;
                ElsDiagnostics.event("video encoder " + c.getName() + ", " + f.getInteger(MediaFormat.KEY_BIT_RATE) / 1000000 + " Mbps, try " + (attempt + 1));
                return;
            }
            catch(RuntimeException e) {
                c.release();
                ElsDiagnostics.event("video encoder refused try " + (attempt + 1) + ": " + e);
                if( attempt == 2 )
                    throw e;
            }
        }
    }

    private static File journals(Context app) {
        return new File(app.getFilesDir(), "els_recordings");
    }

    private void openFile() throws IOException {
        File dir = journals(app);
        if( !dir.isDirectory() && !dir.mkdirs() )
            throw new IOException("can't make " + dir);
        item = MediaFiles.create(app, name, MediaFiles.MP4);
        file = MediaFiles.open(app, item);
        journal = new File(dir, name + ".rec");
        synchronized( ownJournals ) {
            ownJournals.add(journal.getName());
        }
        mp4 = new Mp4Writer(new Channel(file), journal, item.note() + "\n" + planNote(), size.width, size.height, turn, System.currentTimeMillis());
    }

    /** Written before it is known whether ELS runs live: a live plan that failed is only lost if
     *  the app is closed during that recording too. */
    private synchronized String planNote() {
        return plan.note();
    }

    private static final class Channel implements Mp4Writer.Out {
        private final FileOutputStream stream; // keeps the channel open
        private final FileChannel channel;

        Channel(ParcelFileDescriptor file) {
            stream = new FileOutputStream(file.getFileDescriptor());
            channel = stream.getChannel();
        }

        @Override
        public void write(long at, ByteBuffer data) throws IOException {
            while( data.hasRemaining() )
                at += channel.write(data, at);
        }

        @Override
        public void truncate(long size) throws IOException {
            if( channel.size() > size )
                channel.truncate(size);
        }
    }

    private static long freeSpace() {
        try {
            return new StatFs(android.os.Environment.getExternalStorageDirectory().getPath()).getAvailableBytes();
        }
        catch(RuntimeException e) {
            return Long.MAX_VALUE; // can't tell
        }
    }

    // ---------------------------------------------------------------- frames

    private final MediaCodec.Callback callback = new MediaCodec.Callback() {
        @Override
        public void onInputBufferAvailable(MediaCodec codec, int index) {
        }

        @Override
        public void onOutputFormatChanged(MediaCodec codec, MediaFormat f) {
            ElsDiagnostics.event("video encoder gives " + f);
            sendSettings(join(f.getByteBuffer("csd-0"), f.getByteBuffer("csd-1")));
        }

        @Override
        public void onOutputBufferAvailable(MediaCodec codec, int index, MediaCodec.BufferInfo info) {
            try {
                ByteBuffer b = codec.getOutputBuffer(index);
                if( b != null && info.size > 0 ) {
                    byte[] data = new byte[info.size];
                    b.position(info.offset);
                    b.get(data);
                    if( (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0 )
                        sendSettings(data);
                    else
                        frame(data, info);
                }
                codec.releaseOutputBuffer(index, false);
                if( (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 )
                    videoIsOver();
            }
            catch(IllegalStateException e) {
                stopNow("encoder", app.getString(R.string.rec_encoder));
                ElsDiagnostics.error("video encoder output", e);
                videoIsOver();
            }
            catch(OutOfMemoryError e) {
                ElsDiagnostics.error("video encoder output", e);
                stopNow("memory", app.getString(R.string.rec_memory));
                videoIsOver();
            }
        }

        @Override
        public void onError(MediaCodec codec, MediaCodec.CodecException e) {
            ElsDiagnostics.error("VIDEO ENCODER FAILED: " + e.getDiagnosticInfo(), e);
            if( e.isTransient() )
                return;
            stopNow("encoder", app.getString(R.string.rec_encoder));
            videoIsOver();
        }
    };

    private static byte[] join(ByteBuffer a, ByteBuffer b) {
        int n = a != null ? a.remaining() : 0, m = b != null ? b.remaining() : 0;
        byte[] all = new byte[n + m];
        if( n > 0 )
            a.duplicate().get(all, 0, n);
        if( m > 0 )
            b.duplicate().get(all, n, m);
        return all;
    }

    /** Some encoders give their settings with the format, some in a first buffer, some only in
     *  front of the key frames. */
    private void sendSettings(byte[] config) {
        if( settingsSent )
            return;
        if( !Avc.hasConfig(config) ) {
            ElsDiagnostics.event("video encoder settings not usable yet (" + config.length + " bytes)");
            return;
        }
        settingsSent = true;
        add(new Packet(Mp4Writer.VIDEO, config, 0, true, true, 0, 0));
    }

    /** Every frame is shown for as long as any other. */
    private long lapseTime(long nowUs) {
        if( lapseFrames == 0 )
            lapseStart = nowUs;
        return lapseStart + lapseFrames++ * 1000000L / fps;
    }

    private void frame(byte[] data, MediaCodec.BufferInfo info) {
        long nano = System.nanoTime() / 1000, us = lapseMs > 0 ? lapseTime(nano) : clock.toNano(info.presentationTimeUs, nano, SystemClock.elapsedRealtimeNanos() / 1000);
        meter.onFrame(us * 1000, -1);
        boolean first;
        synchronized( queue ) {
            first = firstFrameAt < 0;
            if( first ) {
                firstFrameAt = SystemClock.elapsedRealtime();
                firstUs = info.presentationTimeUs;
            }
        }
        if( first ) {
            ElsDiagnostics.event("first frame " + (SystemClock.elapsedRealtime() - startedAt) + " ms after the encoder was ready, "
                    + (nano - us) / 1000 + " ms old; the camera's clock is " + clock.describe());
            main.post(() -> listener.filming(this));
        }
        boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        if( key && !settingsSent )
            sendSettings(data);
        add(new Packet(Mp4Writer.VIDEO, data, us, key));
        noteDown(info.presentationTimeUs);
    }

    @Override
    public void soundSettings(byte[] config, int rate, int channels) {
        add(new Packet(Mp4Writer.AUDIO, config, 0, true, true, rate, channels));
    }

    @Override
    public void sound(byte[] data, long timeUs) {
        add(new Packet(Mp4Writer.AUDIO, data, timeUs, true));
    }

    @Override
    public void soundOver(String problem) {
        synchronized( queue ) {
            soundOver = true;
            soundLost |= problem != null;
            queue.notifyAll();
        }
    }

    private void videoIsOver() {
        synchronized( queue ) {
            videoOver = true;
            queue.notifyAll();
        }
    }

    private void add(Packet p) {
        synchronized( queue ) {
            if( queued > MOST_QUEUED && !deaf ) {
                queueWaits++;
                long until = SystemClock.elapsedRealtime() + 5000;
                while( queued > MOST_QUEUED && !deaf ) {
                    long left = until - SystemClock.elapsedRealtime();
                    if( left <= 0 )
                        break; // better too much memory than a hole in the video
                    try {
                        queue.wait(left);
                    }
                    catch(InterruptedException e) {
                        break;
                    }
                }
            }
            if( deaf )
                return;
            queue.add(p);
            queued += p.data.length;
            queue.notifyAll();
        }
    }

    // ---------------------------------------------------------------- stopping

    /** Recorder thread. @param trouble For the user, or null. */
    private void stopNow(String why, String trouble) {
        synchronized( queue ) {
            if( trouble != null && problem == null )
                problem = trouble;
            if( stopping )
                return;
            stopping = true;
            stoppedAt = SystemClock.elapsedRealtime();
            queue.notifyAll();
        }
        ElsDiagnostics.event("recording stops: " + why);
        if( trouble != null )
            main.post(() -> listener.ending(this));
        if( !started )
            return;
        if( sound != null )
            sound.finish();
        // the path may still draw frames it held back, and the encoder only takes them while this
        // thread goes on fetching the finished ones
        new Thread(() -> {
            try {
                path.end();
            }
            catch(RuntimeException e) {
                ElsDiagnostics.error("ending the video path", e);
            }
            handler.post(this::endEncoder);
        }, "ElsPathEnd").start();
    }

    private void endEncoder() {
        try {
            encoder.signalEndOfInputStream();
        }
        catch(RuntimeException e) {
            ElsDiagnostics.error("ending the video encoder", e);
            videoIsOver();
        }
    }

    // ---------------------------------------------------------------- the writer thread

    private void writeAll() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY);
        long nextLine = SystemClock.elapsedRealtime() + 1000, nextSpace = nextLine;
        boolean asked = false;
        while( true ) {
            Packet p = null;
            boolean done;
            long now;
            synchronized( queue ) {
                if( queue.isEmpty() && !(videoOver && soundOver) ) {
                    try {
                        queue.wait(200);
                    }
                    catch(InterruptedException ignored) {
                        // only checks a little earlier
                    }
                }
                now = SystemClock.elapsedRealtime();
                if( !queue.isEmpty() ) {
                    p = queue.poll();
                    queued -= p.data.length;
                    queue.notifyAll();
                }
                done = p == null && ((videoOver && soundOver) || (stopping && now - stoppedAt > (firstFrameAt < 0 ? 800 : END_MS)));
                if( done )
                    deaf = true;
            }
            if( done )
                break;
            if( p != null ) {
                try {
                    if( p.settings )
                        mp4.setTrack(p.track, p.data, p.rate, p.channels);
                    else if( mp4.hasTrack(p.track) )
                        mp4.write(p.track, p.data, p.us, p.key);
                }
                catch(IOException | RuntimeException e) {
                    ElsDiagnostics.error("WRITING THE VIDEO FAILED after " + (mp4.bytes() >> 20) + " MB, " + (freeSpace() >> 20) + " MB free", e);
                    synchronized( queue ) {
                        deaf = true;
                        queue.clear();
                        queued = 0;
                        queue.notifyAll();
                    }
                    if( !asked )
                        handler.post(() -> stopNow("storage", app.getString(R.string.rec_storage)));
                    asked = true;
                }
            }
            if( now >= nextLine ) {
                nextLine = now + 1000;
                line();
            }
            if( now >= nextSpace && !asked ) {
                nextSpace = now + 2000;
                if( freeSpace() < LEAST_SPACE ) {
                    asked = true;
                    handler.post(() -> stopNow("storage full", app.getString(R.string.rec_full)));
                }
                else if( waitingForFirst(now) ) {
                    asked = true;
                    handler.post(() -> stopNow("no frames", app.getString(R.string.rec_no_pictures)));
                }
            }
        }
        finish();
    }

    private boolean waitingForFirst(long now) {
        synchronized( queue ) {
            return firstFrameAt < 0 && !stopping && now - startedAt > FIRST_FRAME_MS + 4 * lapseMs;
        }
    }

    /** One line a second for the log. */
    private void line() {
        long waiting;
        int waits;
        synchronized( queue ) {
            waiting = queued;
            waits = queueWaits;
        }
        int heat = -1;
        if( Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q )
            heat = ((PowerManager)app.getSystemService(Context.POWER_SERVICE)).getCurrentThermalStatus();
        CameraController c = camera;
        SoundRecorder s = sound;
        path.eachSecond(c != null ? c.getReadoutNs() : 0, heat, c != null ? c.getFps() : 0.0f);
        ElsDiagnostics.sample(String.format(Locale.US, "file: out %.1f fps, camera %.1f, dropped %d (camera %d), %d frames, %d MB, queue %d KB, waits %d, sound %s, heat %d, light: %s",
                meter.getFps(), c != null ? c.getFps() : 0.0f, meter.getDroppedFrames(), c != null ? c.getDropped() : 0, mp4.frames(), mp4.bytes() >> 20,
                waiting >> 10, waits, s != null ? s.level() : "off", heat, c != null ? c.getLight() : "?"));
    }

    /** Writer thread: makes the file whole. */
    private void finish() {
        long start = SystemClock.elapsedRealtime();
        synchronized( queue ) {
            if( !videoOver || !soundOver )
                ElsDiagnostics.event("not waiting any longer for " + (videoOver ? "" : "the video encoder ") + (soundOver ? "" : "the microphone"));
        }
        Uri uri = null;
        boolean kept = false, later = false;
        try {
            kept = mp4.finish();
        }
        catch(IOException | RuntimeException | OutOfMemoryError e) {
            ElsDiagnostics.error("FINISHING THE VIDEO FAILED, trying again at the next start", e);
            later = true;
        }
        mp4.close();
        closeFile();
        if( kept ) {
            uri = MediaFiles.publish(app, item);
            if( uri == null )
                uri = Uri.EMPTY;
            ElsDiagnostics.event(String.format(Locale.US, "saved %s: %.1f s, %d frames, %d MB, %d Mbps, finished in %d ms", item.name, mp4.durationUs() / 1.0e6,
                    mp4.frames(), mp4.bytes() >> 20, ElsBitrate.averageBitrate(mp4.bytes(), mp4.durationUs()) / 1000000, SystemClock.elapsedRealtime() - start));
        }
        else if( !later ) {
            ElsDiagnostics.event("NOTHING WAS FILMED: " + item.name + " deleted");
            MediaFiles.delete(app, item);
        }
        if( !later && !journal.delete() )
            ElsDiagnostics.event("couldn't delete " + journal);
        boolean copy = kept && !Uri.EMPTY.equals(uri) && ElsFinishService.wantsCopies(app);
        if( kept && (copy || plan.way == Plan.Way.AFTER) && !Uri.EMPTY.equals(uri) ) {
            synchronized( faces ) {
                if( faces.size() > 0 || level.size() > 0 )
                    ElsFinishService.keepFaces(app, uri, faces, level);
            }
        }
        if( kept && plan.way == Plan.Way.AFTER && !Uri.EMPTY.equals(uri) )
            ElsFinishService.enqueue(app, uri, plan.focal, plan.crop, plan.sharpness, plan.extra);
        else if( copy )
            ElsFinishService.enqueueCopy(app, uri); // after finishing, that queues it itself
        report(uri);
        handler.post(this::close);
    }

    private void closeFile() {
        if( file == null )
            return;
        try {
            file.close();
        }
        catch(IOException | RuntimeException e) {
            ElsDiagnostics.error("closing the video file", e);
        }
        file = null;
    }

    private void report(final Uri uri) {
        final String trouble;
        synchronized( queue ) {
            trouble = problem != null ? (uri != null ? app.getString(R.string.cam_kept, problem) : problem)
                    : uri == null ? app.getString(R.string.rec_nothing) : soundLost ? app.getString(R.string.rec_sound) : null;
        }
        main.post(() -> listener.over(this, uri, trouble));
    }

    /** Recorder thread, last of all: frees the encoder, once the camera has let go of it. */
    private void close() {
        if( gravity != null )
            gravity.stop();
        if( started ) {
            try {
                if( !cameraDone.await(5, TimeUnit.SECONDS) )
                    ElsDiagnostics.event("the camera still has the recorder's surface after 5 s");
            }
            catch(InterruptedException ignored) {
                // free it anyway
            }
        }
        else {
            if( mp4 != null )
                mp4.close();
            closeFile();
            if( item != null )
                MediaFiles.delete(app, item);
            if( journal != null )
                //noinspection ResultOfMethodCallIgnored
                journal.delete();
            report(null);
        }
        try {
            if( path != null )
                path.release();
        }
        catch(RuntimeException e) {
            ElsDiagnostics.error("releasing the video path", e);
        }
        if( encoder != null ) {
            try {
                encoder.stop();
            }
            catch(RuntimeException ignored) {
                // failed or never started
            }
            encoder.release();
        }
        if( encoderSurface != null )
            encoderSurface.release();
        ElsDiagnostics.setRecording(false);
        boolean last;
        synchronized( turnLock ) {
            last = current == this;
            if( last )
                current = null;
            turnLock.notifyAll();
        }
        if( last )
            ElsFinishService.setRecording(app, false);
        thread.quitSafely();
    }

    // ---------------------------------------------------------------- after the app was closed

    /** Makes videos whole that were cut off when the app was closed. Not on the main thread.
     *  @return The last one, or null if there were none. */
    public static Uri recoverAll(Context app) {
        File[] files = journals(app).listFiles();
        Uri last = null;
        if( files == null )
            return null;
        for(File journal : files) {
            String failed = journal.getName() + ".failed";
            if( !journal.getName().endsWith(".rec") )
                continue;
            synchronized( ownJournals ) {
                if( ownJournals.contains(journal.getName()) )
                    continue;
            }
            try {
                String note = Mp4Writer.readNote(journal);
                MediaFiles.Item item = note != null ? MediaFiles.Item.fromNote(note) : null;
                long us = 0;
                if( item != null ) {
                    ElsDiagnostics.event("a recording was cut off: " + item.name);
                    try( ParcelFileDescriptor file = MediaFiles.open(app, item) ) {
                        us = Mp4Writer.recover(journal, new Channel(file), file.getStatSize());
                    }
                    if( us > 0 ) {
                        last = MediaFiles.publish(app, item);
                        ElsDiagnostics.event("RECOVERED " + item.name + ": " + us / 1000 + " ms");
                        String[] lines = note.split("\n", -1);
                        Plan plan = Plan.fromNote(lines.length > 4 ? lines[4] : null);
                        if( plan != null && last != null )
                            ElsFinishService.enqueue(app, last, plan.focal, plan.crop, plan.sharpness, plan.extra);
                    }
                    else {
                        ElsDiagnostics.event("nothing had been filmed in " + item.name);
                        MediaFiles.delete(app, item);
                    }
                }
                if( !journal.delete() )
                    ElsDiagnostics.event("couldn't delete " + journal);
            }
            catch(java.io.FileNotFoundException e) {
                ElsDiagnostics.event("the cut off recording is gone: " + e.getMessage());
                //noinspection ResultOfMethodCallIgnored
                journal.delete();
            }
            catch(IOException | RuntimeException | OutOfMemoryError e) {
                ElsDiagnostics.error("RECOVERING FAILED: " + journal.getName(), e);
                // not tried for ever, but kept in case a later version can
                //noinspection ResultOfMethodCallIgnored
                journal.renameTo(new File(journal.getParentFile(), failed));
            }
        }
        return last;
    }
}
