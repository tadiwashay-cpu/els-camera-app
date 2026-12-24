package com.elscamera.camera;

import android.annotation.SuppressLint;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Process;

import com.elscamera.app.ElsDiagnostics;

import java.io.IOException;
import java.nio.ByteBuffer;

/** Records the microphone as AAC, on its own thread. If the microphone fails, the video goes on
 *  without sound (or without the rest of it). */
final class SoundRecorder extends Thread {
    interface Sink {
        void soundSettings(byte[] config, int rate, int channels);

        void sound(byte[] data, long timeUs);

        /** Always called once, at the end. @param problem Null if all went well. */
        void soundOver(String problem);
    }

    private static final int BLOCK = 1024; // samples in an AAC frame

    private final Sink sink;
    private volatile boolean stopping;
    private volatile int peak;
    private volatile boolean silenced;
    private AudioRecord mic;
    private MediaCodec encoder;
    private int rate, channels;
    private boolean ended;
    private final boolean lessWind;
    private boolean voice; // see VoiceFilter
    private volatile float loud;

    /** How loud it is now, 0 to 1. */
    float getLoud() {
        return silenced ? 0.0f : loud;
    }

    /** @param lessWind See WindFilter. */
    SoundRecorder(Sink sink, boolean lessWind, boolean voice) {
        this(sink, lessWind);
        this.voice = voice;
    }

    private SoundRecorder(Sink sink, boolean lessWind) {
        super("ElsSound");
        this.lessWind = lessWind;
        this.sink = sink;
    }

    /** Records what the microphone has heard up to now, then ends. */
    void finish() {
        stopping = true;
    }

    /** For the log: the loudest since the last call, in percent, and whether Android mutes the
     *  microphone (a call, or another app uses it). */
    String level() {
        int p = peak;
        peak = 0;
        return p * 100 / 32768 + "%" + (silenced ? " MUTED BY ANDROID" : "");
    }

    @Override
    public void run() {
        String problem = null;
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
            openMic();
            openEncoder();
            record();
        }
        catch(IOException | RuntimeException | OutOfMemoryError e) {
            ElsDiagnostics.error("sound", e);
            problem = String.valueOf(e.getMessage());
        }
        finally {
            if( mic != null ) {
                try {
                    mic.stop();
                }
                catch(IllegalStateException ignored) {
                    // never started
                }
                mic.release();
            }
            if( encoder != null )
                encoder.release();
            sink.soundOver(problem);
        }
    }

    @SuppressLint("MissingPermission") // only made with the permission
    private void openMic() throws IOException {
        for(int r : new int[]{48000, 44100}) {
            for(int c : new int[]{2, 1}) {
                int mask = c == 2 ? AudioFormat.CHANNEL_IN_STEREO : AudioFormat.CHANNEL_IN_MONO;
                int least = AudioRecord.getMinBufferSize(r, mask, AudioFormat.ENCODING_PCM_16BIT);
                if( least <= 0 )
                    continue;
                AudioRecord m = null;
                try {
                    // room for a second, so nothing is lost while the phone is busy
                    m = new AudioRecord(MediaRecorder.AudioSource.CAMCORDER, r, mask, AudioFormat.ENCODING_PCM_16BIT, Math.max(least * 2, r * c * 2));
                    if( m.getState() == AudioRecord.STATE_INITIALIZED ) {
                        m.startRecording();
                        if( m.getRecordingState() == AudioRecord.RECORDSTATE_RECORDING ) {
                            mic = m;
                            rate = r;
                            channels = c;
                            ElsDiagnostics.event("microphone: " + r + " Hz, " + c + " channels");
                            return;
                        }
                    }
                }
                catch(RuntimeException e) {
                    ElsDiagnostics.event("microphone: " + r + " Hz, " + c + " channels: " + e);
                }
                if( m != null )
                    m.release();
            }
        }
        throw new IOException("the microphone can't be used (another app may have it)");
    }

    private void openEncoder() throws IOException {
        MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels);
        f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        f.setInteger(MediaFormat.KEY_BIT_RATE, channels == 2 ? 192000 : 128000);
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, BLOCK * 2 * channels * 4);
        encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        encoder.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        encoder.start();
    }

    private void record() throws IOException {
        byte[] block = new byte[BLOCK * 2 * channels], silence = new byte[block.length];
        SoundClock clock = new SoundClock(rate);
        AudioTimestamp stamp = new AudioTimestamp();
        long read = 0, blocks = 0;
        long bufferUs = mic.getBufferSizeInFrames() * 1000000L / rate;
        boolean trusted = true;
        String problem = null;
        VoiceFilter clear = voice ? new VoiceFilter(rate, channels) : null;
        WindFilter wind = lessWind ? new WindFilter(rate, channels) : null;
        while( !stopping ) {
            int n = mic.read(block, 0, block.length);
            if( n < 0 ) {
                problem = "the microphone stopped (" + n + ")";
                break;
            }
            int samples = n / (2 * channels);
            if( samples == 0 )
                continue;
            int most = 0;
            for(int i = 1; i < n; i += 8) { // loud enough for the log: every fourth value
                int v = Math.abs((block[i] << 8) | (block[i - 1] & 0xff));
                if( v > peak )
                    peak = v;
                most = Math.max(most, v);
            }
            loud = Math.max(most / 32768.0f, loud * 0.85f);
            // when the first of these samples was heard
            long readAt = System.nanoTime() / 1000, reported = -1;
            if( trusted && mic.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS && stamp.nanoTime > 0 )
                reported = stamp.nanoTime / 1000 + (read - stamp.framePosition) * 1000000L / rate;
            long at = SoundClock.recordedAt(reported, readAt, samples, rate, bufferUs);
            if( reported >= 0 && at != reported ) {
                // not switching back and forth between two clocks
                trusted = false;
                ElsDiagnostics.event("the microphone's clock is " + (reported - at) / 1000 + " ms off, not used");
            }
            read += samples;
            int missing = clock.silenceBefore(at);
            if( missing > 0 )
                ElsDiagnostics.event("sound lost: " + missing * 1000L / rate + " ms, silence added");
            while( missing > 0 ) {
                int part = Math.min(missing, BLOCK);
                encode(silence, part, clock.stamp(part, -1));
                missing -= part;
            }
            if( wind != null )
                wind.apply(block, samples);
            if( clear != null )
                clear.apply(block, samples);
            encode(block, samples, clock.stamp(samples, at));
            if( blocks++ % 50 == 0 && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q ) {
                android.media.AudioRecordingConfiguration c = mic.getActiveRecordingConfiguration();
                boolean now = c != null && c.isClientSilenced();
                if( now != silenced )
                    ElsDiagnostics.event(now ? "microphone MUTED BY ANDROID (a call or another app uses it)" : "microphone works again");
                silenced = now;
            }
        }
        encode(null, 0, clock.stamp(0, -1));
        long until = System.nanoTime() + 1500000000L;
        while( !ended && System.nanoTime() < until )
            drain(10000);
        if( problem != null )
            throw new IOException(problem);
    }

    /** @param data Null for the end. */
    private void encode(byte[] data, int samples, long timeUs) throws IOException {
        long until = System.nanoTime() + 3000000000L;
        int from = 0, sample = 2 * channels, bytes = samples * sample;
        while( true ) {
            drain(0);
            int i = encoder.dequeueInputBuffer(10000);
            if( i >= 0 ) {
                int part = 0;
                if( data != null ) {
                    ByteBuffer b = encoder.getInputBuffer(i);
                    if( b == null || b.capacity() < sample )
                        throw new IOException("sound encoder: no buffer");
                    b.clear();
                    part = Math.min(bytes - from, b.capacity() / sample * sample); // it may be small
                    b.put(data, from, part);
                }
                encoder.queueInputBuffer(i, 0, part, timeUs + from / sample * 1000000L / rate, data == null ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                from += part;
                if( from >= bytes )
                    return;
                continue;
            }
            if( System.nanoTime() > until )
                throw new IOException("the sound encoder is stuck");
        }
    }

    private void drain(long waitUs) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while( !ended ) {
            int i = encoder.dequeueOutputBuffer(info, waitUs);
            if( i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ) {
                MediaFormat f = encoder.getOutputFormat();
                ByteBuffer csd = f.getByteBuffer("csd-0");
                if( csd != null ) {
                    byte[] config = new byte[csd.remaining()];
                    csd.duplicate().get(config);
                    sink.soundSettings(config, rate, channels);
                }
                continue;
            }
            if( i < 0 )
                return;
            ByteBuffer b = encoder.getOutputBuffer(i);
            if( b != null && info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 ) {
                byte[] data = new byte[info.size];
                b.position(info.offset);
                b.get(data);
                sink.sound(data, info.presentationTimeUs);
            }
            encoder.releaseOutputBuffer(i, false);
            if( (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 )
                ended = true;
        }
    }
}
