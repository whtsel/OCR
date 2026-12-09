package com.blackboxstream.mobile;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/** Seekable, read-only access to a completed private copy. */
final class FileMediaBytes implements MediaBytes {
    private final RandomAccessFile file;
    private final long length;

    FileMediaBytes(File source) throws IOException {
        file = new RandomAccessFile(source, "r");
        length = file.length();
    }

    @Override public long size() { return length; }

    @Override public synchronized int read(long offset, byte[] data, int start, int count) throws IOException {
        if (offset < 0 || start < 0 || count < 0 || start > data.length - count) throw new IOException("Invalid media range.");
        if (count == 0) return 0;
        if (offset >= length) return -1;
        file.seek(offset);
        return file.read(data, start, (int) Math.min((long) count, length - offset));
    }

    @Override public synchronized void close() throws IOException { file.close(); }
}
