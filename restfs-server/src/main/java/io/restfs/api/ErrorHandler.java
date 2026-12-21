package io.restfs.api;

import io.restfs.storage.StorageException;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import software.amazon.awssdk.core.exception.SdkClientException;
import org.springframework.dao.DataAccessException;
import org.springframework.http.*;
import org.springframework.transaction.TransactionException;
import org.springframework.web.ErrorResponse;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.context.request.async.AsyncRequestTimeoutException;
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

    @ExceptionHandler(AsyncRequestNotUsableException.class)
    public void disconnected(AsyncRequestNotUsableException ex) {
        log.debug("Async response no longer writable");
    }

    @ExceptionHandler(AsyncRequestTimeoutException.class)
    public ResponseEntity<ErrorBody> timeout(HttpServletResponse response) {
        if (response.isCommitted()) {
            log.debug("Async transfer timed out after headers were sent (status={})", response.getStatus());
            return null;
        }
        log.warn("Async request timed out before response started");
        prepareJson(response);
        return response(ErrorCode.REQUEST_TIMEOUT, "Request timed out");
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorBody> handle(Exception ex, HttpServletResponse response) {
        if (response.isCommitted()) {
            log.error("Response interrupted (status={}, type={})", response.getStatus(), response.getContentType(), ex);
            return null;
        }
        prepareJson(response);
        if (ex instanceof ApiException api) return response(api.getCode(), api.getMessage());
        if (ex instanceof StorageException || ex instanceof DataAccessException || ex instanceof TransactionException)
            return unavailable(ex);
        return other(ex);
    }

    private void prepareJson(HttpServletResponse response) {
        if (response.containsHeader(HttpHeaders.ACCEPT_RANGES) || response.containsHeader(HttpHeaders.CONTENT_RANGE)
                || response.containsHeader(HttpHeaders.CONTENT_LENGTH) || response.getContentType() != null) {
            // Discard buffered bytes, Content-Length, Content-Range and validators together.
            var retained = new HttpHeaders();
            for (String name : response.getHeaderNames()) {
                if (name.toLowerCase(java.util.Locale.ROOT).startsWith("access-control-")
                        || name.equalsIgnoreCase(HttpHeaders.VARY) || name.equalsIgnoreCase("Referrer-Policy"))
                    response.getHeaders(name).forEach(value -> retained.add(name, value));
            }
            response.reset();
            retained.forEach((name, values) -> values.forEach(value -> response.addHeader(name, value)));
            response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
            response.setHeader("X-Content-Type-Options", "nosniff");
        }
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
    }

    public ResponseEntity<ErrorBody> unavailable(Exception ex) {
        if (ex instanceof StorageException && ex.getCause() instanceof SdkClientException sdk
                && sdk.getCause() instanceof IOException io && ex.getSuppressed().length == 0) {
            log.warn("S3 transport failed (operation={}, attempts={}, {}): {}", ex.getMessage(),
                    sdk.numAttempts(), io.getClass().getSimpleName(), io.getMessage());
            log.debug("S3 transport failure details", ex);
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).header("Retry-After", "1")
                    .body(new ErrorBody(ErrorCode.BACKEND_UNAVAILABLE.name(), "Backend unavailable"));
        }
        log.error("Backend operation failed", ex);
        return response(ErrorCode.BACKEND_UNAVAILABLE, "Backend unavailable");
    }

    private ResponseEntity<ErrorBody> other(Exception ex) {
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
