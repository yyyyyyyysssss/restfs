package io.restfs.storage;

public class StorageException extends RuntimeException {
    public StorageException(Throwable cause) {
        this("Storage operation failed", cause);
    }

    protected StorageException(String message, Throwable cause) {
        super(message, cause);
    }

    public StorageException(String message) {
        super(message);
    }
}
