package com.elscamera;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.elscamera.engine.ElsRecordFile;
import com.elscamera.engine.ElsResampler;

import org.junit.Test;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayList;

/** Finishing that carries on after being closed, and the slowed sound. */
public class ElsResumeTest {
    private static ArrayList<String> records(final ElsRecordFile file) throws IOException {
        final ArrayList<String> list = new ArrayList<>();
        file.scan(new ElsRecordFile.Visitor() {
            @Override
            public void record(int type, long at, int length) throws IOException {
                list.add(type + ":" + new String(file.read(at, length), "UTF-8"));
            }
        });
        return list;
    }

    private static ByteBuffer text(String s) {
        return ByteBuffer.wrap(s.getBytes());
    }

    @Test
    public void progressSurvivesBeingCutAnywhere() throws IOException {
        File path = File.createTempFile("els", ".els");
        try( ElsRecordFile file = new ElsRecordFile(path, "video A") ) {
            file.add(1, text("one"));
            file.add(2, text("tw"), text("o"));
            file.add(3);
        }
        byte[] whole = java.nio.file.Files.readAllBytes(path.toPath());
        String[] all = {"1:one", "2:two", "3:"};
        for(int cut = 0; cut <= whole.length; cut++) {
            java.nio.file.Files.write(path.toPath(), java.util.Arrays.copyOf(whole, cut));
            try( ElsRecordFile file = new ElsRecordFile(path, "video A") ) {
                ArrayList<String> got = records(file);
                // always a run of whole records from the start, and more can be added after
                assertTrue(got.size() <= 3);
                for(int i = 0; i < got.size(); i++)
                    assertEquals(all[i], got.get(i));
                file.add(4, text("more"));
                assertEquals(got.size() + 1, records(file).size());
            }
            try( ElsRecordFile file = new ElsRecordFile(path, "video A") ) {
                ArrayList<String> got = records(file);
                assertEquals("4:more", got.get(got.size() - 1));
            }
        }
        java.nio.file.Files.write(path.toPath(), whole);
        try( ElsRecordFile file = new ElsRecordFile(path, "video B") ) {
            assertEquals(0, records(file).size()); // another video or other settings: from the start
        }
        assertTrue(path.delete());
    }

    @Test
    public void progressCanBeCutBack() throws IOException {
        File path = File.createTempFile("els", ".els");
        try( ElsRecordFile file = new ElsRecordFile(path, "k") ) {
            for(int i = 1; i <= 5; i++)
                file.add(i, text("r" + i));
            final long[] third = {0};
            file.scan(new ElsRecordFile.Visitor() {
                @Override
                public void record(int type, long at, int length) {
                    if( type == 3 )
                        third[0] = at;
                }
            });
            file.cutBefore(third[0]);
            assertEquals(java.util.Arrays.asList("1:r1", "2:r2"), records(file));
            file.clear();
            assertEquals(0, records(file).size());
            file.add(9, text("x"));
        }
        try( ElsRecordFile file = new ElsRecordFile(path, "k") ) {
            assertEquals(java.util.Arrays.asList("9:x"), records(file));
        }
        assertTrue(path.delete());
    }

    @Test
    public void slowedSoundIsLongerAndLower() {
        int rate = 48000, n = rate * 2;
        double tone = 1000.0, speed = 0.995;
        short[] in = new short[n * 2];
        for(int i = 0; i < n; i++) {
            in[2 * i] = (short)Math.round(12000 * Math.sin(2 * Math.PI * tone * i / rate));
            in[2 * i + 1] = 500; // the other side: a constant
        }
        short[] whole = resample(in, speed, in.length);
        assertEquals(n / speed, whole.length / 2, 2);
        // the pieces it comes in make no difference (except which way a half is rounded)
        for(int piece : new int[]{2048, 2}) {
            short[] pieces = resample(in, speed, piece);
            assertEquals(whole.length, pieces.length);
            for(int i = 0; i < whole.length; i++)
                assertEquals(whole[i], pieces[i], 1.0);
        }
        // a 995 Hz tone, the same loudness, and no clicks
        for(int i = 0; i < whole.length / 2 - 4; i++) {
            assertEquals(12000 * Math.sin(2 * Math.PI * tone * speed * i / rate), whole[2 * i], 12.0);
            assertEquals(500, whole[2 * i + 1]);
        }
    }

    private static short[] resample(short[] in, double speed, int piece) {
        ElsResampler r = new ElsResampler(2, speed);
        ArrayList<short[]> parts = new ArrayList<>();
        int total = 0;
        for(int at = 0; at < in.length; at += piece) {
            short[] p = java.util.Arrays.copyOfRange(in, at, Math.min(in.length, at + piece));
            parts.add(r.push(p, p.length));
        }
        parts.add(r.end());
        for(short[] p : parts)
            total += p.length;
        short[] out = new short[total];
        int k = 0;
        for(short[] p : parts) {
            System.arraycopy(p, 0, out, k, p.length);
            k += p.length;
        }
        return out;
    }
}
