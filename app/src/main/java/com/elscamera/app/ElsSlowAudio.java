package com.elscamera.app;

import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;

import com.elscamera.engine.ElsResampler;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.ShortBuffer;

/** ELS finish-after: makes a slowed copy of a video's sound (ElsResampler) as an .m4a file. */
class ElsSlowAudio {
    private static final long TIMEOUT_US = 10000;

    /** @param extractor With the sound track selected, at its start. */
    static void make(MediaExtractor extractor, MediaFormat format, double speed, File out, ElsFinisher.Progress progress) throws IOException {
        MediaCodec decoder = null, encoder = null;
        MediaMuxer muxer = null;
        boolean started = false;
        try {
            decoder = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME));
            decoder.configure(format, null, null, 0);
            decoder.start();
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo(), encoded = new MediaCodec.BufferInfo();
            ElsResampler resampler = null;
            int channels = 0, rate = 0, track = -1;
            long made = 0, firstUs = Math.max(0, extractor.getSampleTime());
            short[] waiting = null;
            int sent = 0;
            boolean inputDone = false, decoded = false, endSent = false, done = false;
            int idle = 0;
            while( !done ) {
                if( progress.isCancelled() )
                    throw new ElsFinisher.CancelledException();
                boolean busy = false;
                if( !inputDone ) {
                    int in = decoder.dequeueInputBuffer(0);
                    if( in >= 0 ) {
                        busy = true;
                        ByteBuffer buffer = decoder.getInputBuffer(in);
                        int size = buffer != null ? extractor.readSampleData(buffer, 0) : -1;
                        if( size < 0 ) {
                            decoder.queueInputBuffer(in, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inputDone = true;
                        }
                        else {
                            decoder.queueInputBuffer(in, 0, size, extractor.getSampleTime(), 0);
                            extractor.advance();
                        }
                    }
                }
                if( waiting == null && !decoded ) {
                    int o = decoder.dequeueOutputBuffer(info, busy ? 0 : TIMEOUT_US);
                    if( o >= 0 ) {
                        busy = true;
                        if( resampler == null ) {
                            MediaFormat pcm = decoder.getOutputFormat();
                            channels = pcm.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                            rate = pcm.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                            resampler = new ElsResampler(channels, speed);
                            encoder = startEncoder(format, rate, channels);
                        }
                        ByteBuffer data = decoder.getOutputBuffer(o);
                        if( data != null && info.size > 0 ) {
                            data.position(info.offset);
                            data.limit(info.offset + info.size);
                            ShortBuffer shorts = data.order(ByteOrder.nativeOrder()).asShortBuffer();
                            short[] samples = new short[shorts.remaining()];
                            shorts.get(samples);
                            waiting = resampler.push(samples, samples.length);
                            sent = 0;
                            if( waiting.length == 0 )
                                waiting = null;
                        }
                        decoder.releaseOutputBuffer(o, false);
                        if( (info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 ) {
                            decoded = true;
                            short[] rest = resampler.end();
                            if( waiting == null ) {
                                waiting = rest;
                                sent = 0;
                            }
                            else {
                                int n = waiting.length;
                                waiting = java.util.Arrays.copyOf(waiting, n + rest.length);
                                System.arraycopy(rest, 0, waiting, n, rest.length);
                            }
                        }
                    }
                }
                if( encoder != null && (waiting != null || (decoded && !endSent)) ) {
                    int in = encoder.dequeueInputBuffer(busy ? 0 : TIMEOUT_US);
                    if( in >= 0 ) {
                        busy = true;
                        ByteBuffer buffer = encoder.getInputBuffer(in);
                        if( buffer == null )
                            throw new IOException("sound encoder gave no buffer");
                        buffer.clear();
                        int room = buffer.remaining() / 2 / channels * channels;
                        int n = waiting != null ? Math.min(room, waiting.length - sent) : 0;
                        if( n > 0 )
                            buffer.order(ByteOrder.nativeOrder()).asShortBuffer().put(waiting, sent, n);
                        sent += n;
                        if( waiting != null && sent >= waiting.length )
                            waiting = null;
                        endSent = decoded && waiting == null;
                        encoder.queueInputBuffer(in, 0, n * 2, (long)(firstUs / speed) + made * 1000000L / rate, endSent ? MediaCodec.BUFFER_FLAG_END_OF_STREAM : 0);
                        made += n / channels;
                    }
                }
                if( encoder != null ) {
                    int o = encoder.dequeueOutputBuffer(encoded, busy ? 0 : TIMEOUT_US);
                    if( o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ) {
                        busy = true;
                        muxer = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                        track = muxer.addTrack(encoder.getOutputFormat());
                        muxer.start();
                        started = true;
                    }
                    else if( o >= 0 ) {
                        busy = true;
                        ByteBuffer data = encoder.getOutputBuffer(o);
                        if( data != null && encoded.size > 0 && (encoded.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 ) {
                            if( !started )
                                throw new IOException("sound before its format");
                            data.position(encoded.offset);
                            data.limit(encoded.offset + encoded.size);
                            muxer.writeSampleData(track, data, encoded);
                        }
                        encoder.releaseOutputBuffer(o, false);
                        done = (encoded.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    }
                }
                idle = busy ? 0 : idle + 1;
                if( idle > 300 )
                    throw new IOException("the sound stopped responding");
            }
            if( !started )
                throw new IOException("no sound came out");
            started = false;
            muxer.stop();
        }
        finally {
            release(decoder);
            release(encoder);
            if( muxer != null ) {
                try {
                    if( started )
                        muxer.stop();
                }
                catch(RuntimeException e) {
                    // half made: thrown away
                }
                muxer.release();
            }
        }
    }

    private static MediaCodec startEncoder(MediaFormat original, int rate, int channels) throws IOException {
        MediaFormat f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels);
        int bitrate = original.containsKey(MediaFormat.KEY_BIT_RATE) ? original.getInteger(MediaFormat.KEY_BIT_RATE) : 0;
        f.setInteger(MediaFormat.KEY_BIT_RATE, Math.max(128000, Math.min(320000, bitrate)));
        f.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 64 * 1024);
        MediaCodec codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
        try {
            codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
        }
        catch(RuntimeException e) {
            codec.release();
            throw e;
        }
        return codec;
    }

    private static void release(MediaCodec codec) {
        if( codec == null )
            return;
        try {
            codec.stop();
        }
        catch(RuntimeException e) {
            // was never started, or failed
        }
        codec.release();
    }
}
