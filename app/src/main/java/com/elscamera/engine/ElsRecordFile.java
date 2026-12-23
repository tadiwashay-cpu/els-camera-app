package com.elscamera.engine;

import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;

/** ELS finish-after: a file that is only ever added to, so that work survives Android closing
 *  ELS at any moment. Each record is its type, its length, its bytes and an end mark; a record
 *  cut short at the end of the file is dropped when the file is opened again.
 *  No Android classes, so it can be tested on a computer.
 */
public class ElsRecordFile implements Closeable {
    private static final int MAGIC = 0x454C5331;
    private static final int KEY = 0;

    public interface Visitor {
        /** One record: its bytes are at `at` in the file, `length` of them. */
        void record(int type, long at, int length) throws IOException;
    }

    private final RandomAccessFile file;
    private final FileChannel channel;
    private final ByteBuffer head = ByteBuffer.allocate(8);
    private final ByteBuffer tail = ByteBuffer.allocate(4);
    private long end;

    /** @param key What the work was made with: a file with another key is started again.
     *             Records have types from 1. */
    public ElsRecordFile(File path, String key) throws IOException {
        file = new RandomAccessFile(path, "rw");
        channel = file.getChannel();
        byte[] wanted = key.getBytes(StandardCharsets.UTF_8);
        final boolean[] same = {false};
        final byte[] expect = wanted;
        try {
            end = walk(new Visitor() {
                private boolean first = true;
                @Override
                public void record(int type, long at, int length) throws IOException {
                    if( first )
                        same[0] = type == KEY && length == expect.length && java.util.Arrays.equals(read(at, length), expect);
                    first = false;
                }
            });
            if( !same[0] ) {
                truncate(0);
                add(KEY, ByteBuffer.wrap(wanted));
            }
            else {
                truncate(end);
            }
        }
        catch(IOException e) {
            file.close();
            throw e;
        }
    }

    /** Visits every whole record in order; returns where the last one ends. */
    private long walk(Visitor visitor) throws IOException {
        long at = 0, size = channel.size();
        while( at + 12 <= size ) {
            head.clear();
            if( !fill(head, at) )
                break;
            int type = head.getInt(0), length = head.getInt(4);
            long after = at + 8 + (long)length + 4;
            if( length < 0 || type < 0 || after > size )
                break;
            tail.clear();
            if( !fill(tail, after - 4) || tail.getInt(0) != (length ^ MAGIC) )
                break;
            visitor.record(type, at + 8, length);
            at = after;
        }
        return at;
    }

    public void scan(final Visitor visitor) throws IOException {
        walk(new Visitor() {
            @Override
            public void record(int type, long at, int length) throws IOException {
                if( type != KEY )
                    visitor.record(type, at, length);
            }
        });
    }

    private boolean fill(ByteBuffer to, long at) throws IOException {
        while( to.hasRemaining() ) {
            int n = channel.read(to, at + to.position());
            if( n < 0 )
                return false;
        }
        return true;
    }

    public byte[] read(long at, int length) throws IOException {
        byte[] data = new byte[length];
        if( !fill(ByteBuffer.wrap(data), at) )
            throw new IOException("progress file too short");
        return data;
    }

    /** Reads into `to` from its start, leaving it ready to be read (position 0, limit length). */
    public void read(long at, int length, ByteBuffer to) throws IOException {
        to.clear();
        to.limit(length);
        long from = at;
        while( to.hasRemaining() ) {
            int n = channel.read(to, from);
            if( n < 0 )
                throw new IOException("progress file too short");
            from += n;
        }
        to.flip();
    }

    /** Adds a record made of the given parts. */
    public void add(int type, ByteBuffer... parts) throws IOException {
        int length = 0;
        for(ByteBuffer part : parts)
            length += part.remaining();
        channel.position(end);
        head.clear();
        head.putInt(type).putInt(length).flip();
        write(head);
        for(ByteBuffer part : parts)
            write(part);
        tail.clear();
        tail.putInt(length ^ MAGIC).flip();
        write(tail);
        end = channel.position();
    }

    private void write(ByteBuffer data) throws IOException {
        while( data.hasRemaining() )
            channel.write(data);
    }

    /** Where the record whose bytes are at `at` starts, for cutBefore(). */
    public void cutBefore(long at) throws IOException {
        truncate(at - 8);
    }

    /** Drops every record except the key. */
    public void clear() throws IOException {
        final long[] first = {end};
        scan(new Visitor() {
            private boolean seen;
            @Override
            public void record(int type, long at, int length) {
                if( !seen )
                    first[0] = at - 8;
                seen = true;
            }
        });
        truncate(first[0]);
    }

    private void truncate(long to) throws IOException {
        if( channel.size() > to )
            channel.truncate(to);
        end = to;
    }

    public long size() {
        return end;
    }

    @Override
    public void close() throws IOException {
        file.close();
    }
}
