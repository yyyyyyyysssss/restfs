package io.restfs.storage;

import java.io.IOException;
import java.io.InputStream;

final class RangeInputStream extends InputStream {
    private final InputStream input;
    private long remaining;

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
        if (length == 0) return 0;
        if (remaining == 0) return -1;
        int count = input.read(bytes, offset, (int) Math.min(remaining, length));
        if (count > 0) remaining -= count;
        return count;
    }

    @Override
    public void close() throws IOException {
        input.close();
    }
}
