package com.elscamera.camera;

import com.elscamera.engine.ElsRecordFile;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Writes a video so that it survives the app being closed at any moment.
 *
 *  Android's MediaMuxer writes the index of an MP4 at the end, so a video that is cut off (the
 *  phone runs out of memory and closes the app, the encoder crashes) can't be played at all.
 *  Here the frames go to the video file as they come, and what is where in it goes to a small
 *  file next to it, the journal. If the recording ends well the index is written and the journal
 *  deleted; if not, recover() writes the index from the journal the next time the app starts.
 *
 *  One thread at a time. No Android classes, so it can be tested on a computer.
 */
public class Mp4Writer {
    public static final int VIDEO = Mp4Index.VIDEO, AUDIO = Mp4Index.AUDIO;
    private static final String KEY = "els recording 1";
    private static final int NOTE = 1, SETTINGS = 2, FRAMES = 3, LAYOUT = 4;
    private static final int START = 40; // where the frames start: after the file type and a box header
    /** Frames noted together, about a quarter of a second. */
    private static final int BATCH = 20, FRAME_BYTES = 22;

    /** The video file. */
    public interface Out {
        void write(long at, ByteBuffer data) throws IOException;

        void truncate(long size) throws IOException;
    }

    private final Out out;
    private final Mp4Index index = new Mp4Index();
    private final ElsRecordFile journal;
    private final ByteBuffer batch = ByteBuffer.allocate(BATCH * FRAME_BYTES);
    private long end = START;
    private boolean closed;

    /** @param note Whatever is needed to find the video file again (see readNote()). */
    public Mp4Writer(Out out, File journalFile, String note, int width, int height, int rotation, long createdMs) throws IOException {
        this.out = out;
        index.width = width;
        index.height = height;
        index.rotation = rotation;
        index.createdMs = createdMs;
        journal = new ElsRecordFile(journalFile, KEY);
        try {
            journal.clear();
            journal.add(NOTE, ByteBuffer.wrap(note.getBytes(StandardCharsets.UTF_8)));
            ByteBuffer b = ByteBuffer.allocate(20);
            b.putInt(width).putInt(height).putInt(rotation).putLong(createdMs).flip();
            journal.add(LAYOUT, b);
            writeStart(out, START);
        }
        catch(IOException e) {
            journal.close();
            throw e;
        }
    }

    private Mp4Writer(Out out, ElsRecordFile journal) {
        this.out = out;
        this.journal = journal;
    }

    /** The file type, and the header of the box that holds the frames. */
    private static void writeStart(Out out, long end) throws IOException {
        ByteBuffer b = ByteBuffer.allocate(START);
        b.putInt(24).put("ftypisom".getBytes(StandardCharsets.US_ASCII)).putInt(0x200).put("isommp42".getBytes(StandardCharsets.US_ASCII));
        b.putInt(1).put("mdat".getBytes(StandardCharsets.US_ASCII)).putLong(end - 24);
        b.flip();
        out.write(0, b);
    }

    /** The encoder's settings (csd-0 and csd-1, one after the other), before the first frame.
     *  @param rate,channels For sound. */
    public void setTrack(int track, byte[] config, int rate, int channels) throws IOException {
        if( track == VIDEO )
            Avc.config(config); // unusable settings: better known now than at the end
        applyTrack(index, track, config, rate, channels);
        ByteBuffer b = ByteBuffer.allocate(12 + config.length);
        b.putInt(track).putInt(rate).putInt(channels).put(config).flip();
        journal.add(SETTINGS, b);
    }

    private static void applyTrack(Mp4Index index, int track, byte[] config, int rate, int channels) {
        (track == VIDEO ? index.video : index.audio).config = config;
        if( track == AUDIO ) {
            index.soundRate = rate;
            index.soundChannels = channels;
        }
    }

    public boolean hasTrack(int track) {
        return (track == VIDEO ? index.video : index.audio).config != null;
    }

    /** Adds a frame as it comes from the encoder. */
    public void write(int track, byte[] data, long timeUs, boolean key) throws IOException {
        byte[] bytes = track == VIDEO ? Avc.frame(data) : data;
        if( bytes.length == 0 )
            return;
        out.write(end, ByteBuffer.wrap(bytes));
        (track == VIDEO ? index.video : index.audio).add(end, bytes.length, timeUs, key);
        // noted after it is written: the journal never promises more than there is
        batch.put((byte)track).put((byte)(key ? 1 : 0)).putLong(end).putInt(bytes.length).putLong(timeUs);
        end += bytes.length;
        if( !batch.hasRemaining() )
            flush();
    }

    private void flush() throws IOException {
        if( batch.position() == 0 )
            return;
        batch.flip();
        try {
            journal.add(FRAMES, batch);
        }
        finally {
            batch.clear();
        }
    }

    public long bytes() {
        return end;
    }

    public int frames() {
        return index.video.count;
    }

    public long durationUs() {
        return index.durationUs();
    }

    /** Writes the index. If the phone is out of space, frames are given up from the end to make
     *  room for it. The journal is the caller's to delete, once the video is safe.
     *  @return false if there was nothing to keep. */
    public boolean finish() throws IOException {
        try {
            flush();
        }
        catch(IOException e) {
            // out of space: the index is made from memory
        }
        if( !index.playable() )
            return false;
        for(int tries = 0; ; tries++) {
            byte[] moov = index.build();
            try {
                out.truncate(end);
                out.write(end, ByteBuffer.wrap(moov));
                break;
            }
            catch(IOException e) {
                if( tries == 4 || !giveUp(moov.length + (65536L << (2 * tries))) )
                    throw e;
            }
        }
        writeStart(out, end);
        return true;
    }

    /** Drops frames from the end until this many bytes are free. */
    private boolean giveUp(long bytes) {
        long to = Math.max(START, end - bytes);
        Mp4Index.Track v = index.video, a = index.audio;
        while( v.count > 0 && v.offset[v.count - 1] + v.size[v.count - 1] > to )
            v.count--;
        while( a.count > 0 && a.offset[a.count - 1] + a.size[a.count - 1] > to )
            a.count--;
        if( v.count == 0 )
            return false;
        end = v.offset[v.count - 1] + v.size[v.count - 1];
        if( a.count > 0 )
            end = Math.max(end, a.offset[a.count - 1] + a.size[a.count - 1]);
        return true;
    }

    public void close() {
        if( closed )
            return;
        closed = true;
        try {
            journal.close();
        }
        catch(IOException ignored) {
        }
    }

    // ---------------------------------------------------------------- after the app was closed

    /** The note a journal was made with, or null if it has none (it was cut off at the very
     *  start, before anything was filmed). */
    public static String readNote(File journalFile) throws IOException {
        final String[] note = {null};
        final ElsRecordFile file = new ElsRecordFile(journalFile, KEY);
        try {
            file.scan((type, at, length) -> {
                if( type == NOTE )
                    note[0] = new String(file.read(at, length), StandardCharsets.UTF_8);
            });
        }
        finally {
            file.close();
        }
        return note[0];
    }

    /** Makes a video that was cut off whole again.
     *  @param size The video file's size now.
     *  @return The length kept in microseconds, or 0 if there was nothing to keep. */
    public static long recover(File journalFile, Out out, final long size) throws IOException {
        final ElsRecordFile file = new ElsRecordFile(journalFile, KEY);
        final Mp4Writer w = new Mp4Writer(out, file);
        try {
            file.scan((type, at, length) -> {
                ByteBuffer b = ByteBuffer.wrap(file.read(at, length));
                if( type == LAYOUT ) {
                    w.index.width = b.getInt();
                    w.index.height = b.getInt();
                    w.index.rotation = b.getInt();
                    w.index.createdMs = b.getLong();
                }
                else if( type == SETTINGS ) {
                    int track = b.getInt(), rate = b.getInt(), channels = b.getInt();
                    byte[] config = new byte[b.remaining()];
                    b.get(config);
                    applyTrack(w.index, track, config, rate, channels);
                }
                else if( type == FRAMES ) {
                    while( b.remaining() >= FRAME_BYTES ) {
                        int track = b.get();
                        boolean key = b.get() != 0;
                        long from = b.getLong();
                        int bytes = b.getInt();
                        long us = b.getLong();
                        if( from + bytes > size )
                            continue; // noted, but it never reached the storage
                        (track == VIDEO ? w.index.video : w.index.audio).add(from, bytes, us, key);
                        w.end = Math.max(w.end, from + bytes);
                    }
                }
            });
            return w.finish() ? w.durationUs() : 0;
        }
        finally {
            w.close();
        }
    }
}
