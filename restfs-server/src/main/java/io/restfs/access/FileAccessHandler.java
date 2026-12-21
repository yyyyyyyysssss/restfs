package io.restfs.access;

import io.restfs.file.FileObject;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.restfs.storage.StorageRegistry;
import io.restfs.support.SecureRandomUtils;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.async.WebAsyncUtils;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.Collections;
import java.util.List;

@Component
@RequiredArgsConstructor
public class FileAccessHandler {
    private static final String BYTE_UNIT = "bytes=";
    private static final byte[] CRLF = {'\r', '\n'};
    private final StorageRegistry registry;
    private final ObservationRegistry observations;
    private final io.micrometer.core.instrument.MeterRegistry meters;
    @Value("${restfs.stream-timeout}")
    private Duration streamTimeout;

    public ResponseEntity<StreamingResponseBody> read(HttpServletRequest request, FileObject file,
                                                       boolean download, boolean signed) {
        return read(request, file, download, signed, null);
    }

    public ResponseEntity<StreamingResponseBody> read(HttpServletRequest request, FileObject file,
                                                       boolean download, boolean signed, byte[] generated) {
        var headers = new HttpHeaders();
        long size = file.getFileSize();
        long modified = file.getCreatedAt().toEpochSecond(ZoneOffset.UTC);
        String etag = "\"" + file.getEtag() + "\"";
        headers.setETag(etag);
        headers.setLastModified(modified * 1000);
        headers.setCacheControl(signed || download ? CacheControl.noStore() : CacheControl.noCache().cachePrivate());
        headers.set(HttpHeaders.ACCEPT_RANGES, "bytes");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Content-Security-Policy", "sandbox; default-src 'none'; img-src 'self' data:; media-src 'self'");

        HttpStatus condition = preconditions(request, etag, modified);
        if (condition != HttpStatus.OK) return ResponseEntity.status(condition).headers(headers).build();

        var type = download ? MediaType.APPLICATION_OCTET_STREAM : MediaType.parseMediaType(file.getContentType());
        boolean head = HttpMethod.HEAD.matches(request.getMethod());
        String range = combined(request, HttpHeaders.RANGE);
        boolean partial = !head && range != null && range.regionMatches(true, 0, BYTE_UNIT, 0, BYTE_UNIT.length())
                && ifRangeMatches(request, etag, modified);
        List<ByteRange> ranges = List.of();
        if (partial) {
            try {
                ranges = ByteRange.parse(range.substring(BYTE_UNIT.length()), size);
            } catch (IllegalArgumentException invalid) {
                // Reject malformed or excessive range sets with the same 416 as an empty selection.
            }
            if (ranges.isEmpty()) {
                headers.set(HttpHeaders.CONTENT_RANGE, "bytes */" + size);
                return ResponseEntity.status(HttpStatus.REQUESTED_RANGE_NOT_SATISFIABLE).headers(headers).build();
            }
        }

        // Servlet async timeout covers the whole transfer, including time spent waiting for the player.
        if (!head && generated == null) {
            var async = WebAsyncUtils.getAsyncManager(request).getAsyncWebRequest();
            if (async != null) async.setTimeout(streamTimeout.toMillis());
        }
        if (download) headers.setContentDisposition(ContentDisposition.attachment()
                .filename(file.getOriginalName(), StandardCharsets.UTF_8).build());
        if (ranges.size() > 1) return multipart(file, headers, type, ranges, generated);

        var selection = partial ? ranges.getFirst() : new ByteRange(0, size - 1);
        if (partial) headers.set(HttpHeaders.CONTENT_RANGE, selection.contentRange(size));
        headers.setContentLength(selection.length());
        headers.setContentType(type);
        if (head) return ResponseEntity.ok().headers(headers).build();
        return ResponseEntity.status(partial ? HttpStatus.PARTIAL_CONTENT : HttpStatus.OK).headers(headers)
                .body(output -> transfer(file, List.of(selection), List.of(), output, generated, partial));
    }

    private ResponseEntity<StreamingResponseBody> multipart(FileObject file, HttpHeaders headers,
                                                            MediaType type, List<ByteRange> ranges, byte[] generated) {
        String boundary = "restfs-" + SecureRandomUtils.newId();
        headers.setContentType(MediaType.parseMediaType("multipart/byteranges; boundary=" + boundary));
        List<byte[]> prefixes = ranges.stream().map(range -> (
                "--" + boundary + "\r\nContent-Type: " + type + "\r\nContent-Range: "
                + range.contentRange(file.getFileSize()) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII)).toList();
        byte[] closing = ("--" + boundary + "--\r\n").getBytes(StandardCharsets.US_ASCII);
        long length = closing.length;
        for (int i = 0; i < ranges.size(); i++) {
            length = Math.addExact(length, ranges.get(i).length());
            length = Math.addExact(length, prefixes.get(i).length + CRLF.length);
        }
        headers.setContentLength(length);
        return ResponseEntity.status(HttpStatus.PARTIAL_CONTENT).headers(headers).body(output -> {
            transfer(file, ranges, prefixes, output, generated, true);
            output.write(closing);
        });
    }

    private void transfer(FileObject file, List<ByteRange> ranges, List<byte[]> prefixes, OutputStream output,
                          byte[] generated, boolean partial) throws IOException {
        int capacity = 0;
        for (var range : ranges) capacity = (int) Math.max(capacity, Math.min(65536, range.length()));
        if (capacity == 0) return;
        byte[] buffer = generated == null ? new byte[capacity] : null;
        var storage = generated == null ? registry.require(file.getStorageId()) : null;
        boolean multipart = !prefixes.isEmpty();
        for (int i = 0; i < ranges.size();) {
            // Adjacent parts share a single storage request without changing the multipart wire format.
            int first = i++;
            while (i < ranges.size() && ranges.get(i - 1).end() + 1 == ranges.get(i).start()) i++;
            int stop = i;
            long offset = ranges.get(first).start();
            long length = ranges.get(stop - 1).end() - offset + 1;
            if (generated != null) {
                for (int j = first; j < stop; j++) {
                    var range = ranges.get(j);
                    if (multipart) output.write(prefixes.get(j));
                    output.write(generated, Math.toIntExact(range.start()), Math.toIntExact(range.length()));
                    if (multipart) output.write(CRLF);
                }
                continue;
            }
            Observation.createNotStarted("restfs.storage.download", observations)
                    .lowCardinalityKeyValue("storage", file.getStorageId())
                    .observeChecked(() -> {
                        try (var input = partial ? storage.open(file.location(), offset, length)
                                : storage.openSequential(file.location(), length)) {
                            for (int j = first; j < stop; j++) {
                                if (multipart) output.write(prefixes.get(j));
                                copy(input, output, buffer, ranges.get(j).length());
                                if (multipart) output.write(CRLF);
                            }
                        }
                    });
            meters.counter("restfs.download.bytes", "storage", file.getStorageId()).increment(length);
        }
    }

    private static void copy(InputStream input, OutputStream output, byte[] buffer, long remaining) throws IOException {
        while (remaining > 0) {
            int count = input.read(buffer, 0, (int) Math.min(remaining, buffer.length));
            if (count < 0) throw new EOFException("Incomplete file");
            output.write(buffer, 0, count);
            remaining -= count;
        }
    }

    // Evaluate GET/HEAD preconditions before deciding whether to process Range (RFC 9110 §13.2.2).
    private HttpStatus preconditions(HttpServletRequest request, String etag, long modified) {
        String match = combined(request, HttpHeaders.IF_MATCH);
        if (match != null) {
            if (!matches(match, etag, false)) return HttpStatus.PRECONDITION_FAILED;
        } else {
            long unmodified = date(request, HttpHeaders.IF_UNMODIFIED_SINCE);
            if (unmodified >= 0 && modified > unmodified) return HttpStatus.PRECONDITION_FAILED;
        }
        String none = combined(request, HttpHeaders.IF_NONE_MATCH);
        if (none != null ? matches(none, etag, true) : date(request, HttpHeaders.IF_MODIFIED_SINCE) >= modified) {
            return HttpStatus.NOT_MODIFIED;
        }
        return HttpStatus.OK;
    }

    private boolean ifRangeMatches(HttpServletRequest request, String etag, long modified) {
        String value = request.getHeader(HttpHeaders.IF_RANGE);
        if (value == null) return true;
        if (value.trim().equals(etag)) return true;
        return date(request, HttpHeaders.IF_RANGE) == modified;
    }

    private String combined(HttpServletRequest request, String name) {
        var values = request.getHeaders(name);
        return values.hasMoreElements() ? String.join(",", Collections.list(values)) : null;
    }

    private long date(HttpServletRequest request, String name) {
        try {
            long millis = request.getDateHeader(name);
            return millis < 0 ? -1 : millis / 1000;
        } catch (IllegalArgumentException ignored) {
            return -1;
        }
    }

    private boolean matches(String list, String etag, boolean weak) {
        for (String candidate : list.split(",")) {
            String value = candidate.trim();
            if (value.equals("*") || value.equals(etag) || (weak && value.equals("W/" + etag))) return true;
        }
        return false;
    }
}
