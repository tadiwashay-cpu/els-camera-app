package com.elscamera.camera;

import java.io.IOException;
import java.util.ArrayList;

/** H.264 as the encoder gives it (parts with start codes between them) turned into what an MP4
 *  holds (parts with their length in front). From ITU-T H.264 annex B and ISO/IEC 14496-15.
 *  No Android classes. */
final class Avc {
    private static final int SPS = 7, PPS = 8, DELIMITER = 9;

    private Avc() {
    }

    /** {start, end} of each part, without the start codes. */
    static ArrayList<int[]> parts(byte[] data, int length) {
        ArrayList<int[]> list = new ArrayList<>();
        int start = -1, zeros = 0;
        for(int i = 0; i < length; i++) {
            byte b = data[i];
            if( b == 0 ) {
                zeros++;
                continue;
            }
            if( b == 1 && zeros >= 2 ) {
                if( start >= 0 )
                    list.add(new int[]{start, i - zeros}); // zeros before a start code aren't data
                start = i + 1;
            }
            zeros = 0;
        }
        if( start >= 0 )
            list.add(new int[]{start, length - zeros});
        return list;
    }

    /** One frame for the file. The encoder's settings (SPS, PPS) are left out: they are in the
     *  file's header. */
    static byte[] frame(byte[] data) {
        ArrayList<int[]> parts = parts(data, data.length);
        if( parts.isEmpty() )
            return data; // no start codes: lengths already
        int size = 0;
        for(int[] p : parts) {
            if( keep(data, p) )
                size += 4 + p[1] - p[0];
        }
        byte[] out = new byte[size];
        int at = 0;
        for(int[] p : parts) {
            if( !keep(data, p) )
                continue;
            int n = p[1] - p[0];
            out[at++] = (byte)(n >> 24);
            out[at++] = (byte)(n >> 16);
            out[at++] = (byte)(n >> 8);
            out[at++] = (byte)n;
            System.arraycopy(data, p[0], out, at, n);
            at += n;
        }
        return out;
    }

    private static boolean keep(byte[] data, int[] p) {
        if( p[1] <= p[0] )
            return false;
        int type = data[p[0]] & 31;
        return type != SPS && type != PPS && type != DELIMITER;
    }

    /** The decoder's settings for the file's header (avcC).
     *  @param csd The encoder's csd-0 and csd-1 one after the other. */
    static byte[] config(byte[] csd) throws IOException {
        ArrayList<int[]> sps = new ArrayList<>(), pps = new ArrayList<>();
        int size = 7;
        for(int[] p : parts(csd, csd.length)) {
            if( p[1] <= p[0] )
                continue;
            int type = csd[p[0]] & 31;
            if( type == SPS || type == PPS ) {
                (type == SPS ? sps : pps).add(p);
                size += 2 + p[1] - p[0];
            }
        }
        if( sps.isEmpty() || pps.isEmpty() || sps.get(0)[1] - sps.get(0)[0] < 4 )
            throw new IOException("no H.264 settings from the encoder (" + csd.length + " bytes)");
        byte[] out = new byte[size];
        int s = sps.get(0)[0];
        out[0] = 1;
        out[1] = csd[s + 1]; // profile
        out[2] = csd[s + 2];
        out[3] = csd[s + 3]; // level
        out[4] = (byte)0xff; // lengths have 4 bytes
        out[5] = (byte)(0xe0 | sps.size());
        int at = put(csd, sps, out, 6);
        out[at++] = (byte)pps.size();
        put(csd, pps, out, at);
        return out;
    }

    /** Whether data has the settings a file needs: from the encoder, or in front of a key frame. */
    static boolean hasConfig(byte[] data) {
        try {
            config(data);
            return true;
        }
        catch(IOException e) {
            return false;
        }
    }

    private static int put(byte[] from, ArrayList<int[]> parts, byte[] to, int at) {
        for(int[] p : parts) {
            int n = p[1] - p[0];
            to[at++] = (byte)(n >> 8);
            to[at++] = (byte)n;
            System.arraycopy(from, p[0], to, at, n);
            at += n;
        }
        return at;
    }
}
