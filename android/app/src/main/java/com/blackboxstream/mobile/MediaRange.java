package com.blackboxstream.mobile;

import java.io.IOException;
import java.io.InputStream;

/** A single bounded HTTP byte range over verified media bytes for the isolated WebView player. */
final class MediaRange {
    final long start, length, total;
    final boolean partial;

    private MediaRange(long start, long length, long total, boolean partial) {
        this.start = start; this.length = length; this.total = total; this.partial = partial;
    }

    static MediaRange parse(String header, long total) {
        if (total <= 0) return null;
        if (header == null || header.trim().isEmpty()) return new MediaRange(0, total, total, false);
        String value = header.trim();
        if (!value.regionMatches(true, 0, "bytes=", 0, 6) || value.indexOf(',') >= 0) return null;
        String range = value.substring(6).trim();
        int dash = range.indexOf('-');
        if (dash < 0 || dash != range.lastIndexOf('-')) return null;
        try {
            long first, last;
            if (dash == 0) {
                long suffix = Long.parseLong(range.substring(1));
                if (suffix <= 0) return null;
                first = Math.max(0, total - suffix);
                last = total - 1;
            } else {
                first = Long.parseLong(range.substring(0, dash));
                if (first < 0 || first >= total) return null;
                String end = range.substring(dash + 1);
                last = end.isEmpty() ? total - 1 : Math.min(Long.parseLong(end), total - 1);
                if (last < first) return null;
            }
            return new MediaRange(first, last - first + 1, total, true);
        } catch (NumberFormatException invalid) { return null; }
    }

    String contentRange() { return "bytes " + start + "-" + (start + length - 1) + "/" + total; }

    InputStream open(MediaBytes source) {
        return new InputStream() {
            private long position;
            private boolean closed;

            @Override public int read() throws IOException {
                byte[] one = new byte[1];
                int n = read(one, 0, 1);
                return n < 0 ? -1 : one[0] & 255;
            }

            @Override public int read(byte[] buffer, int offset, int count) throws IOException {
                if (buffer == null) throw new NullPointerException("buffer");
                if (offset < 0 || count < 0 || count > buffer.length - offset) throw new IndexOutOfBoundsException();
                if (closed) throw new IOException("The media response is closed.");
                if (count == 0) return 0;
                if (position >= length) return -1;
                int requested = (int) Math.min((long) count, length - position);
                int read = source.read(start + position, buffer, offset, requested);
                if (read < 0) throw new IOException("The selected media ended before the requested range.");
                if (read == 0) return 0;
                position += read;
                return read;
            }

            @Override public void close() throws IOException {
                if (closed) return;
                closed = true;
                source.close();
            }
        };
    }
}
