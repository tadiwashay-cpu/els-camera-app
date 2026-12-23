package com.elscamera.camera;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** The part of an MP4 that says what is where in it (moov), for one H.264 track and at most one
 *  AAC track. From ISO/IEC 14496-12, -14 and -15. No Android classes. */
final class Mp4Index {
    static final int VIDEO = 0, AUDIO = 1;
    /** Ticks a second for the movie and the video track. */
    private static final int TICKS = 90000;

    /** One track: its settings and its frames, in the order they were written. */
    static final class Track {
        byte[] config; // the encoder's csd-0 (and csd-1 after it)
        int count;
        long[] offset = new long[1024], timeUs = new long[1024];
        int[] size = new int[1024];
        boolean[] key = new boolean[1024];

        void add(long at, int bytes, long us, boolean isKey) {
            if( count == size.length ) {
                int n = count * 2;
                offset = Arrays.copyOf(offset, n);
                timeUs = Arrays.copyOf(timeUs, n);
                size = Arrays.copyOf(size, n);
                key = Arrays.copyOf(key, n);
            }
            offset[count] = at;
            timeUs[count] = us;
            size[count] = bytes;
            key[count++] = isKey;
        }
    }

    int width, height, rotation, soundRate, soundChannels;
    long createdMs;
    final Track video = new Track(), audio = new Track();

    boolean playable() {
        return video.count > 0 && video.config != null;
    }

    long durationUs() {
        if( video.count == 0 )
            return 0;
        long first = Long.MAX_VALUE, last = Long.MIN_VALUE;
        for(int i = 0; i < video.count; i++) {
            first = Math.min(first, video.timeUs[i]);
            last = Math.max(last, video.timeUs[i]);
        }
        return last - first + (video.count > 1 ? (last - first) / (video.count - 1) : 33333);
    }

    // ---------------------------------------------------------------- bytes

    private byte[] out = new byte[65536];
    private int at;

    private void room(int n) {
        if( at + n > out.length )
            out = Arrays.copyOf(out, Math.max(out.length * 2, at + n));
    }

    private void u8(int v) {
        room(1);
        out[at++] = (byte)v;
    }

    private void u16(int v) {
        u8(v >> 8);
        u8(v);
    }

    private void u32(long v) {
        room(4);
        out[at++] = (byte)(v >> 24);
        out[at++] = (byte)(v >> 16);
        out[at++] = (byte)(v >> 8);
        out[at++] = (byte)v;
    }

    private void u64(long v) {
        u32(v >>> 32);
        u32(v);
    }

    private void bytes(byte[] b) {
        room(b.length);
        System.arraycopy(b, 0, out, at, b.length);
        at += b.length;
    }

    private void text(String s) {
        bytes(s.getBytes(StandardCharsets.US_ASCII));
    }

    private void zeros(int n) {
        for(int i = 0; i < n; i++)
            u8(0);
    }

    private void set32(int where, long v) {
        int now = at;
        at = where;
        u32(v);
        at = now;
    }

    private int box(String type) {
        int start = at;
        u32(0);
        text(type);
        return start;
    }

    private int fullBox(String type, int version, int flags) {
        int start = box(type);
        u32(((long)version << 24) | flags);
        return start;
    }

    private void end(int start) {
        set32(start, at - start);
    }

    // ---------------------------------------------------------------- the index

    /** @return The whole box, ready to be written after the frames. */
    byte[] build() throws IOException {
        if( !playable() )
            throw new IOException("no video to index");
        at = 0;
        long zeroUs = Long.MAX_VALUE;
        for(int i = 0; i < video.count; i++)
            zeroUs = Math.min(zeroUs, video.timeUs[i]);
        long movieUs = durationUs();
        // sound from before the first picture or after the last is left out
        int soundFrom = 0, soundTo = 0;
        if( audio.config != null && soundRate > 0 ) {
            while( soundFrom < audio.count && audio.timeUs[soundFrom] < zeroUs )
                soundFrom++;
            soundTo = soundFrom;
            while( soundTo < audio.count && audio.timeUs[soundTo] < zeroUs + movieUs )
                soundTo++;
        }
        boolean sound = soundTo > soundFrom;

        int moov = box("moov");
        int mvhd = fullBox("mvhd", 0, 0);
        times();
        u32(TICKS);
        u32(ticks(movieUs, TICKS));
        u32(0x10000); // normal speed
        u16(0x100); // full volume
        zeros(10);
        matrix(0);
        zeros(24);
        u32(sound ? 3 : 2);
        end(mvhd);
        track(1, video, 0, video.count, zeroUs, movieUs, true);
        if( sound )
            track(2, audio, soundFrom, soundTo, zeroUs, movieUs, false);
        end(moov);
        return Arrays.copyOf(out, at);
    }

    private static long ticks(long us, long scale) {
        return Math.round(us * (double)scale / 1.0e6);
    }

    private void times() {
        long t = createdMs / 1000 + 2082844800L; // since 1904
        u32(t);
        u32(t);
    }

    private void matrix(int turn) {
        int a = 0, b = 0, c = 0, d = 0;
        long x = 0, y = 0;
        switch( turn ) {
            case 90: b = 1; c = -1; x = height; break;
            case 180: a = -1; d = -1; x = width; y = height; break;
            case 270: b = -1; c = 1; y = width; break;
            default: a = 1; d = 1; break;
        }
        u32((long)a << 16);
        u32((long)b << 16);
        u32(0);
        u32((long)c << 16);
        u32((long)d << 16);
        u32(0);
        u32(x << 16);
        u32(y << 16);
        u32(0x40000000L);
    }

    private void track(int id, Track t, int from, int to, long zeroUs, long movieUs, boolean isVideo) throws IOException {
        int n = to - from;
        int scale = isVideo ? TICKS : soundRate;
        // when each frame is shown, and when it has to be decoded: the same, unless the encoder
        // changed the order of the frames
        long[] shown = new long[n];
        boolean inOrder = true;
        for(int i = 0; i < n; i++) {
            shown[i] = ticks(t.timeUs[from + i] - zeroUs, scale);
            inOrder &= i == 0 || shown[i] >= shown[i - 1];
        }
        long[] decoded = shown;
        long shift = 0;
        if( !inOrder ) {
            decoded = shown.clone();
            Arrays.sort(decoded);
            for(int i = 0; i < n; i++)
                shift = Math.max(shift, decoded[i] - shown[i]);
        }
        long usual = isVideo ? (n > 1 ? Math.max(1, (decoded[n - 1] - decoded[0]) / (n - 1)) : TICKS / 30) : 1024;
        long length = decoded[n - 1] - decoded[0] + usual;
        long delay = isVideo ? 0 : ticks(t.timeUs[from] - zeroUs, TICKS);
        long movieLength = isVideo ? ticks(movieUs, TICKS) : delay + Math.round(length * (double)TICKS / scale);

        int trak = box("trak");
        int tkhd = fullBox("tkhd", 0, 7);
        times();
        u32(id);
        u32(0);
        u32(movieLength);
        zeros(8);
        u16(0);
        u16(0);
        u16(isVideo ? 0 : 0x100);
        u16(0);
        matrix(isVideo ? rotation : 0);
        u32(isVideo ? (long)width << 16 : 0);
        u32(isVideo ? (long)height << 16 : 0);
        end(tkhd);

        if( delay > 0 || shift > 0 ) {
            int edts = box("edts"), elst = fullBox("elst", 0, 0);
            u32(delay > 0 ? 2 : 1);
            if( delay > 0 ) { // nothing until the sound starts
                u32(delay);
                u32(-1);
                u32(0x10000);
            }
            u32(movieLength - delay);
            u32(shift);
            u32(0x10000);
            end(elst);
            end(edts);
        }

        int mdia = box("mdia");
        int mdhd = fullBox("mdhd", 0, 0);
        times();
        u32(scale);
        u32(length);
        u16(0x55c4); // no language
        u16(0);
        end(mdhd);
        int hdlr = fullBox("hdlr", 0, 0);
        u32(0);
        text(isVideo ? "vide" : "soun");
        zeros(12);
        text(isVideo ? "VideoHandle" : "SoundHandle");
        u8(0);
        end(hdlr);
        int minf = box("minf");
        if( isVideo ) {
            int vmhd = fullBox("vmhd", 0, 1);
            zeros(8);
            end(vmhd);
        }
        else {
            int smhd = fullBox("smhd", 0, 0);
            zeros(4);
            end(smhd);
        }
        int dinf = box("dinf"), dref = fullBox("dref", 0, 0);
        u32(1);
        end(fullBox("url ", 0, 1)); // in this file
        end(dref);
        end(dinf);

        int stbl = box("stbl");
        int stsd = fullBox("stsd", 0, 0);
        u32(1);
        if( isVideo )
            videoEntry(t);
        else
            soundEntry(t, from, to, movieUs);
        end(stsd);

        int stts = fullBox("stts", 0, 0), runs = 0, runsAt = at;
        u32(0);
        long same = 0, run = 0;
        for(int i = 0; i < n; i++) {
            long d = i + 1 < n ? decoded[i + 1] - decoded[i] : usual;
            if( run > 0 && d != same ) {
                u32(run);
                u32(same);
                runs++;
                run = 0;
            }
            same = d;
            run++;
        }
        u32(run);
        u32(same);
        set32(runsAt, runs + 1);
        end(stts);

        if( !inOrder ) {
            int ctts = fullBox("ctts", 0, 0);
            u32(n);
            for(int i = 0; i < n; i++) {
                u32(1);
                u32(shown[i] - decoded[i] + shift);
            }
            end(ctts);
        }
        if( isVideo ) {
            int stss = fullBox("stss", 0, 0), keys = 0, keysAt = at;
            u32(0);
            for(int i = 0; i < n; i++) {
                if( t.key[from + i] ) {
                    u32(i + 1);
                    keys++;
                }
            }
            set32(keysAt, keys);
            end(stss);
        }
        int stsz = fullBox("stsz", 0, 0);
        u32(0);
        u32(n);
        for(int i = from; i < to; i++)
            u32(t.size[i]);
        end(stsz);

        // frames next to each other in the file make a chunk
        int stsc = fullBox("stsc", 0, 0), changes = 0, changesAt = at;
        u32(0);
        long[] chunks = new long[n];
        int chunk = 0, before = 0;
        for(int i = from; i < to; ) {
            int j = i + 1;
            while( j < to && t.offset[j] == t.offset[j - 1] + t.size[j - 1] )
                j++;
            chunks[chunk++] = t.offset[i];
            if( j - i != before ) {
                u32(chunk);
                u32(j - i);
                u32(1);
                changes++;
                before = j - i;
            }
            i = j;
        }
        set32(changesAt, changes);
        end(stsc);
        boolean big = chunks[chunk - 1] > 0xffffffffL;
        int stco = fullBox(big ? "co64" : "stco", 0, 0);
        u32(chunk);
        for(int i = 0; i < chunk; i++) {
            if( big )
                u64(chunks[i]);
            else
                u32(chunks[i]);
        }
        end(stco);
        end(stbl);
        end(minf);
        end(mdia);
        end(trak);
    }

    private void videoEntry(Track t) throws IOException {
        int avc1 = box("avc1");
        zeros(6);
        u16(1);
        zeros(16);
        u16(width);
        u16(height);
        u32(0x480000); // 72 dpi
        u32(0x480000);
        u32(0);
        u16(1);
        zeros(32);
        u16(24);
        u16(0xffff);
        int avcc = box("avcC");
        bytes(Avc.config(t.config));
        end(avcc);
        end(avc1);
    }

    private void soundEntry(Track t, int from, int to, long movieUs) {
        long total = 0;
        for(int i = from; i < to; i++)
            total += t.size[i];
        long rate = movieUs > 0 ? total * 8 * 1000000 / movieUs : 0;
        int mp4a = box("mp4a");
        zeros(6);
        u16(1);
        zeros(8);
        u16(soundChannels);
        u16(16);
        u32(0);
        u32((long)soundRate << 16);
        int esds = fullBox("esds", 0, 0);
        int config = t.config.length;
        u8(3);
        u8(3 + 2 + 13 + 2 + config + 2 + 1);
        u16(0);
        u8(0);
        u8(4);
        u8(13 + 2 + config);
        u8(0x40); // AAC
        u8(0x15); // sound
        u8(0);
        u16(6144 / 8 * soundChannels);
        u32(rate);
        u32(rate);
        u8(5);
        u8(config);
        bytes(t.config);
        u8(6);
        u8(1);
        u8(2);
        end(esds);
        end(mp4a);
    }
}
