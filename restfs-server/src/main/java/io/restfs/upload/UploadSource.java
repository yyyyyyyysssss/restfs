package io.restfs.upload;

import io.restfs.storage.StorageException;
import org.apache.commons.codec.digest.DigestUtils;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.io.InputStream;
import java.security.DigestInputStream;
import java.util.HexFormat;
import java.util.function.Supplier;

/** Each SDK reopen starts a fresh digest. Never combine bytes from different attempts. */
final class UploadSource implements Supplier<InputStream> {
    private final MultipartFile file;
    private Attempt current;

    UploadSource(MultipartFile file) {
        this.file = file;
    }

    @Override
    public InputStream get() {
        try {
            current = new Attempt(file.getInputStream());
            return current;
        } catch (IOException ex) {
            throw new StorageException(ex);
        }
    }

    String checksum() {
        if (file.getSize() == 0) return DigestUtils.sha256Hex(new byte[0]);
        if (current == null || current.count != file.getSize()) throw new StorageException("Incomplete upload");
        return HexFormat.of().formatHex(current.getMessageDigest().digest());
    }

    private static final class Attempt extends DigestInputStream {
        private long count;

        Attempt(InputStream input) {
            super(input, DigestUtils.getSha256Digest());
        }

        @Override
        public boolean markSupported() {
            return false;
        }

        @Override
        public void reset() throws IOException {
            throw new IOException("Reopen the upload source to retry");
        }

        @Override
        public int read() throws IOException {
            int value = super.read();
            if (value >= 0) count++;
            return value;
        }

        @Override
        public int read(byte[] bytes, int offset, int length) throws IOException {
            int n = super.read(bytes, offset, length);
            if (n > 0) count += n;
            return n;
        }
    }
}
