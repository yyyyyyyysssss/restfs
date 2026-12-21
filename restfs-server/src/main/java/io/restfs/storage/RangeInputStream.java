package io.restfs.storage;

import java.io.IOException;
import java.io.InputStream;
import java.util.Objects;

class RangeInputStream extends InputStream {
    private final InputStream input;
    private long remaining;
    private boolean closed;

    static long endExclusive(long offset, long length) {
        if (offset < 0 || length < 0 || length > Long.MAX_VALUE - offset)
            throw new IllegalArgumentException("Invalid byte range");
        return offset + length;
    }

    static boolean matches(String contentRange, long offset, long end) {
        String prefix = "bytes " + offset + "-" + end + "/";
        if (contentRange == null || !contentRange.regionMatches(true, 0, prefix, 0, prefix.length())) return false;
        String total = contentRange.substring(prefix.length());
        if (total.equals("*")) return true;
        try {
            return Long.parseLong(total) > end;
        } catch (NumberFormatException invalid) {
            return false;
        }
    }

    RangeInputStream(InputStream input, long length) {
        this.input = input;
        this.remaining = length;
    }

    @Override
    public int read() throws IOException {
        if (remaining == 0) return -1;
        int value = input.read();
        if (value >= 0) remaining--;
        return value;
    }

    @Override
    public int read(byte[] bytes, int offset, int length) throws IOException {
        Objects.checkFromIndexSize(offset, length, bytes.length);
        if (length == 0) return 0;
        if (remaining == 0) return -1;
        int count = input.read(bytes, offset, (int) Math.min(remaining, length));
        if (count > 0) remaining -= count;
        return count;
    }

    @Override
    public final void close() throws IOException {
        if (closed) return;
        closed = true;
        closeSource(remaining == 0);
    }

    protected void closeSource(boolean complete) throws IOException {
        input.close();
    }
}
