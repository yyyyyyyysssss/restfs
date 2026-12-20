package io.restfs.sdk;

public final class RestFsException extends RuntimeException {
    private final int statusCode;
    private final String errorCode;
    private final String uploadId;

    RestFsException(int status, String code, String message, String id, Throwable cause) {
        super(message, cause);
        statusCode = status;
        errorCode = code;
        uploadId = id;
    }

    RestFsException(String code, String id) { this(0, code, code, id, null); }
    RestFsException(Throwable cause) { this(0, "IO", "RestFS transfer failed", null, cause); }
    public int statusCode() { return statusCode; }
    public String errorCode() { return errorCode; }
    public String uploadId() { return uploadId; }
}
