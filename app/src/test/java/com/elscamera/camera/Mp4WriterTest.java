package com.elscamera.camera;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;

public class Mp4WriterTest {
    @Rule
    public final TemporaryFolder dir = new TemporaryFolder();

    private static final byte[] CONFIG = {0, 0, 0, 1, 0x67, 0x64, 0, 0x28, 1, 2, 3, 0, 0, 0, 1, 0x68, 5, 6};
    private static final byte[] SOUND = {0x11, (byte)0x90};

    /** A file, with a limit like a full phone. */
    private static class Disk implements Mp4Writer.Out {
        final RandomAccessFile file;
        long space = Long.MAX_VALUE;

        Disk(File f) throws IOException {
            file = new RandomAccessFile(f, "rw");
        }

        @Override
        public void write(long at, ByteBuffer data) throws IOException {
            int n = data.remaining();
            if( at + n > space ) {
                file.seek(at); // full: part of it is written
                file.write(data.array(), 0, (int)Math.max(0, space - at));
                throw new IOException("No space left on device");
            }
            file.seek(at);
            file.write(data.array(), data.position(), n);
        }

        @Override
        public void truncate(long size) throws IOException {
            if( file.length() > size )
                file.setLength(size);
        }
    }

    private static byte[] frame(int i) {
        byte[] b = new byte[4 + 200 + i % 7];
        Arrays.fill(b, (byte)(i % 100 + 50));
        b[0] = b[1] = b[2] = 0;
        b[3] = 1;
        b[4] = (byte)(i % 30 == 0 ? 0x65 : 0x41);
        return b;
    }

    /** A second and a half: 45 frames, and sound that starts a little before. */
    private Mp4Writer film(Disk disk, File journal, int frames) throws IOException {
        Mp4Writer w = new Mp4Writer(disk, journal, "note \u00e9", 1920, 1440, 90, 1700000000000L);
        w.setTrack(Mp4Writer.VIDEO, CONFIG, 0, 0);
        w.setTrack(Mp4Writer.AUDIO, SOUND, 48000, 2);
        int sound = 0;
        for(int i = 0; i < frames; i++) {
            long t = 5000000 + i * 33333L;
            while( 4990000 + sound * 21333L < t + 33333 )
                w.write(Mp4Writer.AUDIO, new byte[]{1, 2, 3, 4, 5}, 4990000 + sound++ * 21333L, true);
            w.write(Mp4Writer.VIDEO, frame(i), t, i % 30 == 0);
        }
        return w;
    }

    // a small reader ------------------------------------------------------------

    /** Where a box's contents start, by path ("moov/trak/tkhd"; "trak2" is the second). */
    private static int find(ByteBuffer b, int from, int to, String path) {
        String[] p = path.split("/", 2);
        String type = p[0].substring(0, 4);
        int which = p[0].length() > 4 ? p[0].charAt(4) - '0' : 1;
        int at = from;
        while( at + 8 <= to ) {
            long size = b.getInt(at) & 0xffffffffL;
            int head = 8;
            if( size == 1 ) {
                size = b.getLong(at + 8);
                head = 16;
            }
            assertTrue("box of " + size + " at " + at, size >= head && at + size <= to);
            if( new String(b.array(), at + 4, 4, StandardCharsets.US_ASCII).equals(type) && --which == 0 )
                return p.length == 1 ? at + head : find(b, at + head, (int)(at + size), p[1]);
            at += (int)size;
        }
        assertEquals("the boxes fill the file", to, at);
        return -1;
    }

    private static final String STBL = "/mdia/minf/stbl/";

    /** Reads a video back: checks that every frame is where the index says. Returns the number of frames. */
    private static int check(File f) throws IOException {
        ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(f.toPath()));
        int end = b.capacity();
        int stsz = find(b, 0, end, "moov/trak" + STBL + "stsz"), stco = find(b, 0, end, "moov/trak" + STBL + "stco");
        int stsc = find(b, 0, end, "moov/trak" + STBL + "stsc"), stts = find(b, 0, end, "moov/trak" + STBL + "stts");
        int n = b.getInt(stsz + 8), chunks = b.getInt(stco + 4), rows = b.getInt(stsc + 4);
        int sample = 0, row = 0;
        for(int c = 0; c < chunks; c++) {
            while( row + 1 < rows && b.getInt(stsc + 8 + 12 * (row + 1)) <= c + 1 )
                row++;
            int at = b.getInt(stco + 8 + 4 * c);
            for(int i = 0; i < b.getInt(stsc + 8 + 12 * row + 4); i++, sample++) {
                int size = b.getInt(stsz + 12 + 4 * sample);
                byte[] want = frame(sample);
                assertEquals(want.length, size);
                assertEquals(size - 4, b.getInt(at)); // the length instead of the start code
                assertArrayEquals(Arrays.copyOfRange(want, 4, want.length), Arrays.copyOfRange(b.array(), at + 4, at + size));
                at += size;
            }
        }
        assertEquals(n, sample);
        int counted = 0;
        for(int i = 0; i < b.getInt(stts + 4); i++) {
            counted += b.getInt(stts + 8 + 8 * i);
            assertEquals(3000, b.getInt(stts + 12 + 8 * i), 1);
        }
        assertEquals(n, counted);
        return n;
    }

    @Test
    public void wholeVideo() throws IOException {
        File f = dir.newFile(), j = new File(dir.getRoot(), "j");
        Mp4Writer w = film(new Disk(f), j, 45);
        assertEquals(1500000, w.durationUs(), 100);
        assertTrue(w.finish());
        w.close();
        assertEquals(45, check(f));
        ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(f.toPath()));
        int tkhd = find(b, 0, b.capacity(), "moov/trak/tkhd");
        assertEquals(1920 << 16, b.getInt(tkhd + 76));
        assertEquals(0, b.getInt(tkhd + 40)); // turned by 90 degrees
        assertEquals(0x10000, b.getInt(tkhd + 44));
        assertEquals(135000, b.getInt(find(b, 0, b.capacity(), "moov/mvhd") + 16), 2);
        int stss = find(b, 0, b.capacity(), "moov/trak" + STBL + "stss");
        assertEquals(2, b.getInt(stss + 4));
        assertEquals(31, b.getInt(stss + 12));
        // the sound from before the first picture is gone, and the rest starts a little later
        int elst = find(b, 0, b.capacity(), "moov/trak2/edts/elst");
        assertEquals(2, b.getInt(elst + 4));
        assertEquals((21333 - 10000) * 90 / 1000, b.getInt(elst + 8), 1);
        assertEquals(70, b.getInt(find(b, 0, b.capacity(), "moov/trak2" + STBL + "stsz") + 8), 1);
    }

    @Test
    public void appClosedWhileFilming() throws IOException {
        File f = dir.newFile(), j = new File(dir.getRoot(), "j");
        Mp4Writer w = film(new Disk(f), j, 45);
        w.close(); // never finished
        assertEquals("note \u00e9", Mp4Writer.readNote(j));
        long us = Mp4Writer.recover(j, new Disk(f), f.length());
        assertTrue("kept " + us, us > 1000000);
        int n = check(f);
        assertTrue(n + " frames", n >= 45 - 20);
        // cut off again while mending, or mended twice: nothing is lost
        assertEquals(us, Mp4Writer.recover(j, new Disk(f), f.length()));
        assertEquals(n, check(f));
    }

    @Test
    public void filesCutShort() throws IOException {
        File f = dir.newFile(), j = new File(dir.getRoot(), "j");
        film(new Disk(f), j, 45).close();
        new RandomAccessFile(f, "rw").setLength(5000); // the last frames never reached the storage
        try( RandomAccessFile r = new RandomAccessFile(j, "rw") ) {
            r.setLength(r.length() - 7); // nor the last note
        }
        assertTrue(Mp4Writer.recover(j, new Disk(f), f.length()) > 0);
        int n = check(f);
        assertTrue(n + " frames", n > 10 && n < 25);
    }

    @Test
    public void nothingFilmed() throws IOException {
        File f = dir.newFile(), j = new File(dir.getRoot(), "j");
        Mp4Writer w = new Mp4Writer(new Disk(f), j, "x", 1920, 1080, 0, 0);
        assertFalse(w.finish());
        w.close();
        assertEquals(0, Mp4Writer.recover(j, new Disk(f), f.length()));
        assertNull(Mp4Writer.readNote(dir.newFile()));
    }

    @Test
    public void phoneFull() throws IOException {
        File f = dir.newFile(), j = new File(dir.getRoot(), "j");
        Disk d = new Disk(f);
        Mp4Writer w = new Mp4Writer(d, j, "x", 1920, 1080, 0, 0);
        w.setTrack(Mp4Writer.VIDEO, CONFIG, 0, 0);
        d.space = 200000;
        int i = 0;
        try {
            for(; i < 100000; i++)
                w.write(Mp4Writer.VIDEO, frame(i), i * 33333L, i % 30 == 0);
            throw new AssertionError("never full");
        }
        catch(IOException full) {
            assertTrue(i > 900);
        }
        assertTrue(w.finish());
        w.close();
        assertTrue(f.length() <= 200000);
        int n = check(f);
        assertTrue(n + " of " + i, n > 500 && n < i);
    }

    @Test
    public void startCodes() throws IOException {
        // two parts, a short and a long start code, and settings in between that are dropped
        byte[] in = {0, 0, 1, 0x65, 9, 0, 0, 3, 1, 0, 0, 0, 1, 0x67, 1, 1, 1, 0, 0, 0, 1, 0x65, 7, 7, 0, 0};
        assertArrayEquals(new byte[]{0, 0, 0, 6, 0x65, 9, 0, 0, 3, 1, 0, 0, 0, 3, 0x65, 7, 7}, Avc.frame(in));
        byte[] c = Avc.config(CONFIG);
        assertArrayEquals(new byte[]{1, 0x64, 0, 0x28, (byte)0xff, (byte)0xe1, 0, 7, 0x67, 0x64, 0, 0x28, 1, 2, 3, 1, 0, 3, 0x68, 5, 6}, c);
        try {
            Avc.config(new byte[]{0, 0, 1, 0x67});
            throw new AssertionError();
        }
        catch(IOException expected) {
        }
    }
}
