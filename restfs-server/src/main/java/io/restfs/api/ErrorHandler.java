package io.restfs.api;

import io.restfs.storage.StorageException;
import lombok.extern.slf4j.Slf4j;
import software.amazon.awssdk.core.exception.SdkClientException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.*;
import org.springframework.transaction.TransactionException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartException;

import java.io.IOException;

@RestControllerAdvice
@Slf4j
public class ErrorHandler {
    public record ErrorBody(String code, String message) {}

    private ResponseEntity<ErrorBody> response(ErrorCode code, String message) {
        return ResponseEntity.status(code.status()).body(new ErrorBody(code.name(), message));
    }

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ErrorBody> business(ApiException ex) {
        return response(ex.getCode(), ex.getMessage());
    }

    @ExceptionHandler({StorageException.class, DataAccessException.class, TransactionException.class})
    public ResponseEntity<ErrorBody> unavailable(Exception ex) {
        if (ex instanceof StorageException && ex.getCause() instanceof SdkClientException sdk
                && sdk.getCause() instanceof IOException io && ex.getSuppressed().length == 0) {
            log.warn("S3 transport failed (attempts={}, {}): {}", sdk.numAttempts(),
                    io.getClass().getSimpleName(), io.getMessage());
            log.debug("S3 transport failure details", ex);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "1")
                    .body(new ErrorBody(ErrorCode.BACKEND_UNAVAILABLE.name(), "Backend unavailable"));
        }
        log.error("Backend operation failed", ex);
        return response(ErrorCode.BACKEND_UNAVAILABLE, "Backend unavailable");
    }

    @ExceptionHandler(AsyncRequestNotUsableException.class)
    public void responseUnavailable(AsyncRequestNotUsableException ex) {
        log.debug("Async response no longer writable", ex);
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorBody> other(Exception ex) {
        if (ex instanceof MaxUploadSizeExceededException) {
            return response(ErrorCode.UPLOAD_LIMIT, "File too large");
        }
        if (ex instanceof org.springframework.http.converter.HttpMessageNotReadableException
                || ex instanceof org.springframework.web.method.annotation.MethodArgumentTypeMismatchException) {
            return response(ErrorCode.INVALID_REQUEST, "Invalid request parameters or JSON body");
        }
        if (ex instanceof MultipartException) {
            return response(ErrorCode.INVALID_REQUEST, "Invalid multipart body");
        }
        if (ex instanceof ErrorResponse error) {
            var status = error.getStatusCode();
            return ResponseEntity.status(status).headers(error.getHeaders())
                    .body(new ErrorBody("HTTP_" + status.value(), HttpStatus.valueOf(status.value()).getReasonPhrase()));
        }
        log.error("Unexpected request failure", ex);
        return response(ErrorCode.INTERNAL_ERROR, "Internal server error");
    }
}
